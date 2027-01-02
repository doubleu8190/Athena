> [!NOTE] 历史归档文档：后端内嵌的 `com.athena.eval` 模块与 `eval_*` 表已移除，评测能力已迁移至独立 `eval/` 子项目。

# Athena 数据库表结构诊断报告与重构决策清单

> 本文档基于 [database-schema.md](./database-schema.md) 的 48 张有效表及对应的 Flyway（`V1`–`V9`）、Java Entity/Mapper/Service 与跨存储（Qdrant / Redis / MinIO）实现交叉核验得出，旨在提供客观的问题定位与可落地的分级重构方案。

---

## 1. 执行摘要（Executive Summary）

### 1.1 整体评估画像

Athena 当前的 PostgreSQL Schema 在**核心状态机严谨性**与**并发安全**方面打下了扎实基础（例如 `FOR UPDATE SKIP LOCKED` 队列抢占、`execution_epoch` 围栏、`DEFERRABLE INITIALLY DEFERRED` 双向外键校验、复合外键防止跨会话越权）。

但在经历 `V1`–`V9` 快速迭代（Qdrant 切换、记忆系统重构、Eval 系统接入）后，Schema 在**生命周期清理、查询索引匹配度、历史包袱、单表膨胀及跨存储一致性**上积累了显著技术债：

| 严重级别 | 数量 | 核心主题 |
| --- | --- | --- |
| **P0（高风险 / 必改）** | **4 项** | 软删除与历史表无清理/TTL 导致永久膨胀、高频轮询/补偿 SQL 缺少索引、`pgvector` 扩展/配置历史残留、记忆系统 Qdrant 异步删除无补偿导致孤儿向量 |
| **P1（中风险 / 建议改）** | **8 项** | `runs` 表职责过重（45 列）、消息表/事件表/思考表写放大与存储冗余、Eval 与核心表双向无外键耦合、多态授权无参照完整性、命名/约束规范不统一 |
| **P2（低风险 / 规范化）** | **5 项** | 冗余索引清理、枚举大小写/命名统一（`deleted_time` vs `deleted_at`）、单例表合并、弱引用外键补齐或明确化 |

### 1.2 最值得优先处理的 Top 5 问题

1. **`F-01`（P0）软删除与海量流水表缺少生命周期清理机制**：整个后端无任何 `@Scheduled` 数据清理任务；`sessions` 软删除从不触发 `ON DELETE CASCADE`，导致 `run_events`、`execution_messages`、`session_files`、`auth_sessions` 无限膨胀。
2. **`F-13`（P0）高频轮询与补偿 SQL 缺少对应索引**：`KnowledgeJobMapper` 的 `index_cleanup` 互斥检查与单 owner 并发统计、`RunMapper` 的 `eval_trial_id` 孤儿回收、`SessionContextSummaryMapper` 的最新摘要查询均未命中最优索引。
3. **`F-06`（P1）`runs` 表承担 5 种职责（45 列）**：同时充当状态机、配置快照、Worker 租约队列、Subagent 树与 Eval 隔离载体，行宽过大且高频心跳 `UPDATE` 放大 MVCC 膨胀。
4. **`F-16`（P0）`user_memories` 与 Qdrant 之间缺少持久化删除补偿**：知识库通过 `knowledge_jobs` 保证 PG ↔ Qdrant 最终一致，而长期记忆采用“异步 fire-and-forget + 仅日志告警”，删除失败即产生 Qdrant 孤儿向量。
5. **`F-02`（P0）`pgvector` 扩展与历史迁移包袱**：`V5` 已删除 `knowledge_chunks.embedding`，但 `10-create-databases.sh` 与 `V1` 仍强制安装 `vector` 扩展，增加目标环境部署门槛。

---

## 2. 专项深度诊断：会话与执行链路（12 张表）

本链路包含 `sessions`、`conversation_messages`、`execution_messages`、`run_requests`、`runs`、`run_events`、`run_input_requests`、`run_tool_calls`、`run_reasoning_rounds`、`session_context_summaries`、`session_files`、`skill_executions` 共 12 张表。

