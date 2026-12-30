# Athena Graph Engine 架构设计文档

## 1. 背景、设计目标与总体架构

### 1.1 背景与设计目标

Athena 当前的 Run 执行链路由 [RunWorkerScheduler.java](../backend/src/main/java/com/athena/run/worker/RunWorkerScheduler.java) 抢占 PostgreSQL 队列任务，交由 [RunExecutor.java](../backend/src/main/java/com/athena/run/worker/RunExecutor.java) 驱动过程式 ReAct 循环，并通过 [ToolRoundCoordinator.java](../backend/src/main/java/com/athena/run/worker/ToolRoundCoordinator.java) 与 [SubagentRunCoordinator.java](../backend/src/main/java/com/athena/run/worker/SubagentRunCoordinator.java) 协调工具执行、挂起恢复与子智能体异步委派。

Athena Graph Engine 旨在构建一套基于 Java 25 的自研 Pregel/Superstep 图编排内核，在不引入外部 LangGraph 运行时依赖的前提下，完整落地 Checkpointer、Superstep、Subgraph、Interrupt 与 GraphStore 概念模型。核心设计决策如下：

1. **技术形态**：Java 25 内核自研，基于 Pregel/Superstep、Checkpointer 与 Interrupt 语义，复用现有 Spring Boot 基础设施、多厂商 LLM 网关、MCP/沙盒执行器与事务机制。
2. **双轨编排**：同时提供 Java 25 强类型 Graph DSL 与版本化声明式 JSON 图定义，统一编译为不可变运行时中间表示 `CompiledGraph`。
3. **统一树形 Subgraph**：所有子智能体与子工作流统一作为可嵌套 `CompiledGraph` 运行于虚拟线程中，依托分层 `checkpoint_ns` 独立落盘，原生支持 `Send` 动态扇出、`Command(goto)` 平级移交与跨层级 `interrupt()` 冒泡。
4. **Session 级 Thread 与 CQRS**：每个会话对应一个长生命周期 `Thread`；PostgreSQL Checkpointer 保存完整 Superstep 状态树作为执行事实源，事务内同步更新面向检索与统计的读模型表。
5. **跨角色可编辑中断与全场景时间旅行**：统一 `interrupt()` 支持审批改参、结构化表单、计划修订与跨角色审批路由；面向终端用户开放会话分支重跑，面向管理员与评测系统开放任意 Superstep 状态修改与分叉回放。
6. **双视图 State 与跨线程 `GraphStore`**：区分轻量规范历史（大载荷存不可变 Artifact 表）与版本化工作上下文视图（随分支隔离），压缩逻辑内化为图内可插拔节点；跨会话记忆与共享知识收敛为统一 `GraphStore`。
7. **Run 级连续推进与基础设施下沉**：单个 Worker 通过租约连续推进一次 Run 的多个 Superstep；并行分支完成即增量写入 `checkpoint_writes`；租约心跳、Fencing 条件写与取消传播通过 JDK 25 `ScopedValue` 下沉至内核层。
8. **节点/子图级声明式能力策略**：取消 [MainAgentToolPolicy.java](../backend/src/main/java/com/athena/tool/runtime/MainAgentToolPolicy.java) 中的硬编码二分法，采用分层 `CapabilityPolicy` 交集计算与统一拦截器洋葱管线。
9. **全栈一体化交付**：升级多模式 SSE 协议（`messages`/`updates`/`custom`/`trace`），建设会话分支交互视图、跨角色审批待办中心（`/approvals`）、Graph Studio（`/admin/studio`）以及基于 Checkpoint 的 Eval 评测闭环。

### 1.2 总体分层架构

```mermaid
flowchart TB
    subgraph Authoring["1. 编排定义与双轨编译层"]
        JavaDsl["Java 25 强类型 Graph DSL"]
        JsonSpec["版本化声明式 JSON 图定义"]
        Compiler["GraphCompiler (Schema/类型/环路与策略校验 -> 不可变 IR)"]
        JavaDsl --> Compiler
        JsonSpec --> Compiler
    end

    subgraph Runtime["2. Java 25 Pregel 运行时内核"]
        Compiled["CompiledGraph (统一可执行 IR)"]
        Pregel["PregelRunner (BSP Superstep 循环 / 分层 checkpoint_ns)"]
        VThread["虚拟线程并发调度器 (Send 扇出 / Subgraph 嵌套)"]
        Middleware["Node 与 Tool 拦截器管线 (CapabilityPolicy / RBAC / 身份绑定 / 审批中断 / 熔断)"]
        Compiled --> Pregel
        Pregel --> VThread
        VThread --> Middleware
    end

    subgraph Infra["3. 基础设施与持久化执行层"]
        Scheduler["RunScheduler (PG SKIP LOCKED / 租约心跳 / execution_epoch)"]
        Scope["ScopedValue 作用域 (Lease / CancelToken / IdempotencyScope / StreamSink)"]
        Checkpointer["PostgreSQL Checkpointer (checkpoints + checkpoint_writes + blobs)"]
        Projector["事务内 CQRS 读模型投影器 (消息 / 工具审计 / 审批票据 / 用量)"]
        Store["GraphStore (跨线程 Namespace KV + Qdrant 语义检索)"]
        Scheduler --> Scope
        Scope --> Pregel
        Pregel --> Checkpointer
        Checkpointer --> Projector
        Middleware --> Store
    end

    subgraph Product["4. 流式通道与产品工作台"]
        Stream["多模式 SSE 网关 (Redis Streams + Pub/Sub: messages/updates/custom/trace)"]
        ChatUi["会话分支交互视图 (对话 + 计划审阅 + 分支切换)"]
        InboxUi["跨角色审批待办中心 (审批 / 改参 / 路由转派)"]
        StudioUi["Graph Studio (画布编排 / 实时节点高亮 / State Diff / Time-Travel)"]
        EvalEngine["Eval 评测引擎 (Checkpoint 分叉回放 / A-B 对比 / 节点断言)"]
        Scope --> Stream
        Stream --> ChatUi
        Stream --> StudioUi
        Projector --> InboxUi
        Checkpointer --> EvalEngine
    end

    Compiler --> Compiled
```

### 1.3 核心领域概念

| 概念 | 职责与语义 |
| :--- | :--- |
| `GraphDefinition` / `GraphVersion` | 图定义的逻辑标识与不可变发布版本，同时涵盖代码注册图与管理后台声明式编排图。 |
| `CompiledGraph` | 双轨编译产物（不可变运行时 IR），包含节点表、Channel 拓扑、边与路由规则及默认 `CapabilityPolicy`。 |
| `Thread` | 对应单个会话（Session）的长生命周期执行线，维护当前活跃的 `ThreadBranch` 指针。 |
| `ThreadBranch` | 会话内的独立分支指针，记录分叉基点 `base_checkpoint_id` 与最新头节点 `head_checkpoint_id`。 |
| `Run` | 在指定 `ThreadBranch` 与基准 `base_checkpoint_id` 上发起的一次执行实例（用户输入、中断恢复、分叉重跑或评测回放），终结后产出 `head_checkpoint_id`。 |
| `Superstep` | Pregel 同步超步。单超步包含三个阶段：规划活跃节点、并发执行并增量写入 `checkpoint_writes`、执行 Channel Reducer 归约并原子提交新 `Checkpoint`。 |
| `Checkpoint` | 单个 Superstep 结束时的不可变状态快照，由 `(thread_id, checkpoint_ns, checkpoint_id)` 唯一标识，通过 `parent_checkpoint_id` 构成有向无环分支树（DAG）。 |
| `InterruptTicket` | 跨角色人工中断票据，记录中断载荷、可编辑字段掩码、目标审批人/角色路由规则与审批生命周期状态。 |
| `GraphStore` | 跨 Thread 持久化命名空间存储，提供结构化 KV 与 Qdrant 向量/BM25 混合检索，统一承载长期记忆、项目指令与组织共享知识。 |

