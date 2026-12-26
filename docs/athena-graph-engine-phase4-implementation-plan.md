# Athena Graph Engine 阶段 4 实施方案（声明式编译器与 Graph Studio）

## 1. 架构重构决策（推翻与替换范围）

基于当前阶段 1~3 的落地代码现状，阶段 4 在允许推翻现有局部架构的前提下，对以下四处耦合点进行彻底替换：

| 现有实现与局限 | 阶段 4 替换方案 |
| :--- | :--- |
| [AthenaGraphRunRuntimeFactory.java](../backend/src/main/java/com/athena/run/graph/AthenaGraphRunRuntimeFactory.java) 忽略 `run.getGraphVersionId()`，硬编码构建单一 `ConversationGraphFactory` 图实例；[GraphRegistry.java](../backend/src/main/java/com/athena/graph/scheduler/GraphRegistry.java) 仅维护无刷新的进程内 `ConcurrentHashMap`。 | 引入 `GraphVersionResolver` 与 Caffeine 不可变版本缓存。按 `run.getGraphVersionId()` 统一解析 `CODE` 与 `DECLARATIVE` 两类图版本，将静态拓扑（`CompiledGraph`）与单次运行依赖（`NodeExecutionServices`）解耦，运行时通过 `NodeContext` 注入服务依赖。 |
| [CompiledGraph.java](../backend/src/main/java/com/athena/graph/core/CompiledGraph.java) 与 [NodeDefinition.java](../backend/src/main/java/com/athena/graph/core/NodeDefinition.java) 仅持有可执行 Lambda，缺少节点类型、配置摘要、路由表达式与布局信息，前端无法统一渲染 `CODE` 与 `DECLARATIVE` 图拓扑。 | 升级 `CompiledGraph` 元数据模型，为节点与边补充结构化 `NodeDescriptor` / `EdgeDescriptor`。`CODE` 图在应用启动时同步导出只读 `GraphSpec` 快照写入 `graph_versions`，使 Graph Studio 对代码图与声明式图使用同一套拓扑渲染与调试协议。 |
| [RunStreamService.java](../backend/src/main/java/com/athena/run/service/RunStreamService.java) 绑定于 `/api/v1/sessions/{session_id}/runs/{run_id}/stream` 且校验 `ownerId == session.ownerId`，`SuperAdmin` 无法在 Studio 中跨会话订阅任意 Run 的 `trace` 流；`trace` 事件目前仅覆盖节点起止。 | 新增独立端点 `GET /api/v1/runs/{run_id}/stream?modes=...`，`SuperAdmin` 可跨用户订阅任意 Run 的全部流模式；补齐 Superstep 生命周期、Checkpoint 提交、压缩、子图进出与租约切换全量 `trace` 帧，并在事务 `afterCommit` 后投递。 |
| 子智能体通过 `SubagentService` 动态拼装临时子图，与声明式 `subgraph_node` 分属两套体系。 | `subgraph_node` 统一按 `graph_slug` / `graph_version_id` 引用已发布 `GraphVersion`，通过 `fan_out_expr` 生成 `SendBatch` 并发扇出；历史 `subagents` 记录通过适配器映射为只读子图版本或迁移为标准 `GraphVersion`。 |

---

## 2. 总体模块划分

