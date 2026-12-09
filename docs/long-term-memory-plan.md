# 记忆系统重构设计方案（对话内工具驱动 + 轻量双层 + Qdrant 混合检索）

状态：已确认并进入实施。

## 1. 定位与核心决策

本次重构放弃重型后台异步提取、多版本历史及遗忘指纹流水线，采用**对话内工具驱动 + 轻量分层 + Qdrant 混合检索**架构：

1. **核心范式**：主模型在对话中按需调用工具检索与维护记忆，不建立后台异步 LLM 提取流水线。
2. **作用域（Scope）**：
   - `personal`（个人全局记忆）：跨所有会话生效，`project_id` 为空。
   - `project`（项目记忆）：归个人所有，但仅在所属项目会话内可见与检索，不跨项目共享或泄漏。
3. **双层分层机制**：
   - **常驻层（`pinned = true`）**：高优先级稳定偏好与关键约束，每轮主 Run 自动注入（上限 600 Token）。
   - **普通层（`pinned = false`）**：其余事实、决策与工作经历，按当前用户消息轻量自动召回（Top-6、上限 1,200 Token、超时 1.5 秒），并支持模型通过 `memory_search` 主动深查。
   - 用户可在管理界面随时一键置顶或取消置顶。
4. **存储与检索引擎**：
   - PostgreSQL `user_memories` 作为唯一主存与权限真源。
   - Qdrant 独立 Collection（`athena_memories_<env>`）复用现有 `RemoteEmbeddingClient` 与 `ChineseTokenizer`，提供向量 + 全文关键词 RRF 混合检索。
   - Embedding 或 Qdrant 故障/超时时，自动降级为 PostgreSQL `ILIKE` 关键词匹配或最近更新排序，不阻断主对话。
5. **模型工具权限与审批**：
   - `memory_search`、`memory_save`（兼容旧别名 `save_user_memory`）、`memory_update`：**免审批**，允许模型主动检索、新增与更新。
   - `memory_delete`：**强制需用户审批**（复用现有 Tool Approval 机制），防止模型误删重要记忆。
6. **极简数据模型与去重/冲突兜底**：
   - 单表扁平结构，不维护多版本历史表与遗忘指纹表。
   - 上下文注入时为每条记忆附带 ID 与精确到秒的更新时间（`[umem_xxx | YYYY-MM-DD HH:MM:SS]`），模型可直接据此调用 `memory_update` 或 `memory_delete`；若同时召回矛盾记忆，以更新时间较新者为准并按需更新旧条目。
   - `memory_save` 在同 `(user_id, scope, project_id)` 作用域内执行归一化精确文本去重，重复内容返回 `unchanged`。
7. **项目删除生命周期**：
   - 软删除项目时，同步清理该项目下的所有项目记忆及 Qdrant 向量，不影响个人全局记忆。
   - 删除会话不影响已保存的记忆；`source_session_id` 仅作弱引用。

## 2. 数据结构设计

### 2.1 PostgreSQL `user_memories`（Flyway `V8__refactor_memory_system.sql`）

在既有 `user_memories` 表上平滑扩展字段，保留原有全部数据与 ID：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | `VARCHAR(64) PK` | 主键（`umem_...`） |
| `user_id` | `VARCHAR(128) NOT NULL` | 归属用户，外键级联删除 |
| `scope` | `VARCHAR(16) NOT NULL DEFAULT 'personal'` | `personal` / `project` |
| `project_id` | `VARCHAR(64) NULL` | 所属项目（外键 `projects(id) ON DELETE CASCADE`） |
| `category` | `VARCHAR(32) NOT NULL DEFAULT 'fact'` | `preference` / `fact` / `decision` / `experience` |
| `pinned` | `BOOLEAN NOT NULL DEFAULT false` | 是否常驻上下文 |
| `content` | `VARCHAR(500) NOT NULL` | 记忆正文（1–500 字符） |
| `source` | `VARCHAR(32) NOT NULL` | `manual` / `chat_explicit` / `chat_auto` |
| `source_session_id` | `VARCHAR(64) NULL` | 来源会话 ID（弱引用） |
| `created_at` | `TIMESTAMPTZ NOT NULL` | 创建时间 |
| `updated_at` | `TIMESTAMPTZ NOT NULL` | 更新时间 |