---

## 2. Java 25 Pregel 图编排内核设计

### 2.1 状态通道（Channel）与归约模型

内核采用显式 Channel 注册表管理图状态，使代码 DSL 与声明式 JSON 图共享同一套类型、归约与序列化体系。

| Channel 类型 | 写入语义 | 并发行为 | 典型用途 |
| :--- | :--- | :--- | :--- |
| `LastValueChannel<T>` | 单超步内至多接收一次写入 | 并发多写直接抛出 `InvalidConcurrentUpdateException` | 当前执行计划、活跃智能体标识、当前模型配置 |
| `ReducerChannel<T, D>` | 按结合律函数 `(current, delta) -> next` 归约 | 允许并行 `Send` 分支与多工具同时写入 | `canonical_history`、`artifact_refs`、`usage_accumulator` |
| `EphemeralChannel<T>` | 仅在相邻两个 Superstep 之间传递瞬态值 | 可配置单写或列表归约；写入新 Checkpoint 后自动清空 | 当前轮次 `LlmToolCalls`、单步路由指令 |
| `BarrierChannel` | 等待声明的全部前置分支写入完成后就绪 | 跟踪到达集合，齐备后触发下游汇聚节点 | 多路子图结果汇总、并行审查门控 |

```java
package com.athena.graph.core;

import java.util.List;

public sealed interface Channel<T, D>
        permits LastValueChannel, ReducerChannel, EphemeralChannel, BarrierChannel {

    String name();

    int schemaVersion();

    Class<T> stateType();

    T initialValue();

    T apply(T current, List<D> deltas);

    default boolean isEphemeral() {
        return false;
    }
}

public interface StateCodec<T> {
    String codecId();

    int schemaVersion();

    byte[] encode(T value);

    T decode(byte[] bytes, int sourceSchemaVersion);
}
```

### 2.2 节点输出原语与控制流

每个节点（`NodeAction`）接收只读状态视图与运行上下文，返回受限密封类型 `NodeOutcome`。

```java
package com.athena.graph.core;

import java.util.List;
import java.util.Map;

public sealed interface NodeOutcome
        permits StateUpdate, Command, SendBatch, InterruptSignal {
}

public record StateUpdate(Map<String, Object> writes) implements NodeOutcome {
}

public enum GraphScope {
    CURRENT,
    PARENT
}

public record Command(
        Map<String, Object> update,
        String gotoTarget,
        GraphScope scope) implements NodeOutcome {
}

public record Send(String targetNode, Map<String, Object> payload) {
}

public record SendBatch(List<Send> sends, Map<String, Object> update) implements NodeOutcome {
}

public record InterruptSpec(
        String interruptId,
        InterruptType type,
        Map<String, Object> payload,
        Map<String, Object> editableSchema,
        RoutingPolicy routingPolicy) {
}

public record InterruptSignal(
        List<InterruptSpec> specs,
        Map<String, Object> partialWrites) implements NodeOutcome {
}

@FunctionalInterface
public interface NodeAction {
    NodeOutcome execute(NodeStateView state, NodeContext context);
}
```

| 原语类型 | 语义 | 典型场景 |
| :--- | :--- | :--- |
| `StateUpdate` | 向指定 Channel 写入增量，由静态边或条件边决定下一超步活跃节点 | 普通 LLM 节点、上下文压缩节点、工具执行节点 |
| `Command` | 合并状态更新与显式跳转目标；`scope = PARENT` 时支持子图直接向父图交回控制权并路由 | Swarm/Handoff 平级移交、审批驳回跳转修正节点、早停退出 |
| `SendBatch` | 动态生成 N 个 `(targetNode, payload)` 任务并在下一超步并发执行 | 多子智能体动态扇出、多路工具并发执行、多文档并行分析 |
| `InterruptSignal` | 冻结当前任务并向上层冒泡中断请求，同时提交中断前的增量写入 | 工具审批、审批改参、结构化表单提问、计划审阅、跨角色风控审核 |

### 2.3 `CompiledGraph` 与 `PregelRunner` 执行循环

```java
package com.athena.graph.core;

import java.util.List;
import java.util.Map;

public record CompiledGraph(
        String graphVersionId,
        String entryNode,
        Map<String, NodeDefinition> nodes,
        Map<String, Channel<?, ?>> channels,
        List<EdgeDefinition> edges,
        CapabilityPolicy defaultPolicy,
        int recursionLimit) {
}

public interface PregelRunner {
    RunExecutionResult execute(
            CompiledGraph graph,
            RunTrigger trigger,
            Checkpointer checkpointer,
            GraphStore store);
}
```

单次 `PregelRunner.execute` 执行循环如下：

1. 根据 `trigger.baseCheckpointId()` 与 `checkpoint_ns` 加载基准 `Checkpoint` 及已存在的 `checkpoint_writes`。
2. 若触发源为 `Command(resume = ...)`，将恢复载荷注入对应挂起任务的 `NodeContext`，优先恢复目标中断节点。
3. 进入 BSP Superstep 循环（受 `graph.recursionLimit()` 与 `CapabilityPolicy.budgets()` 约束）：
   - **规划阶段**：根据上一超步变更的 Channel、静态边、条件路由与待执行 `Send` 队列计算当前超步活跃任务列表 `List<ScheduledTask>`。无活跃任务时结束当前图执行。
   - **并发执行与增量落盘阶段**：对命中 `checkpoint_writes` 的已完成任务直接读取缓存结果；其余任务在 `StructuredTaskScope` 虚拟线程内并发执行（经过 Node 拦截器管线），每个任务完成后立即通过 `LeasedCheckpointStore` 写入 `checkpoint_writes`。
   - **归约与提交阶段**：若本超步出现 `InterruptSignal`，在宽限窗口内等待非阻塞兄弟分支完成落盘，收集全部中断规格，在同一 PostgreSQL 事务内提交中断前增量、`interrupt_tickets` 与 `runs.status = WAITING_FOR_INTERACTION` 并释放 Worker；若无中断，则按确定性任务顺序执行 Channel Reducer 归约，递增 `superstep`，在同一事务内原子提交新 `Checkpoint`、`checkpoint_blobs` 与 CQRS 读模型投影。
   - **流式通知**：事务提交后（`afterCommit`），通过 Redis Streams / Pub/Sub 推送 `updates` 与 `trace` 事件帧。

