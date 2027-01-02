> [!NOTE] 历史归档文档：后端内嵌的 `com.athena.eval` 模块与 `eval_*` 表已移除，评测能力已迁移至独立 `eval/` 子项目。

# Athena 数据库表结构字典（基于基线重构后 V1 有效态）

> 本文档基于 `backend/src/main/resources/db/migration/V1__initial_schema.sql`（由原 V1–V11 合并）、`infra/docker/postgres/init/10-create-databases.sh` 以及 `backend/src/main/java/com/athena/**/entity|mapper` 整理，反映 **基线重构后 PostgreSQL 的有效表结构**（共 **49 张业务表**，不含 Flyway 元数据表 `flyway_schema_history`）。
>
> 配套结构诊断与重构建议请见 [database-schema-audit.md](./database-schema-audit.md)。

---

## 1. 总览

### 1.1 数据库基础设施

- **数据库引擎**：PostgreSQL（开发/测试库 `athena` / `athena_test`，通过 `10-create-databases.sh` 创建）。
- **ORM / 迁移框架**：MyBatis-Plus（`map-underscore-to-camel-case: true`，`id-type: INPUT`）+ Flyway（`classpath:db/migration`，`baseline-on-migrate: false`）。
- **扩展**：不依赖任何第三方扩展（已彻底移除 `pgvector` 依赖，全部向量与 BM25 检索由 Qdrant 承担）。
- **主键风格**：全部业务表均由应用层生成带前缀的字符串 ID（`com.athena.common.Ids`，`VARCHAR(64)` 或 `VARCHAR(128)`），或采用联合主键 / 单例整型主键（`singleton_id = 1`）。

### 1.2 Flyway V1–V9 演进脉络

| 版本 | 文件名 | 核心变更 | 有效表数 |
| --- | --- | --- | --- |
| V1 | `V1__initial_schema.sql` | 建立组织权限、配置、扩展能力、知识库、会话与 Run 执行链路共 39 张基线表 + `system_prompt_versions/settings` 种子数据 | 39 |
| V2 | `V2__add_tool_call_approval_hash.sql` | 为 `run_tool_calls` 新增 `approved_payload_sha256` 审批参数防篡改摘要 | 39 |
| V3 | `V3__add_run_reasoning_rounds.sql` | 新增 `run_reasoning_rounds` 表，持久化多轮思考摘要 | 40 |
| V4 | `V4__qdrant_index_staging.sql` | 新增 `knowledge_index_staging` 暂存表、`uq_knowledge_reindex_pending` 部分唯一索引，并为 `knowledge_chunks.search_document` 添加默认值以过渡 Qdrant 切换 | 41 |
| V5 | `V5__remove_postgres_retrieval.sql` | 删除 `knowledge_chunks.search_document`、`knowledge_chunks.embedding` 列及 `ix_knowledge_chunks_fts`、`ix_knowledge_chunks_embedding_hnsw` 索引 | 41 |
| V6 | `V6__remove_unused_index_staging_text.sql` | 删除 `knowledge_index_staging.index_text` 冗余列 | 41 |
| V7 | `V7__clear_terminal_pending_versions.sql` | 数据修复：清理已达终态（`ready`/`failed`）却仍残留的 `knowledge_documents.pending_version_id` | 41 |
| V8 | `V8__refactor_memory_system.sql` | 重构 `user_memories`：新增 `scope`/`project_id`/`category`/`pinned`/`source_session_id`，扩展 `source` 枚举，升级存量个人记忆为常驻偏好 | 41 |
| V9 | `V9__add_eval_system.sql` | 为 `sessions`/`runs`/`run_tool_calls`/`user_memories` 增加评测隔离/Mock 列；新增 7 张 `eval_*` 评测系统表 | 48 |
| V10 | `V10__schema_quick_wins.sql` | 补齐 `knowledge_jobs` 与 `runs` 缺失索引、修复 `session_context_summaries` 索引顺序、补全 `CHECK` 约束、设置 `runs`/`run_tool_calls` `fillfactor=80` | 48 |
| V11 | `V11__maintenance_indexes_and_cleanup.sql` | 删除 `runs` 冗余索引 `ix_runs_claim`，并补齐周期性清理与评测会话回收索引 | 48 |

> 当前仓库 `backend/src/main/resources/db/migration/` 已收口为单一基线脚本 `V1__initial_schema.sql`，仅支持新基线初始化，不包含旧版增量迁移测试。

### 1.3 跨存储分工矩阵

| 存储引擎 | 承担职责 | 权威性（Source of Truth） | 核心同步/恢复机制 |
| --- | --- | --- | --- |
| **PostgreSQL** | 全部业务实体、状态机、权限规则、消息与审计历史、文档切片正文、配置版本 | **全局主真源**（除实时 token 流与限流临时计数外） | 事务内落库；部分表使用 `FOR UPDATE SKIP LOCKED` 充当任务队列 |
| **Qdrant** | 知识库切片（`athena_knowledge_<env>`）与长期记忆（`athena_memories_<env>`）的稠密向量 + BM25 混合检索 | **派生检索索引** | 知识库通过 `knowledge_jobs` + `knowledge_index_staging` 保证最终一致；长期记忆通过异步写入 + 查询兜底自愈 |
| **Redis** | Run 实时增量流（`athena:run:{id}:stream`）、登录限流计数 | **易失加速/临时态**（默认 24h / 7d 过期） | 断线重连通过 `XREAD` 续传；过期或丢失时由前端降级回 PG 快照校正 |
| **MinIO (S3)** | 知识库原始文件、会话上传附件/沙盒产物/抽取文本、Skill 压缩包与执行日志 | **二进制大对象主存**（元数据与引用键在 PG） | 知识库通过 `knowledge_jobs(index_cleanup)` 删除；其余孤儿对象依赖离线 CLI `OpsCliRunner` 核对 `findReferencedObjectKeys` 清理 |

---

## 2. 业务域划分与 ER 图

全库 49 张表按业务内聚性划分为 **7 个业务域**：

### 域 1：组织架构与认证授权（6 张表）
`departments`、`users`、`auth_sessions`、`dept_admin_scopes`、`user_departments`、`resource_visibility_grants`

```mermaid
erDiagram
    departments ||--o{ departments : "parent_id"
    users ||--o{ auth_sessions : "user_id"
    users ||--o{ dept_admin_scopes : "user_id / granted_by"
    departments ||--o{ dept_admin_scopes : "department_id"
    users ||--o{ user_departments : "user_id"
    departments ||--o{ user_departments : "department_id"

    departments {
        varchar id PK
        varchar external_id UK
        varchar parent_id FK
        varchar name
        varchar path
        varchar status
    }
    users {
        varchar id PK
        varchar email UK
        varchar status
        varchar role
        varchar auth_provider
        timestamptz deleted_at
    }
    auth_sessions {
        varchar id PK
        varchar user_id FK
        varchar token_sha256 UK
        timestamptz expires_at
        timestamptz revoked_at
    }
    dept_admin_scopes {
        varchar user_id PK,FK
        varchar department_id PK,FK
        boolean include_subdepartments
        varchar granted_by FK
    }
    user_departments {
        varchar user_id PK,FK
        varchar department_id PK,FK
        boolean primary_department
    }
    resource_visibility_grants {
        varchar id PK
        varchar resource_type
        varchar resource_id
        varchar target_type
        varchar target_id
        boolean include_subdepartments
    }
```

### 域 2：用户画像与长期记忆（2 张表）
`user_work_profiles`、`user_memories`

```mermaid
erDiagram
    users ||--o| user_work_profiles : "user_id"
    users ||--o{ user_memories : "user_id"
    projects ||--o{ user_memories : "project_id"

    user_work_profiles {
        varchar user_id PK,FK
        text custom_instructions
        boolean memory_enabled
        timestamptz updated_at
    }
    user_memories {
        varchar id PK
        varchar user_id FK
        varchar scope
        varchar project_id FK
        varchar category
        boolean pinned
        varchar content
        varchar source
        varchar source_session_id
        varchar eval_trial_id
    }
```

### 域 3：LLM 与系统提示词配置（6 张表）
`llm_model_profile_versions`、`llm_default_model_profile`、`llm_compression_policy_versions`、`llm_current_compression_policy`、`system_prompt_versions`、`system_prompt_settings`

```mermaid
erDiagram
    llm_model_profile_versions ||--o| llm_default_model_profile : "model_profile_id"
    llm_model_profile_versions ||--o{ llm_compression_policy_versions : "compression_model_profile_id"
    llm_compression_policy_versions ||--o| llm_current_compression_policy : "policy_version_id"
    system_prompt_versions ||--o| system_prompt_versions : "restored_from_version_id"
    system_prompt_versions ||--o| system_prompt_settings : "current_version_id"

    llm_model_profile_versions {
        varchar id PK
        varchar name
        varchar protocol
        varchar model
        boolean enabled
        integer version
        timestamptz deleted_at
    }
    llm_default_model_profile {
        integer singleton_id PK
        varchar model_profile_id FK
    }
    llm_compression_policy_versions {
        varchar id PK
        varchar compression_model_profile_id FK
        bigint trigger_tokens
        double trigger_ratio
        double recent_ratio
        double summary_ratio
    }
    llm_current_compression_policy {
        integer singleton_id PK
        varchar policy_version_id FK
    }
    system_prompt_versions {
        varchar id PK
        varchar kind
        text content
        varchar restored_from_version_id FK
    }
    system_prompt_settings {
        varchar kind PK
        varchar current_version_id FK
    }
```

### 域 4：扩展能力 — MCP / Skill / Subagent（5 张表）
`mcp_servers`、`mcp_tools`、`subagents`、`skills`、`skill_versions`

```mermaid
erDiagram
    departments ||--o{ mcp_servers : "owner_department_id"
    users ||--o{ mcp_servers : "created_by"
    mcp_servers ||--o{ mcp_tools : "server_id"
    departments ||--o{ subagents : "owner_department_id"
    users ||--o{ skills : "owner_id"
    departments ||--o{ skills : "owner_department_id"
    skills ||--o{ skill_versions : "skill_id"
    skill_versions ||--o| skills : "current_version_id"

    mcp_servers {
        varchar id PK
        varchar name
        varchar transport
        jsonb config
        varchar visibility_scope
        varchar owner_department_id FK
        timestamptz deleted_at
    }
    mcp_tools {
        varchar id PK
        varchar server_id FK
        varchar remote_name
        varchar function_name UK
        boolean requires_approval
        varchar side_effect_level
    }
    subagents {
        varchar id PK
        varchar slug
        varchar name
        varchar model_profile_id
        jsonb allowed_tool_ids
        varchar visibility_scope
        timestamptz deleted_at
    }
    skills {
        varchar id PK
        varchar slug
        varchar visibility_scope
        varchar owner_id FK
        varchar owner_department_id FK
        varchar current_version_id FK
        varchar format
        timestamptz deleted_at
    }
    skill_versions {
        varchar id PK
        varchar skill_id FK
        integer ordinal
        varchar object_key UK
        varchar package_sha256
    }
```

### 域 5：项目与知识库（10 张表）
`projects`、`knowledge_bases`、`knowledge_sources`、`knowledge_documents`、`knowledge_document_versions`、`knowledge_chunks`、`knowledge_index_staging`、`knowledge_jobs`、`knowledge_requests`、`project_knowledge_bases`