### 2.1 数据流与职责边界图

```mermaid
flowchart LR
    S["sessions"] --> CM["conversation_messages<br/>(前端展示对话)"]
    S --> EM["execution_messages<br/>(LLM 上下文轨迹)"]
    S --> RR["run_requests<br/>(接口幂等缓存)"]
    S --> SF["session_files<br/>(上传/产物元数据)"]
    S --> SCS["session_context_summaries<br/>(压缩摘要链)"]
    S --> R["runs<br/>(状态机/队列/快照/Subagent树)"]
    R --> RE["run_events<br/>(持久化SSE业务事件)"]
    R --> RIR["run_input_requests<br/>(澄清中断)"]
    R --> RTC["run_tool_calls<br/>(工具状态/审批/结果)"]
    R --> RRR["run_reasoning_rounds<br/>(每轮思考文本)"]
    RTC --> SE["skill_executions<br/>(Skill脚本执行审计)"]
    RTC --> SF
```

### 2.2 链路核心诊断结论

1. **为什么有两张消息表（`conversation_messages` vs `execution_messages`）？**
   - **合理之处**：`conversation_messages` 面向终端用户展示（仅主 Run `depth = 0` 的提问与最终回答），`execution_messages` 面向 LLM 上下文恢复（含 `system`/`tool` 及 Subagent 的 `thread_id`）。两者分离避免了前端列表被海量工具调用和子代理内部对话污染。
   - **当前痛点**：
     - `execution_messages.sequence` 写时使用 `pg_advisory_xact_lock(hashtext(...))` 串行化分配，在同一会话并发运行多个 Subagent 时会形成事务锁竞争。
     - `conversation_messages` 在 `V1` 建了 3 个二级索引 + 3 个唯一约束（共 7 个索引含 PK），写入放大明显。
2. **事件与思考文本的“三处落盘”问题**：
   - 一次带有思考和工具调用的 Run，会在 `run_events`（持久业务事件 JSONB）、`run_reasoning_rounds`（思考文本）、`run_tool_calls`（工具状态与结果 `outcome` JSONB）、`execution_messages`（工具参数与结果 `parts` JSONB）以及 `Redis Streams` 同时写入。
   - **重叠点**：`run_tool_calls.outcome` 与 `execution_messages.parts`（`role='tool'`）存在显著内容重叠；`run_events.payload` 与 `run_tool_calls` 状态变更存在双写冗余。
3. **Subagent 与主 Run 混居 `runs` 表**：
   - `runs` 中 7 个字段（`parent_run_id`, `root_run_id`, `parent_tool_call_id`, `depth`, `subagent_*`）仅服务于子代理，且部分局部索引（如 `uq_runs_active_session WHERE depth = 0`）必须显式过滤 `depth = 0`。

---

## 3. 五维度结构诊断详情

### 维度一：冗余与历史遗留

#### `F-01` [P0] 软删除与时序流水表缺乏生命周期清理机制
- **证据**：全仓检索 `@Scheduled` 返回 0 条；`DELETE FROM` 仅出现在 `project_knowledge_bases` 与 `knowledge_index_staging`（`KnowledgeIndexStageMapper.java:26`）。`SessionService.delete()` 仅设置 `sessions.deleted_time`。
- **影响**：
  - `sessions` 软删后，挂载的 `ON DELETE CASCADE` 永远不会触发，`conversation_messages`、`execution_messages`、`run_events`、`session_files`（含 MinIO 对象）长期滞留。
  - `auth_sessions` 过期/吊销后永不清理；`run_requests` 与 `knowledge_requests` 幂等表永不清理。
- **改造选项**：
  - **增量 `V10+`**：无需改表结构，新增定时归档/清理任务（如 `auth_sessions` 过期 30 天物理删、`run_requests`/`knowledge_requests` 保留 7 天、软删 `sessions` 超过 N 天后触发物理删除级联 + MinIO 异步清理）。
  - **基线重构**：为高频流水表（`run_events`、`execution_messages`）引入按月分区（`PARTITION BY RANGE (created_at)`）以便 `DROP PARTITION` 秒级回收。