### 2.4 分层 Subgraph 与跨层级 `interrupt()` 冒泡

所有子智能体与子工作流统一作为父图内的 Subgraph 节点执行，替代 [SubagentRunCoordinator.java](../backend/src/main/java/com/athena/run/worker/SubagentRunCoordinator.java) 中的父子独立 Run 队列模型：

1. **分层命名空间（`checkpoint_ns`）**：
   - 根图命名空间为空字符串 `""`。
   - 父图节点 `dispatch_worker` 通过 `Send` 派生两个并发子图任务 `t1`、`t2` 时，各自获得独立命名空间 `dispatch_worker:t1` 与 `dispatch_worker:t2`；多层嵌套按 `parent_ns|node_id:task_id` 拼接。
   - 每个子图在其自身的 `checkpoint_ns` 下独立提交 `checkpoints` 与 `checkpoint_writes`。若 `t1` 已完成而 `t2` 执行期间发生 Worker 崩溃，恢复后 `t1` 直接从已完成记录读出结果，仅从 `t2` 最近一次 Superstep 续跑。
2. **跨层级 `interrupt()` 冒泡与精准恢复**：
   - 深层子图节点返回 `InterruptSignal` 时，子图先冻结当前自身 `Checkpoint`，再将携带完整 `checkpoint_ns`、`task_id` 与 `interrupt_id` 的中断信号冒泡至父图。
   - 同一超步内若存在并行兄弟分支，内核等待非阻塞分支在宽限窗口内落盘到 `checkpoint_writes`（并合并收集并行中断），随后原子挂起父图 Run。
   - 恢复时传入 `Command(resume = Map<interruptId, ResumeDecision>)`；内核按 `interrupt_id` 定位精确的 `checkpoint_ns` 路径，自顶向下重入挂起节点并注入恢复载荷，已完成兄弟分支直接复用 `checkpoint_writes`。

### 2.5 双轨编译架构（Java 25 DSL + 声明式 JSON）

两条编排轨道在发布与启动前均经由 `GraphCompiler` 编译为同一套不可变 `CompiledGraph`：

1. **Java 25 强类型 Graph DSL**：用于沉淀平台核心高阶拓扑（内置默认主对话图、Plan-and-Execute 图、Swarm 协作图、Actor-Critic 图、Eval 评测图），提供编译期 State/Channel 类型校验。
2. **版本化声明式 JSON 图定义**：面向管理后台与业务团队，采用受限且可静态验证的标准化节点目录：

| 节点类型（`type`） | 核心职责 | 关键配置项 |
| :--- | :--- | :--- |
| `llm_node` | 调用多厂商 LLM 网关，支持流式输出与结构化 Schema | `model_profile_id`、`prompt_version_id`、`output_schema`、`tool_policy`、`stream_enabled` |
| `tool_router_node` / `tool_exec_node` | 解析工具调用并经由统一拦截器链并发执行 | `allowed_tools`、`max_parallelism`、`retry_policy` |
| `subgraph_node` | 嵌套调用已发布 `GraphVersion` 或专职智能体 | `graph_version_id`、`input_mapping`、`output_mapping`、`fan_out_expr` |
| `human_task_node` | 显式触发跨角色人工审批、表单填报或计划审阅中断 | `interrupt_type`、`routing_policy`、`editable_schema`、`timeout_action` |
| `context_compact_node` | 执行可配置水位的上下文压缩并更新工作视图 | `compression_policy_id`、`trigger_ratio`、`target_ratio` |
| `store_io_node` | 读写 `GraphStore` 长期记忆与执行混合知识检索 | `operation`（`get`/`put`/`search`）、`namespace_template`、`top_k` |
| `branch_router_node` | 基于受限安全表达式引擎（如 CEL Java）执行条件路由 | `cases[{expr, target}]`、`default_target` |
| `sandbox_script_node` | 调用 Go 沙盒网关执行受限 Python/Node 数据处理 | `runtime`、`script_ref`、`timeout_seconds`、`memory_limit_mb` |

声明式 JSON 图定义示例：

```json
{
  "schema_version": 1,
  "slug": "payroll_variance_review",
  "entry_node": "compact_context",
  "recursion_limit": 24,
  "channels": {
    "canonical_history": { "type": "reducer", "reducer": "append_history" },
    "working_context": { "type": "last_value", "schema_version": 1 },
    "audit_report": { "type": "last_value", "schema_version": 1 },
    "risk_level": { "type": "last_value", "schema_version": 1 }
  },
  "nodes": [
    { "id": "compact_context", "type": "context_compact_node", "config": { "trigger_ratio": 0.75 } },
    { "id": "analyze", "type": "subgraph_node", "config": { "graph_slug": "payroll_auditor_agent" } },
    {
      "id": "risk_router",
      "type": "branch_router_node",
      "config": {
        "cases": [
          { "expr": "state.risk_level == 'HIGH'", "target": "manager_approval" }
        ],
        "default_target": "__END__"
      }
    },
    {
      "id": "manager_approval",
      "type": "human_task_node",
      "config": {
        "interrupt_type": "TOOL_APPROVAL",
        "routing_policy": { "mode": "INITIATOR_MANAGER" },
        "timeout_seconds": 86400
      }
    }
  ],
  "edges": [
    { "from": "compact_context", "to": "analyze" },
    { "from": "analyze", "to": "risk_router" },
    { "from": "manager_approval", "to": "__END__" }
  ],
  "policy": {
    "allowed_tools": ["mcp:enterprise_payroll:*"],
    "budgets": { "max_tokens": 120000, "max_fan_out": 5 }
  }
}
```

**编译期静态校验与版本锁定**：
- `GraphCompiler` 发布 `GraphVersion` 时执行可达性分析、Channel 读写类型检查、环路 `recursion_limit` 校验、无匹配路由兜底校验、CEL 表达式语法/类型检查与引用工具存在性校验。
- 每个 `Checkpoint` 强制绑定 `graph_version_id`；挂起恢复与时间旅行重放默认沿用原 `graph_version_id`，仅在管理员显式确认兼容时执行跨版本迁移重跑。

---

## 3. 内置多智能体拓扑模式库

依托 `SendBatch`、`Command(goto)`、Subgraph 与 `InterruptSignal` 四个原语，平台原生提供四类可组合的内置拓扑模板：

| 拓扑模式 | 核心图结构 | 协作机制与适用场景 |
| :--- | :--- | :--- |
| **Supervisor + Dynamic Map-Reduce** | `supervisor -> SendBatch(specialists...) -> reducer -> supervisor` | 主控节点动态拆分任务并发派发多个专职子图（招聘分析、薪酬稽核、知识库检索），各子图在隔离 `checkpoint_ns` 内调用专属工具，由 `ReducerChannel` 汇总回主控节点整合回答。 |
| **Swarm / Handoff** | `agent_a <-> agent_b <-> agent_c`（对等节点） | 多个专业智能体共享精简对话视图，任一节点识别到跨领域诉求时返回 `Command(goto = targetAgent, update = handoffSummary)`，在同一线程内切换系统提示与工具集。 |
| **Plan-and-Execute with Editable Review** | `planner -> plan_review(interrupt) -> dispatcher(SendBatch) -> executor -> replan` | 规划节点生成结构化任务 DAG，`plan_review` 触发 `PLAN_REVIEW` 中断支持用户增删改步骤；确认后按拓扑分批并发执行，每步结束后由 `replan` 判定继续、修订计划或汇总结束。 |
| **Actor-Critic / Reflection** | `actor -> critic -> (PASS -> END \| REVISE -> actor)` | 生成节点产出草稿后交由独立审校节点（更高推理模型或确定性规则引擎）校验数据一致性、权限脱敏与引用准确性；未通过时携带结构化意见回环修订（受 `max_revisions` 约束）。 |