```mermaid
flowchart TB
    subgraph Authoring["声明式编排与编译层 (com.athena.graph.declarative)"]
        Spec["GraphSpec v1 (Schema / 节点目录 / 布局)"]
        Cel["CelExpressionEngine (编译期类型检查 + 受限求值)"]
        DeclCompiler["DeclarativeGraphCompiler (静态校验 / 诊断 / 生成 CompiledGraph)"]
        Spec --> DeclCompiler
        Cel --> DeclCompiler
    end

    subgraph Runtime["统一运行时解析与标准节点 (com.athena.graph.nodes / runtime)"]
        Resolver["GraphVersionResolver (CODE + DECLARATIVE + Caffeine 缓存)"]
        Services["NodeExecutionServices (LLM / Tool / Sandbox / Store / Subgraph / Compaction)"]
        StdNodes["8 类标准节点执行器"]
        Pregel["DefaultPregelRunner (补齐 afterCommit trace 帧)"]
        DeclCompiler --> Resolver
        Resolver --> Pregel
        Services --> StdNodes
        StdNodes --> Pregel
    end

    subgraph StudioApi["Studio 管理与调试接口 (com.athena.graph.studio)"]
        StudioCtrl["AdminStudioGraphController (草稿 / 校验 / 发布 / 目录)"]
        DebugCtrl["AdminStudioDebugController (Run 拓扑 / Checkpoint 树 / State Diff / Fork)"]
        StreamCtrl["GraphRunStreamController (/api/v1/runs/{run_id}/stream)"]
        StudioCtrl --> DeclCompiler
        DebugCtrl --> Pregel
        Pregel --> StreamCtrl
    end

    subgraph Frontend["Graph Studio 前端 (frontend/src/features/studio)"]
        Canvas["编排画布 (React Flow + JSON 双向同步)"]
        LiveDebug["实时拓扑高亮 + 嵌套子图 + 时间轴瀑布图"]
        TimeTravel["Checkpoint DAG + State Diff + 状态注入分叉对比"]
        Canvas --> StudioCtrl
        LiveDebug --> StreamCtrl
        LiveDebug --> DebugCtrl
        TimeTravel --> DebugCtrl
    end
```

---

## 3. 后端实施设计

### 3.1 声明式 JSON Schema 规范（`GraphSpec` v1）

新增包 `com.athena.graph.declarative`，以强类型 Java Record 定义 `GraphSpec` 对应版本化 JSON 协议，并使用 `com.networknt:json-schema-validator` 执行入参结构校验：

```json
{
  "schema_version": 1,
  "slug": "payroll_variance_review",
  "name": "薪酬差异稽核工作流",
  "entry_node": "compact_context",
  "recursion_limit": 24,
  "channels": {
    "canonical_history": { "type": "reducer", "reducer": "append_history", "schema_version": 1 },
    "working_context": { "type": "last_value", "schema_version": 1 },
    "audit_items": { "type": "reducer", "reducer": "append_list", "schema_version": 1 },
    "risk_level": { "type": "last_value", "schema_version": 1 }
  },
  "nodes": [
    {
      "id": "compact_context",
      "type": "context_compact_node",
      "label": "上下文压缩",
      "config": { "trigger_ratio": 0.75, "target_ratio": 0.5 },
      "policy": {}
    }
  ],
  "edges": [
    { "id": "e1", "from": "compact_context", "to": "analyze", "kind": "STATIC" }
  ],
  "policy": {
    "allowed_tools": ["mcp:enterprise_payroll:*"],
    "budgets": { "max_supersteps": 24, "max_tokens": 120000, "max_fan_out": 5 }
  },
  "ui_layout": {
    "nodes": { "compact_context": { "x": 120, "y": 80 } },
    "viewport": { "x": 0, "y": 0, "zoom": 1.0 }
  }
}
```

**受支持的 Channel 声明类型与内置 Reducer 注册表**：
- `last_value`：映射 `LastValueChannel`
- `reducer`：映射 `ReducerChannel`，`reducer` 取值限于受控注册表（`append_history`、`append_list`、`merge_map`、`sum_usage`、`set_union`）
- `ephemeral`：映射 `EphemeralChannel`（支持 `mode: single | list`）
- `barrier`：映射 `BarrierChannel`（必填 `wait_for: string[]`）

### 3.2 安全表达式引擎（CEL Java）

在 [backend/pom.xml](../backend/pom.xml) 中引入 Google 官方 `dev.cel:cel`（CEL Java），封装 `CelExpressionEngine`：
- **安全边界**：关闭反射、文件、网络与自定义宏扩展；设置最大 AST 深度（32）与单次求值成本上限（cost limit = 10,000），禁止循环与无界正则。
- **标准变量绑定**：
  - `state`：`Map<String, Object>`，当前超步各 Channel 的只读快照
  - `input`：`Map<String, Object>`，当前任务 `Send` 载荷或 Run 触发入参
  - `meta`：`Map<String, Object>`，包含 `thread_id`、`run_id`、`superstep`、`checkpoint_ns`、`initiator_id`、`initiator_roles`