#### `F-02` [P0] `pgvector` 扩展在 V5 切换 Qdrant 后仍被初始化脚本强依赖
- **证据**：`V5__remove_postgres_retrieval.sql` 已删除 `knowledge_chunks.embedding` 与 `ix_knowledge_chunks_embedding_hnsw`；`docs/qdrant-knowledge-cutover.md:26` 明确“运行检索不再使用它”。但 `infra/docker/postgres/init/10-create-databases.sh:10` 与 `V1__initial_schema.sql:4` 仍执行 `CREATE EXTENSION IF NOT EXISTS vector;`。
- **影响**：标准 PostgreSQL 实例（未安装 `pgvector` 扩展包）无法执行 Flyway 初始化。
- **改造选项**：
  - **增量 `V10+`**：若保留 `V1`–`V9` 历史不可变，可在新增 `V10` 执行 `DROP EXTENSION IF EXISTS vector;`（但新库跑 `V1` 仍需 `vector` 扩展）。
  - **基线重构（推荐，若允许重置库）**：合并重写 `V1` 基线脚本时彻底移除 `CREATE EXTENSION IF NOT EXISTS vector;` 及 `10-create-databases.sh` 中的扩展安装命令。

#### `F-03` [P1] `V1`–`V9` 存在大量已被 `V5`/`V6`/`V8` 推翻的演进包袱
- **证据**：`V1` 建了 `search_document` + `embedding` + GIN/HNSW 索引 → `V4` 加暂存表和 `index_text` → `V5` 删 `search_document`/`embedding` → `V6` 删 `index_text`；`V1` 建 `user_memories` → `V8` 大幅改造字段与约束。
- **影响**：新环境冷启动或阅读历史迁移成本高。
- **改造选项**：
  - **增量 `V10+`**：保持 `V1`–`V9` 不动，后续改动追加 `V10+`。
  - **基线重构**：在确认重置开发/测试库的前提下，将 `V1`–`V9` Squash 为干净的 `V1__baseline.sql`。

#### `F-04` [P2] 两个无 Entity 的孤立表映射风格不一致
- **证据**：`knowledge_index_staging`（`KnowledgeIndexStageMapper.java`）与 `run_reasoning_rounds`（`RunReasoningMapper.java`）无对应的 `*Entity.java`，其余 46 张表均有 `*Entity.java`。
- **影响**：不影响运行正确性，但团队代码检索与统一字段审计时容易遗漏。
- **改造选项**：低成本补充 Entity 或在文档中明确标记为“轻量原生 SQL 表”。

---

### 维度二：领域边界与表设计

#### `F-05` [P1] `runs` 表职责过重（45 列，集 5 种角色于一身）
- **证据**：`V1__initial_schema.sql:631-700` + `V9__add_eval_system.sql:11-17`。一张表同时包含：
  1. 执行状态机（`status`, `safe_error_code`, `finished_at`）
  2. 分布式队列与租约（`worker_id`, `lease_expires_at`, `execution_epoch`, `queued_at`）
  3. 不可变配置快照（`model_snapshot_json`, `skill_snapshot`, `tool_snapshot`, `*_version_id`）
  4. Subagent 父子树（`parent_run_id`, `root_run_id`, `subagent_*`, `depth`）
  5. Eval 隔离标记（`origin`, `eval_trial_id`）
- **影响**：
  - 每 5 秒一次的心跳续期 `UPDATE runs SET lease_expires_at = ...`（`RunMapper.renewLease`）与每次 LLM 请求递增 `llm_request_count`、`event_sequence`、`usage` 都会触发 PostgreSQL MVCC 整行写拷贝（包含巨大的 `model_snapshot_json` / `tool_snapshot`）。
- **改造选项**：
  - **增量 `V10+`**：暂不拆分表，确保心跳更新不触碰大 JSONB 列（PG TOAST 机制对未修改的 TOAST 列不会重写，但行头与索引仍会膨胀，需调低表级 `fillfactor` 如 `fillfactor = 80` 以启用 HOT 更新）。
  - **基线重构**：将 `*_snapshot` 拆入只写一次的 `run_snapshots(run_id PK, ...)`，或将队列租约拆入轻量 `run_leases`。