```mermaid
erDiagram
    users ||--o{ projects : "owner_id"
    users ||--o{ knowledge_bases : "owner_id"
    departments ||--o{ knowledge_bases : "owner_department_id"
    projects ||--o{ project_knowledge_bases : "project_id"
    knowledge_bases ||--o{ project_knowledge_bases : "knowledge_base_id"
    knowledge_bases ||--o{ knowledge_documents : "knowledge_base_id"
    knowledge_documents ||--o{ knowledge_document_versions : "document_id"
    knowledge_sources ||--o{ knowledge_document_versions : "source_id"
    knowledge_document_versions ||--o{ knowledge_chunks : "version_id"
    knowledge_chunks ||--o| knowledge_index_staging : "chunk_id"
    users ||--o{ knowledge_jobs : "owner_id"
    users ||--o{ knowledge_requests : "owner_id"

    projects {
        varchar id PK
        varchar owner_id FK
        varchar name
        jsonb default_skill_ids
        timestamptz deleted_at
    }
    knowledge_bases {
        varchar id PK
        varchar owner_id FK
        varchar visibility_scope
        varchar owner_department_id FK
        timestamptz deleted_at
    }
    project_knowledge_bases {
        varchar project_id PK,FK
        varchar knowledge_base_id PK,FK
        varchar owner_id FK
    }
    knowledge_sources {
        varchar id PK
        varchar object_key UK
        varchar content_sha256
    }
    knowledge_documents {
        varchar id PK
        varchar knowledge_base_id FK
        varchar active_version_id
        varchar pending_version_id
        timestamptz deleted_at
    }
    knowledge_document_versions {
        varchar id PK
        varchar document_id FK
        varchar source_id FK
        varchar status
        integer chunk_count
    }
    knowledge_chunks {
        varchar id PK
        varchar document_id FK
        varchar version_id FK
        integer ordinal
        text content
    }
    knowledge_index_staging {
        varchar chunk_id PK,FK
        jsonb vector
        varchar indexed_title
    }
    knowledge_jobs {
        varchar id PK
        varchar owner_id FK
        varchar kind
        varchar target_id
        varchar status
    }
    knowledge_requests {
        varchar owner_id PK,FK
        varchar operation PK
        varchar idempotency_key PK
        varchar document_id
        varchar version_id
    }
```

### 域 6：会话与 Agent 执行链路（13 张表）
`sessions`、`conversation_messages`、`execution_messages`、`run_requests`、`runs`、`run_snapshots`、`run_events`、`run_input_requests`、`run_tool_calls`、`run_reasoning_rounds`、`session_context_summaries`、`session_files`、`skill_executions`

```mermaid
erDiagram
    projects ||--o{ sessions : "project_id"
    sessions ||--o{ conversation_messages : "session_id"
    sessions ||--o{ execution_messages : "session_id"
    sessions ||--o{ run_requests : "session_id"
    sessions ||--o{ runs : "session_id"
    runs ||--o| run_snapshots : "run_id"
    runs ||--o{ conversation_messages : "run_id"
    runs ||--o{ execution_messages : "run_id"
    runs ||--o{ runs : "retry_of_run_id"
    runs ||--o{ run_events : "run_id"
    runs ||--o{ run_input_requests : "run_id"
    runs ||--o{ run_tool_calls : "run_id"
    runs ||--o{ run_reasoning_rounds : "run_id"
    runs ||--o{ session_context_summaries : "run_id"
    sessions ||--o{ session_files : "session_id"
    run_tool_calls ||--o{ session_files : "source_tool_call_id"
    run_tool_calls ||--o| skill_executions : "tool_call_id"
    runs ||--o{ skill_executions : "run_id"

    sessions {
        varchar id PK
        varchar owner_id FK
        varchar project_id FK
        bigint last_message_sequence
        varchar origin
        varchar eval_trial_id
        timestamptz deleted_at
    }
    conversation_messages {
        varchar id PK
        varchar session_id FK
        varchar run_id FK
        varchar role
        varchar status
        bigint sequence
    }
    execution_messages {
        varchar id PK
        varchar session_id FK
        varchar run_id FK
        varchar thread_id
        bigint sequence
        varchar role
        varchar protocol_tool_call_id
    }
    run_requests {
        varchar id PK
        varchar owner_id FK
        varchar session_id FK
        varchar operation
        varchar idempotency_key
    }
    runs {
        varchar id PK
        varchar session_id FK
        varchar status
        varchar trigger_message_id FK
        varchar response_message_id FK
        integer depth
        varchar origin
    }
    run_snapshots {
        varchar run_id PK,FK
        jsonb model_snapshot
        jsonb skill_snapshot
        jsonb tool_snapshot
    }
    run_events {
        varchar id PK
        varchar run_id FK
        bigint sequence
        varchar type
    }
    run_input_requests {
        varchar id PK
        varchar run_id FK
        varchar question_message_id FK
        varchar answer_message_id FK
        varchar status
    }
    run_tool_calls {
        varchar id PK
        varchar run_id FK
        varchar protocol_tool_call_id
        varchar status
        varchar call_message_id FK
        varchar result_message_id FK
        boolean mocked
    }
    run_reasoning_rounds {
        varchar run_id PK,FK
        integer round_no PK
        text content
    }
    session_context_summaries {
        varchar id PK
        varchar session_id FK
        varchar run_id FK
        bigint covered_through_sequence
    }
    session_files {
        varchar id PK
        varchar session_id FK
        varchar source
        varchar object_key UK
        varchar source_tool_call_id FK
    }
    skill_executions {
        varchar id PK
        varchar run_id FK
        varchar tool_call_id FK
        varchar skill_id FK
        varchar status
    }
```

### 域 7：评测系统 Eval（7 张表）
`eval_datasets`、`eval_case_drafts`、`eval_dataset_versions`、`eval_version_cases`、`eval_runs`、`eval_trials`、`eval_grader_results`

```mermaid
erDiagram
    eval_datasets ||--o{ eval_case_drafts : "dataset_id"
    eval_datasets ||--o{ eval_dataset_versions : "dataset_id"
    eval_dataset_versions ||--o{ eval_version_cases : "dataset_version_id"
    eval_datasets ||--o{ eval_runs : "dataset_id"
    eval_dataset_versions ||--o{ eval_runs : "dataset_version_id"
    eval_runs ||--o{ eval_trials : "eval_run_id"
    eval_version_cases ||--o{ eval_trials : "version_case_id"
    eval_trials ||--o{ eval_grader_results : "trial_id"

    eval_datasets {
        varchar id PK
        varchar slug UK
        varchar name
        integer latest_version_no
        boolean draft_dirty
    }
    eval_case_drafts {
        varchar id PK
        varchar dataset_id FK
        varchar case_key
        varchar severity
        boolean enabled
    }
    eval_dataset_versions {
        varchar id PK
        varchar dataset_id FK
        integer version_no
        varchar snapshot_sha256
    }
    eval_version_cases {
        varchar id PK
        varchar dataset_version_id FK
        varchar draft_case_id
        jsonb payload
    }
    eval_runs {
        varchar id PK
        varchar dataset_id FK
        varchar dataset_version_id FK
        varchar baseline_run_id
        varchar status
    }
    eval_trials {
        varchar id PK
        varchar eval_run_id FK
        varchar version_case_id FK
        integer trial_index
        varchar session_id
        varchar status
    }
    eval_grader_results {
        varchar id PK
        varchar trial_id FK
        varchar grader_name
        varchar grader_type
        numeric score
        boolean passed
    }
```

---

## 3. 完整表结构字典（49 张表）

### 域 1：组织架构与认证授权

#### 1.1 `departments`
- **业务职责**：组织部门树（使用物化路径 `path` 加速子部门可见性计算）。
- **Java 映射**：`DepartmentEntity` / `DepartmentMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(64)` | NO | - | 主键 |
| `external_id` | `VARCHAR(128)` | NO | - | 外部组织系统部门 ID |
| `parent_id` | `VARCHAR(64)` | YES | - | 父部门 ID（自引用 `departments(id) ON DELETE SET NULL`） |
| `name` | `VARCHAR(120)` | NO | - | 部门名称 |
| `path` | `VARCHAR(2048)` | NO | - | 物化路径（如 `/root/dept_a/`） |
| `sort_order` | `INTEGER` | NO | `0` | 排序权重 |
| `status` | `VARCHAR(16)` | NO | `'active'` | 状态：`active` / `archived` |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |
| `updated_at` | `TIMESTAMPTZ` | NO | - | 更新时间 |

- **约束**：`PRIMARY KEY (id)`；`uq_departments_external_id UNIQUE (external_id)`；`ck_departments_status CHECK (status IN ('active', 'archived'))`
- **索引**：`ix_departments_path (path)`；`ix_departments_path_pattern (path varchar_pattern_ops)`

#### 1.2 `users`
- **业务职责**：系统用户账号主表（支持本地密码、Mock 登录与软删除）。
- **Java 映射**：`UserEntity` / `UserMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(128)` | NO | - | 主键 |
| `email` | `VARCHAR(320)` | YES | - | 小写规范化邮箱 |
| `password_hash` | `VARCHAR(255)` | YES | - | Argon2 密码哈希（`auth_provider='local'` 时必填） |
| `display_name` | `VARCHAR(80)` | YES | - | 展示名 |
| `status` | `VARCHAR(16)` | NO | - | 账号状态：`active` / `disabled` |
| `role` | `VARCHAR(16)` | NO | `'member'` | 角色：`super_admin` / `dept_admin` / `member` |
| `auth_provider` | `VARCHAR(16)` | NO | `'local'` | 认证来源：`local` / `mock` |
| `employee_no` | `VARCHAR(64)` | YES | - | 工号（用于 MCP 身份参数绑定） |
| `avatar_url` | `VARCHAR(1024)` | YES | - | 头像 URL |
| `job_title` | `VARCHAR(120)` | YES | - | 岗位头衔 |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |
| `updated_at` | `TIMESTAMPTZ` | NO | - | 更新时间 |
| `deleted_at` | `TIMESTAMPTZ` | YES | - | 软删除时间戳 |

- **约束**：`PRIMARY KEY (id)`；`ck_users_status`；`ck_users_role`；`ck_users_email_normalized`；`ck_users_auth_provider`；`ck_users_local_password`
- **索引**：`uq_users_email_active (email) WHERE email IS NOT NULL AND deleted_at IS NULL`

#### 1.3 `auth_sessions`
- **业务职责**：用户登录态 Token 会话记录（支持滑动续期与主动吊销）。
- **Java 映射**：`AuthSessionEntity` / `AuthSessionMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(64)` | NO | - | 主键 |
| `user_id` | `VARCHAR(128)` | NO | - | FK → `users(id) ON DELETE CASCADE` |
| `token_sha256` | `VARCHAR(64)` | NO | - | 会话 Token SHA-256 哈希 |
| `expires_at` | `TIMESTAMPTZ` | NO | - | 过期时间 |
| `revoked_at` | `TIMESTAMPTZ` | YES | - | 吊销时间 |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |

- **约束**：`PRIMARY KEY (id)`；`uq_auth_sessions_token_sha256 UNIQUE (token_sha256)`
- **索引**：`ix_auth_sessions_user_state (user_id, revoked_at, expires_at)`；`[V11] ix_auth_sessions_expires_at (expires_at)`