---

## 4. 状态模型、双视图上下文与跨线程 `GraphStore`

对现有 [RunContextAssembler.java](../backend/src/main/java/com/athena/run/worker/RunContextAssembler.java) 与双表上下文压缩机制进行图内化重构，确保多分支时间旅行时状态完全隔离且 Checkpoint 体积受控。

```mermaid
flowchart LR
    subgraph CheckpointState["Checkpoint 内版本化 Channel (按分支隔离)"]
        Canon["1. canonical_history<br/>(轻量事件索引 + artifact_ref_id)"]
        Work["2. working_context<br/>(WorkingLedger + EpisodeRefs + ActiveWindowCursor + PromptCacheAnchor)"]
        Ctrl["3. execution_state<br/>(Plan / ActiveAgent / Budgets / CircuitBreakerState)"]
    end

    BlobStore["不可变 Artifact 存储 (PG / MinIO)<br/>完整工具输出 / 长文档 / 思考原文"]
    Projector["ContextProjector (确定性投影为 LLM Messages)"]
    Compact["ContextCompactionNode (Micro -> Auto -> Fallback)"]

    Canon -.引用.-> BlobStore
    Canon --> Compact
    Work --> Compact
    Compact --> Work
    Canon --> Projector
    Work --> Projector
```

### 4.1 双视图 State Channel

1. **`canonical_history`（规范历史通道）**：
   - 以 Append-Only 列表记录精简消息与工具调用元数据。
   - 超过阈值（默认 4 KB）的工具输出原文、附件正文与长思考文本写入不可变内容寻址表 `graph_artifacts`（大对象转存 MinIO），Channel 中仅保存 `artifact_id`、摘要、字节数与 `sha256`。
   - 任意历史分支均可通过 `artifact_id` 无损读取完整原始输出，兼容 `get_tool_call_result` 与审计核查。
2. **`working_context`（工作上下文视图通道）**：
   - 将 `WorkingStateLedger`、`EpisodeRefs`、`active_window_start_seq` 与 `prompt_cache_anchor` 作为版本化 Channel 纳入 Checkpoint。
   - 分支分叉时，新分支继承分叉点时的 `WorkingLedger` 与 `EpisodeRefs` 快照，后续各自独立演进，消除多分支相互覆盖账本的问题。
   - `ContextProjector` 延续四段 Append-Only 消息布局（系统边界提示、冻结参考上下文、稳定前缀 Episode/历史、活跃轮次增量），仅在触发压缩时推进 `prompt_cache_anchor`，常规轮次保持严格前缀一致以维持 LLM Prompt Cache 命中率。
3. **`ContextCompactionNode`（图内可插拔压缩节点）**：
   - 部署于 `llm_node` 前置路径，按 Token 水位依次执行 `micro`（卸载旧轮次大工具正文为摘要引用）、`auto`（生成新不可变 Episode 并更新 `WorkingLedger`）与 `fallback`（安全裁剪）。
   - 压缩产出作为标准 `StateUpdate` 写入当前 Superstep Checkpoint，直接纳入 Trace 瀑布图与 State Diff。

### 4.2 跨线程 `GraphStore`

统一整合长期记忆、用户偏好、项目指令与共享知识检索接口：

- **寻址模型**：`(namespace: List<String>, key: String) -> StoreItem(value_json, embedding_ref, metadata, updated_at, acl)`。
  - 命名空间示例：`["org", orgId, "user", userId, "memories"]`、`["org", orgId, "project", projectId, "directives"]`、`["org", orgId, "dept", deptId, "playbooks"]`。
- **双引擎存储**：PostgreSQL 保存结构化 JSONB、版本与 RBAC 元数据；Qdrant 负责向量与 BM25 混合语义检索。
- **访问接口**：提供 `put`、`get`、`delete`、`search(namespacePrefix, query, filter, topK)`，通过 `store_io_node` 或 `NodeContext.store()` 暴露，自动附加发起用户 RBAC 命名空间过滤。

---

## 5. PostgreSQL Checkpointer、CQRS 投影与时间旅行设计

### 5.1 核心数据表 DDL 蓝图