- **使用场景**：
  1. `branch_router_node` 的 `cases[].expr`（编译期强校验返回类型为 `bool`）
  2. `subgraph_node` 的 `fan_out_expr`（校验返回类型为 `list<map<string, dyn>>`）与 `input_mapping` / `output_mapping`
  3. `CapabilityPolicy.approvalOverrides` 中的参数条件表达式

### 3.3 双轨统一编译器（`DeclarativeGraphCompiler`）

`DeclarativeGraphCompiler` 将 `GraphSpec` 编译为不可变 `CompiledGraph`，底层复用 [StateGraphCompiler.java](../backend/src/main/java/com/athena/graph/dsl/StateGraphCompiler.java) 的图拓扑与无环校验，并扩展声明式静态诊断：

| 校验阶段 | 检查项 | 诊断定位字段 |
| :--- | :--- | :--- |
| 1. 结构与 Schema | JSON Schema v1 合规、节点 ID 合法（禁含 `\|`、`:`、`__START__`、`__END__`）、无重复节点/边 ID | `json_pointer` |
| 2. 拓扑与可达性 | 入口节点存在、静态/条件边目标存在、无不可达死节点、存在环路时校验 `recursion_limit` 上限 | `node_id` / `edge_id` |
| 3. 路由与表达式 | `branch_router_node` 必须声明 `default_target`；CEL 表达式语法与静态类型校验（`bool` / `list` / `map`） | `node_id` / `field` |
| 4. Channel 读写一致性 | 校验节点声明的 `output_channel` / `input_channels` 在 `channels` 表中存在；检测静态并行的两节点同时写入同一 `last_value` Channel | `node_id` / `channel` |
| 5. 外部引用存在性 | 校验 `model_profile_id`、`prompt_version_id`、`allowed_tools` 模式、`graph_slug` / `graph_version_id` 存在且已发布；跨图引用递归检测子图循环依赖 | `node_id` / `ref_id` |
| 6. 策略与安全边界 | 校验节点级 `CapabilityPolicy` 预算不超过图级上限；`human_task_node` 的 `editable_schema` 禁止包含身份绑定保留字段 | `node_id` / `field` |

编译结果返回 `CompileResult(boolean valid, CompiledGraph compiledGraph, String irSha256, List<GraphDiagnostic> diagnostics)`。其中 `GraphDiagnostic` 包含 `severity`（`ERROR` / `WARNING`）、`code`、`message`、`nodeId`、`edgeId`、`jsonPointer`，供前端画布直接在对应节点与表单项标红。

### 3.4 8 类标准节点目录与运行时解耦

新建 `com.athena.graph.nodes` 包，定义 `DeclarativeNodeFactory` 接口与 8 类标准节点实现，全部通过 `NodeContext` 注入的 `NodeExecutionServices` 访问平台能力：