#### 1.4 `dept_admin_scopes`
- **业务职责**：部门管理员的管理范围授权表。
- **Java 映射**：`DeptAdminScopeEntity` / `DeptAdminScopeMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `user_id` | `VARCHAR(128)` | NO | - | 复合主键，FK → `users(id) ON DELETE CASCADE` |
| `department_id` | `VARCHAR(64)` | NO | - | 复合主键，FK → `departments(id) ON DELETE CASCADE` |
| `include_subdepartments` | `BOOLEAN` | NO | `true` | 是否包含子部门 |
| `granted_by` | `VARCHAR(128)` | YES | - | 授权人 FK → `users(id) ON DELETE SET NULL` |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |

- **约束**：`PRIMARY KEY (user_id, department_id)`
- **索引**：`ix_dept_admin_scopes_dept (department_id)`

#### 1.5 `user_departments`
- **业务职责**：用户与部门的多对多归属关系表。
- **Java 映射**：`UserDepartmentEntity` / `UserDepartmentMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `user_id` | `VARCHAR(128)` | NO | - | 复合主键，FK → `users(id) ON DELETE CASCADE` |
| `department_id` | `VARCHAR(64)` | NO | - | 复合主键，FK → `departments(id) ON DELETE CASCADE` |
| `primary_department` | `BOOLEAN` | NO | `false` | 是否为主部门 |

- **约束**：`PRIMARY KEY (user_id, department_id)`
- **索引**：`ix_user_departments_department (department_id, user_id)`

#### 1.6 `resource_visibility_grants`
- **业务职责**：跨资源类型（知识库、Skill、MCP Server、Subagent）的多态可见性授权表。
- **Java 映射**：`ResourceVisibilityGrantEntity` / `ResourceVisibilityGrantMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(64)` | NO | - | 主键 |
| `resource_type` | `VARCHAR(32)` | NO | - | 资源类型：`knowledge_base` / `skill` / `mcp_server` / `subagent` |
| `resource_id` | `VARCHAR(128)` | NO | - | 多态资源 ID（无外键） |
| `target_type` | `VARCHAR(16)` | NO | - | 授权对象类型：`department` / `role` |
| `target_id` | `VARCHAR(64)` | NO | - | 目标部门 ID 或角色名（无外键） |
| `include_subdepartments` | `BOOLEAN` | NO | `true` | 授权对象为部门时是否含子部门 |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |

- **约束**：`PRIMARY KEY (id)`；`uq_resource_visibility_grant UNIQUE (resource_type, resource_id, target_type, target_id)`；`ck_resource_visibility_grants_resource_type`；`ck_resource_visibility_grants_target_type`
- **索引**：`ix_resource_visibility_grants_lookup (resource_type, target_type, target_id)`

---

### 域 2：用户画像与长期记忆

#### 2.1 `user_work_profiles`
- **业务职责**：用户个性化工作指令与长期记忆总开关。
- **Java 映射**：`UserWorkProfileEntity` / `UserWorkProfileMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `user_id` | `VARCHAR(128)` | NO | - | 主键，FK → `users(id) ON DELETE CASCADE` |
| `custom_instructions` | `TEXT` | NO | `''` | 用户自定义系统指令 |
| `memory_enabled` | `BOOLEAN` | NO | `true` | 是否启用长期记忆 |
| `updated_at` | `TIMESTAMPTZ` | NO | - | 更新时间 |

#### 2.2 `user_memories`
- **业务职责**：用户长期记忆条目（V8 扩展作用域/分类/置顶，V9 增加评测 Trial 隔离列；同步索引至 Qdrant `athena_memories_*`）。
- **Java 映射**：`UserMemoryEntity` / `UserMemoryMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(64)` | NO | - | 主键（`umem_...`） |
| `user_id` | `VARCHAR(128)` | NO | - | FK → `users(id) ON DELETE CASCADE` |
| `scope` | `VARCHAR(16)` | NO | `'personal'` | `[V8]` 作用域：`personal` / `project` |
| `project_id` | `VARCHAR(64)` | YES | - | `[V8]` FK → `projects(id) ON DELETE CASCADE` |
| `category` | `VARCHAR(32)` | NO | `'fact'` | `[V8]` 分类：`preference` / `fact` / `decision` / `experience` |
| `pinned` | `BOOLEAN` | NO | `false` | `[V8]` 是否常驻注入 |
| `content` | `VARCHAR(500)` | NO | - | 记忆正文 |
| `source` | `VARCHAR(32)` | NO | - | 来源：`manual` / `chat_explicit` / `chat_auto`（V8 扩展） |
| `source_session_id` | `VARCHAR(64)` | YES | - | `[V8]` 来源会话弱引用（无外键） |
| `eval_trial_id` | `VARCHAR(64)` | YES | - | `[V9]` 评测 Trial 隔离标识（无外键） |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |
| `updated_at` | `TIMESTAMPTZ` | NO | - | 更新时间 |

- **约束**：`PRIMARY KEY (id)`；`ck_user_memories_source`；`ck_user_memories_scope`；`ck_user_memories_category`；`ck_user_memories_scope_project`
- **索引**：`ix_user_memories_user_updated (user_id, updated_at DESC, id DESC)`；`ix_user_memories_scope_pinned (user_id, scope, project_id, pinned DESC, updated_at DESC, id DESC)`；`ix_user_memories_project (project_id) WHERE project_id IS NOT NULL`；`ix_user_memories_eval_trial (eval_trial_id) WHERE eval_trial_id IS NOT NULL`

---

### 域 3：LLM 与系统提示词配置

#### 3.1 `llm_model_profile_versions`
- **业务职责**：不可变/版本化的 LLM 模型配置档案（含加密存储的 API Key）。
- **Java 映射**：`LlmModelProfileVersionEntity` / `LlmModelProfileVersionMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(64)` | NO | - | 主键 |
| `name` | `VARCHAR(120)` | NO | - | 展示名称 |
| `protocol` | `VARCHAR(32)` | NO | - | 协议（仅允许 `chat_completions`） |
| `base_url` | `VARCHAR(2048)` | NO | - | 接口 Base URL |
| `model` | `VARCHAR(200)` | NO | - | 模型标识符 |
| `api_key_ciphertext` | `BYTEA` | NO | - | API Key 密文 |
| `api_key_nonce` | `BYTEA` | NO | - | 加密 Nonce |
| `api_key_encryption_key_version` | `INTEGER` | NO | - | 密钥版本号 |
| `context_window_tokens` | `INTEGER` | NO | - | 上下文窗口大小（>0） |
| `tokenizer_encoding` | `VARCHAR(32)` | NO | - | 分词编码：`cl100k_base` / `o200k_base` |
| `supports_stream` | `BOOLEAN` | NO | `true` | 是否支持流式输出 |
| `supports_tools` | `BOOLEAN` | NO | `true` | 是否支持工具调用 |
| `supports_parallel_tool_calls` | `BOOLEAN` | NO | `false` | 是否支持并行工具调用 |
| `max_output_tokens` | `INTEGER` | NO | - | 最大输出 Token（>0） |
| `request_timeout_seconds` | `INTEGER` | NO | - | 单次请求超时（>0） |
| `execution_timeout_seconds` | `INTEGER` | NO | - | 执行总超时（>0） |
| `max_concurrency` | `INTEGER` | NO | - | 最大并发数（>0） |
| `temperature` | `DOUBLE PRECISION` | YES | - | 采样温度 |
| `enabled` | `BOOLEAN` | NO | `true` | 是否启用 |
| `visible_to_users` | `BOOLEAN` | NO | `true` | 是否对终端用户可见 |
| `scenario_label` | `VARCHAR(64)` | YES | - | 场景标签 |
| `scenario_description` | `VARCHAR(255)` | YES | - | 场景说明 |
| `supports_vision` | `BOOLEAN` | NO | `false` | 是否支持视觉输入 |
| `deleted_at` | `TIMESTAMPTZ` | YES | - | 软删除时间 |
| `version` | `INTEGER` | NO | `1` | 乐观锁/版本号（>=1） |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |
| `updated_at` | `TIMESTAMPTZ` | NO | - | 更新时间 |

#### 3.2 `llm_default_model_profile`
- **业务职责**：全局默认 LLM 模型指针（单行表）。
- **Java 映射**：`LlmDefaultModelProfileEntity` / `LlmDefaultModelProfileMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `singleton_id` | `INTEGER` | NO | - | 主键，`CHECK (singleton_id = 1)` |
| `model_profile_id` | `VARCHAR(64)` | NO | - | FK → `llm_model_profile_versions(id) ON DELETE RESTRICT` |

#### 3.3 `llm_compression_policy_versions`
- **业务职责**：上下文压缩策略版本记录。
- **Java 映射**：`LlmCompressionPolicyVersionEntity` / `LlmCompressionPolicyVersionMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(64)` | NO | - | 主键 |
| `compression_model_profile_id` | `VARCHAR(64)` | NO | - | FK → `llm_model_profile_versions(id) ON DELETE RESTRICT` |
| `trigger_tokens` | `BIGINT` | NO | - | 触发压缩 Token 阈值（>0） |
| `trigger_ratio` | `DOUBLE PRECISION` | NO | `0.75` | 触发压缩窗口比例（0 < x < 1，原 V2 合并） |
| `recent_ratio` | `DOUBLE PRECISION` | NO | - | 保留近期消息比例（0 < x < 1） |
| `recent_token_cap` | `BIGINT` | NO | - | 保留近期消息 Token 上限（>0） |
| `summary_ratio` | `DOUBLE PRECISION` | NO | - | 摘要预算比例（0 < x < 1） |
| `summary_token_cap` | `BIGINT` | NO | - | 摘要 Token 上限（>0） |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |

#### 3.4 `llm_current_compression_policy`
- **业务职责**：当前生效压缩策略指针（单行表）。
- **Java 映射**：`LlmCurrentCompressionPolicyEntity` / `LlmCurrentCompressionPolicyMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `singleton_id` | `INTEGER` | NO | - | 主键，`CHECK (singleton_id = 1)` |
| `policy_version_id` | `VARCHAR(64)` | NO | - | FK → `llm_compression_policy_versions(id) ON DELETE RESTRICT` |

#### 3.5 `system_prompt_versions`
- **业务职责**：系统主提示词与压缩提示词版本表（V1 预置两条种子数据）。
- **Java 映射**：`SystemPromptVersionEntity` / `SystemPromptVersionMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(128)` | NO | - | 主键 |
| `kind` | `VARCHAR(16)` | NO | - | 类型：`main` / `compression` |
| `content` | `TEXT` | NO | - | 提示词正文 |
| `created_by` | `VARCHAR(128)` | YES | - | 创建人 ID（无外键） |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |
| `restored_from_version_id` | `VARCHAR(128)` | YES | - | 回滚来源版本（复合 FK `(restored_from_version_id, kind)` → 自表 `ON DELETE RESTRICT`） |

- **约束 & 索引**：`uq_system_prompt_versions_id_kind UNIQUE (id, kind)`；`ix_system_prompt_versions_kind_created_id (kind, created_at, id)`

#### 3.6 `system_prompt_settings`
- **业务职责**：系统主提示词/压缩提示词的当前生效版本指针。
- **Java 映射**：`SystemPromptSettingEntity` / `SystemPromptSettingMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `kind` | `VARCHAR(16)` | NO | - | 主键：`main` / `compression` |
| `current_version_id` | `VARCHAR(128)` | NO | - | 复合 FK `(current_version_id, kind)` → `system_prompt_versions(id, kind) ON DELETE RESTRICT` |

---

### 域 4：扩展能力（MCP / Skill / Subagent）