```sql
CREATE TABLE graph_definitions (
    id                 VARCHAR(64) PRIMARY KEY,
    slug               VARCHAR(128) NOT NULL UNIQUE,
    name               VARCHAR(256) NOT NULL,
    kind               VARCHAR(24)  NOT NULL CHECK (kind IN ('CODE', 'DECLARATIVE')),
    active_version_id  VARCHAR(64)  NULL,
    created_by         VARCHAR(64)  NULL,
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at         TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE TABLE graph_versions (
    id              VARCHAR(64) PRIMARY KEY,
    graph_id        VARCHAR(64) NOT NULL REFERENCES graph_definitions(id),
    version_no      INTEGER     NOT NULL,
    spec_json       JSONB       NOT NULL,
    ir_checksum     CHAR(64)    NOT NULL,
    status          VARCHAR(24) NOT NULL CHECK (status IN ('DRAFT', 'PUBLISHED', 'ARCHIVED')),
    created_by      VARCHAR(64) NULL,
    published_at    TIMESTAMPTZ NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_graph_versions UNIQUE (graph_id, version_no)
);

CREATE TABLE threads (
    id                        VARCHAR(64) PRIMARY KEY,
    session_id                VARCHAR(64) NOT NULL UNIQUE,
    owner_id                  VARCHAR(64) NOT NULL,
    active_branch_id          VARCHAR(64) NULL,
    default_graph_version_id  VARCHAR(64) NULL REFERENCES graph_versions(id),
    created_at                TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at                TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE thread_branches (
    id                       VARCHAR(64) PRIMARY KEY,
    thread_id                VARCHAR(64) NOT NULL REFERENCES threads(id) ON DELETE CASCADE,
    name                     VARCHAR(128) NOT NULL,
    base_checkpoint_id       VARCHAR(64) NULL,
    head_checkpoint_id       VARCHAR(64) NULL,
    created_from_branch_id   VARCHAR(64) NULL REFERENCES thread_branches(id),
    status                   VARCHAR(24) NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'ARCHIVED', 'EVAL')),
    created_at               TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at               TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE checkpoints (
    thread_id              VARCHAR(64)  NOT NULL REFERENCES threads(id) ON DELETE CASCADE,
    checkpoint_ns          VARCHAR(512) NOT NULL DEFAULT '',
    checkpoint_id          VARCHAR(64)  NOT NULL,
    parent_checkpoint_id   VARCHAR(64)  NULL,
    graph_version_id       VARCHAR(64)  NOT NULL REFERENCES graph_versions(id),
    run_id                 VARCHAR(64)  NOT NULL,
    superstep              INTEGER      NOT NULL,
    channel_versions_json  JSONB        NOT NULL,
    metadata_json          JSONB        NOT NULL DEFAULT '{}'::jsonb,
    created_at             TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    PRIMARY KEY (thread_id, checkpoint_ns, checkpoint_id)
);
CREATE INDEX idx_checkpoints_parent ON checkpoints (thread_id, checkpoint_ns, parent_checkpoint_id);
CREATE INDEX idx_checkpoints_run ON checkpoints (run_id, superstep);

CREATE TABLE checkpoint_blobs (
    thread_id      VARCHAR(64)  NOT NULL REFERENCES threads(id) ON DELETE CASCADE,
    checkpoint_ns  VARCHAR(512) NOT NULL DEFAULT '',
    channel_name   VARCHAR(128) NOT NULL,
    version        BIGINT       NOT NULL,
    codec          VARCHAR(64)  NOT NULL,
    schema_version INTEGER      NOT NULL DEFAULT 1,
    payload_bytes  BYTEA        NOT NULL,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    PRIMARY KEY (thread_id, checkpoint_ns, channel_name, version)
);

CREATE TABLE checkpoint_writes (
    thread_id      VARCHAR(64)  NOT NULL REFERENCES threads(id) ON DELETE CASCADE,
    checkpoint_ns  VARCHAR(512) NOT NULL DEFAULT '',
    checkpoint_id  VARCHAR(64)  NOT NULL,
    task_id        VARCHAR(128) NOT NULL,
    write_idx      INTEGER      NOT NULL,
    channel_name   VARCHAR(128) NOT NULL,
    value_json     JSONB        NOT NULL,
    task_path      VARCHAR(512) NOT NULL DEFAULT '',
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    PRIMARY KEY (thread_id, checkpoint_ns, checkpoint_id, task_id, write_idx)
);

CREATE TABLE graph_artifacts (
    id            VARCHAR(64)  PRIMARY KEY,
    thread_id     VARCHAR(64)  NOT NULL REFERENCES threads(id) ON DELETE CASCADE,
    sha256        CHAR(64)     NOT NULL,
    content_type  VARCHAR(128) NOT NULL,
    byte_size     BIGINT       NOT NULL,
    inline_text   TEXT         NULL,
    object_key    VARCHAR(512) NULL,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_graph_artifacts_thread_sha UNIQUE (thread_id, sha256)
);

CREATE TABLE interrupt_tickets (
    id                    VARCHAR(64)  PRIMARY KEY,
    thread_id             VARCHAR(64)  NOT NULL REFERENCES threads(id) ON DELETE CASCADE,
    run_id                VARCHAR(64)  NOT NULL,
    checkpoint_ns         VARCHAR(512) NOT NULL DEFAULT '',
    checkpoint_id         VARCHAR(64)  NOT NULL,
    task_id               VARCHAR(128) NOT NULL,
    interrupt_type        VARCHAR(32)  NOT NULL CHECK (interrupt_type IN ('TOOL_APPROVAL', 'USER_INPUT', 'PLAN_REVIEW', 'HUMAN_TASK', 'UNKNOWN_SIDE_EFFECT_CONFIRM')),
    routing_policy_json   JSONB        NOT NULL,
    assigned_actor_ids    TEXT[]       NOT NULL DEFAULT '{}',
    assigned_role_ids     TEXT[]       NOT NULL DEFAULT '{}',
    payload_json          JSONB        NOT NULL,
    editable_schema_json  JSONB        NOT NULL DEFAULT '{}'::jsonb,
    status                VARCHAR(24)  NOT NULL CHECK (status IN ('PENDING', 'APPROVED', 'EDITED_APPROVED', 'REJECTED', 'EXPIRED', 'CANCELLED')),
    resolved_by           VARCHAR(64)  NULL,
    decision_json         JSONB        NULL,
    expires_at            TIMESTAMPTZ  NULL,
    resolved_at           TIMESTAMPTZ  NULL,
    created_at            TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_interrupt_tickets_pending_actors ON interrupt_tickets USING GIN (assigned_actor_ids) WHERE status = 'PENDING';
CREATE INDEX idx_interrupt_tickets_pending_roles ON interrupt_tickets USING GIN (assigned_role_ids) WHERE status = 'PENDING';
CREATE INDEX idx_interrupt_tickets_run ON interrupt_tickets (run_id, status);

CREATE TABLE tool_effect_ledger (
    idempotency_key  CHAR(64)     PRIMARY KEY,
    thread_id        VARCHAR(64)  NOT NULL REFERENCES threads(id) ON DELETE CASCADE,
    run_id           VARCHAR(64)  NOT NULL,
    checkpoint_ns    VARCHAR(512) NOT NULL DEFAULT '',
    tool_id          VARCHAR(128) NOT NULL,
    status           VARCHAR(24)  NOT NULL CHECK (status IN ('IN_FLIGHT', 'COMMITTED', 'FAILED', 'UNKNOWN')),
    result_ref       VARCHAR(64)  NULL,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE TABLE runs (
    id                   VARCHAR(64) PRIMARY KEY,
    thread_id            VARCHAR(64) NOT NULL REFERENCES threads(id) ON DELETE CASCADE,
    branch_id            VARCHAR(64) NOT NULL REFERENCES thread_branches(id),
    graph_version_id     VARCHAR(64) NOT NULL REFERENCES graph_versions(id),
    trigger_type         VARCHAR(32) NOT NULL CHECK (trigger_type IN ('USER_MESSAGE', 'RESUME_INTERRUPT', 'FORK_RETRY', 'EVAL_REPLAY')),
    base_checkpoint_id   VARCHAR(64) NULL,
    head_checkpoint_id   VARCHAR(64) NULL,
    status               VARCHAR(32) NOT NULL CHECK (status IN ('QUEUED', 'RUNNING', 'WAITING_FOR_INTERACTION', 'CANCELLING', 'COMPLETED', 'FAILED', 'CANCELLED')),
    worker_id            VARCHAR(128) NULL,
    execution_epoch      BIGINT      NOT NULL DEFAULT 0,
    lease_expires_at     TIMESTAMPTZ NULL,
    usage_json           JSONB       NOT NULL DEFAULT '{}'::jsonb,
    error_code           VARCHAR(128) NULL,
    started_at           TIMESTAMPTZ NULL,
    ended_at             TIMESTAMPTZ NULL,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_runs_queue ON runs (status, created_at) WHERE status = 'QUEUED';
CREATE INDEX idx_runs_thread_branch ON runs (thread_id, branch_id, created_at DESC);
```

**Channel 版本去重机制**：`checkpoints.channel_versions_json` 仅记录每个 Channel 当前指向的版本号。单超步内未发生变化的 Channel 直接复用既有 `checkpoint_blobs` 行，避免全量状态重复落盘，同时保持按 `checkpoint_id` 点查任意历史快照的复杂度为 O(Channel 数)。