| 节点 `type` | 核心配置项 | 执行语义与返回原语 |
| :--- | :--- | :--- |
| `llm_node` | `model_profile_id`、`prompt_version_id`、`system_prompt_inline`、`output_channel`、`output_schema`、`tool_policy`、`stream_enabled` | 投影 `working_context` 或构造模板提示词，调用 `LlmClient` 流式输出（发射 `messages` 帧），产生文本或 `tool_calls` 写入目标 Channel，返回 `StateUpdate`。 |
| `tool_router_node` / `tool_exec_node` | `input_channel`、`output_channel`、`allowed_tools`、`max_parallelism`、`retry_policy` | `tool_router_node` 将待调用工具列表展开为 `SendBatch` 扇出至 `tool_exec_node`；`tool_exec_node` 经由 `ToolInterceptorChain`（策略交集、身份绑定、审批中断、幂等账本、熔断、Artifact 卸载）执行，返回 `StateUpdate` 或 `InterruptSignal`。 |
| `subgraph_node` | `graph_slug`、`graph_version_id`（发布时锁定）、`fan_out_expr`、`input_mapping`、`output_mapping`、`output_channel` | 单实例模式编译为 `SubgraphNodeDefinition`；配置 `fan_out_expr` 时先求值列表，通过 `SendBatch` 为每个元素派生独立 `checkpoint_ns` 并发子图任务，子图结果经 `output_mapping` 归约至父图 `output_channel`。 |
| `human_task_node` | `interrupt_type`、`title_expr`、`payload_mapping`、`editable_schema`、`routing_policy`、`timeout_seconds`、`on_reject_target`、`output_channel` | 首次进入时返回 `InterruptSignal` 创建 `InterruptTicket` 并挂起；审批恢复后读取 `NodeContext.resumeDecision()`：通过/改参通过则写入 `output_channel` 返回 `StateUpdate`，驳回且配置 `on_reject_target` 时返回 `Command(goto = on_reject_target)`。 |
| `context_compact_node` | `trigger_ratio`、`target_ratio`、`preserve_recent_turns`、`summarizer_model_profile_id` | 调用现有 `ContextCompactionNode` 执行 `micro -> auto -> fallback` 压缩，输出新 `working_context` 与压缩指标，发射 `trace` 事件 `compaction_applied`。 |
| `store_io_node` | `operation`（`get`/`put`/`delete`/`search`）、`namespace_template`、`key_expr`、`query_expr`、`value_expr`、`top_k`、`output_channel` | 通过 `NodeContext.store()` 读写 `GraphStore`，自动附带当前发起用户 `StoreAccessContext` RBAC 过滤，将查询结果写入 `output_channel`。 |
| `branch_router_node` | `cases[{id, label, expr, target}]`、`default_target` | 按序使用 `CelExpressionEngine` 求值 `cases`，命中首个为 `true` 的分支返回 `Command(goto = target)`，均未命中则跳转 `default_target`；发射 `trace` 事件 `route_evaluated` 记录命中条件与目标。 |
| `sandbox_script_node` | `runtime`（`python`/`node`）、`script_inline`、`input_mapping`、`output_channel`、`timeout_seconds`、`memory_limit_mb` | 通过现有沙盒网关执行受限脚本，标准输出 JSON 解析后写入 `output_channel`，大输出自动转存 `graph_artifacts`。 |

**运行时统一解析（替换 `AthenaGraphRunRuntimeFactory` 硬编码逻辑）**：
1. 引入 `GraphVersionResolver`：
   - 查 Caffeine 缓存（key = `graphVersionId`，仅缓存 `PUBLISHED` 或 `ARCHIVED` 不可变版本，上限 512 项）。
   - 未命中时查询 `graph_versions`：
     - `GraphKind.CODE`：从 `CodeGraphProvider` 注册表按 `graphVersionId` 获取 `CompiledGraph`。
     - `GraphKind.DECLARATIVE`：调用 `DeclarativeGraphCompiler.compile(entity.getSpec())` 生成 `CompiledGraph` 并校验 `irSha256` 一致性。
2. 保留 `Run` 启动时的 `GraphRunRuntimeFactory.resolve(run, runtimeOptions)` 接口，内部改为调用 `GraphVersionResolver.resolve(run.getGraphVersionId())` 并装配 `NodeExecutionServices`（绑定当前 Run 的 `ModelProfileService`、`LlmClient`、`ToolExecutionBridge`、`GraphArtifactStore`、`GraphStore`、沙盒网关与 `SubgraphResolver`）。
3. `ThreadBranchController` 与 `RunService` 支持在发起 Run 时指定目标 `graph_version_id`（默认回退至会话绑定图或平台默认主对话图），使 Studio 试运行与业务入口复用同一套 `GraphRunScheduler` 调度与租约容错机制。

### 3.5 多模式 SSE `trace` 流升级

1. **新增统一流端点**：在 `com.athena.graph.controller` 新增 `GraphRunStreamController`，暴露 `GET /api/v1/runs/{run_id}/stream?modes=messages,updates,custom,trace&after_cursor=...`（支持 `Last-Event-ID` 断点续传）。
   - 权限校验：普通用户仅可订阅 `run.ownerId == currentUser.id` 的 Run 且禁止包含 `trace`；`SuperAdmin` 可订阅任意 Run 且允许开启 `trace`。
   - 原 `/api/v1/sessions/{session_id}/runs/{run_id}/stream` 保持兼容，内部直接委托同一 `RunStreamService` 流读取实现。
2. **补齐全量 `trace` 事件帧**（所有持久化相关事件均通过 `TransactionSynchronizationManager.registerSynchronization(afterCommit)` 发射）：

