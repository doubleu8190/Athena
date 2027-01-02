> [!NOTE] 历史归档文档：后端内嵌的 `com.athena.eval` 模块与 `eval_*` 表已移除，评测能力已迁移至独立 `eval/` 子项目。

# Athena Graph Engine 阶段 1 实施计划（Java 25 Pregel 内核与 Checkpointer 基座）

本文档对应架构设计 [athena-graph-engine-design.md](file:///Users/udouble/Documents/code/Athena_Java/docs/athena-graph-engine-design.md) 第 10.1 节的阶段 1 范围，并配套迁移脚本 [V23__add_graph_engine_foundation.sql](file:///Users/udouble/Documents/code/Athena_Java/backend/src/main/resources/db/migration/V23__add_graph_engine_foundation.sql) 与迁移集成测试 [GraphEngineMigrationPgTest.java](file:///Users/udouble/Documents/code/Athena_Java/backend/src/test/java/com/athena/graph/migration/GraphEngineMigrationPgTest.java)。

---

## 1. 阶段 1 目标、架构边界与旧架构替换策略

### 1.1 目标

构建基于 Java 25 LTS 的独立 Pregel/Superstep 图编排内核与 PostgreSQL Checkpointer 持久化基座，交付范围包括：

- 强类型 `StateGraph` DSL、不可变 `CompiledGraph` 运行时中间表示（IR）与静态编译器 `StateGraphCompiler`。
- `DefaultPregelRunner` 同步超步执行引擎，支持线性图、条件循环图、`SendBatch` 动态扇出、`Command(goto/scope)` 控制流跳转与多层嵌套 `Subgraph`。
- 分层 `checkpoint_ns` 命名空间与 `checkpoint_writes` 增量落盘，支持 Worker 崩溃恢复时的任务级局部重放。
- 基于 JDK 25 `ScopedValue`（JEP 506，正式 API）与 `StructuredTaskScope`（JEP 505，第五次预览 API）的租约上下文下沉、取消传播与 `execution_epoch` Fencing 条件写。
- 独立于旧运行链路的 11 张 PostgreSQL 表与全局 Blob 版本序列 `seq_checkpoint_blob_version`，支持 `checkpoint_blobs` 跨超步去重。
- 独立后台调度器 `GraphRunScheduler`（阶段 1 默认关闭 `athena.workers.graph.enabled=false`）。

### 1.2 包边界与依赖方向

新引擎全部代码置于新建顶层包 `com.athena.graph`，仅允许单向依赖 `com.athena.common` 与 `com.athena.config`，零引用旧包 `com.athena.run`（包括 `RunEntity`、`RunMapper`、`RunWorkerScheduler`、`RunExecutor`、`ToolRoundCoordinator`、`SubagentRunCoordinator`）与任何业务领域包。子包结构如下：

| 子包 | 职责 | 允许依赖的内部包 |
| :--- | :--- | :--- |
| `com.athena.graph.core` | Channel、Codec、NodeOutcome、CompiledGraph、Policy 骨架与异常体系 | `com.athena.common` |
| `com.athena.graph.dsl` | `StateGraphBuilder`、`StateGraphCompiler` 与拓扑静态校验 | `graph.core`、`com.athena.common` |
| `com.athena.graph.checkpoint` | 枚举、实体、`StringArrayTypeHandler`、MyBatis-Plus Mapper、`LeasedCheckpointStore` | `graph.core`、`com.athena.common`、`com.athena.config` |
| `com.athena.graph.runtime` | `ExecutionRuntimeScope`、`CancellationToken`、`SuperstepPlanner`、`SuperstepTaskExecutor`、`SubgraphExecutor`、`ChannelReducerEngine`、`DefaultPregelRunner` | `graph.core`、`graph.checkpoint`、`com.athena.common` |
| `com.athena.graph.scheduler` | `GraphWorkerProperties`、`GraphRegistry`、`GraphRunScheduler` | `graph.core`、`graph.checkpoint`、`graph.runtime`、`com.athena.common`、`com.athena.config` |

### 1.3 旧架构替换与阶段 2 清理清单

现有 [V1__initial_schema.sql](file:///Users/udouble/Documents/code/Athena_Java/backend/src/main/resources/db/migration/V1__initial_schema.sql) 已存在过程式 `runs` 表，并被 10 张旧表外键以及 18 个业务模块的 `*PostgresTestSupport` 全量 Flyway 迁移依赖。阶段 1 采用增量迁移 `V23` 新建独立图引擎表家族，新执行表命名为 `graph_runs`（与 `graph_definitions`、`graph_versions`、`graph_artifacts`、`eval_runs` 命名一致），保持阶段 1 期间既有模块测试正常运行。

阶段 2 完成主对话图切换与 CQRS 读模型投影上线后，执行一次性清理，删除以下旧表与旧代码，不保留兼容适配层：

| 清理类别 | 目标对象 |
| :--- | :--- |
| 旧过程式数据库表（10 张） | `runs`、`run_snapshots`、`run_events`、`run_reasoning_rounds`、`run_input_requests`、`run_tool_calls`、`run_requests`、`execution_messages`、`session_context_episodes`、`session_context_ledgers`（以及依赖旧 `run_tool_calls` 外键的 `session_files.source_tool_call_id`、`skill_executions.tool_call_id` 改造迁移） |
| 旧后端代码包 | 整个 `com.athena.run` 包（含 `RunWorkerScheduler`、`RunExecutor`、`ToolRoundCoordinator`、`SubagentRunCoordinator`、`RunContextAssembler` 等） |

---

## 2. 阶段划分与依赖关系（Stage 1.0 ~ Stage 1.6）

```mermaid
flowchart LR
    S10["Stage 1.0: JDK 25 LTS 与 Flyway V23"] --> S11["Stage 1.1: graph.core 内核模型"]
    S11 --> S12["Stage 1.2: graph.dsl 编译器"]
    S11 --> S13["Stage 1.3: graph.checkpoint 持久层"]
    S12 --> S14["Stage 1.4: graph.runtime Pregel 引擎"]
    S13 --> S14
    S14 --> S15["Stage 1.5: graph.scheduler 调度器"]
    S15 --> S16["Stage 1.6: 静态检查与无 Mock 集成验收"]
```

| 阶段 | 核心交付范围 | 主要涉及目录 / 文件 | 阶段验证命令 |
| :--- | :--- | :--- | :--- |
| Stage 1.0 | JDK 25 LTS 工具链配置、Flyway `V23` 迁移脚本与迁移测试 | [pom.xml](file:///Users/udouble/Documents/code/Athena_Java/backend/pom.xml)、[entrypoint.sh](file:///Users/udouble/Documents/code/Athena_Java/backend/entrypoint.sh)、[Dockerfile](file:///Users/udouble/Documents/code/Athena_Java/backend/Dockerfile)、[V23__add_graph_engine_foundation.sql](file:///Users/udouble/Documents/code/Athena_Java/backend/src/main/resources/db/migration/V23__add_graph_engine_foundation.sql)、[GraphEngineMigrationPgTest.java](file:///Users/udouble/Documents/code/Athena_Java/backend/src/test/java/com/athena/graph/migration/GraphEngineMigrationPgTest.java) | `JAVA_HOME=/opt/homebrew/opt/openjdk@25 mvn -f backend/pom.xml test -Dtest=GraphEngineMigrationPgTest -Dathena.test.requirePostgres=true` |
| Stage 1.1 | `Channel`、`StateCodec`、`NodeOutcome`、`CompiledGraph`、`CapabilityPolicy` 骨架与异常体系 | `backend/src/main/java/com/athena/graph/core/` | `JAVA_HOME=/opt/homebrew/opt/openjdk@25 mvn -f backend/pom.xml -DskipTests test-compile checkstyle:check` |
| Stage 1.2 | `StateGraphBuilder` 与 `StateGraphCompiler`（6 项静态校验与 `irSha256`） | `backend/src/main/java/com/athena/graph/dsl/` | 同上，并运行 `graph.dsl` 集成测试 |
| Stage 1.3 | 9 个枚举、11 个实体、`StringArrayTypeHandler`、11 个 Mapper、`LeasedCheckpointStore` | `backend/src/main/java/com/athena/graph/checkpoint/` | 运行 `CheckpointStorePgIntegrationTest` |
| Stage 1.4 | `ExecutionRuntimeScope`、`SuperstepPlanner`、`SuperstepTaskExecutor`、`SubgraphExecutor`、`ChannelReducerEngine`、`DefaultPregelRunner` | `backend/src/main/java/com/athena/graph/runtime/` | 运行 Pregel 全场景无 Mock PostgreSQL 集成测试 |
| Stage 1.5 | `GraphWorkerProperties`、`GraphRegistry`、`GraphRunScheduler` | `backend/src/main/java/com/athena/graph/scheduler/`、[application.yml](file:///Users/udouble/Documents/code/Athena_Java/backend/src/main/resources/application.yml) | 运行 `GraphRunSchedulerPgIntegrationTest` |
| Stage 1.6 | Checkstyle 零违例、ArchUnit 守卫、9 组无 Mock PostgreSQL 集成测试 | `backend/src/test/java/com/athena/graph/` | 第 8.2 节全量验收命令 |

---

## 3. Stage 1.0 — JDK 25 LTS 工具链配置与 Flyway V23 基座

### 3.1 Java 25 LTS 与 Preview API 工程策略

当前构建基线已升级至 OpenJDK 25 LTS + Spring Boot `3.5.13` + ArchUnit `1.4.1` + Checkstyle `10.26.1` + `springdoc-openapi-starter-webmvc-ui:2.8.15`，容器镜像升级为 `maven:3.9-eclipse-temurin-25` 与 `eclipse-temurin:25-jre`。

两项并发 API 在 JDK 25 中的状态与使用约束如下：

1. **`java.lang.ScopedValue`（JEP 506，Final）**：已转正为正式稳定 API，**无需** `--enable-preview`。注意 `ScopedValue.orElse(...)` 不再接受 `null` 参数。
2. **`java.util.concurrent.StructuredTaskScope`（JEP 505，Fifth Preview）**：仍属预览 API，使用静态工厂方法 `StructuredTaskScope.open(Joiner)` 替代旧版 `new StructuredTaskScope.ShutdownOnFailure()` 构造器。仅在 Stage 1.4 实际引入 `StructuredTaskScope` 时，同步在以下位置启用 `--enable-preview`：
   - [pom.xml](file:///Users/udouble/Documents/code/Athena_Java/backend/pom.xml)：在 `maven-compiler-plugin` 的 `<compilerArgs>` 与 `maven-surefire-plugin` 的 `<argLine>` 添加 `--enable-preview`。
   - [entrypoint.sh](file:///Users/udouble/Documents/code/Athena_Java/backend/entrypoint.sh)：在 `api` 与 `cli` 分支的 `java` 启动参数中加入 `--enable-preview`。
3. 作用域收敛：全仓库仅允许 `ExecutionRuntimeScope` 引用 `java.lang.ScopedValue`，仅允许 `SuperstepTaskExecutor` 引用 `java.util.concurrent.StructuredTaskScope`。
4. 兼容性闸口：开启 `--enable-preview` 后立即执行 `mvn test-compile checkstyle:check` 与 `ArchitectureGuardrailTest`，确认 Checkstyle `10.26.1` 与 ArchUnit `1.4.1` 正常解析 Java 25（classfile major version `69`）字节码。

### 3.2 Flyway V23 表结构与序列清单

脚本 [V23__add_graph_engine_foundation.sql](file:///Users/udouble/Documents/code/Athena_Java/backend/src/main/resources/db/migration/V23__add_graph_engine_foundation.sql) 已完成编写，遵循全库命名规范 [database-naming-refactor-plan.md](file:///Users/udouble/Documents/code/Athena_Java/docs/database-naming-refactor-plan.md)（JSONB 列省略 `_json` 后缀、SHA-256 摘要列统一 `*_sha256`、MIME 类型统一 `mime_type`、结束时间统一 `finished_at`、用户引用列宽统一对齐 `users.id` 为 `VARCHAR(128)`、约束与索引前缀统一 `ck_`/`uq_`/`fk_`/`ix_`）。

| 对象名 | 类型 | 主键 / 唯一约束 | 关键设计说明 |
| :--- | :--- | :--- | :--- |
| `seq_checkpoint_blob_version` | 序列 | `BIGINT`, `CACHE 64` | 分配全局单调递增 Blob 版本号，消除并发写入同 Channel 主键冲突 |
| `graph_definitions` | 表 | `PK (id)`, `UQ (slug)` | 复合外键 `(active_version_id, id) -> graph_versions(id, graph_id)` 防跨图引用 |
| `graph_versions` | 表 | `PK (id)`, `UQ (graph_id, version_no)`, `UQ (id, graph_id)` | 校验 `PUBLISHED` 状态必须存在 `published_at` |
| `threads` | 表 | `PK (id)`, 部分唯一索引 `uq_threads_session_id` | `session_id` 可空，兼容会话绑定与独立离线/Eval 执行；延迟复合外键指向活跃分支 |
| `thread_branches` | 表 | `PK (id)`, `UQ (id, thread_id)` | `created_from_branch_id` 复合自引用外键设 `DEFERRABLE INITIALLY DEFERRED` |
| `graph_runs` | 表 | `PK (id)`, 部分唯一索引 `uq_graph_runs_active_branch` | `WITH (fillfactor = 80)`；同分支至多 1 个活跃 Run，允许同 Thread 多分支并发 |
| `checkpoints` | 表 | `PK (thread_id, checkpoint_ns, checkpoint_id)` | 含 `status`、`channel_versions`、`versions_seen`、`next_frontier`；延迟父节点外键 |
| `checkpoint_blobs` | 表 | `PK (thread_id, checkpoint_ns, channel_name, version)` | 含 `payload_sha256`、`byte_size`、`codec`、`schema_version`、`payload_bytes` |
| `checkpoint_writes` | 表 | `PK (thread_id, checkpoint_ns, checkpoint_id, task_id, write_idx)` | 含 `run_id`、`superstep`、`write_kind`；不建指向 `checkpoints` 的外键 |
| `graph_artifacts` | 表 | `PK (id)`, `UQ (thread_id, content_sha256)`, 部分唯一索引 `uq_graph_artifacts_object_key` | `CHECK ((inline_text IS NOT NULL) <> (object_key IS NOT NULL))` 强制存储互斥 |
| `interrupt_tickets` | 表 | `PK (id)` | `assigned_actor_ids`/`assigned_role_ids` 为 `TEXT[]` 并建 `PENDING` 部分 GIN 索引 |
| `tool_effect_ledger` | 表 | `PK (idempotency_key)` | 记录外部副作用 `IN_FLIGHT`/`COMMITTED`/`FAILED`/`UNKNOWN` 状态 |

### 3.3 较设计文档 5.1 蓝图的 7 项生产级补全

| 序号 | 变更对象 | 补全内容 | 动因 |
| :--- | :--- | :--- | :--- |
| 1 | `graph_runs` | 独立命名为 `graph_runs`；增加 `trigger_payload`、`max_attempts`、`cancel_requested_at`、`queued_at` 与 `fillfactor=80`；增加 `(branch_id, thread_id)` 复合外键与 `uq_graph_runs_active_branch` | 隔离旧 `runs` 表；支撑崩溃重试上限、租约回收、分支级并发控制与降低热点更新页裂 |
| 2 | `threads` | `session_id` 改为可空并配 `WHERE session_id IS NOT NULL` 部分唯一索引 | 同时支持对话会话 1:1 绑定与独立图任务执行 |
| 3 | `checkpoints` | 增加 `status`（`COMMITTED`/`INTERRUPTED`）、`versions_seen`、`next_frontier` | 完整保存节点已见水位与跨超步 `sends`/`gotos`/`EphemeralChannel` 瞬态前沿，支撑确定性崩溃续跑与时间旅行 |
| 4 | `checkpoint_blobs` | 增加全局序列 `seq_checkpoint_blob_version`、`payload_sha256`、`byte_size` | 避免多分支并发写同一 Channel 触发主键冲突，同时保留未变更 Channel 复用旧版本的去重能力 |
| 5 | `checkpoint_writes` | 增加 `run_id`、`superstep`、`write_kind`（6 种写入类型）；明确不建指向 `checkpoints` 的外键 | 任务完成即增量落盘先于 Superstep 屏障提交；区分通道写入、扇出、跳转、中断与任务完成哨兵 |
| 6 | 复合与延迟外键 | `graph_definitions.active_version_id` 复合外键；`threads.active_branch_id`、`thread_branches.created_from_branch_id`、`checkpoints.parent_checkpoint_id` 设为 `ON DELETE RESTRICT DEFERRABLE INITIALLY DEFERRED` | 防止跨图/跨线程错绑与误删父行，同时确保级联删除 `threads`/`sessions` 时在事务提交点一次清空 |
| 7 | `graph_artifacts` | 互斥约束 `(inline_text IS NOT NULL) <> (object_key IS NOT NULL)` 及 `object_key` 部分唯一索引 | 杜绝同时为空或双写不一致的脏记录 |

---

## 4. Stage 1.1 & 1.2 — `com.athena.graph.core` 与 `com.athena.graph.dsl`

### 4.1 `com.athena.graph.core` 核心类型

| 类型 | 形式 | 核心成员与契约 |
| :--- | :--- | :--- |
| `Channel<T, D>` | `sealed interface` | `name()`、`schemaVersion()`、`stateType()`、`initialValue()`、`apply(T current, List<D> deltas)`、`isEphemeral()`；`permits LastValueChannel, ReducerChannel, EphemeralChannel, BarrierChannel` |
| `LastValueChannel<T>` | `record` | 单超步内至多接收 1 次写入；多于 1 次写入抛出 `InvalidConcurrentUpdateException` |
| `ReducerChannel<T, D>` | `record` | 持有 `BiFunction<T, D, T> reducer` 与 `Supplier<T> initialSupplier`，按确定性任务顺序依次归约 |
| `EphemeralChannel<T>` | `record` | `isEphemeral() = true`；仅在相邻两个 Superstep 之间保留在 `next_frontier` 中，下一超步规划消费后清空，支持配置单写或合并列表 |
| `BarrierChannel` | `record` | 持有 `Set<String> expectedSenders`；状态记录已到达发送方集合，全部齐备时标记就绪并触发汇聚节点 |
| `StateCodec<T>` | `interface` | `codecId()`、`schemaVersion()`、`encode(T value)`、`decode(byte[] bytes, int sourceSchemaVersion)` |
| `StateUpcaster<T>` | `interface` | `sourceSchemaVersion()`、`targetSchemaVersion()`、`upcast(byte[] rawBytes)` |
| `StateCodecRegistry` | `class` | 管理 `codecId -> StateCodec` 与版本链 Upcaster，提供 `JacksonJsonStateCodec` 默认实现（使用 `JacksonConfig.sharedJsonMapper()`） |
| `NodeOutcome` | `sealed interface` | `permits StateUpdate, Command, SendBatch, InterruptSignal` |
| `StateUpdate` | `record` | `Map<String, Object> writes` |
| `Command` | `record` | `Map<String, Object> update, String gotoTarget, GraphScope scope`（`CURRENT` / `PARENT`） |
| `Send` / `SendBatch` | `record` | `Send(String targetNode, Map<String, Object> payload)`；`SendBatch(List<Send> sends, Map<String, Object> update)` |
| `InterruptSpec` / `InterruptSignal` | `record` | `InterruptSpec(String interruptId, InterruptType type, Map<String, Object> payload, Map<String, Object> editableSchema, Map<String, Object> routingPolicy)`；`InterruptSignal(List<InterruptSpec> specs, Map<String, Object> partialWrites)` |
| `NodeStateView` | `interface` | `get(String channelName)`、`get(String channelName, Class<T> type)`、`versionOf(String channelName)`、`inputPayload()`、`snapshot()` |
| `NodeContext` | `record` | `threadId`、`runId`、`checkpointNs`、`checkpointId`、`taskId`、`superstep`、`Map<String, Object> resumePayloads`、`isCancelled()`、`checkCancelled()` |
| `NodeAction` | `@FunctionalInterface` | `NodeOutcome execute(NodeStateView state, NodeContext context)` |
| `NodeDefinition` | `sealed interface` | `ActionNode(id, action, triggers, policy)` 与 `SubgraphNode(id, compiledSubgraph, inputMapper, outputMapper, triggers, policy)` |
| `EdgeDefinition` | `sealed interface` | `StaticEdge(from, to)` 与 `ConditionalEdge(from, router, declaredTargets)` |
| `CapabilityPolicy` | `record` | 阶段 1 骨架字段：`maxSupersteps`、`maxFanOut`、`nodeTimeout`、`allowedTargets`（阶段 2 扩展工具与 RBAC 交集） |
| `CompiledGraph` | `record` | `graphVersionId`、`entryNode`、`nodes`、`channels`、`edges`、`defaultPolicy`、`recursionLimit`、`irSha256` |
| `GraphConstants` | `final class` | `START = "__START__"`、`END = "__END__"`、`ROOT_NAMESPACE = ""`、`TASK_COMPLETED_CHANNEL = "__task__"` |
| 异常体系 | `RuntimeException` 子类 | `GraphCompilationException`、`InvalidConcurrentUpdateException`、`GraphRecursionLimitException`、`GraphLeaseLostException`、`GraphCancelledException`、`GraphCheckpointException` |

### 4.2 `com.athena.graph.dsl` 编译器与静态校验

`StateGraphBuilder` 提供流式构建 API（`channel(...)`、`addNode(...)`、`addSubgraphNode(...)`、`addEdge(...)`、`addConditionalEdge(...)`、`entryPoint(...)`、`recursionLimit(...)`、`policy(...)`、`compile(String graphVersionId)`）。

`StateGraphCompiler.compile(...)` 强制执行 6 项静态校验，任一失败抛出 `GraphCompilationException`：

1. **入口与节点标识校验**：`entryNode` 必须已注册且不为 `__END__`；节点 ID 不允许为空、包含 `|` 或 `:`（保留为 `checkpoint_ns` 分隔符）。
2. **边端点存在性校验**：所有 `StaticEdge` 与 `ConditionalEdge` 的 `from`、`to` 及 `declaredTargets` 必须命中已注册节点或 `__END__`。
3. **可达性分析**：自 `entryNode` 执行 BFS，报告所有不可达节点。
4. **Channel 引用合法性**：`triggers` 与 `BarrierChannel` 引用的名称必须存在于 `channels` 注册表。
5. **递归上限校验**：`recursionLimit >= 1`，存在有向环路时显式确认有限预算。
6. **子图嵌套校验**：检查嵌套 `SubgraphNode` 无自身直接/间接循环引用（按 `graphVersionId` 集合检测）。

`irSha256` 计算口径：对规范化排序后的 `entryNode`、节点 ID/类型/触发器、边列表、Channel 名称/类型/`schemaVersion` 及 `recursionLimit` 序列化为规范 JSON，调用 [Hashes.java](file:///Users/udouble/Documents/code/Athena_Java/backend/src/main/java/com/athena/common/Hashes.java) 计算 `SHA-256` 小写十六进制摘要。

---

## 5. Stage 1.3 — `com.athena.graph.checkpoint` 持久层

### 5.1 枚举、实体与 TypeHandler

9 个枚举全部使用 MyBatis-Plus `@EnumValue` 映射大写 `SNAKE_CASE` 字符串：
- `GraphKind`（`CODE`、`DECLARATIVE`）
- `GraphVersionStatus`（`DRAFT`、`PUBLISHED`、`ARCHIVED`）
- `ThreadBranchStatus`（`ACTIVE`、`ARCHIVED`、`EVAL`）
- `GraphRunTriggerType`（`USER_MESSAGE`、`RESUME_INTERRUPT`、`FORK_RETRY`、`EVAL_REPLAY`）
- `GraphRunStatus`（`QUEUED`、`RUNNING`、`WAITING_FOR_INTERACTION`、`CANCELLING`、`COMPLETED`、`FAILED`、`CANCELLED`）
- `CheckpointStatus`（`COMMITTED`、`INTERRUPTED`）
- `CheckpointWriteKind`（`CHANNEL_WRITE`、`SEND`、`GOTO`、`INTERRUPT`、`TASK_COMPLETED`、`PARENT_COMMAND`）
- `InterruptType`（`TOOL_APPROVAL`、`USER_INPUT`、`PLAN_REVIEW`、`HUMAN_TASK`、`UNKNOWN_SIDE_EFFECT_CONFIRM`）
- `InterruptTicketStatus`（`PENDING`、`APPROVED`、`EDITED_APPROVED`、`REJECTED`、`EXPIRED`、`CANCELLED`）
- `ToolEffectStatus`（`IN_FLIGHT`、`COMMITTED`、`FAILED`、`UNKNOWN`）

（共 10 个枚举，完整覆盖 `V23` 全部 `CHECK` 约束。）

11 个实体类一一映射 `V23` 的 11 张表，JSONB 列复用既有 [JsonbMapTypeHandler.java](file:///Users/udouble/Documents/code/Athena_Java/backend/src/main/java/com/athena/config/typehandler/JsonbMapTypeHandler.java) 与 [JsonbTypeHandler.java](file:///Users/udouble/Documents/code/Athena_Java/backend/src/main/java/com/athena/config/typehandler/JsonbTypeHandler.java)。新增 `StringArrayTypeHandler` 实现 PostgreSQL `TEXT[]` 与 `List<String>` 的双向映射（用于 `interrupt_tickets.assigned_actor_ids` 与 `assigned_role_ids`）。

### 5.2 关键 Mapper SQL 契约

11 个 Mapper（`GraphDefinitionMapper`、`GraphVersionMapper`、`ThreadMapper`、`ThreadBranchMapper`、`GraphRunMapper`、`CheckpointMapper`、`CheckpointBlobMapper`、`CheckpointWriteMapper`、`GraphArtifactMapper`、`InterruptTicketMapper`、`ToolEffectLedgerMapper`）中的关键 SQL：

| Mapper | 方法 | 核心 SQL 语义 |
| :--- | :--- | :--- |
| `GraphRunMapper` | `claimNextQueuedRun(workerId, leaseSeconds)` | `clock_timestamp()` + `FOR UPDATE SKIP LOCKED` 抢占 `QUEUED` 行，`execution_epoch = execution_epoch + 1`，设置 `worker_id`、`lease_expires_at` |
| `GraphRunMapper` | `renewLeaseAndGetStatus(runId, workerId, epoch, leaseSeconds)` | Fencing 条件 `WHERE id = ? AND worker_id = ? AND execution_epoch = ? AND status IN ('RUNNING', 'CANCELLING')`，续期并返回当前 `status`；未命中返回 `null` |
| `GraphRunMapper` | `lockActiveLeaseOwner(runId, workerId, epoch)` | `SELECT id FROM graph_runs WHERE id = ? AND worker_id = ? AND execution_epoch = ? AND status IN ('RUNNING', 'CANCELLING') FOR UPDATE` |
| `GraphRunMapper` | `requeueLeaseExpiredRuns(now)` | 对 `status = 'RUNNING' AND lease_expires_at < clock_timestamp() AND execution_epoch < max_attempts` 置回 `QUEUED`、清空 `worker_id` 与 `lease_expires_at`（保留 `execution_epoch`） |
| `GraphRunMapper` | `failExhaustedLeaseRuns(now)` | 对 `execution_epoch >= max_attempts` 的失联 Run 置 `FAILED` 并写入 `lease_attempts_exhausted` |
| `GraphRunMapper` | `markCompletedFenced(...)` / `markWaitingFenced(...)` / `markCancelledFenced(...)` / `markFailedFenced(...)` | 携带 `worker_id` 与 `execution_epoch` Fencing 校验更新终态或挂起态 |
| `CheckpointBlobMapper` | `nextBlobVersion()` | `SELECT nextval('seq_checkpoint_blob_version')` |
| `CheckpointBlobMapper` | `selectBlobsByKeys(threadId, ns, pairs)` | 批量点查指定 `(channel_name, version)` 集合对应的 Blob 行 |
| `CheckpointWriteMapper` | `insertWriteIgnoreConflict(entity)` | `INSERT INTO checkpoint_writes ... ON CONFLICT (thread_id, checkpoint_ns, checkpoint_id, task_id, write_idx) DO NOTHING` |
| `CheckpointWriteMapper` | `selectWrites(threadId, ns, targetCheckpointId)` | 按 `task_id ASC, write_idx ASC` 查询目标超步已落盘的任务增量 |

### 5.3 `LeasedCheckpointStore` 事务与 Fencing 边界

`LeasedCheckpointStore` 负责封装所有对 Checkpoint 相关表的写入，调用方不传入 `workerId` 或 `executionEpoch`，统一由方法内部从 `ExecutionRuntimeScope.current()` 读取：

1. **增量写入 `appendWrites(...)`**：
   - 单事务首步执行 `graphRunMapper.lockActiveLeaseOwner(runId, workerId, epoch)`；若返回 `null`，立即抛出 `GraphLeaseLostException`。
   - 调用 `checkpointWriteMapper.insertWriteIgnoreConflict(...)` 落盘任务产出与 `TASK_COMPLETED` 哨兵。
2. **原子提交 `commitSuperstep(...)`**：
   - 单事务首步执行 `lockActiveLeaseOwner` 校验租约所有权。
   - 仅对本超步实际变更的 Channel 调用 `nextBlobVersion()`，编码后写入 `checkpoint_blobs`；未变更 Channel 直接沿用父 Checkpoint 的 `channel_versions` 映射值，实现去重。
   - 写入 `checkpoints` 行（含 `status = COMMITTED`、`channel_versions`、`versions_seen`、`next_frontier`）。
   - 若为根命名空间 `""`，同步推进 `thread_branches.head_checkpoint_id` 与 `graph_runs.head_checkpoint_id`。
3. **中断提交 `commitInterrupt(...)`**：
   - 单事务首步执行 `lockActiveLeaseOwner`。
   - 写入 `status = INTERRUPTED` 的 `checkpoints` 行（保存中断前已归约增量与挂起前沿）。
   - 写入全部收集到的 `interrupt_tickets`（`status = PENDING`）。
   - 原子更新 `graph_runs.status = WAITING_FOR_INTERACTION`、清空 `worker_id` 与 `lease_expires_at` 并更新 `head_checkpoint_id`。

---

## 6. Stage 1.4 — `com.athena.graph.runtime` Pregel BSP 引擎与 `ScopedValue` 下沉

### 6.1 确定性 ID 推导公式

为确保 Worker 崩溃重跑后仍能精确命中已写入 `checkpoint_writes` 的记录，任务 ID 与目标 Checkpoint ID 必须基于确定性输入计算（使用 `Hashes.sha256Hex` 截取前 32 位十六进制）：

- `targetCheckpointId = "ckpt_" + sha256Hex(runId + "|" + checkpointNs + "|" + parentCheckpointIdOrRoot + "|" + superstep).substring(0, 32)`
- `taskId = "task_" + sha256Hex(checkpointNs + "|" + superstep + "|" + nodeId + "|" + taskOrdinal).substring(0, 32)`

其中 `parentCheckpointIdOrRoot` 在首步为空时固定为 `"__ROOT__"`，`taskOrdinal` 为本超步规划列表按 `(nodeId, sendPayloadHash)` 确定性排序后的序号。`taskId` 不纳入 `runId`，保证跨 Run 恢复中断时父任务导出相同的子图 `checkpoint_ns`。

### 6.2 `ScopedValue` 作用域下沉

- `ExecutionRuntimeContext(ExecutionIdentity identity, ExecutionLifecycle lifecycle, ExecutionSecurity security, ExecutionResources resources, ExecutionObservability observability, Map<Class<?>, Object> nodeExtensions)`（其中 `ExecutionLifecycle` 仅持有 `CancellationToken`，不含全局截止时间）。
- `ExecutionRuntimeScope` 持有 `private static final ScopedValue<ExecutionRuntimeContext> CURRENT = ScopedValue.newInstance();`，暴露 `runWith(ctx, callable)` 与 `current()`。
- `CancellationToken` 内部基于 `AtomicReference<ExecutionStopReason>` 复用 [ExecutionStopReason.java](file:///Users/udouble/Documents/code/Athena_Java/backend/src/main/java/com/athena/common/execution/ExecutionStopReason.java)（`NONE`、`USER_CANCELLED`、`LEASE_LOST`、`SHUTDOWN`）与线程中断回调集合，支持租约丢失、用户取消与停机排空向所有派生子线程协同传播。

### 6.3 核心组件协作流程

1. **`SuperstepPlanner`**：
   - 首步（`parentCheckpoint == null`）：规划 `entryNode`。
   - 恢复中断（`parentCheckpoint.status == INTERRUPTED`）：从 `checkpoint_writes` 中的 `INTERRUPT` 记录与 `interrupt_tickets` 匹配待恢复的 `(taskId, interruptId)`，注入 `resumePayloads`，并保留同一超步未完成的其他兄弟任务。
   - 常规超步：综合三类来源生成确定性排序的 `List<ScheduledTask>`：(a) 上一超步 `next_frontier.sends`；(b) 上一超步 `next_frontier.gotos`；(c) 满足 `triggers` 中任一 Channel 当前版本高于 `versions_seen[nodeId][channel]` 的节点（含 `BarrierChannel` 就绪检查）。
2. **`SuperstepTaskExecutor`**：
   - 首先读取 `checkpoint_writes` 中已包含 `TASK_COMPLETED` 哨兵的 `taskId`，直接跳过节点重跑并复用其写入结果。
   - 其余任务在 `StructuredTaskScope.open(Joiner)`（JDK 25 JEP 505）虚拟线程作用域内并发执行（自动继承父线程 `ExecutionRuntimeScope`）：
     - 常规超步使用 `Joiner.awaitAllSuccessfulOrThrow()`；涉及并行中断宽限收集时使用自定义 `Joiner` 在收集首个 `InterruptSignal` 后等待非阻塞兄弟任务落盘。
     - 受 `CapabilityPolicy.nodeTimeout()` 约束。
     - 任务完成立即调用 `LeasedCheckpointStore.appendWrites(...)` 落盘全部增量与 `TASK_COMPLETED` 哨兵。
     - 任一任务检测到 `GraphLeaseLostException` 或 `GraphCancelledException` 时，取消 `CancellationToken` 并终止整个超步。
     - 任一任务返回 `InterruptSignal` 时，不立即取消非阻塞兄弟任务，在宽限窗口内等待其完成落盘并合并全部中断规格。
3. **`SubgraphExecutor`**：
   - 计算子命名空间：`childNs = parentNs.isEmpty() ? (nodeId + ":" + taskId) : (parentNs + "|" + nodeId + ":" + taskId)`。
   - 以相同 `DefaultPregelRunner` 递归执行 `compiledSubgraph`（继承当前 `ExecutionRuntimeScope`）。
   - 子图返回 `InterruptSignal` 时，先在 `childNs` 下冻结子图自身 `INTERRUPTED` Checkpoint，再将携带完整 `childNs`、`taskId` 与 `interrupt_id` 的信号冒泡至父图。
   - 子图返回 `Command(scope = PARENT)` 时，关闭当前子图循环并将 `update` 与 `gotoTarget` 交回父图任务结果处理。
4. **`ChannelReducerEngine`**：
   - 按 `taskId` 确定性顺序汇集所有 `CHANNEL_WRITE`。
   - 对 `LastValueChannel` 检查单步写入次数不超过 1，否则抛出 `InvalidConcurrentUpdateException`。
   - 对 `ReducerChannel` 依次调用 `apply(current, deltas)`。
   - 对 `EphemeralChannel` 将值写入下一超步的 `next_frontier.ephemeralValues`，不持久写入 `checkpoint_blobs`。
   - 对 `BarrierChannel` 累加到达集合，满足预期全部发送方时标记版本递增。
5. **`DefaultPregelRunner`**：
   - 驱动 BSP 主循环直至 `SuperstepPlanner` 返回空任务列表（正常结束）或触发 `InterruptSignal`（挂起释放 Worker）。
   - 每次循环检查 `superstep < graph.recursionLimit()` 与 `cancellationToken.isCancelled()`。

---

## 7. Stage 1.5 — `com.athena.graph.scheduler` 分布式调度与租约恢复

- **`GraphWorkerProperties`**：绑定前缀 `athena.workers.graph`，包含 `enabled`（阶段 1 默认 `false`，避免影响未切换的线上链路）、`workerConcurrency`（默认 `4`）、`leaseSeconds`（默认 `30`）、`heartbeatSeconds`（默认 `5`）、`queuePollMillis`（默认 `500`）、`reclaimSeconds`（默认 `5`）、`shutdownDrainSeconds`（默认 `30`）、`interruptGraceSeconds`（默认 `10`）。已移除 `athena.workers.graph.execution-seconds`（`ATHENA_GRAPH_EXECUTION_SECONDS`）配置项，部署清单同步清理。
- **`GraphRegistry`**：按 `graphVersionId` 注册与查询不可变 `CompiledGraph` 实例。
- **`GraphRunScheduler`**：
  - 使用并发 `Semaphore` 控制执行上限，每个被抢占的 `graph_runs` 任务在独立虚拟线程中绑定 `ExecutionRuntimeScope` 并启动配套心跳虚拟线程。
  - 心跳线程定期调用 `renewLeaseAndGetStatus`；命中 `CANCELLING` 时触发 `USER_CANCELLED`，返回 `null` 时触发 `LEASE_LOST` 并中断执行线程。
  - 定时回收任务执行 `requeueLeaseExpiredRuns`（未超 `max_attempts` 时重入 `QUEUED` 等待其他 Worker 从最近一次 Checkpoint 与 `checkpoint_writes` 续跑）与 `failExhaustedLeaseRuns`。
  - 不设置全局 `execution_deadline_at` 硬超时，长任务与 `WAITING_FOR_INTERACTION` 挂起不受总墙钟时间限制，由单超步 `nodeTimeout`、`recursionLimit` 与人工取消协同兜底；心跳循环对超过 1 小时的在途任务按小时间隔输出只读 `graph_run_long_running` 告警日志用于排查。
  - 优雅停机按 `shutdownDrainSeconds` 排空在途任务，超时后广播 `SHUTDOWN` 并释放资源。

---

## 8. Stage 1.6 — 静态检查约束与无 Mock PostgreSQL 集成测试验收矩阵

### 8.1 静态检查与架构守卫

所有新增代码必须通过现有仓库门禁：

- Checkstyle（[checkstyle.xml](file:///Users/udouble/Documents/code/Athena_Java/backend/config/checkstyle/checkstyle.xml)）：`NestedIfDepth <= 3`、`NestedForDepth <= 2`、`NestedTryDepth <= 2`、`CyclomaticComplexity <= 15`、`MethodLength <= 100`、`FileLength <= 1600`、零未用导入。
- `ArchitectureGuardrailTest`：零新增顶层包循环依赖，`com.athena.graph` 不依赖 `com.athena.llm.provider` 或第三方 LLM SDK。
- `TestStrategyGuardrailTest`：全部新增测试禁止引入 `org.mockito`、`okhttp3.mockwebserver` 或 `java.lang.reflect.Proxy`。

### 8.2 无 Mock PostgreSQL 集成测试矩阵

所有测试类复用独立随机 Schema + Flyway `V1 -> V23` 迁移模式（参照 [GraphEngineMigrationPgTest.java](file:///Users/udouble/Documents/code/Athena_Java/backend/src/test/java/com/athena/graph/migration/GraphEngineMigrationPgTest.java)），覆盖设计文档 10.1 节全部阶段 1 验收项：

| 测试用例 | 核心输入与故障注入 | 关键断言 |
| :--- | :--- | :--- |
| 1. `GraphEngineMigrationPgTest` | 执行 `V1 -> V23` 迁移并逐项触发约束 | 11 张表与序列存在；跨图/跨线程外键拦截；`uq_graph_runs_active_branch` 并发拦截与多分支并行放行；`checkpoint_writes` 先于 `checkpoints` 写入；级联删除全表清空 |
| 2. 线性图执行 | `A -> B -> C -> __END__`，使用 `LastValueChannel` + `ReducerChannel` | 各超步按序提交 `checkpoints`，`head_checkpoint_id` 指向终态，未变更 Channel 复用既有 `checkpoint_blobs` 行（无冗余副本） |
| 3. 条件循环图与递归上限 | 计数节点自环并在 `n == 3` 经 `ConditionalEdge` 退出；另测永不退出环路 | 正常图在 3 轮后终止且 `versions_seen` 单调递增；超限图抛出 `GraphRecursionLimitException` 并置 `FAILED` |
| 4. 并发 `SendBatch` 扇出与 `BarrierChannel` | 入口节点扇出 3 个并发任务汇聚至 `BarrierChannel` 节点 | 3 个任务在 `StructuredTaskScope` 并发执行并按确定性顺序归约；同一超步多写 `LastValueChannel` 抛出 `InvalidConcurrentUpdateException` |
| 5. `Command(goto, scope)` 控制流 | 子图返回 `Command(gotoTarget="recover", scope=PARENT)` | 控制权跨命名空间交回父图并精确路由至 `recover`，`update` 增量写入父图 Channel |
| 6. 多层嵌套 Subgraph 与独立 `checkpoint_ns` | 根图扇出 2 个并发子图 `t1`/`t2` 且 `t1` 内再嵌套子图 | PostgreSQL 中形成 `""`、`dispatch:t1`、`dispatch:t1|nested:t3`、`dispatch:t2` 独立 Checkpoint 链，互不覆盖 |
| 7. 崩溃后 `checkpoint_writes` 局部重放 | 在 `T1`/`T2` 落盘后强制中止 `T3` 并由新 `workerId` 与新 `execution_epoch` 抢占续跑 | `T1` 与 `T2` 的执行计数器保持为 `1`（直接命中缓存），仅 `T3` 重新执行并完成 Superstep 提交 |
| 8. 租约切换防脑裂（Fencing） | 模拟旧 Worker 租约失效并被新 Worker 递增 `execution_epoch` 接管后，旧 Worker 尝试提交 `appendWrites` 与 `commitSuperstep` | 旧 Worker 收到 `GraphLeaseLostException`，PostgreSQL 中无旧代次污染记录 |
| 9. 跨层级 `interrupt()` 冒泡与精准恢复 | 嵌套子图触发 `InterruptSignal`，同超步非阻塞兄弟任务正常完成；随后提交恢复载荷 | `checkpoints.status = INTERRUPTED`、`interrupt_tickets` 为 `PENDING`、`graph_runs` 为 `WAITING_FOR_INTERACTION`；恢复后兄弟任务不重跑，子图精确接收 `resumePayloads` 并完成全图 |

验收命令：

```bash
JAVA_HOME=/opt/homebrew/opt/openjdk@25 mvn -f backend/pom.xml -DskipTests test-compile checkstyle:check
JAVA_HOME=/opt/homebrew/opt/openjdk@25 mvn -f backend/pom.xml test -Dtest=ArchitectureGuardrailTest,TestStrategyGuardrailTest
JAVA_HOME=/opt/homebrew/opt/openjdk@25 mvn -f backend/pom.xml test -Dtest=GraphEngineMigrationPgTest -Dathena.test.requirePostgres=true
```