### 5.2 事务内 CQRS 读模型投影

每次 Superstep 提交新 `Checkpoint` 时，在同一数据库事务内同步更新以下读模型表：

| 读模型表 | 投影内容 | 查询用途 |
| :--- | :--- | :--- |
| `conversation_messages_view` | 用户提问、助手最终回答、人工提问卡片，绑定 `branch_id` 与 `checkpoint_id` | 前端按当前活跃分支分页渲染对话流 |
| `tool_call_audit` | 模型原始提议参数、审批修订后参数、审批人与时间戳、执行结果引用、耗时与错误码 | 合规审计、问题排查与参数 Diff 检索 |
| `interrupt_tickets` | 活跃中断票据、可编辑字段掩码与目标审批人/角色索引 | 跨角色审批待办中心（`/approvals`）毫秒级筛选 |
| `run_step_metrics` | 单 Superstep 各节点耗时、TTFT、Input/Cached/Output Token、`execution_epoch` 与错误码 | 性能观测、成本计量与全局 Run 列表检索 |

### 5.3 全场景时间旅行与分叉机制

所有时间旅行场景统一收敛为内核原语 `forkAndResume(threadId, targetCheckpointId, statePatch, overrideOptions)`：

1. **终端用户会话分支**：用户编辑历史消息或触发重试/切换模型时，从目标 `checkpoint_id` 创建新 `ThreadBranch` 并发起新 `Run`，原分支完整保留；前端展示分支切换控件并更新 `threads.active_branch_id`。
2. **Admin 任意 Superstep 调试**：管理员在 Graph Studio 选中任意历史 Superstep（包含子图 `checkpoint_ns` 节点），修改指定 Channel 值、替换 Prompt 或切换模型后创建调试分支重跑，并对比两条分支的轨迹与 State Diff。
3. **Eval 确定性分叉回放**：评测引擎以线上故障或基准样本的任意中间 `checkpoint_id` 为起点，并发派生隔离分支（`status = EVAL`），横向对比不同模型、Prompt 或 `GraphVersion`。

---

## 6. 企业级跨角色可编辑中断

### 6.1 `InterruptTicket` 路由策略与状态机

统一中断类型包括 `TOOL_APPROVAL`、`USER_INPUT`、`PLAN_REVIEW`、`HUMAN_TASK` 与 `UNKNOWN_SIDE_EFFECT_CONFIRM`。

路由解析器 `InterruptRoutingResolver` 支持四类规则：
- `SESSION_OWNER`：路由给当前会话发起人。
- `INITIATOR_MANAGER`：依据组织架构查询发起人直属部门主管。
- `ROLE_GROUP`：路由给指定角色或部门审批组（如 `dept_admin`、薪酬审计组）。
- `EXPLICIT_USERS`：指定审批人列表，支持会签（`ALL`）与或签（`ANY`）。

状态流转：`PENDING` → `APPROVED` / `EDITED_APPROVED` / `REJECTED` / `EXPIRED` / `CANCELLED`。跨人审批命中时推送待办通知至审批人收件箱，发起人界面显示脱敏等待状态（例如“等待薪酬主管审批”）。

### 6.2 审批改参安全校验闭环

针对审批人修改工具入参（`EDITED_APPROVED`）场景，内核强制执行以下四步校验：

1. **可编辑字段掩码**：生成票据时自动剥离 `athena.security.identity-bound-params` 对应的受保护身份字段（如 `operator_id`、`auditor_no`、`applicant_no`），仅将业务可调字段写入 `editable_schema_json`。
2. **鉴权与并发互斥**：提交决策时校验当前用户命中 `assigned_actor_ids` 或 `assigned_role_ids`；使用 `SELECT ... FOR UPDATE` 保证或签场景下仅首个有效决策生效并记录 `resolved_by`。
3. **二次校验与身份重绑定**：唤醒图执行前，针对修订后参数重新执行 JSON Schema 校验、强制以原始任务发起人身份覆写受保护字段、二次执行目标资源 RBAC 权限校验；若修改后触发更高风控阈值，再次产生升级审批中断。
4. **双版本审计**：`tool_call_audit` 同时保留模型原始参数、修订后参数、审批人与决策时间。

---

## 7. 分布式调度、持久化容错与基础设施下沉

### 7.1 `ScopedValue` 运行时作用域下沉

Worker 虚拟线程启动单次 Run 时，通过 JDK 25 `ScopedValue`（JEP 506，正式稳定 API）绑定只读 `ExecutionRuntimeContext`：

- 成员：`runId`、`threadId`、`workerId`、`executionEpoch`、`CancellationToken`（聚合用户取消、租约丢失与停机排空）、`StreamSink`、`IdempotencyScope`。
- 并发子任务通过 JDK 25 `StructuredTaskScope`（JEP 505，第五次预览，使用 `StructuredTaskScope.open(Joiner)`）派生，自动继承父作用域的 `ScopedValue`（JEP 506，正式稳定 API）与取消信号；任意分支检测到 `LeaseLostException` 或 `RunCancelledException` 时协同取消同批在途 LLM/MCP/沙盒 I/O。
- 图节点代码与工具拦截器均不接收 `workerId`、`executionEpoch` 或租约错误枚举。

### 7.2 `checkpoint_writes` 增量落盘与外部副作用幂等

1. **Superstep 局部容错**：
   - 并行任务 `T1`、`T2`、`T3` 中每完成一个，即由 `LeasedCheckpointStore` 携带 `WHERE id = ? AND worker_id = ? AND execution_epoch = ?` Fencing 校验写入 `checkpoint_writes`。
   - Worker 在 `T3` 执行期间崩溃后，新 Worker 重新抢占并加载上一 `Checkpoint` 及已落盘 `checkpoint_writes`，跳过 `T1`、`T2` 直接复用结果，仅重跑 `T3`。