| `mode` | `event` | 关键 `payload` 字段 |
| :--- | :--- | :--- |
| `trace` | `superstep_started` | `superstep`、`planned_tasks[{task_id, node_id, checkpoint_ns}]` |
| `trace` | `node_started` | `task_id`、`node_type`、`input_channel_versions` |
| `trace` | `node_completed` | `task_id`、`duration_ms`、`ttft_ms`、`usage`、`written_channels` |
| `trace` | `node_failed` | `task_id`、`duration_ms`、`error_code`、`retryable` |
| `trace` | `route_evaluated` | `matched_case_id`、`expr`、`target_node` |
| `trace` | `compaction_applied` | `stage`（`micro`/`auto`/`fallback`）、`tokens_before`、`tokens_after`、`episode_id` |
| `trace` | `subgraph_entered` / `subgraph_exited` | `child_checkpoint_ns`、`child_graph_version_id`、`status`、`duration_ms` |
| `trace` | `checkpoint_saved` | `checkpoint_id`、`parent_checkpoint_id`、`changed_channels`、`channel_versions` |
| `trace` | `interrupt_raised` | `ticket_ids`、`interrupt_types`、`assigned_roles` |
| `trace` | `lease_switched` | `previous_epoch`、`execution_epoch`、`worker_id` |
| `trace` | `run_terminal` | `status`、`head_checkpoint_id`、`total_duration_ms`、`total_usage` |

### 3.6 Studio 调试、Diff 与 Time-Travel 服务

新建 `com.athena.graph.studio.StudioDebugService`：
1. **Checkpoint 分支树查询**：按 `thread_id` 或 `run_id` 查询全量 `checkpoints`（含嵌套 `checkpoint_ns`），返回 DAG 节点列表（`checkpoint_id`、`parent_checkpoint_id`、`checkpoint_ns`、`run_id`、`branch_id`、`superstep`、`graph_version_id`、`changed_channels`、`created_at`）以及对应的 `run_step_metrics` 耗时与 Token 统计。
2. **懒加载 State Diff**：`GET /api/v1/admin/studio/checkpoints/{checkpoint_id}/diff?checkpoint_ns=...&compare_to=...`
   - 默认与 `parent_checkpoint_id` 对比，支持任意指定 `compare_to`（用于双分支横向对比）。
   - 先比对两份 `channel_versions_json`，版本号相同的 Channel 直接标记为 `UNCHANGED` 不读 `checkpoint_blobs`；仅解码版本号变化的 Channel，生成结构化字段级 Diff（`ADDED` / `REMOVED` / `MODIFIED` + `before` / `after` 裁剪预览）。
   - 若字段包含 `ArtifactRef`，仅返回元数据与 `artifact_id`，前端点击展开时通过 `GET /api/v1/admin/studio/artifacts/{artifact_id}` 按需加载正文。
3. **状态注入分叉重跑**：`POST /api/v1/admin/studio/threads/{thread_id}/fork`
   - 底层直接调用阶段 3 已落地的 [TimeTravelService.java](../backend/src/main/java/com/athena/graph/timetravel/TimeTravelService.java) `forkAndResume(...)`，支持 `target_checkpoint_id`、`checkpoint_ns`、`state_patch`、`override_model_profile_id`、`override_prompt_version_id`、`override_graph_version_id`、`resume_immediately = true`。
   - 放开 `checkpoint_ns` 支持，允许对子图内部某一 Superstep 注入状态并派生调试分支。

---

## 4. 数据库变更设计（`V27__stage4_declarative_graphs_and_studio.sql`）

现有 `graph_definitions` 与 `graph_versions` 已在 V23 建立，阶段 4 补充 Studio 编排、诊断与调试查询所需列及索引：