#### 4.1 `mcp_servers`
- **业务职责**：MCP Server 配置与加密凭据表。
- **Java 映射**：`McpServerEntity` / `McpServerMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(64)` | NO | - | 主键 |
| `name` | `VARCHAR(120)` | NO | - | 服务名称（活跃唯一） |
| `transport` | `VARCHAR(32)` | NO | - | 传输方式：`streamable_http` / `stdio` |
| `config` | `JSONB` | NO | - | 非敏感配置 JSON |
| `secrets_ciphertext` | `BYTEA` | YES | - | 凭据密文（与 nonce、secrets_key_version 同空或同非空） |
| `secrets_nonce` | `BYTEA` | YES | - | 凭据 Nonce |
| `secrets_key_version` | `INTEGER` | YES | - | 密钥版本（>=1） |
| `config_version` | `INTEGER` | NO | `1` | 配置版本号 |
| `enabled` | `BOOLEAN` | NO | `true` | 是否启用 |
| `visibility_scope` | `VARCHAR(16)` | NO | `'company'` | 可见范围：`company` / `department` |
| `owner_department_id` | `VARCHAR(64)` | YES | - | FK → `departments(id) ON DELETE RESTRICT` |
| `created_by` | `VARCHAR(128)` | YES | - | FK → `users(id) ON DELETE SET NULL` |
| `deleted_at` | `TIMESTAMPTZ` | YES | - | 软删除时间 |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |
| `updated_at` | `TIMESTAMPTZ` | NO | - | 更新时间 |
| `tools_discovered_at` | `TIMESTAMPTZ` | YES | - | 最近工具发现时间 |

- **索引**：`uq_mcp_servers_name_active (name) WHERE deleted_at IS NULL`；`ix_mcp_servers_visibility_dept (visibility_scope, owner_department_id)`

#### 4.2 `mcp_tools`
- **业务职责**：从 MCP Server 发现并持久化的工具目录及审批/UI 展示模板。
- **Java 映射**：`McpToolEntity` / `McpToolMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(64)` | NO | - | 主键 |
| `server_id` | `VARCHAR(64)` | NO | - | FK → `mcp_servers(id) ON DELETE CASCADE` |
| `remote_name` | `VARCHAR(256)` | NO | - | 远端工具名 |
| `function_name` | `VARCHAR(128)` | NO | - | 暴露给模型的全局唯一工具名 |
| `description` | `VARCHAR(8192)` | NO | - | 工具描述 |
| `input_schema` | `JSONB` | NO | - | JSON Schema |
| `requires_approval` | `BOOLEAN` | NO | `false` | 是否需要人工审批 |
| `side_effect_level` | `VARCHAR(16)` | NO | `'UNKNOWN'` | 副作用等级：`READ_ONLY` / `WRITE` / `UNKNOWN` |
| `display_name` | `VARCHAR(120)` | YES | - | 前端展示名 |
| `approval_summary_template` | `VARCHAR(500)` | YES | - | 审批摘要模板 |
| `parameter_labels` | `JSONB` | NO | `'{}'` | 参数标签映射 |
| `result_labels` | `JSONB` | NO | `'{}'` | 结果标签映射 |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |

- **约束**：`uq_mcp_tools_server_remote UNIQUE (server_id, remote_name)`；`uq_mcp_tools_function_name UNIQUE (function_name)`

#### 4.3 `subagents`
- **业务职责**：可委派子智能体（Subagent）配置定义表。
- **Java 映射**：`SubagentEntity` / `SubagentMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(64)` | NO | - | 主键 |
| `slug` | `VARCHAR(64)` | NO | - | 唯一标识（活跃唯一） |
| `name` | `VARCHAR(100)` | NO | - | 名称 |
| `description` | `VARCHAR(1000)` | NO | - | 触发描述 |
| `system_prompt` | `TEXT` | NO | - | 子智能体系统提示词 |
| `model_profile_id` | `VARCHAR(64)` | YES | - | 指定模型档案 ID（无外键） |
| `allowed_tool_ids` | `JSONB` | NO | `'[]'` | 允许调用的工具 ID 列表 |
| `enabled` | `BOOLEAN` | NO | `true` | 是否启用 |
| `visibility_scope` | `VARCHAR(16)` | NO | `'company'` | `company` / `department` |
| `owner_department_id` | `VARCHAR(64)` | YES | - | FK → `departments(id) ON DELETE RESTRICT` |
| `max_llm_requests` | `INTEGER` | YES | - | 最大 LLM 请求数（1–50） |
| `timeout_seconds` | `INTEGER` | YES | - | 执行超时秒数（10–1800） |
| `version` | `INTEGER` | NO | `1` | 乐观锁/版本号 |
| `created_by` | `VARCHAR(128)` | YES | - | 创建人（无外键） |
| `deleted_at` | `TIMESTAMPTZ` | YES | - | 软删除时间 |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |
| `updated_at` | `TIMESTAMPTZ` | NO | - | 更新时间 |

- **索引**：`uq_subagents_slug_active (slug) WHERE deleted_at IS NULL`；`ix_subagents_enabled_created (enabled, created_at, id)`；`ix_subagents_visibility_dept (visibility_scope, owner_department_id, deleted_at)`

#### 4.4 `skills`
- **业务职责**：Skill 资产主表（支持公司/部门/个人三层作用域及包/Markdown 两种格式，与 `skill_versions` 互为外键）。
- **Java 映射**：`SkillEntity` / `SkillMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(128)` | NO | - | 主键 |
| `slug` | `VARCHAR(64)` | NO | - | Skill 标识 |
| `visibility_scope` | `VARCHAR(16)` | NO | `'company'` | `company` / `department` / `personal` |
| `owner_id` | `VARCHAR(128)` | YES | - | FK → `users(id) ON DELETE RESTRICT` |
| `owner_department_id` | `VARCHAR(64)` | YES | - | FK → `departments(id) ON DELETE RESTRICT` |
| `deleted_at` | `TIMESTAMPTZ` | YES | - | 软删除时间（`company` 作用域禁止软删） |
| `current_version_id` | `VARCHAR(128)` | YES | - | 复合 FK `(current_version_id, id)` → `skill_versions(id, skill_id) ON DELETE RESTRICT` |
| `enabled` | `BOOLEAN` | NO | `false` | 是否启用 |
| `script_requires_approval` | `BOOLEAN` | NO | `false` | 脚本执行是否需要审批 |
| `format` | `VARCHAR(16)` | NO | `'package'` | `markdown` / `package`（个人技能仅限 `markdown`） |
| `featured` | `BOOLEAN` | NO | `false` | 是否精选推荐 |
| `starter_prompt` | `VARCHAR(500)` | YES | - | 启动引导语 |
| `version` | `INTEGER` | NO | `1` | 乐观锁/版本号 |
| `created_by` | `VARCHAR(128)` | YES | - | 创建人（无外键） |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |
| `updated_at` | `TIMESTAMPTZ` | NO | - | 更新时间 |

- **索引**：`uq_skills_company_slug`；`uq_skills_department_slug`；`uq_skills_personal_owner_slug`；`ix_skills_public_order`；`ix_skills_owner_scope_enabled`；`ix_skills_department_scope`

#### 4.5 `skill_versions`
- **业务职责**：Skill 不可变版本快照（含 MinIO 包对象键、SHA-256、依赖检查与请求幂等键）。
- **Java 映射**：`SkillVersionEntity` / `SkillVersionMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(128)` | NO | - | 主键 |
| `skill_id` | `VARCHAR(128)` | NO | - | FK → `skills(id) ON DELETE RESTRICT` |
| `ordinal` | `INTEGER` | NO | - | 版本序号（>0） |
| `label` | `VARCHAR(64)` | NO | - | 版本标签 |
| `guide` | `TEXT` | NO | - | 技能指导文本 |
| `manifest` | `JSONB` | NO | - | 清单 JSON |
| `object_key` | `VARCHAR(1024)` | YES | - | MinIO 对象键（唯一） |
| `package_sha256` | `VARCHAR(64)` | NO | - | 包内容摘要 |
| `dependency_requirements` | `JSONB` | NO | - | 依赖声明 |
| `dependency_check` | `JSONB` | NO | - | 依赖检查结果 |
| `created_by` | `VARCHAR(128)` | YES | - | FK → `users(id) ON DELETE RESTRICT` |
| `request_operation` | `VARCHAR(16)` | NO | - | `import` / `add_version` / `personal_create` / `personal_publish` |
| `idempotency_key` | `VARCHAR(128)` | NO | - | 幂等键 |
| `request_fingerprint` | `VARCHAR(64)` | NO | - | 请求指纹 |
| `request_target_skill_id` | `VARCHAR(128)` | YES | - | 目标 Skill ID |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |

- **约束 & 索引**：`uq_skill_versions_ordinal (skill_id, ordinal)`；`uq_skill_versions_object_key (object_key)`；`uq_skill_versions_id_skill (id, skill_id)`；`uq_skill_versions_request_key (created_by, request_operation, idempotency_key)`；`ix_skill_versions_package_sha256`

---

### 域 5：项目与知识库

#### 5.1 `projects`
- **业务职责**：用户项目工作空间（绑定专属指令、默认 Skill 与关联知识库）。
- **Java 映射**：`ProjectEntity` / `ProjectMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(64)` | NO | - | 主键 |
| `owner_id` | `VARCHAR(128)` | NO | - | FK → `users(id)`（默认 `RESTRICT`） |
| `name` | `VARCHAR(120)` | NO | - | 项目名称 |
| `description` | `VARCHAR(500)` | YES | - | 项目简介 |
| `instructions` | `TEXT` | YES | - | 项目级指令 |
| `default_skill_ids` | `JSONB` | NO | `'[]'` | 默认 Skill ID 列表 |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |
| `updated_at` | `TIMESTAMPTZ` | NO | - | 更新时间 |
| `deleted_at` | `TIMESTAMPTZ` | YES | - | 软删除时间 |

- **约束 & 索引**：`uq_projects_id_owner (id, owner_id)`；`ix_projects_owner_active_updated (owner_id, updated_at DESC, id DESC) WHERE deleted_at IS NULL`

#### 5.2 `knowledge_bases`
- **业务职责**：知识库容器（支持个人、部门、全公司三种可见性）。
- **Java 映射**：`KnowledgeBaseEntity` / `KnowledgeBaseMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(64)` | NO | - | 主键 |
| `owner_id` | `VARCHAR(128)` | NO | - | FK → `users(id) ON DELETE CASCADE` |
| `name` | `VARCHAR(120)` | NO | - | 知识库名称 |
| `description` | `VARCHAR(500)` | YES | - | 描述 |
| `visibility_scope` | `VARCHAR(16)` | NO | `'personal'` | `company` / `department` / `personal` |
| `owner_department_id` | `VARCHAR(64)` | YES | - | FK → `departments(id) ON DELETE RESTRICT` |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |
| `updated_at` | `TIMESTAMPTZ` | NO | - | 更新时间 |
| `deleted_at` | `TIMESTAMPTZ` | YES | - | 软删除时间 |

- **索引**：`ix_knowledge_bases_owner_updated (owner_id, updated_at)`；`ix_knowledge_bases_visibility_dept (visibility_scope, owner_department_id, deleted_at)`