#### `F-06` [P1] `eval_*` 与主业务表（`sessions`/`runs`/`user_memories`）之间缺乏外键与级联隔离
- **证据**：`V9__add_eval_system.sql:2-27` 在 `sessions`、`runs`、`user_memories` 增加 `eval_trial_id VARCHAR(64) NULL`（无 FK），而在 `eval_trials` 中有 `session_id` 与 `run_ids_json`（无 FK）。
- **影响**：删除 `eval_runs` 或 `eval_datasets` 时会 `ON DELETE CASCADE` 级联删除 `eval_trials`，但**不会清理**关联的 `sessions(origin='eval')`、`runs(origin='eval')`、`user_memories(eval_trial_id=...)` 及 MinIO 产物，形成跨模块孤儿评测数据（目前依赖 `EvalTrialRunner` 异常补偿逻辑 `reclaimOrphanedEvalRuns`）。
- **改造选项**：
  - **增量 `V10+`**：在删除 `eval_runs` / `eval_datasets` 的 Service 层显式触发对应 `eval` 会话与记忆清理；并保留/完善补偿任务。
  - **基线重构**：若评测会话允许独立清理，可增加定时清理 `origin = 'eval'` 且关联 `eval_trials` 已不存在的孤儿会话。

#### `F-07` [P1] `resource_visibility_grants` 多态关联无外键约束
- **证据**：`V1__initial_schema.sql:66-78` 中 `resource_type IN ('knowledge_base', 'skill', 'mcp_server', 'subagent')` + `resource_id`，`target_type IN ('department', 'role')` + `target_id`。
- **影响**：当资源或部门被硬删除时，数据库无法自动级联清理授权记录，可能残留脏权限记录（若 ID 复用将导致越权）。
- **改造选项**：
  - **增量 `V10+`**：在资源/部门删除服务层强制清理对应 `resource_visibility_grants`；由于资源均采用带前缀全局唯一 ID，目前无 ID 复用风险。

#### `F-08` [P2] 单例配置指针表过度碎片化
- **证据**：`llm_default_model_profile`（2 列）与 `llm_current_compression_policy`（2 列）均为 `singleton_id = 1` 的单行表。
- **影响**：无严重性能问题，但增加了表数量和 Mapper 数量。可维持现状或合并为统一的 `system_settings` 配置表（低优先级）。

---

### 维度三：约束与数据建模规范

#### `F-09` [P1] 软删除字段命名与外键 `ON DELETE` 策略不统一
- **证据**：
  - 命名混用：`users`、`projects`、`knowledge_bases`、`knowledge_documents`、`sessions` 使用 **`deleted_time`**；而 `llm_model_profile_versions`、`mcp_servers`、`subagents`、`skills` 使用 **`deleted_at`**；`auth_sessions` 使用 `revoked_time`。
  - 外键策略混用：`knowledge_bases.owner_id` 为 `ON DELETE CASCADE`，而 `projects.owner_id` 与 `sessions.owner_id` 为默认 `RESTRICT`；`eval_datasets.created_by` 等均为默认 `RESTRICT`。
- **影响**：编写通用拦截器或审计脚本时容易写错列名；若未来支持用户物理注销，`RESTRICT` 会阻断删除。
- **改造选项**：
  - **增量 `V10+`**：不建议仅为了改名做破坏性 DDL（影响全部 Entity/Mapper）。
  - **基线重构**：统一规范为 `deleted_at`（与 `created_at`/`updated_at` 保持一致）。

#### `F-10` [P1] 部分关键状态/枚举字段缺少数据库 `CHECK` 约束
- **证据**：
  - `knowledge_jobs.kind`（`ingest` / `reindex` / `cleanup` / `index_cleanup`）无 `CHECK` 约束（`V1:494`）。
  - `run_events.type` 无 `CHECK` 约束（事件类型较多，可接受应用层控制）。
  - `eval_version_cases.severity` 无 `CHECK` 约束（`eval_case_drafts.severity` 有 `CHECK`，但快照表 `eval_version_cases` 漏建）。