```sql
ALTER TABLE graph_definitions
    ADD COLUMN IF NOT EXISTS description TEXT NOT NULL DEFAULT '',
    ADD COLUMN IF NOT EXISTS archived_at TIMESTAMPTZ NULL;

ALTER TABLE graph_versions
    ADD COLUMN IF NOT EXISTS change_summary TEXT NOT NULL DEFAULT '',
    ADD COLUMN IF NOT EXISTS ui_layout_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    ADD COLUMN IF NOT EXISTS diagnostics_json JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN IF NOT EXISTS updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW();

CREATE INDEX IF NOT EXISTS idx_graph_versions_graph_status
    ON graph_versions (graph_id, status, version_no DESC);

CREATE INDEX IF NOT EXISTS idx_checkpoints_thread_ns_step
    ON checkpoints (thread_id, checkpoint_ns, superstep ASC);

CREATE INDEX IF NOT EXISTS idx_run_step_metrics_run_ns_step
    ON run_step_metrics (run_id, checkpoint_ns, superstep ASC);
```

---

## 5. REST API 契约清单

所有 `/api/v1/admin/studio/**` 接口均校验 `UserRole.SUPER_ADMIN`。

| 方法与路径 | 用途 |
| :--- | :--- |
| `GET /api/v1/admin/studio/catalog` | 返回 8 类标准节点 Schema 定义、内置 Reducer 列表、可用模型 Profile、System Prompt 版本、可用工具列表与已发布子图列表 |
| `GET /api/v1/admin/studio/graphs` | 分页查询图定义列表（含 `CODE` 与 `DECLARATIVE`，返回当前 `active_version` 与草稿状态） |
| `POST /api/v1/admin/studio/graphs` | 创建新声明式图定义及首个 `DRAFT` 版本 |
| `GET /api/v1/admin/studio/graphs/{graph_id}` | 获取图定义详情、全量版本列表及指定版本的 `spec_json`、`ui_layout_json`、`diagnostics_json` |
| `PUT /api/v1/admin/studio/graphs/{graph_id}/draft` | 保存草稿 `spec_json` 与 `ui_layout_json`，同步返回实时静态编译诊断 |
| `POST /api/v1/admin/studio/graphs/{graph_id}/validate` | 无副作用 dry-run 编译校验，返回精确到节点/边/字段的 `GraphDiagnostic[]` |
| `POST /api/v1/admin/studio/graphs/{graph_id}/publish` | 校验通过后锁定依赖子图版本号，生成不可变 `PUBLISHED` 版本与 `ir_sha256`，更新 `active_version_id` |
| `POST /api/v1/admin/studio/graphs/{graph_id}/versions/{version_id}/activate` | 将历史已发布版本重新设为 `active_version_id`（版本回滚） |
| `POST /api/v1/admin/studio/graphs/{graph_id}/test-run` | 在隔离测试 Thread 上基于指定已发布版本发起试运行，返回 `thread_id`、`branch_id`、`run_id` |
| `GET /api/v1/admin/studio/runs` | 按 `graph_id` / `graph_version_id` / `status` / `thread_id` 检索运行记录 |
| `GET /api/v1/admin/studio/runs/{run_id}/trace-snapshot` | 返回该 Run 关联的 `GraphSpec` 拓扑、全部 `checkpoints`（含子图 `checkpoint_ns`）及 `run_step_metrics` 瀑布图数据 |
| `GET /api/v1/admin/studio/checkpoints/{checkpoint_id}/diff` | 懒加载 Checkpoint 与父节点或指定 `compare_to` 节点的 Channel State Diff |
| `GET /api/v1/admin/studio/artifacts/{artifact_id}` | 按需读取被卸载的大载荷 Artifact 原文 |
| `POST /api/v1/admin/studio/threads/{thread_id}/fork` | 注入 `state_patch` / 模型或版本覆盖并分叉重跑 |
| `GET /api/v1/runs/{run_id}/stream?modes=...` | 统一多模式 SSE 流（`SuperAdmin` 支持 `trace`） |

---

## 6. Graph Studio 前端实施方案（`/admin/studio`）

### 6.1 依赖与目录结构

在 [frontend/package.json](../frontend/package.json) 新增：
- `@xyflow/react`（React Flow v12，用于交互式 DAG 画布、自定义节点、小地图与缩放控制）
- `@dagrejs/dagre`（自动分层布局，用于无坐标草稿或 `CODE` 导出图的首次排版）