#### 5.3 `project_knowledge_bases`
- **业务职责**：项目与知识库的多对多绑定关系表。
- **Java 映射**：`ProjectKnowledgeBaseEntity` / `ProjectKnowledgeBaseMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `project_id` | `VARCHAR(64)` | NO | - | 复合主键，复合 FK `(project_id, owner_id)` → `projects(id, owner_id) ON DELETE CASCADE` |
| `knowledge_base_id` | `VARCHAR(64)` | NO | - | 复合主键，FK → `knowledge_bases(id) ON DELETE CASCADE` |
| `owner_id` | `VARCHAR(128)` | NO | - | 所属用户 |
| `created_at` | `TIMESTAMPTZ` | NO | - | 绑定时间 |

#### 5.4 `knowledge_sources`
- **业务职责**：知识库上传原始文件的 MinIO 对象元数据表。
- **Java 映射**：`KnowledgeSourceEntity` / `KnowledgeSourceMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(64)` | NO | - | 主键 |
| `owner_id` | `VARCHAR(128)` | NO | - | FK → `users(id) ON DELETE CASCADE` |
| `object_key` | `VARCHAR(256)` | NO | - | MinIO 对象键（唯一） |
| `filename` | `VARCHAR(255)` | NO | - | 原始文件名 |
| `mime_type` | `VARCHAR(128)` | NO | - | MIME 类型 |
| `size_bytes` | `INTEGER` | NO | - | 文件大小（字节） |
| `content_sha256` | `VARCHAR(64)` | NO | - | 文件 SHA-256 |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |

- **索引**：`ix_knowledge_sources_owner_id (owner_id)`

#### 5.5 `knowledge_documents`
- **业务职责**：知识库文档逻辑实体（维护 `active_version_id` 与 `pending_version_id` 指针）。
- **Java 映射**：`KnowledgeDocumentEntity` / `KnowledgeDocumentMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(64)` | NO | - | 主键 |
| `owner_id` | `VARCHAR(128)` | NO | - | 归属用户（无外键） |
| `knowledge_base_id` | `VARCHAR(64)` | NO | - | FK → `knowledge_bases(id) ON DELETE CASCADE` |
| `title` | `VARCHAR(255)` | NO | - | 文档标题 |
| `active_version_id` | `VARCHAR(64)` | YES | - | 当前生效版本 ID（逻辑引用，无外键） |
| `pending_version_id` | `VARCHAR(64)` | YES | - | 处理中版本 ID（逻辑引用，无外键） |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |
| `updated_at` | `TIMESTAMPTZ` | NO | - | 更新时间 |
| `deleted_at` | `TIMESTAMPTZ` | YES | - | 软删除时间 |

- **索引**：`ix_knowledge_documents_owner_kb (owner_id, knowledge_base_id, updated_at)`；`ix_knowledge_documents_kb_active_updated (knowledge_base_id, updated_at DESC, id DESC) WHERE deleted_at IS NULL`

#### 5.6 `knowledge_document_versions`
- **业务职责**：文档的每次解析/入库版本记录。
- **Java 映射**：`KnowledgeDocumentVersionEntity` / `KnowledgeDocumentVersionMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(64)` | NO | - | 主键 |
| `document_id` | `VARCHAR(64)` | NO | - | FK → `knowledge_documents(id) ON DELETE CASCADE` |
| `owner_id` | `VARCHAR(128)` | NO | - | 归属用户 |
| `source_id` | `VARCHAR(64)` | YES | - | FK → `knowledge_sources(id)`（与 `source_text` 互斥必填） |
| `source_text` | `TEXT` | YES | - | 纯文本入库内容 |
| `content_sha256` | `VARCHAR(64)` | NO | - | 内容哈希 |
| `embedding_profile_id` | `VARCHAR(128)` | NO | - | Embedding 配置标识 |
| `status` | `VARCHAR(16)` | NO | - | 状态：`queued` / `processing` / `ready` / `failed` |
| `error_code` | `VARCHAR(64)` | YES | - | 失败错误码 |
| `warnings` | `JSONB` | NO | - | 解析告警 JSON |
| `chunk_count` | `INTEGER` | NO | - | 分片总数 |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |
| `completed_at` | `TIMESTAMPTZ` | YES | - | 完成时间 |

- **约束 & 索引**：`uq_knowledge_versions_id_document (id, document_id)`；`ix_knowledge_versions_doc_created (document_id, created_at DESC, id DESC)`；`ix_knowledge_versions_source_id (source_id) WHERE source_id IS NOT NULL`

#### 5.7 `knowledge_chunks`
- **业务职责**：文档分片正文与来源定位主存（V5 已移除 `search_document` 与 `embedding` 列，向量与 BM25 索引由 Qdrant 承担）。
- **Java 映射**：`KnowledgeChunkEntity` / `KnowledgeChunkMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(64)` | NO | - | 主键 |
| `document_id` | `VARCHAR(64)` | NO | - | 复合 FK `(version_id, document_id)` → `knowledge_document_versions` `ON DELETE CASCADE` |
| `version_id` | `VARCHAR(64)` | NO | - | 所属版本 ID |
| `ordinal` | `INTEGER` | NO | - | 分片序号 |
| `content` | `TEXT` | NO | - | 分片正文 |
| `locator` | `JSONB` | NO | - | 来源定位信息（页码/章节/偏移） |
| `token_count` | `INTEGER` | NO | - | Token 计数 |

- **约束**：`PRIMARY KEY (id)`；`uq_knowledge_chunks_version_ordinal UNIQUE (version_id, ordinal)`

#### 5.8 `knowledge_index_staging`
- **业务职责**：`[V4 新增, V6 精简]` 知识库入库/重索引向 Qdrant 写入前的向量暂存表，版本发布成功后即删。
- **Java 映射**：无独立 Entity / `KnowledgeIndexStageMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `chunk_id` | `VARCHAR(64)` | NO | - | 主键，FK → `knowledge_chunks(id) ON DELETE CASCADE` |
| `vector` | `JSONB` | YES | - | 稠密向量 JSON 数组（V6 已删除 `index_text`） |
| `indexed_title` | `VARCHAR(255)` | NO | - | 生成向量时的文档标题 |

#### 5.9 `knowledge_jobs`
- **业务职责**：知识库异步后台任务队列（入库 `ingest`、重索引 `reindex`、索引与对象清理 `index_cleanup`），基于 `FOR UPDATE SKIP LOCKED` 与 `execution_epoch` 抢占执行。
- **Java 映射**：`KnowledgeJobEntity` / `KnowledgeJobMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(64)` | NO | - | 主键 |
| `owner_id` | `VARCHAR(128)` | NO | - | FK → `users(id) ON DELETE CASCADE` |
| `kind` | `VARCHAR(16)` | NO | - | 任务类型：`ingest` / `reindex` / `cleanup` / `index_cleanup`（`[V10]` 增加 CHECK 约束） |
| `target_id` | `VARCHAR(64)` | NO | - | 目标 ID（如 `ver:xxx` / `doc:xxx` / `baseId`） |
| `status` | `VARCHAR(16)` | NO | - | 状态：`queued` / `processing` / `retry` / `done` / `failed` |
| `attempt_count` | `INTEGER` | NO | - | 重试次数 |
| `lease_expires_at` | `TIMESTAMPTZ` | YES | - | 租约到期时间 |
| `execution_epoch` | `INTEGER` | NO | - | 执行代次/围栏计数 |
| `next_attempt_at` | `TIMESTAMPTZ` | NO | - | 下次可执行时间 |
| `error_code` | `VARCHAR(64)` | YES | - | 错误码 |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |
| `updated_at` | `TIMESTAMPTZ` | NO | - | 更新时间 |

- **约束 & 索引**：`ck_knowledge_jobs_status`；`[V10] ck_knowledge_jobs_kind`；`ix_knowledge_jobs_ready (status, next_attempt_at)`；`ix_knowledge_jobs_lease (status, lease_expires_at)`；`[V4] uq_knowledge_reindex_pending (target_id) WHERE kind='reindex' AND status IN ('queued','retry','processing')`；`[V10] ix_knowledge_jobs_active_kind_target (kind, target_id) WHERE status IN ('queued','retry','processing')`；`[V10] ix_knowledge_jobs_owner_processing_lease (owner_id, status, lease_expires_at)`