2. **确定性幂等键与未知副作用确认**：
   - 外部工具调用自动计算确定性幂等键：`SHA256(thread_id | checkpoint_ns | task_id | tool_call_seq)`，不包含 `run_id` 与 `checkpoint_id`；同一逻辑调用在租约重试、中断恢复和手动重试之间复用同一键。
   - 仅可能产生副作用的写工具写入 `tool_effect_ledger`，只读工具跳过账本；写入 `IN_FLIGHT` 时保存工具标识、函数名、有效参数与模型原始参数、参数哈希、`checkpoint_id`、`task_id`、`tool_call_seq` 与 `execution_epoch`，不记录 `worker_id`。
   - MCP 调用通过 `X-Idempotency-Key` 请求头透传该键；沙箱网关读取同一请求头，按请求指纹校验并回放已持久化的完成结果，请求指纹不一致返回 409 冲突。
   - 对账标记为 `UNKNOWN` 的调用，或高风险工具（`write`、`high`、`external_write`、`unknown`）未声明 `supportsIdempotencyKey=true` 且处于 `IN_FLIGHT` 时，恢复执行生成 `UNKNOWN_SIDE_EFFECT_CONFIRM` 人工确认中断，人工确认结果直接更新账本。
   - 声明支持幂等键的高风险工具在 `IN_FLIGHT` 或普通 `FAILED` 时使用同一幂等键重试；账本状态约束为 `COMMITTED` 与人工处置结果不可覆盖，普通执行失败可被后续同键成功结果推进为 `COMMITTED`。账本通过自增 `execution_epoch` CAS 围栏防止旧执行者回写覆盖新尝试。
   - 终态 run（`FAILED`、`CANCELLED`、`COMPLETED`）遗留的 `IN_FLIGHT` 记录由后台对账任务标记为 `UNKNOWN` / `PENDING`。会话所有者通过 `GET /api/v1/tool-effect-reconciliations` 查询待对账记录，通过 `POST /api/v1/tool-effect-reconciliations/{idempotency_key}/resolve` 提交 `CONFIRMED`、`NOT_OCCURRED` 或 `ABORTED`：`CONFIRMED` 写入结果产物并将账本置为 `COMMITTED`（`resultText` 为空时采用 `athena.workers.tool-effect-reconciliation.default-confirmed-text`），`NOT_OCCURRED` 置为 `FAILED` 且允许后续重试再次执行，`ABORTED` 置为 `FAILED` 并阻止后续重试执行。
   - **V1 基线收敛说明**：所有表结构简化统一收敛至 `V1__initial_schema.sql`（已移除 `V2__simplify_tool_effect_ledger.sql`）；`tool_effect_ledger` 仅删除 `worker_id` 列，保留 `execution_epoch` 作为账本 CAS 围栏；`graph_runs`、`checkpoint_writes` 与 Run 状态推进继续保留 `execution_epoch` fencing。
   - **验证记录（2026-12-30）**：
     - 静态门禁：`scripts/review/gate.sh --fast` 通过（Checkstyle 0 违例，ArchUnit 与测试策略门禁 17/17 通过）。
     - 后端集成测试：`ToolEffectReconciliationControllerIntegrationTest`、`ToolEffectReconciliationWorkerIntegrationTest`、`RemoteHttpSandboxClientTest` 与 `ToolEffectReconciliationPgIntegrationTest` 覆盖 REST 鉴权/响应头/错误映射、Worker 启停与指标、`approved`/`retry`/`rejected` 恢复分支、`CANCELLED`/`COMPLETED` 终态扫描、非 `CONFIRMED` 清空 `result_ref`、只读工具跳过账本、普通失败重试及 `COMMITTED`/人工结论不可覆盖。
     - Go 沙盒网关：`infra/sandbox/gateway` `go test -v ./...` 全部通过（含磁盘按需读盘与 LRU 淘汰、`staging_failed` 不缓存、等待取消 408、损坏/过期文件清理及 Prometheus 指标断言）。

---

## 8. 声明式能力策略与统一拦截器管线

### 8.1 分层 `CapabilityPolicy` 交集计算

废弃硬编码于 [MainAgentToolPolicy.java](../backend/src/main/java/com/athena/tool/runtime/MainAgentToolPolicy.java) 的工具二分规则，改为按 `Graph -> Subgraph -> Node` 逐级收窄的声明式策略：

- `allowedTools` / `deniedTools`：支持 Tool ID、MCP Server、工具标签与读写分类匹配。
- `allowedModels` / `maxReasoningEffort`：限制允许使用的模型与推理强度。
- `budgets`：最大 Superstep 数、最大 Token 消耗、最大并发扇出数、节点超时时间。
- `approvalOverrides`：按工具与参数条件表达式覆盖审批策略及跨角色路由目标。
- `dataBoundary`：知识库 ID 与 `GraphStore` 命名空间前缀白名单。

运行时有效权限计算公式：

$$\text{EffectivePolicy}(\text{Node}) = \text{GraphPolicy} \cap \text{SubgraphPolicy} \cap \text{NodePolicy} \cap \text{UserRBAC}(\text{Initiator})$$

下级节点与子图仅能收窄上级权限，无法突破父图或发起用户 RBAC 边界。

### 8.2 统一拦截器洋葱管线

- **Node 级流水线**：`NodeExecutionPipeline`（`NodeBudgetGuard` 前置步数与 Token 预算 → `NodeRetryExecutor` 瞬态错误重试与降级 → `NodeTelemetryTracer` 采集耗时、TTFT、Token 并发射 `trace` 流 → `NodeBudgetGuard` 后置扇出预算）。
- **Tool 级拦截器**：`PolicyIntersectionInterceptor`（策略与 RBAC 校验）→ `IdentityParamBindingInterceptor`（强制绑定并锁定身份字段）→ `ApprovalRoutingInterceptor`（命中风控规则抛出 `InterruptSignal`）→ `PostEditRevalidationInterceptor`（改参恢复后二次执行 Schema 与资源权限校验）→ `CircuitBreakerInterceptor`（工具故障熔断）→ `ArtifactOffloadInterceptor`（超大输出转存 `graph_artifacts` 并返回精简引用）。

---

## 9. 多模式流式协议、产品工作台与 Eval 闭环

### 9.1 统一多模式 SSE 协议

沿用现有 Redis Streams（增量缓存与断线续传）与 Redis Pub/Sub（分片低延迟唤醒）基础设施，将 SSE 协议升级为按 `stream_modes` 订阅。每条事件帧统一携带 `run_id`、`branch_id`、`checkpoint_ns`、`superstep`、`node_id` 与 `seq`：

```json
{
  "mode": "updates",
  "event": "node_completed",
  "run_id": "run_01J...",
  "branch_id": "br_01J...",
  "checkpoint_ns": "dispatch_worker:t1",
  "superstep": 3,
  "node_id": "analyze",
  "seq": 42,
  "payload": {
    "checkpoint_id": "ckpt_01J...",
    "status": "SUCCEEDED",
    "duration_ms": 1840
  }
}
```

| 流模式（`mode`） | 推送内容 | 访问权限与典型消费者 |
| :--- | :--- | :--- |
| `messages` | LLM 增量正文（`text_delta`）、思考增量（`reasoning_delta`）、工具调用与结果卡片 | 会话归属用户；对话界面 |
| `updates` | 节点起止状态、工具状态、中断票据摘要、分支头指针变更 | 会话归属用户；进度指示与审批卡片 |
| `custom` | 节点主动发射的自定义业务进度（沙盒日志、检索命中列表、计划步骤进度） | 会话归属用户；定制业务组件 |
| `trace` | Superstep 拓扑推进、TTFT/Token 指标、压缩水位、Checkpoint ID、State Diff 索引、租约切换标记 | 仅限 `SuperAdmin`；Graph Studio 与观测台 |

### 9.2 核心 REST API 契约