在 `frontend/src/features/studio/` 下按职责拆分模块：
- `api.ts` / `hooks.ts` / `types.ts`：Studio REST API 与 React Query Hooks、`useRunTraceStream` 多模式 SSE 订阅 Hook（基于现有 `eventsource-parser`）
- `StudioListPage.tsx`：图定义列表、新建图弹窗（支持空白画布或从内置拓扑模板初始化）
- `StudioWorkspacePage.tsx`：单图工作台壳层，提供顶部模式切换（`编排与发布` / `实时调试` / `Time-Travel`）、版本选择器、校验状态徽章、发布按钮与试运行抽屉
- `editor/`：
  - `GraphCanvas.tsx`：React Flow 画布，支持 8 类标准节点自定义渲染、拖放连线、校验错误角标高亮与一键自动布局
  - `NodePalette.tsx`：左侧标准节点目录面板
  - `NodeInspector.tsx`：右侧选中节点/边配置表单（表单修改实时回写 `GraphSpec`，含 CEL 路由条件列表与 `CapabilityPolicy` 编辑器）
  - `JsonSpecEditor.tsx`：与画布双向同步的受控 JSON 源码视图（切回画布时自动反解析并高亮语法/Schema 错误）
  - `DiagnosticsDrawer.tsx`：底部静态编译诊断列表，点击条目自动聚焦并高亮画布对应节点
- `debugger/`：
  - `LiveTopologyView.tsx`：订阅 `modes=trace,updates,messages,custom`，按 `node_id` 实时切换节点状态色（`PENDING` / `RUNNING` / `SUCCEEDED` / `INTERRUPTED` / `FAILED`）；点击 `subgraph_node` 可展开或面包屑下钻进入子图 `checkpoint_ns` 画布
  - `SuperstepTimeline.tsx`：按 `superstep` 与 `checkpoint_ns` 缩进展示多层时间轴瀑布图（耗时条、TTFT、Token 消耗、压缩事件标记与租约切换标记）
  - `ChannelStateInspector.tsx`：展示选中 Checkpoint 的各 Channel 版本与值，大载荷 `ArtifactRef` 折叠展示并支持按需展开
- `timetravel/`：
  - `CheckpointTreePanel.tsx`：展示当前 Thread 的 Checkpoint 分支 DAG，标识活跃分支与 `EVAL` / 调试分支
  - `StateDiffViewer.tsx`：调用 `/checkpoints/{id}/diff` 展示结构化 Channel Diff
  - `ForkInjectModal.tsx`：在选中历史 Checkpoint 上编辑可修改 Channel JSON、切换模型或 `GraphVersion`，提交分叉重跑
  - `BranchCompareSplitView.tsx`：分屏对比两条分支的 Superstep 轨迹、工具调用审计与最终输出差异

路由接入：在 [AppRoutes.tsx](../frontend/src/app/AppRoutes.tsx) 的 `SuperAdminRoute` 下注册 `/admin/studio` 与 `/admin/studio/:graphId`，并在 `AppShell` 管理员侧栏增加「Graph Studio」入口。

---

## 7. 实施步骤与验证方案

### 7.1 推荐执行顺序

1. **数据库与依赖准备**：新增 `V27__stage4_declarative_graphs_and_studio.sql`；后端引入 `dev.cel:cel`，前端安装 `@xyflow/react` 与 `@dagrejs/dagre`。
2. **声明式 Schema、CEL 引擎与编译器**：落地 `GraphSpec`、`CelExpressionEngine`、`DeclarativeGraphCompiler` 与全量静态诊断；补充 `CompiledGraph` 描述符并导出内置 `CODE` 图快照。
3. **运行时解耦与 8 类标准节点**：落地 `GraphVersionResolver`、`NodeExecutionServices` 与 8 类标准节点执行器，替换 `AthenaGraphRunRuntimeFactory` 硬编码构建逻辑，验证 `subgraph_node` 并发扇出与跨层级 `interrupt()` 冒泡。
4. **多模式 `trace` 流与 Studio 后端 API**：补齐 `DefaultPregelRunner` 全量 `afterCommit` `trace` 帧；落地 `/api/v1/runs/{run_id}/stream`、`AdminStudioGraphController` 与 `AdminStudioDebugController`。
5. **Graph Studio 前端三视图**：依次交付编排发布视图（画布/JSON 双向同步 + 诊断）、实时调试视图（SSE 高亮 + 子图下钻 + 瀑布图）与 Time-Travel 调试器（State Diff + 注入分叉 + 双分支对比）。
6. **集成测试与端到端验收**：执行后端集成测试、静态检查（Checkstyle / ArchUnit / TypeScript / ESLint）与 Playwright E2E 测试。