- **改造选项**：
  - **增量 `V10+`**：在 `V10` 为 `knowledge_jobs.kind` 和 `eval_version_cases.severity` 补加 `CHECK` 约束（低成本、零破坏）。

#### `F-11` [P2] `eval_*` 表状态枚举使用大写，其余全库表均使用小写
- **证据**：`eval_runs.status`（`'QUEUED', 'RUNNING', ...`）、`eval_trials.status`（`'PENDING', 'RUNNING', ...`）为全大写，而全库其余 40+ 张表（`runs.status`, `knowledge_jobs.state`, `departments.status` 等）均使用 `snake_case` 小写。
- **改造选项**：若尚未接入外部大量 CI 脚本，可在开发期统一为小写或维持现状并在 API 文档明确标注。

#### `F-12` [P2] `knowledge_documents` 的版本指针缺少外键约束
- **证据**：`knowledge_documents.active_version_id` 与 `pending_version_id`（`V1:435-436`）无外键约束，仅靠业务事务维护（也是 `V7__clear_terminal_pending_versions.sql` 需要修复脏指针的原因）。
- **改造选项**：保持无外键（避免与 `knowledge_document_versions.document_id` 循环依赖）或改为 `DEFERRABLE` 复合外键 `(active_version_id, id)`。

---

### 维度四：索引与大表演进风险

#### `F-13` [P0] 高频查询与后台轮询 SQL 存在明显索引缺口
经逐一核对 Java Mapper SQL，发现以下 4 处高频查询未命中理想索引：

| 表名 | Mapper 方法与 SQL 条件 | 现状索引 | 风险与建议索引 |
| --- | --- | --- | --- |
| `knowledge_jobs` | `KnowledgeJobMapper.findClaimableOwnerIds` / `claimNextJobForOwner` / `hasActiveVersionCleanup`：`WHERE kind = 'index_cleanup' AND target_id = ... AND state IN ('queued','retry','processing')`；以及 `countActiveProcessingByOwner`：`WHERE owner_id = ? AND state = 'processing' AND lease_until > ...` | 仅 `(state, next_attempt_at)`、`(state, lease_until)` 及 `reindex` 部分唯一索引 | **每次 Worker 轮询均执行关联子查询**，数据量增长后将退化为全表扫描。建议新增：<br>1. `(kind, target_id) WHERE state IN ('queued', 'retry', 'processing')`<br>2. `(owner_id, state, lease_until)` |
| `runs` | `RunMapper.failUnfinishedEvalRuns` / `reclaimOrphanedEvalRuns`：`WHERE eval_trial_id = ? AND origin = 'eval'` | 无 `eval_trial_id` 索引 | 每次 Trial 结束/回收需扫描大量 `runs`。建议新增：<br>`(eval_trial_id) WHERE eval_trial_id IS NOT NULL` |
| `session_context_summaries` | `SessionContextSummaryMapper.selectLatestBySessionId`：`WHERE session_id = ? ORDER BY covered_through_sequence DESC, created_at DESC LIMIT 1` | `ix_context_summaries_session_coverage (session_id, owner_id, covered_through_sequence, created_at)` | 索引第二列是 `owner_id`，而查询未带 `owner_id`，导致无法利用索引有序性避免 `Sort`。建议将索引调整为 `(session_id, covered_through_sequence DESC, created_at DESC)` |
| `user_memories` | `MemoryService` 按 `source_session_id` 或 `eval_trial_id` 排查/清理 | 已有 `eval_trial_id` 索引，无 `source_session_id` 索引 | 若后续需按会话追溯记忆，可按需补建部分索引 |

#### `F-14` [P1] `runs` 表存在冗余/重叠索引
- **证据**：
  - `V1`：`ix_runs_claim (status, queued_at, id)`
  - `V9`：`ix_runs_origin_status_queued (origin, status, queued_at ASC, id ASC)`
  - `RunMapper.claimNextQueuedRun` 已改为 `WHERE status = 'queued' AND origin = 'user'`，同时 `ix_runs_lease (status, lease_expires_at)` 与 `ix_runs_session_status (session_id, status)` 也存在。