| 接口 | 权限 | 用途 |
| :--- | :--- | :--- |
| `POST /api/v1/threads/{thread_id}/runs` | 会话用户 | 在指定分支发起新 Run（含消息提交、中断恢复与重试） |
| `POST /api/v1/threads/{thread_id}/fork` | 会话用户 / Admin | 基于指定 `checkpoint_id` 与可选 `state_patch` 创建新分支并可选立即重跑 |
| `GET /api/v1/threads/{thread_id}/branches` | 会话用户 | 查询会话分支树及各分支头指针 |
| `GET /api/v1/runs/{run_id}/stream?modes=messages,updates,custom` | 会话用户 / Admin | 多模式 SSE 订阅（`trace` 校验 `SuperAdmin`） |
| `GET /api/v1/approvals/inbox` | 登录用户 | 查询当前用户个人及所属角色组名下待处理的 `InterruptTicket` |
| `POST /api/v1/approvals/{ticket_id}/decision` | 命中路由审批人 | 提交通过、改参通过、驳回或转派决策 |
| `GET/POST /api/v1/admin/studio/graphs` | `SuperAdmin` | 图定义列表、创建草稿、编译诊断与发布 `GraphVersion` |
| `GET /api/v1/admin/studio/checkpoints/{checkpoint_id}/diff` | `SuperAdmin` | 懒加载指定 Checkpoint 与父节点的 Channel State Diff |
| `POST /api/v1/admin/evals/fork-replay` | `SuperAdmin` | 批量基于历史 Checkpoint 派生隔离评测分支并执行 A/B 对照 |

### 9.3 产品工作台矩阵

1. **会话分支交互视图（终端用户）**：支持 `PLAN_REVIEW` 计划步骤编辑确认、工具可编辑参数审批卡片、跨角色等待状态展示、以及历史消息分叉重跑与分支切换器。
2. **跨角色审批待办中心（`/approvals`）**：统一聚合个人及角色组名下的 `PENDING` 票据，展示脱敏业务摘要、模型原始参数与可编辑表单、审批流转历史，支持一键通过、改参通过、驳回回流修正与转派。
3. **Graph Studio（`/admin/studio`）**：
   - **编排与发布视图**：可视化节点画布（与 JSON Schema 双向同步）、标准节点面板、条件路由编辑器、`CapabilityPolicy` 配置、静态编译诊断与版本发布。
   - **实时运行调试视图**：拓扑画布实时高亮当前活跃节点（支持展开嵌套子图 `checkpoint_ns`），并列提供多层时间轴瀑布图与右侧 State/Channel 检查器。
   - **Time-Travel 调试器**：展示 Checkpoint 分支树，支持检视 State Diff、修改指定 Channel 或切换模型/Prompt、一键分叉重跑并分屏对比双分支轨迹与结果。

### 9.4 基于 Checkpointer 的 Eval 评测闭环

1. **Checkpoint 样本导入**：支持将线上真实会话的任意中间 `checkpoint_id` 导出脱敏为评测起点样本，冻结历史上下文与工具返回。
2. **中间节点确定性分叉回放**：直接从目标节点（如 `planner_node`、`risk_router`、`context_compact_node`）分叉评测，避免重复执行前置工具链路。
3. **平行 A/B 对照与轨迹断言**：同一基线 Checkpoint 并发派生多组配置（不同模型、Prompt 版本、`GraphVersion` 或压缩策略），基于 `checkpoints` 与 `tool_call_audit` 执行声明式断言（必经节点、禁止工具、Schema 合规性、成本/步数上限与 LLM-as-a-Judge 评分）。
4. **集成化测试隔离**：评测运行复用真实图执行引擎与隔离数据库/沙盒/MCP Server，保证评测轨迹与线上语义一致。

---

## 10. 演进路线与核心工程风险

### 10.1 分阶段实施路线

| 阶段 | 核心交付范围 | 验收标准 |
| :--- | :--- | :--- |
| **阶段 1：Pregel 内核与 Checkpointer 基座** | Java 25 `StateGraph` DSL、`CompiledGraph` IR、`PregelRunner`、分层 `checkpoint_ns`、`ScopedValue` 租约下沉、PostgreSQL Checkpointer（含 `checkpoint_blobs` 去重与 `checkpoint_writes`）及集成测试 | 线性图、循环图、并发 `Send`、多层 Subgraph、崩溃后 `checkpoint_writes` 局部重放及租约切换防脑裂的集成测试全部通过 |
| **阶段 2：核心拓扑、上下文与治理接入** | 双视图 State、`ContextCompactionNode`、`GraphStore`、节点级 `CapabilityPolicy` 与拦截器管线、CQRS 投影器，以内置图替换现有 [RunExecutor.java](../backend/src/main/java/com/athena/run/worker/RunExecutor.java)、[ToolRoundCoordinator.java](../backend/src/main/java/com/athena/run/worker/ToolRoundCoordinator.java) 与 [SubagentRunCoordinator.java](../backend/src/main/java/com/athena/run/worker/SubagentRunCoordinator.java) | 现有对话、招聘/薪酬 MCP、知识库、沙盒与多子智能体场景测试通过，Prompt Cache 命中率与端到端延迟维持基线水平 |
| **阶段 3：跨角色中断与全场景时间旅行** | `InterruptTicket` 路由与审批改参安全闭环、跨角色审批待办中心（`/approvals`）、`thread_branches` 与 `forkAndResume` API、前端会话分支切换与计划审阅交互 | 跨人审批改参、身份字段防篡改校验、分支隔离压缩及任意历史节点分叉重跑 E2E 测试通过 |
| **阶段 4：声明式编译器与 Graph Studio** | 声明式 JSON Schema 与 `GraphCompiler`、标准节点目录、多模式 SSE `trace` 流、前端可视化画布编辑器与实时拓扑/Time-Travel 调试台 | 在 Studio 中编排并发布一条含条件路由、并发子图与跨角色人工节点的工作流，完成实时高亮观测与状态注入分叉 |
| **阶段 5：Eval 评测闭环对接** | Eval 引擎接入 Checkpoint 样本导入、中间节点分叉回放、多版本 A/B 对比面板与声明式轨迹断言引擎 | 基于历史线上 Checkpoint 完成两版 Graph/Prompt 的自动分叉对比评测并生成差异报告 |

### 10.2 核心风险与应对前提

1. **Checkpoint Schema 演进兼容**：长生命周期会话的历史 `Checkpoint` 会在数周后恢复或分叉；每个 `StateCodec` 必须携带 `schema_version` 并实现向前只读反序列化升级器（Upcaster），`checkpoints` 强制绑定 `graph_version_id`。
2. **高并发分支写入行锁竞争**：单超步并发 `Send` 扇出时，`checkpoint_writes` 按 `(thread_id, checkpoint_ns, checkpoint_id, task_id, write_idx)` 独立主键插入；父级 `checkpoints` 与 `runs` 行仅在 Superstep 屏障收口时更新。
3. **跨角色审批长时等待与权限漂移**：`InterruptTicket` 需配置 `expires_at` 超时策略与过期升级/终止机制；恢复执行前拦截器必须重新核验发起人实时 RBAC 与目标资源状态。
4. **声明式路由表达式安全**：条件表达式运行于后端 JVM，必须使用无反射、无 I/O、受步数与耗时限制的受限表达式引擎（如 CEL Java），并在发布编译期完成语法与类型检查。
5. **存储增长与冷数据归档**：PostgreSQL `checkpoint_blobs` 与 `graph_artifacts` 需配套按时间分区表、大载荷自动转存 MinIO 以及面向已归档会话的定期压缩与清理任务。