### 7.2 集成测试与 E2E 验收用例（禁用 Mock）

1. **后端编译与执行集成测试**（真实 PostgreSQL + Redis + 沙盒/MCP）：
   - 静态校验用例：覆盖不可达节点、缺失 `default_target`、CEL 返回非 `bool`、并行写同一 `last_value` Channel、循环子图引用、跨图引用未发布版本、`editable_schema` 包含身份绑定字段，断言全部返回精确 `node_id` 与错误码。
   - 运行时全链路用例：通过 API 创建并发布一条包含 `context_compact_node -> branch_router_node -> subgraph_node(fan_out_expr 2路并发) -> human_task_node(跨角色审批) -> sandbox_script_node` 的声明式工作流；触发 `test-run`，验证子图在独立 `checkpoint_ns` 并发落盘、`human_task_node` 挂起并生成跨角色 `InterruptTicket`、审批改参恢复后完成收口。
   - `trace` 流与权限用例：验证普通用户订阅 `modes=trace` 返回 `403`；`SuperAdmin` 通过 `/api/v1/runs/{run_id}/stream?modes=trace,updates` 收到完整有序的 `superstep_started`、`route_evaluated`、`subgraph_entered`、`checkpoint_saved`、`run_terminal` 帧且 `Last-Event-ID` 断线续传无遗漏。
   - Time-Travel 调试用例：调用 `/checkpoints/{id}/diff` 验证未变更 Channel 不触发无效差异；调用 `/admin/studio/threads/{thread_id}/fork` 向历史 Checkpoint 注入修改后的 `risk_level` 状态并重跑，验证新分支走入另一条件路由且原分支 Checkpoint 保持不变。
2. **前端 Playwright E2E 验收**：
   - 使用 `SuperAdmin` 登录进入 `/admin/studio`，在画布编排包含条件路由、并发子图与跨角色人工节点的工作流，验证故意制造路由配置错误时画布节点标红与诊断面板定位，修正后发布成功。
   - 点击「试运行」进入实时调试视图，验证活跃节点实时高亮、点击并发子图节点可展开嵌套 `checkpoint_ns` 视图，时间轴瀑布图与 Channel State 检查器数据完整。
   - 审批人账号在 `/approvals` 完成审批后，回到 Studio 确认运行完成；随后切至 Time-Travel 视图选中路由前 Checkpoint，修改状态字段并触发分叉重跑，在分屏对比视图中验证两条分支的路由差异与 State Diff。

---

## 8. 前提条件与工程风险

1. **前置依赖**：阶段 4 依赖阶段 1~3 已落地的 `DefaultPregelRunner`、分层 `checkpoint_ns`、`InterruptTicket` 跨角色审批闭环与 `TimeTravelService` 处于稳定通过状态。
2. **表达式引擎版本兼容**：`dev.cel:cel` 需选用兼容 Java 25 的最新稳定版本，且发布编译期需对自定义函数签名进行集中注册，避免运行时因类型装箱差异抛出求值异常。
3. **声明式图与版本锁定**：`subgraph_node` 在草稿态允许按 `graph_slug` 引用最新草稿或发布版，但在点击「发布」时必须固化为具体 `graph_version_id`，确保历史 Checkpoint 在子图后续升级后仍可确定性恢复与回放。
4. **高频 `trace` 事件写放大**：单个复杂工作流在开启全量 `trace` 时会产生较多 Redis Stream 条目；`checkpoint_saved` 帧仅携带 `checkpoint_id` 与变更 Channel 名称列表，具体 State Diff 一律由前端按需调用 REST 接口懒加载，避免大载荷进入 SSE 通道。
5. **前后端 Schema 一致性**：`GraphSpec` 的节点目录与校验规则以服务端为唯一事实源，前端表单组件通过 `/api/v1/admin/studio/catalog` 驱动渲染并配合 `npm run generate:api` 同步 OpenAPI 类型，避免前后端手工维护两套 Schema 导致漂移。