#### 5.10 `knowledge_requests`
- **业务职责**：知识库文档写入操作幂等键去重表。
- **Java 映射**：`KnowledgeRequestEntity` / `KnowledgeRequestMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `owner_id` | `VARCHAR(128)` | NO | - | 复合主键，FK → `users(id) ON DELETE CASCADE` |
| `operation` | `VARCHAR(16)` | NO | - | 复合主键：操作类型 |
| `idempotency_key` | `VARCHAR(128)` | NO | - | 复合主键：客户端幂等键 |
| `request_fingerprint` | `VARCHAR(64)` | NO | - | 请求摘要 |
| `document_id` | `VARCHAR(64)` | NO | - | 关联文档 ID |
| `version_id` | `VARCHAR(64)` | NO | - | 关联版本 ID |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |


---

### 域 6：会话与 Agent 执行链路

#### 6.1 `sessions`
- **业务职责**：对话会话主表（V9 增加 `origin` 与 `eval_trial_id` 以逻辑隔离评测会话）。
- **Java 映射**：`SessionEntity` / `SessionMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(64)` | NO | - | 主键 |
| `owner_id` | `VARCHAR(128)` | NO | - | FK → `users(id)`（默认 `RESTRICT`） |
| `title` | `VARCHAR(120)` | YES | - | 会话标题 |
| `project_id` | `VARCHAR(64)` | YES | - | 复合 FK `(project_id, owner_id)` → `projects(id, owner_id) ON DELETE RESTRICT` |
| `last_message_sequence` | `BIGINT` | NO | `0` | 话轮/消息序号计数器（>=0） |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |
| `updated_at` | `TIMESTAMPTZ` | NO | - | 更新时间 |
| `deleted_at` | `TIMESTAMPTZ` | YES | - | 软删除时间 |
| `origin` | `VARCHAR(16)` | NO | `'user'` | `[V9]` 来源：`user` / `eval` |
| `eval_trial_id` | `VARCHAR(64)` | YES | - | `[V9]` 关联评测 Trial ID（无外键） |

- **约束 & 索引**：`uq_sessions_id_owner (id, owner_id)`；`ix_sessions_owner_active_updated (owner_id, updated_at DESC, id DESC) WHERE deleted_at IS NULL`；`ix_sessions_owner_project_active_updated (owner_id, project_id, updated_at DESC, id DESC) WHERE deleted_at IS NULL`；`[V9] ix_sessions_origin_owner_updated (origin, owner_id, updated_at DESC, id DESC) WHERE deleted_at IS NULL`；`[V11] ix_sessions_deleted_at (deleted_at) WHERE deleted_at IS NOT NULL`；`[V11] ix_sessions_eval_trial (eval_trial_id) WHERE eval_trial_id IS NOT NULL`

#### 6.2 `conversation_messages`
- **业务职责**：面向前端展示的正式对话消息表（仅记录用户提问与主 Run 最终回答/状态，隔离内部子代理和工具轨迹）。
- **Java 映射**：`ConversationMessageEntity` / `ConversationMessageMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(64)` | NO | - | 主键 |
| `session_id` | `VARCHAR(64)` | NO | - | FK → `sessions(id) ON DELETE CASCADE` |
| `role` | `VARCHAR(32)` | NO | - | `user` / `assistant` |
| `status` | `VARCHAR(32)` | NO | - | `pending` / `streaming` / `completed` / `failed` / `cancelled` |
| `sequence` | `BIGINT` | NO | - | 会话内严格递增序号 |
| `parts` | `JSONB` | NO | - | 富文本/附件/结构化内容块 |
| `reply_to_message_id` | `VARCHAR(64)` | YES | - | 自引用 FK → `conversation_messages(id) ON DELETE SET NULL` |
| `run_id` | `VARCHAR(128)` | NO | - | 延迟复合 FK `(run_id, session_id)` → `runs(id, session_id) ON DELETE RESTRICT DEFERRABLE` |
| `context_turn_id` | `VARCHAR(64)` | NO | - | 上下文轮次标识 |
| `client_message_id` | `VARCHAR(128)` | YES | - | 客户端幂等消息 ID |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |
| `completed_at` | `TIMESTAMPTZ` | YES | - | 完成时间 |
| `metadata` | `JSONB` | NO | - | 扩展元数据 |

- **约束 & 索引**：`uq_conversation_messages_session_sequence (session_id, sequence)`；`uq_conversation_messages_client (session_id, client_message_id)`；`uq_conversation_messages_id_session (id, session_id)`；`ix_conversation_messages_session_role_sequence`；`ix_conversation_messages_session_created`；`ix_conversation_messages_session_run_seq`

#### 6.3 `execution_messages`
- **业务职责**：面向 LLM 上下文组装的完整执行轨迹表（含 `system`/`user`/`assistant`/`tool` 四种角色及子代理 `thread_id`）。
- **Java 映射**：`ExecutionMessageEntity` / `ExecutionMessageMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(64)` | NO | - | 主键 |
| `session_id` | `VARCHAR(64)` | NO | - | FK → `sessions(id) ON DELETE CASCADE` |
| `run_id` | `VARCHAR(128)` | NO | - | 延迟复合 FK `(run_id, session_id)` → `runs` `ON DELETE RESTRICT DEFERRABLE` |
| `thread_id` | `VARCHAR(128)` | NO | - | 执行线程 ID（主 Run 或子代理线程） |
| `sequence` | `BIGINT` | NO | - | 会话内严格递增序号（写时通过 `pg_advisory_xact_lock` 串行分配） |
| `role` | `VARCHAR(32)` | NO | - | `system` / `user` / `assistant` / `tool` |
| `parts` | `JSONB` | NO | - | 消息体/tool_calls/tool_result |
| `protocol_tool_call_id` | `VARCHAR(128)` | YES | - | 仅 `role='tool'` 时非空 |
| `source_message_id` | `VARCHAR(64)` | YES | - | FK → `conversation_messages(id) ON DELETE SET NULL` |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |
| `metadata` | `JSONB` | NO | - | 元数据 |

- **约束 & 索引**：`uq_execution_messages_session_sequence (session_id, sequence)`；`uq_execution_messages_id_session (id, session_id)`；`uq_execution_messages_scope_tool (session_id, run_id, thread_id, protocol_tool_call_id)`；`ix_execution_messages_thread_sequence (thread_id, sequence)`；`ix_execution_messages_run_sequence (run_id, sequence)`

#### 6.4 `run_requests`
- **业务职责**：Run 写操作接口（提交、回答、重试、工具审批）的请求幂等记录表。
- **Java 映射**：`RunRequestEntity` / `RunRequestMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(128)` | NO | - | 主键 |
| `owner_id` | `VARCHAR(128)` | NO | - | 复合 FK `(session_id, owner_id)` → `sessions` `ON DELETE CASCADE` |
| `session_id` | `VARCHAR(64)` | NO | - | 会话 ID |
| `operation` | `VARCHAR(32)` | NO | - | 当前仅使用 `submit` / `retry`（库表 CHECK 约束兼容保留 `answer` / `decide_tool_approval` / `submit_interactions` 历史记录） |
| `idempotency_key` | `VARCHAR(128)` | NO | - | 客户端幂等键 |
| `request_fingerprint` | `VARCHAR(64)` | NO | - | 请求参数指纹 |
| `result` | `JSONB` | NO | - | 缓存响应体 |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |

- **约束 & 索引**：`uq_run_requests_scope_key (owner_id, session_id, operation, idempotency_key)`；`ix_run_requests_session_created (session_id, created_at)`；`[V11] ix_run_requests_created_at (created_at)`

#### 6.5 `runs`
- **业务职责**：Agent 执行任务核心状态机、配置快照、Worker 租约队列及 Subagent 父子树表（已将 6 个不可变大快照列垂直拆分至 `run_snapshots`）。
- **Java 映射**：`RunEntity` / `RunMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(128)` | NO | - | 主键 |
| `session_id` | `VARCHAR(64)` | NO | - | 复合 FK `(session_id, owner_id)` → `sessions` `ON DELETE CASCADE` |
| `owner_id` | `VARCHAR(128)` | NO | - | 所有者 ID |
| `status` | `VARCHAR(32)` | NO | - | `queued` / `running` / `waiting_for_user_action` / `cancelling` / `completed` / `failed` / `cancelled` |
| `trigger_message_id` | `VARCHAR(64)` | NO | - | 延迟复合 FK → `conversation_messages` |
| `context_cutoff_sequence` | `BIGINT` | NO | - | 上下文截断序号（>=0） |
| `retry_of_run_id` | `VARCHAR(128)` | YES | - | 复合 FK `(retry_of_run_id, session_id)` → `runs` `ON DELETE RESTRICT` |
| `model_profile_id` | `VARCHAR(64)` | NO | - | FK → `llm_model_profile_versions(id) ON DELETE RESTRICT` |
| `main_prompt_version_id` | `VARCHAR(128)` | NO | - | FK → `system_prompt_versions(id) ON DELETE RESTRICT` |
| `compression_prompt_version_id` | `VARCHAR(128)` | NO | - | FK → `system_prompt_versions(id) ON DELETE RESTRICT` |
| `compression_policy_version_id` | `VARCHAR(64)` | YES | - | FK → `llm_compression_policy_versions(id) ON DELETE RESTRICT` |
| `auth_session_id` | `VARCHAR(128)` | YES | - | 发起时的认证会话 ID（弱引用） |
| `llm_request_count` | `BIGINT` | NO | `0` | LLM 请求计数（0–50） |
| `event_sequence` | `BIGINT` | NO | `0` | 持久事件序号计数器（>=0） |
| `execution_epoch` | `BIGINT` | NO | `0` | 执行代次/围栏计数（>=0） |
| `worker_id` | `VARCHAR(128)` | YES | - | 当前持有租约的 Worker ID |
| `lease_expires_at` | `TIMESTAMPTZ` | YES | - | 租约过期时间 |
| `execution_started_at` | `TIMESTAMPTZ` | YES | - | 本次代次执行开始时间 |
| `execution_deadline_at` | `TIMESTAMPTZ` | YES | - | 总执行超时截止时间 |
| `queued_at` | `TIMESTAMPTZ` | NO | - | 入队时间 |
| `first_started_at` | `TIMESTAMPTZ` | YES | - | 首次开始执行时间 |
| `finished_at` | `TIMESTAMPTZ` | YES | - | 终态结束时间 |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |
| `updated_at` | `TIMESTAMPTZ` | NO | - | 更新时间 |
| `cancel_requested_at` | `TIMESTAMPTZ` | YES | - | 取消请求时间 |
| `error_code` | `VARCHAR(128)` | YES | - | 脱敏错误码 |
| `response_message_id` | `VARCHAR(64)` | YES | - | 延迟复合 FK → `conversation_messages`（最终答复消息） |
| `usage` | `JSONB` | NO | `'{}'` | 累计 Token 用量 |
| `parent_run_id` | `VARCHAR(128)` | YES | - | 父 Run ID（无外键） |
| `root_run_id` | `VARCHAR(128)` | YES | - | 根 Run ID（无外键） |
| `parent_protocol_tool_call_id` | `VARCHAR(256)` | YES | - | 触发子 Run 的父工具调用协议 ID |
| `depth` | `INTEGER` | NO | `0` | 层级深度（0 为主 Run） |
| `subagent_profile_id` | `VARCHAR(64)` | YES | - | 子智能体档案 ID |
| `subagent_slug` | `VARCHAR(64)` | YES | - | 子智能体 Slug |
| `subagent_name` | `VARCHAR(100)` | YES | - | 子智能体名称 |
| `max_llm_requests` | `INTEGER` | YES | - | 最大 LLM 请求数覆盖 |
| `timeout_seconds` | `INTEGER` | YES | - | 超时秒数覆盖 |
| `origin` | `VARCHAR(16)` | NO | `'user'` | `[V9]` 来源：`user` / `eval` |
| `eval_trial_id` | `VARCHAR(64)` | YES | - | `[V9]` 关联评测 Trial ID（无外键） |

- **约束 & 索引**：`uq_runs_id_session_pair (id, session_id)`；`uq_runs_active_session (session_id) WHERE depth = 0 AND status IN (...)`；`ix_runs_lease (status, lease_expires_at)`；`ix_runs_session_created (session_id, created_at DESC, id DESC)`；`ix_runs_session_status (session_id, status)`；`ix_runs_parent_run_id`；`ix_runs_root_run_id`；`[V9] ix_runs_origin_status_queued (origin, status, queued_at ASC, id ASC)`；`[V10] ix_runs_eval_trial (eval_trial_id) WHERE eval_trial_id IS NOT NULL`（`[V11]` 已移除冗余索引 `ix_runs_claim`；表存储参数 `[V10] fillfactor=80`）


#### 6.5.1 `run_snapshots`
- **业务职责**：Run 不可变配置快照表（与 `runs` 1:1 垂直拆分，减少高频心跳/状态更新时的行宽与 MVCC 膨胀）。
- **Java 映射**：`RunSnapshotEntity` / `RunSnapshotMapper` / `RunSnapshotService`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `run_id` | `VARCHAR(128)` | NO | - | 主键，FK → `runs(id) ON DELETE CASCADE` |
| `model_snapshot` | `JSONB` | NO | - | 运行时模型配置快照 |
| `skill_snapshot` | `JSONB` | YES | - | Skill 版本快照 |
| `tool_snapshot` | `JSONB` | YES | - | 可用工具快照 |
| `input_file_ids` | `JSONB` | NO | `'[]'` | 输入文件 ID 列表 |
| `knowledge_base_ids` | `JSONB` | YES | - | 关联知识库 ID 列表 |
| `subagent_system_prompt` | `TEXT` | YES | - | 子智能体系统提示词快照 |

#### 6.6 `run_events`
- **业务职责**：Run 持久化业务事件流表（用于 SSE 断线重放与审计）。
- **Java 映射**：`RunEventEntity` / `RunEventMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(128)` | NO | - | 主键 |
| `run_id` | `VARCHAR(128)` | NO | - | 复合 FK `(run_id, session_id)` → `runs` `ON DELETE CASCADE` |
| `session_id` | `VARCHAR(64)` | NO | - | 会话 ID |
| `sequence` | `BIGINT` | NO | - | Run 内严格递增事件序号 |
| `type` | `VARCHAR(64)` | NO | - | 事件类型 |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |
| `payload` | `JSONB` | NO | - | 事件载荷 |

- **约束**：`PRIMARY KEY (id)`；`uq_run_events_run_sequence UNIQUE (run_id, sequence)`

#### 6.7 `run_input_requests`
- **业务职责**：`request_user_input` 澄清中断请求与用户回答关联表。
- **Java 映射**：`RunInputRequestEntity` / `RunInputRequestMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(128)` | NO | - | 主键 |
| `run_id` | `VARCHAR(128)` | NO | - | 复合 FK `(run_id, session_id)` → `runs` `ON DELETE CASCADE` |
| `session_id` | `VARCHAR(64)` | NO | - | 会话 ID |
| `question_message_id` | `VARCHAR(64)` | NO | - | 复合 FK → `conversation_messages` `ON DELETE RESTRICT` |
| `status` | `VARCHAR(32)` | NO | - | `pending` / `answered` / `closed` |
| `answer_message_id` | `VARCHAR(64)` | YES | - | 复合 FK → `conversation_messages` `ON DELETE RESTRICT` |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |
| `answered_at` | `TIMESTAMPTZ` | YES | - | 回答时间 |
| `closed_at` | `TIMESTAMPTZ` | YES | - | 关闭时间 |

- **索引**：`uq_run_input_requests_pending (run_id) WHERE status = 'pending'`；`ix_run_input_requests_run_created (run_id, created_at, id)`

#### 6.8 `run_tool_calls`
- **业务职责**：工具调用状态机、审批决策、防篡改哈希与执行结果表（V2 增加 `approved_payload_sha256`，V9 增加 `mocked`）。
- **Java 映射**：`RunToolCallEntity` / `RunToolCallMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(128)` | NO | - | 主键 |
| `run_id` | `VARCHAR(128)` | NO | - | 复合 FK `(run_id, session_id)` → `runs` `ON DELETE CASCADE` |
| `session_id` | `VARCHAR(64)` | NO | - | 会话 ID |
| `protocol_tool_call_id` | `VARCHAR(256)` | NO | - | 模型协议返回的 `tool_call_id` |
| `ordinal` | `BIGINT` | NO | - | Run 内调用序号（>0） |
| `tool_id` | `VARCHAR(64)` | YES | - | 内部工具 ID（`builtin_*` 或 MCP 工具 ID） |
| `tool_kind` | `VARCHAR(16)` | YES | - | `builtin` / `mcp` |
| `function_name` | `VARCHAR(256)` | NO | - | 暴露给模型的工具名 |
| `execution_epoch` | `BIGINT` | NO | - | 执行代次（>0） |
| `status` | `VARCHAR(16)` | NO | - | `pending_approval` / `approved` / `executing` / `completed` / `failed` / `cancelled` / `unknown` |
| `call_message_id` | `VARCHAR(64)` | NO | - | 复合 FK → `execution_messages` `ON DELETE RESTRICT` |
| `result_message_id` | `VARCHAR(64)` | YES | - | 复合 FK → `execution_messages` `ON DELETE RESTRICT`（唯一） |
| `requires_approval` | `BOOLEAN` | NO | `false` | 是否需人工审批 |
| `approval_requested_at` | `TIMESTAMPTZ` | YES | - | 发起审批时间 |
| `approval_decision` | `VARCHAR(8)` | YES | - | `approve` / `reject` |
| `approval_decided_at` | `TIMESTAMPTZ` | YES | - | 审批决策时间 |
| `approved_payload_sha256` | `VARCHAR(64)` | YES | - | `[V2]` 审批通过时的参数 SHA-256 |
| `started_at` | `TIMESTAMPTZ` | YES | - | 开始执行时间 |
| `finished_at` | `TIMESTAMPTZ` | YES | - | 结束时间 |
| `error_code` | `VARCHAR(128)` | YES | - | 脱敏错误码 |
| `outcome` | `JSONB` | YES | - | 执行结果结构化摘要 |
| `safe_skill_projection` | `JSONB` | YES | - | 脱敏后的 Skill 执行投影 |
| `round_no` | `BIGINT` | NO | `0` | 所属 LLM 轮次 |
| `mocked` | `BOOLEAN` | NO | `false` | `[V9]` 是否由评测 Mock 返回 |

- **约束 & 索引**：`uq_run_tool_calls_protocol_id (run_id, protocol_tool_call_id)`；`uq_run_tool_calls_ordinal (run_id, ordinal)`；`uq_run_tool_calls_result_message (result_message_id)`；`ix_run_tool_calls_call_message (call_message_id)`；`ix_run_tool_calls_run_status (run_id, status)`（表存储参数 `[V10] fillfactor=80`）

#### 6.9 `run_reasoning_rounds`
- **业务职责**：`[V3 新增]` 持久化每轮模型调用的思考（Reasoning）摘要文本。
- **Java 映射**：无独立 Entity / `RunReasoningMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `run_id` | `VARCHAR(128)` | NO | - | 复合主键，FK → `runs(id) ON DELETE CASCADE` |
| `round_no` | `INTEGER` | NO | - | 复合主键，轮次序号（>0） |
| `content` | `TEXT` | NO | - | 思考内容 |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |

#### 6.10 `session_context_summaries`
- **业务职责**：长对话上下文压缩摘要链路表（记录覆盖截止序号与所使用的策略/模型/提示词版本）。
- **Java 映射**：`SessionContextSummaryEntity` / `SessionContextSummaryMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(128)` | NO | - | 主键 |
| `session_id` | `VARCHAR(64)` | NO | - | 复合 FK `(session_id, owner_id)` → `sessions` `ON DELETE CASCADE` |
| `owner_id` | `VARCHAR(128)` | NO | - | 所有者 ID |
| `covered_through_sequence` | `BIGINT` | NO | - | 摘要覆盖的最大消息序号（>0） |
| `parent_summary_id` | `VARCHAR(128)` | YES | - | 复合 FK `(parent_summary_id, session_id)` → 自表 `ON DELETE RESTRICT` |
| `content` | `TEXT` | NO | - | 压缩摘要正文 |
| `run_id` | `VARCHAR(128)` | NO | - | 复合 FK `(run_id, session_id)` → `runs` `ON DELETE CASCADE` |
| `execution_epoch` | `BIGINT` | NO | - | 执行代次（>0） |
| `idempotency_key` | `VARCHAR(128)` | NO | - | 幂等操作键 |
| `policy_version_id` | `VARCHAR(64)` | NO | - | FK → `llm_compression_policy_versions(id) ON DELETE RESTRICT` |
| `compression_model_profile_id` | `VARCHAR(64)` | NO | - | FK → `llm_model_profile_versions(id) ON DELETE RESTRICT` |
| `compression_prompt_version_id` | `VARCHAR(128)` | NO | - | FK → `system_prompt_versions(id) ON DELETE RESTRICT` |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |

- **约束 & 索引**：`uq_context_summaries_id_session (id, session_id)`；`uq_context_summary_run_idempotency (run_id, idempotency_key)`；`[V10 重建] ix_context_summaries_session_coverage (session_id, covered_through_sequence DESC, created_at DESC)`

#### 6.11 `session_files`
- **业务职责**：会话内用户上传附件与沙盒/工具输出产物文件元数据表（实体二进制与抽取文本存于 MinIO）。
- **Java 映射**：`SessionFileEntity` / `SessionFileMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(128)` | NO | - | 主键 |
| `session_id` | `VARCHAR(64)` | NO | - | 复合 FK `(session_id, owner_id)` → `sessions` `ON DELETE CASCADE` |
| `owner_id` | `VARCHAR(128)` | NO | - | 所有者 ID |
| `source` | `VARCHAR(16)` | NO | - | `upload` / `artifact` |
| `filename` | `VARCHAR(255)` | NO | - | 文件名 |
| `label` | `VARCHAR(255)` | YES | - | 展示标签 |
| `mime_type` | `VARCHAR(255)` | NO | - | MIME 类型 |
| `size_bytes` | `BIGINT` | NO | - | 文件大小（>=0） |
| `content_sha256` | `VARCHAR(64)` | NO | - | 文件内容 SHA-256 |
| `object_key` | `VARCHAR(1024)` | NO | - | MinIO 对象键（唯一） |
| `source_tool_call_id` | `VARCHAR(128)` | YES | - | 产物来源工具调用 FK → `run_tool_calls(id) ON DELETE RESTRICT` |
| `output_index` | `INTEGER` | YES | - | 同一次调用的产物序号（>=0） |
| `idempotency_key` | `VARCHAR(128)` | YES | - | 上传幂等键 |
| `request_fingerprint` | `VARCHAR(64)` | YES | - | 上传请求指纹 |
| `extraction_status` | `VARCHAR(16)` | NO | `'none'` | 文本抽取状态：`none` / `ready` / `failed` |
| `extracted_text_object_key` | `VARCHAR(1024)` | YES | - | 抽取文本 MinIO 对象键（唯一） |
| `extracted_text_bytes` | `BIGINT` | YES | - | 抽取文本字节数 |
| `extraction_error_code` | `VARCHAR(64)` | YES | - | 抽取失败错误码 |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |

- **索引**：`ix_session_files_session_created (session_id, created_at, id)`；`uq_session_files_extracted_text_object_key (extracted_text_object_key)`

#### 6.12 `skill_executions`
- **业务职责**：Skill 脚本在沙盒/本地 Python 进程执行的详细审计表（日志存 MinIO）。
- **Java 映射**：`SkillExecutionEntity` / `SkillExecutionMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(128)` | NO | - | 主键 |
| `run_id` | `VARCHAR(128)` | NO | - | 复合 FK `(run_id, session_id)` → `runs` `ON DELETE CASCADE` |
| `session_id` | `VARCHAR(64)` | NO | - | 会话 ID |
| `tool_call_id` | `VARCHAR(128)` | NO | - | 唯一 FK → `run_tool_calls(id) ON DELETE RESTRICT` |
| `skill_id` | `VARCHAR(128)` | NO | - | FK → `skills(id) ON DELETE RESTRICT` |
| `skill_version_id` | `VARCHAR(128)` | NO | - | FK → `skill_versions(id) ON DELETE RESTRICT` |
| `script_path` | `VARCHAR(512)` | NO | - | 执行脚本相对路径 |
| `input_file_ids` | `JSONB` | NO | - | 输入文件 ID 列表 |
| `parameters_sha256` | `VARCHAR(64)` | NO | - | 参数哈希 |
| `python_version` | `VARCHAR(64)` | NO | - | 运行时 Python 版本 |
| `dependency_check` | `JSONB` | NO | - | 依赖检查快照 |
| `status` | `VARCHAR(16)` | NO | - | `running` / `succeeded` / `failed` / `unknown` |
| `log_object_key` | `VARCHAR(1024)` | YES | - | MinIO 执行日志对象键 |
| `log_truncated` | `BOOLEAN` | NO | `false` | 日志是否截断 |
| `log_error_code` | `VARCHAR(128)` | YES | - | 日志上传错误码 |
| `error_code` | `VARCHAR(128)` | YES | - | 执行错误码 |
| `cleanup_error_code` | `VARCHAR(128)` | YES | - | 临时目录清理错误码 |
| `result_artifacts` | `JSONB` | NO | - | 产物描述 JSON |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |
| `finished_at` | `TIMESTAMPTZ` | YES | - | 结束时间 |

- **索引**：`ix_skill_executions_log_object_key (log_object_key) WHERE log_object_key IS NOT NULL`

---

### 域 7：评测系统 Eval（V9 新增）

#### 7.1 `eval_datasets`
- **业务职责**：评测集主表。
- **Java 映射**：`EvalDatasetEntity` / `EvalDatasetMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(64)` | NO | - | 主键（`eds_...`） |
| `slug` | `VARCHAR(128)` | NO | - | 唯一英文标识（UNIQUE） |
| `name` | `VARCHAR(200)` | NO | - | 评测集名称 |
| `description` | `TEXT` | YES | - | 描述 |
| `latest_version_no` | `INTEGER` | NO | `0` | 最新已发布版本号 |
| `draft_dirty` | `BOOLEAN` | NO | `false` | 草稿是否有未发布修改 |
| `tags` | `JSONB` | NO | `'[]'` | 标签 JSON |
| `created_by` | `VARCHAR(128)` | NO | - | FK → `users(id)` |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |
| `updated_at` | `TIMESTAMPTZ` | NO | - | 更新时间 |