- **建议**：若保留 `ix_runs_origin_status_queued`，可将 `ix_runs_claim` 改为仅针对待处理状态的局部索引或评估是否合并，减少 `runs` 表（45 列、高频更新）的索引维护写放大。

#### `F-15` [P1] `run_events`、`execution_messages`、`knowledge_chunks` 长期膨胀风险
- **证据**：
  - `run_events` 与 `execution_messages` 随每次对话线性/超线性增长，单行含较大 `JSONB`。
  - `knowledge_chunks` 在 `V5` 移除了 `embedding` 和 `search_document` 后体积大幅缩减，但若文档频繁重传版本且不清理历史非 `active` 版本，`chunks` 仍会持续累积。
- **建议**：短期内通过 `F-01` 的定时归档/清理策略控制；中长期对 `run_events` 采用冷热分离或时间分区。

---

### 维度五：跨存储一致性（PG ↔ Qdrant / Redis / MinIO）

#### `F-16` [P0] `user_memories` 与 Qdrant 之间缺少持久化异步重试/删除补偿
- **证据**：`MemoryIndexService.java:99-133` 中 `deleteByMemoryId` 与 `deleteByProject` 使用 `CompletableFuture.runAsync(...)`，捕获异常后仅 `log.warn(...)`，**没有任何重试队列或 Outbox 表**。
- **影响**：若 Qdrant 短暂抖动或重启期间用户删除了记忆或项目，PG 记录已删除但 Qdrant 中向量永久残留（成为孤儿点，占用检索 Top-K 名额）。相比之下，知识库领域设计了完备的 `knowledge_jobs(kind='index_cleanup')` 持久化重试机制。
- **改造选项**：
  - **增量 `V10+`**：复用 `knowledge_jobs` 思路增加轻量 `memory_index_jobs`（或通用 `outbox_jobs`），或增加定期低频对账脚本比对 PG `user_memories.id` 与 Qdrant `athena_memories_*` 点集。

#### `F-17` [P1] MinIO 孤儿对象依赖离线 CLI 人工清理，缺少在线回收闭环
- **证据**：`SessionFileMapper.findReferencedObjectKeys`（`SessionFileMapper.java:67-84`）联合查询 `session_files`、`skill_versions`、`skill_executions`、`knowledge_sources` 供 `OpsCliRunner` 离线清理。
- **影响**：
  - 上传失败/超时中止、会话软删除、Skill 废弃版本等产生的 MinIO 对象，在常规运行期间不会自动删除。
  - 若新增引用 MinIO 的表列而忘记更新 `findReferencedObjectKeys` 的 `UNION` SQL，离线清理可能误删活跃文件！
- **建议**：在 `V10+` 或代码规范中将对象引用清单集中管理，并逐步将过期会话文件清理接入后台任务。

#### `F-18` [P2] Redis Streams 与 PG `runs` / `run_events` 一致性设计合理，但需注意 Key 空间治理
- **证据**：`docs/redis-streams-sse-plan.md` 与 `RunEventPublisher.java`、`RunStreamService.java` 明确 PG 为权威真源，Redis Streams 仅作 24 小时有界增量加速与 `epoch` 隔离，缺失时通过 10 秒对账与快照自动校正。
- **风险**：整体设计健壮；唯一需关注的是 `athena:run:{run_id}:stream` 在高并发 Eval 批量跑数时可能瞬间产生大量 Key，需确保 Eval 场景下及时设置或缩短 TTL。

---

## 4. 重构决策清单（Decision Matrix）

请结合当前开发/内测阶段的目标，勾选确认下一步要执行的改造项：

### 第一梯队：Quick Wins（低成本 `V10+` 增量迁移，零破坏性，强烈建议优先执行）