存量旧数据迁移策略：将旧有个人显式记忆统一标记为 `pinned = true, category = 'preference'`，确保升级后老用户行为无回退。

配额与预算默认值：
- 单用户总记忆上限：500 条
- 单作用域常驻上限：20 条（`personal` 最多 20 条，每个 `project` 各自最多 20 条）
- 单条正文长度：1–500 字符
- 常驻注入预算：600 Token
- 自动召回预算：1,200 Token，最多 6 条，总超时 1,500 ms
- `memory_search` 工具：默认返回最多 8 条，上限 20 条，总超时 4,000 ms

### 2.2 Qdrant Collection（`athena_memories_<env>`）

- 向量配置：`dense`（Cosine，`dimensions` 与全局 `athena.embedding.dimensions` 一致）
- Payload 索引：`memory_id`、`user_id`、`scope`、`project_id`、`category`（keyword），`pinned`（bool），`index_text`（text + `ChineseTokenizer` 分词预加工文本）
- 检索过滤：在 Qdrant 查询层强制施加 `user_id` 与 `scope/project_id` 隔离条件，不允许跨用户或跨项目召回。

## 3. 模型工具契约

| 工具 ID / 模型名 | 审批 | 职责与入参 |
| --- | --- | --- |
| `builtin_memory_search` / `memory_search` | 免审批 | 按关键词/语义检索个人与当前项目记忆。参数：`query`、`scope`(`all`/`personal`/`project`)、`category`(可选)、`limit`(1–20) |
| `builtin_memory_save` / `memory_save`（兼容 `save_user_memory`） | 免审批 | 新增一条记忆（同作用域精确去重）。参数：`content`、`scope`(`personal`/`project`)、`category`、`pinned` |
| `builtin_memory_update` / `memory_update` | 免审批 | 按 `memory_id` 更新记忆正文、分类或常驻状态 |
| `builtin_memory_delete` / `memory_delete` | **需用户审批** | 按 `memory_id` 删除记忆，需附带 `reason` 说明删除原因供审批卡片展示 |

所有写工具与查询工具的 `project_id` 均从服务端 `BuiltinExecutionContext.projectId()` 获取，不接受模型任意指定其他项目 ID。

## 4. 上下文组装与管理接口

### 4.1 `RunContextAssembler`

非系统参考上下文 `<athena_reference_context>` 中除 `<project_instructions>`、`<user_work_profile>`、`<conversation_summary>` 外，注入：
- `<user_pinned_memories>`：常驻记忆列表，每条附带 `[id]` 与 `(个人/分类)` 或 `(项目/分类)` 标签。
- `<user_recalled_memories>`：按当前用户最新消息召回的普通记忆列表（排除已注入常驻 ID），附带 `[id]` 与标签。

### 4.2 HTTP 管理接口（`/api/v1/me/memories`）

- `GET /api/v1/me/memories`：支持 `scope`、`project_id`、`category`、`pinned`、`q`、`page`、`page_size` 筛选与分页。
- `POST /api/v1/me/memories`：手动创建记忆（支持指定个人或所属项目、分类与是否置顶）。
- `PATCH /api/v1/me/memories/{memory_id}`：编辑正文、分类或一键切换 `pinned`。
- `DELETE /api/v1/me/memories/{memory_id}`：删除记忆并异步清理 Qdrant 向量。

## 5. 前端改造

- `/preferences`：保留自定义指令独立草稿与记忆总开关；记忆管理区新增作用域（全部/个人/按项目）、分类、常驻筛选与关键词搜索，支持分页、置顶切换、编辑、删除与新建。同步 `?scope=project&project_id=...` URL 查询参数。
- 项目工作台（`ProjectConfigPanel`）：增加「管理项目记忆」快捷跳转按钮。
- 删除项目弹窗（`DeleteProjectDialog`）：明确提示删除项目将一并清除该项目下的项目记忆，个人全局记忆不受影响。