- **索引**：`ix_eval_datasets_updated (updated_at DESC, id DESC)`

#### 7.2 `eval_case_drafts`
- **业务职责**：可编辑的评测用例草稿表。
- **Java 映射**：`EvalCaseDraftEntity` / `EvalCaseDraftMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(64)` | NO | - | 主键 |
| `dataset_id` | `VARCHAR(64)` | NO | - | FK → `eval_datasets(id) ON DELETE CASCADE` |
| `case_key` | `VARCHAR(128)` | NO | - | 用例键（数据集内唯一） |
| `title` | `VARCHAR(255)` | NO | - | 用例标题 |
| `category` | `VARCHAR(64)` | YES | - | 分类 |
| `severity` | `VARCHAR(16)` | NO | `'normal'` | `critical` / `normal` / `smoke` |
| `enabled` | `BOOLEAN` | NO | `true` | 是否启用 |
| `context_setup` | `JSONB` | NO | `'{}'` | 初始上下文/记忆配置 |
| `turns` | `JSONB` | NO | `'[]'` | 对话轮次脚本 |
| `tool_mocks` | `JSONB` | NO | `'[]'` | 工具 Mock 规则 |
| `approval_policy` | `JSONB` | NO | `'{}'` | 自动审批/澄清策略 |
| `graders` | `JSONB` | NO | `'[]'` | 评分器配置 |
| `source_session_id` | `VARCHAR(64)` | YES | - | 脱敏导入来源会话（弱引用） |
| `sort_order` | `INTEGER` | NO | `0` | 排序权重 |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |
| `updated_at` | `TIMESTAMPTZ` | NO | - | 更新时间 |

- **约束 & 索引**：`uq_eval_case_drafts_dataset_key (dataset_id, case_key)`；`ix_eval_case_drafts_dataset_sort (dataset_id, sort_order ASC, created_at ASC)`

#### 7.3 `eval_dataset_versions`
- **业务职责**：不可变评测集版本快照主表。
- **Java 映射**：`EvalDatasetVersionEntity` / `EvalDatasetVersionMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(64)` | NO | - | 主键 |
| `dataset_id` | `VARCHAR(64)` | NO | - | FK → `eval_datasets(id) ON DELETE CASCADE` |
| `version_no` | `INTEGER` | NO | - | 版本号 |
| `snapshot_sha256` | `VARCHAR(64)` | NO | - | 快照内容哈希 |
| `case_count` | `INTEGER` | NO | `0` | 用例数 |
| `changelog` | `TEXT` | YES | - | 变更说明 |
| `created_by` | `VARCHAR(128)` | NO | - | FK → `users(id)` |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |

- **约束 & 索引**：`uq_eval_dataset_versions_no (dataset_id, version_no)`；`ix_eval_dataset_versions_dataset (dataset_id, version_no DESC)`

#### 7.4 `eval_version_cases`
- **业务职责**：版本冻结后的不可变用例快照表。
- **Java 映射**：`EvalVersionCaseEntity` / `EvalVersionCaseMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(64)` | NO | - | 主键 |
| `dataset_version_id` | `VARCHAR(64)` | NO | - | FK → `eval_dataset_versions(id) ON DELETE CASCADE` |
| `draft_case_id` | `VARCHAR(64)` | NO | - | 对应草稿用例 ID |
| `case_key` | `VARCHAR(128)` | NO | - | 用例键 |
| `title` | `VARCHAR(255)` | NO | - | 用例标题 |
| `category` | `VARCHAR(64)` | YES | - | 分类 |
| `severity` | `VARCHAR(16)` | NO | `'normal'` | 严重级别 |
| `sort_order` | `INTEGER` | NO | `0` | 排序权重 |
| `payload` | `JSONB` | NO | - | 冻结完整用例载荷 |

- **约束 & 索引**：`[V10] ck_eval_version_cases_severity CHECK (severity IN ('critical', 'normal', 'smoke'))`；`ix_eval_version_cases_ver_case (dataset_version_id, draft_case_id)`；`ix_eval_version_cases_ver_sort (dataset_version_id, sort_order ASC, id ASC)`

#### 7.5 `eval_runs`
- **业务职责**：评测实验/回归任务主表。
- **Java 映射**：`EvalRunEntity` / `EvalRunMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(64)` | NO | - | 主键 |
| `name` | `VARCHAR(200)` | NO | - | 实验名称 |
| `dataset_id` | `VARCHAR(64)` | NO | - | FK → `eval_datasets(id) ON DELETE CASCADE` |
| `dataset_version_id` | `VARCHAR(64)` | NO | - | FK → `eval_dataset_versions(id) ON DELETE RESTRICT` |
| `baseline_run_id` | `VARCHAR(64)` | YES | - | 对比基线 Run ID（无外键） |
| `baseline` | `BOOLEAN` | NO | `false` | 是否设为 Baseline |
| `execution_overrides` | `JSONB` | NO | `'{}'` | 被测模型/Prompt/参数覆写配置 |
| `judge_config` | `JSONB` | NO | `'{}'` | Judge 模型配置 |
| `trials_per_case` | `INTEGER` | NO | `1` | 每用例采样次数（1–10） |
| `budget_config` | `JSONB` | NO | `'{}'` | 预算熔断配置 |
| `status` | `VARCHAR(24)` | NO | - | `queued` / `running` / `completed` / `failed` / `cancelled` / `budget_exceeded` |
| `summary_metrics` | `JSONB` | NO | `'{}'` | 汇总指标 JSON |
| `trigger_source` | `VARCHAR(16)` | NO | `'web'` | `web` / `api` / `ci` |
| `git_commit` | `VARCHAR(64)` | YES | - | 触发时的 Git Commit |
| `triggered_by` | `VARCHAR(128)` | NO | - | FK → `users(id)` |
| `started_at` | `TIMESTAMPTZ` | YES | - | 开始时间 |
| `finished_at` | `TIMESTAMPTZ` | YES | - | 结束时间 |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |
| `updated_at` | `TIMESTAMPTZ` | NO | - | 更新时间 |

- **索引**：`ix_eval_runs_dataset_created (dataset_id, created_at DESC, id DESC)`；`ix_eval_runs_status (status, created_at ASC)`

#### 7.6 `eval_trials`
- **业务职责**：单条用例单次采样的执行与指标表（同时充当 `EvalTrialMapper` 的 `SKIP LOCKED` 队列，并记录领取租约供心跳续租与过期回收）。
- **Java 映射**：`EvalTrialEntity` / `EvalTrialMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(64)` | NO | - | 主键 |
| `eval_run_id` | `VARCHAR(64)` | NO | - | FK → `eval_runs(id) ON DELETE CASCADE` |
| `draft_case_id` | `VARCHAR(64)` | NO | - | 对应草稿用例 ID |
| `version_case_id` | `VARCHAR(64)` | NO | - | FK → `eval_version_cases(id) ON DELETE RESTRICT` |
| `trial_index` | `INTEGER` | NO | - | 采样序号 |
| `session_id` | `VARCHAR(64)` | YES | - | 关联沙盒评测会话 ID（弱引用） |
| `run_ids` | `JSONB` | NO | `'[]'` | 产生的 `runs.id` 列表 |
| `status` | `VARCHAR(24)` | NO | - | `pending` / `running` / `awaiting_grading` / `grading` / `completed` / `failed` / `timeout` / `cancelled` |
| `latency_ms` | `BIGINT` | YES | - | 端到端耗时（ms） |
| `grading_latency_ms` | `BIGINT` | YES | - | 评分阶段耗时（ms，原 V2 合并） |
| `input_tokens` | `INTEGER` | NO | `0` | 输入 Token |
| `output_tokens` | `INTEGER` | NO | `0` | 输出 Token |
| `total_cost_usd` | `NUMERIC(12,6)` | NO | `0` | 估算费用（USD） |
| `trajectory_summary` | `JSONB` | NO | `'{}'` | 执行轨迹摘要 |
| `auto_score` | `NUMERIC(5,4)` | YES | - | 自动综合得分 |
| `auto_passed` | `BOOLEAN` | YES | - | 自动判定是否通过 |
| `human_override_score` | `NUMERIC(5,4)` | YES | - | 人工复核覆盖得分 |
| `human_override_passed` | `BOOLEAN` | YES | - | 人工复核覆盖通过状态 |
| `final_passed` | `BOOLEAN` | YES | - | 最终是否通过 |
| `error_message` | `TEXT` | YES | - | 异常信息 |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |
| `finished_at` | `TIMESTAMPTZ` | YES | - | 结束时间 |
| `claimed_at` | `TIMESTAMPTZ` | YES | - | 最近一次被调度器领取的时间 |
| `lease_expires_at` | `TIMESTAMPTZ` | YES | - | 当前租约到期时间，由心跳续租 |
| `worker_id` | `VARCHAR(128)` | YES | - | 当前持有租约的后端实例标识 |
| `attempt_count` | `INTEGER` | NO | `0` | 领取次数 |

- **索引**：`ix_eval_trials_run_status (eval_run_id, status, created_at ASC, id ASC)`；`ix_eval_trials_run_case (eval_run_id, draft_case_id, trial_index ASC)`；`ix_eval_trials_lease_expires (status, lease_expires_at) WHERE status IN ('running', 'grading')`
- **历史数据兼容性（V35）**：`claimed_at`、`lease_expires_at`、`worker_id` 均为可空，`attempt_count` 默认 `0`。过期租约回收 SQL 仅扫描 `lease_expires_at IS NOT NULL` 的记录；升级前若存在卡死在 `running`/`grading` 且 `lease_expires_at IS NULL` 的历史记录，须在发布前排空队列或执行一次性清理脚本。

#### 7.7 `eval_grader_results`
- **业务职责**：单次 Trial 的各评分器明细表。
- **Java 映射**：`EvalGraderResultEntity` / `EvalGraderResultMapper`

| 字段 | 类型 | 可空 | 默认值 | 说明 |
| --- | --- | --- | --- | --- |
| `id` | `VARCHAR(64)` | NO | - | 主键 |
| `trial_id` | `VARCHAR(64)` | NO | - | FK → `eval_trials(id) ON DELETE CASCADE` |
| `grader_name` | `VARCHAR(128)` | NO | - | 评分器名称 |
| `grader_type` | `VARCHAR(16)` | NO | - | `rule` / `llm_judge` / `human` |
| `score` | `NUMERIC(6,4)` | NO | - | 得分 |
| `max_score` | `NUMERIC(6,4)` | NO | `1.0` | 满分 |
| `passed` | `BOOLEAN` | NO | - | 是否通过 |
| `reasoning` | `TEXT` | YES | - | 评分理由/人工备注 |
| `evidence` | `JSONB` | NO | `'{}'` | 证据 JSON |
| `judge_model_profile_id` | `VARCHAR(64)` | YES | - | Judge 模型档案 ID |
| `reviewer_id` | `VARCHAR(128)` | YES | - | 人工复核员 ID |
| `created_at` | `TIMESTAMPTZ` | NO | - | 创建时间 |

- **索引**：`ix_eval_grader_results_trial (trial_id, created_at ASC)`