| 编号 | 关联发现 | 改造内容 | 预估成本 | 建议 |
| --- | --- | --- | --- | --- |
| **QW-1** | `F-13` | `V10` 新增 3 个关键缺失索引：<br>- `knowledge_jobs(kind, target_id) WHERE state IN ('queued','retry','processing')`<br>- `knowledge_jobs(owner_id, state, lease_until)`<br>- `runs(eval_trial_id) WHERE eval_trial_id IS NOT NULL` | 极低（纯 SQL） | **已完成（`V10__schema_quick_wins.sql`）** |
| **QW-2** | `F-13` | `V10` 修复 `session_context_summaries` 索引顺序为 `(session_id, covered_through_sequence DESC, created_at DESC)` | 极低（纯 SQL） | **已完成（`V10__schema_quick_wins.sql`）** |
| **QW-3** | `F-10` | `V10` 为 `knowledge_jobs.kind` 与 `eval_version_cases.severity` 补全 `CHECK` 约束 | 极低（纯 SQL） | **已完成（`V10__schema_quick_wins.sql`）** |
| **QW-4** | `F-05` | `V10` 为 `runs`、`run_tool_calls` 设置 `ALTER TABLE ... SET (fillfactor = 80)` 优化高频状态更新 | 极低（纯 SQL） | **已完成（`V10__schema_quick_wins.sql`）** |

### 第二梯队：中期结构与一致性治理（需同步调整少量 Java Service / Worker）

| 编号 | 关联发现 | 改造内容 | 预估成本 | 建议 |
| --- | --- | --- | --- | --- |
| **MG-1** | `F-01` | 新增后台定期清理 Worker：清理过期 `auth_sessions`、超期幂等表（`run_requests` / `knowledge_requests`）及软删除超过保留期的 `sessions`（触发级联 + MinIO 清理） | 中 | **已完成（`DatabaseMaintenanceScheduler` + `SessionPurgeService` + `V11`）** |
| **MG-2** | `F-16` | 为 `user_memories` ↔ Qdrant 同步补齐失败重试/定期对账机制，消除孤儿向量 | 中 | **已完成（`MemoryIndexService` 重试与 `reconcileOrphanVectors`）** |
| **MG-3** | `F-06` | 在 `EvalDatasetService.delete` / `EvalRunService` 补齐级联清理 `origin='eval'` 会话与隔离记忆 | 低-中 | **已完成（`EvalDatasetService.deleteDataset` 级联清理）** |
| **MG-4** | `F-14` | 评估并清理 `runs` 冗余索引（`ix_runs_claim` vs `ix_runs_origin_status_queued`） | 低 | **已完成（`V11` 移除 `ix_runs_claim`）** |

### 第三梯队：基线重建（仅当决定重置开发/测试库并合并 Flyway 时考虑）

| 编号 | 关联发现 | 改造内容 | 预估成本 | 建议 |
| --- | --- | --- | --- | --- |
| **BR-1** | `F-02`, `F-03` | 将 `V1`–`V11` Squash 为单一 `V1__initial_schema.sql`，彻底移除 `pgvector` 扩展依赖及历史列变更包袱 | 中（需重置库） | **已完成（`V1__initial_schema.sql` 重建）** |
| **BR-2** | `F-09`, `F-11` | 统一全库软删除字段命名（`deleted_time` → `deleted_at`）及 `eval_*` 状态枚举小写风格 | 高（改 Entity/SQL/前端） | **已完成（全仓同步更新）** |
| **BR-3** | `F-05` | 将 `runs` 表拆分为核心执行表 + `run_snapshots`（只读快照表），减轻主表行宽与 MVCC 压力 | 高（改 Entity/Service） | **已完成（`run_snapshots` 垂直拆分）** |
| **BR-4** | `F-09` 延伸 | 全库 64 处字段命名全栈规范化（外键、JSONB、时间戳、状态、对象键、SHA-256、工具调用 ID、错误码、布尔/序数/围栏）并合并两个 V2 迁移脚本至 `V1__initial_schema.sql`（详见 [database-naming-refactor-plan.md](./database-naming-refactor-plan.md)） | 高（全栈同步） | **已完成（DB 基线 + 后端 + 前端 + 文档全栈同步）** |
