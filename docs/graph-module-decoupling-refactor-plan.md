> [!NOTE] 历史归档文档：后端内嵌的 `com.athena.eval` 模块与 `eval_*` 表已移除，评测能力已迁移至独立 `eval/` 子项目。

# graph 模块四层解耦重构方案

本文档定义 `com.athena.graph` 与 `com.athena.run.graph` 的四层解耦重构方案。方案保留全部现有功能（Graph Studio 可视化编排、声明式图编译与校验、Time-Travel 分支与回溯、多签审批、上下文压缩、子代理派发、评测证据）以及现有前端 HTTP API 契约与数据库表结构。重构目标是建立清晰的单向依赖边界，将业务代码与编排内核彻底解耦，消除 `ThreadLocal` 隐式传参与双轨节点实现，并通过静态架构测试固化边界约束。

---

## 一、背景与现状问题

### 1.1 代码规模分布

当前 `backend/src/main/java/com/athena/graph` 包含 17 个子包、219 个文件、23,307 行代码；运行期适配层 `backend/src/main/java/com/athena/run/graph` 包含 8 个文件、1,530 行代码。两者合计 24,837 行。

| 子包 | 文件数 | 代码行数 | 当前职责 |
| :--- | ---: | ---: | :--- |
| `checkpoint` | 52 | 3,926 | 租约检查点、12 张表实体/Mapper、类型处理器 |
| `runtime` | 20 | 2,681 | Pregel 超步调度、任务批处理、子图执行 |
| `middleware` | 26 | 2,221 | 节点拦截器、工具拦截链、熔断、幂等账本 |
| `declarative` | 9 | 1,921 | 声明式图模型、CEL 引擎、静态校验、编译器 |
| `nodes` | 12 | 1,556 | 声明式标准节点执行器（LLM、工具、压缩、沙箱等） |
| `timetravel` | 6 | 1,537 | 分支管理、Fork/Replay、图版本兼容性检查 |
| `core` | 47 | 1,434 | Channel、Reducer、Barrier、Send、Command 等原语 |
| `studio` | 5 | 1,409 | Studio 编排 CRUD、调试快照、内置图注册 |
| `projection` | 10 | 1,238 | CQRS 投影（消息视图、工具审计、步骤指标） |
| `interrupt` | 5 | 1,162 | 审批票据状态机、路由、转交、升级、多签 |
| `topology` | 2 | 1,080 | 主对话图 `ConversationGraphFactory` 与 `BuiltInTopologies` |
| `store` | 6 | 897 | GraphStore（Postgres KV、Qdrant 向量、ACL） |
| `context` | 11 | 890 | 历史消息通道、上下文投影、压缩摘要 |
| `scheduler` | 4 | 535 | 基于数据库租约的 Run 调度与恢复 |
| `dsl` | 2 | 400 | Java 图构建 DSL 与编译器 |
| `controller` | 2 | 290 | `ApprovalTicketController`、`ThreadBranchController` |
| `artifact` | 2 | 130 | 大产物卸载端口与实现 |
| `com.athena.run.graph` | 8 | 1,530 | 运行期适配胶水层 |

### 1.2 边界问题

1. **编排层反向依赖业务包**：`com.athena.graph` 直接引用了 `common`（85 处）、`config`（49 处）、`llm`（33 处）、`security`（11 处）、`web`（8 处）、`org`（8 处）、`tool`（6 处）、`systemprompt`（6 处）、`sandbox`（4 处）、`mcp`（4 处）、`storage`（1 处）。
   - `backend/src/main/java/com/athena/graph/runtime/DefaultPregelRunner.java` 直接引用对话业务概念 `CanonicalHistoryChannel`、`StepTelemetryCollector`、`ToolAuditRecord`。
   - `backend/src/main/java/com/athena/graph/checkpoint/LeasedCheckpointStore.java` 在检查点提交事务中直接调用 `PostgresCqrsProjector` 与 `InterruptRoutingResolver`。
   - `backend/src/main/java/com/athena/graph/studio/StudioGraphService.java` 直接引用 `LlmModelProfileVersionMapper`、`SystemPromptVersionMapper`、`ToolProvider`。
2. **外部模块穿透内部存储层**：`com.athena.eval`（如 `GraphTrialEvidenceCollector`、`EvalBranchDiffService`）与 `com.athena.run`（如 `RunService`、`RunQueryService`、`RunStreamService`）直接引用 `graph.checkpoint.entity.*`、`graph.checkpoint.mapper.*` 与 `graph.projection.*`，数据库表结构直接暴露为跨模块公共契约。
3. **隐式状态传递**：`backend/src/main/java/com/athena/graph/nodes/NodeExecutionServices.java` 与 `ExecutionRuntimeScope` 通过 `ThreadLocal` 隐式传递运行期业务依赖，调用链与依赖关系无法从方法签名识别。
4. **代码图与声明式图双轨重复**：`backend/src/main/java/com/athena/graph/topology/ConversationGraphFactory.java`（828 行）与 `backend/src/main/java/com/athena/graph/nodes/`（如 `LlmNodeExecutor`、`ToolExecNodeExecutor`）各自维护了一套 LLM 调用、上下文投影与工具恢复逻辑，`AthenaGraphRunRuntimeFactory` 需要双轨装配。
5. **非编排核心能力堆积在 `graph` 内**：`graph/interrupt` 属于审批业务领域，`graph/store` 与 `memory` 模块存在存储重叠，`graph/scheduler` 属于通用任务调度层，`graph/middleware/tool` 属于工具执行域。

### 1.3 既有约束与前提

- 前端已对接 `/api/v1/admin/studio/**`、`/api/v1/approvals/**` 与 `/api/v1/threads/**`（见 `frontend/src/app/AppRoutes.tsx` 与 `frontend/src/features/studio/api.ts`）。重构保持 HTTP API 契约与现有数据库表结构不变。
- 仓库已具备 ArchUnit 1.4.1 与 Checkstyle 10.26.1（见 `backend/pom.xml`），且已有 `backend/src/test/java/com/athena/architecture/ArchitectureGuardrailTest.java` 及基线文件。

---

## 二、目标四层架构与模块边界

重构后将原 `com.athena.graph` 拆分为四个单向依赖层级。阶段 1 至阶段 3 在单 Maven 模块内通过包结构与 ArchUnit 规则强制隔离；阶段 4 可将 `com.athena.workflow.engine` 提升为独立 Maven 子模块 `athena-workflow-engine`，在编译期固化零业务依赖。

```text
[L4 对外门面与接口]  com.athena.workflow.api / com.athena.workflow.studio
                              │
[L3 业务领域插件]    conversation / approval / tool / llm / sandbox / memory / run / eval
                              │  （实现 L1 SPI、订阅引擎事件、调用 L4 Facade）
[L2 编译与持久化]    com.athena.workflow.declarative / com.athena.workflow.persistence
                              │  （实现 L1 SPI）
[L1 纯编排内核]      com.athena.workflow.engine
                              （零 Spring、零 MyBatis、零业务包依赖）
```

| 层级 | 目标包路径 | 职责范围 | 允许依赖 | 禁止依赖 |
| :--- | :--- | :--- | :--- | :--- |
| L1 纯编排内核 | `com.athena.workflow.engine` | 图拓扑、状态归约、超步调度、子图执行、中断/恢复状态机、节点通用拦截器、SPI 接口 | JDK、Jackson、`com.athena.common.policy` | Spring、MyBatis、Web、Security 及全部业务包 |
| L2 编译与持久化 | `com.athena.workflow.declarative`<br>`com.athena.workflow.persistence` | 声明式 `GraphSpec` 校验与编译（CEL）、检查点与租约持久化、图版本管理、Time-Travel 分支内核、步骤指标持久化 | L1、Spring TX、MyBatis-Plus、CEL | `llm`、`tool`、`sandbox`、`org`、`memory`、`eval`、`conversation`、`approval`、`systemprompt` |
| L3 业务领域插件 | `com.athena.conversation`<br>`com.athena.approval`<br>`com.athena.tool`<br>`com.athena.llm`<br>`com.athena.sandbox`<br>`com.athena.memory`<br>`com.athena.run` | 各类 `NodeHandler` 实现、审批工单域、对话消息投影与上下文压缩、工具中间件与熔断、KV/向量记忆、Run 调度 | L1 SPI、L4 `workflow.api` 门面、本域资源 | `workflow.persistence.entity`、`workflow.persistence.mapper`、`workflow.engine.internal` |
| L4 对外门面与接口 | `com.athena.workflow.api`<br>`com.athena.workflow.studio` | 跨模块读写门面接口与 DTO、Graph Studio 管理端 Controller/Service、`ThreadBranchController` | L1、L2、`security`、`web` | 业务域内部 Mapper（通过 SPI 聚合只读目录） |

---

## 三、核心 SPI 与对外 Facade 接口签名

### 3.1 L1 编排内核 SPI（`com.athena.workflow.engine.spi`）

废除 `NodeExecutionServices` 与 `ExecutionRuntimeScope` 中的 `ThreadLocal` 隐式状态传递，所有运行期参数通过不可变 `ExecutionContext` 显式传入。业务依赖通过各 `NodeHandler` 实现类的构造函数注入。

```java
package com.athena.workflow.engine.spi;

import com.athena.common.policy.CapabilityPolicy;
import com.athena.workflow.engine.model.GraphDefinition;
import com.athena.workflow.engine.model.NodeOutcome;
import com.athena.workflow.engine.model.NodeStateView;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BooleanSupplier;

public record ExecutionContext(
        String threadId,
        String branchId,
        String runId,
        String sessionId,
        String actorId,
        String checkpointNs,
        String checkpointId,
        String taskId,
        int superstep,
        Map<String, Object> resumePayloads,
        CapabilityPolicy effectivePolicy,
        BooleanSupplier cancelProbe,
        ExecutionEventSink eventSink) {
}

@FunctionalInterface
public interface NodeHandler {
    NodeOutcome execute(NodeStateView state, ExecutionContext context);
}

public interface NodeHandlerRegistry {
    Optional<NodeHandler> resolve(String nodeType, Map<String, Object> nodeConfig);
}

public interface SnapshotStore {
    void appendWrites(List<TaskWrite> writes);
    void commitStep(GraphDefinition graph, StepCommit commit);
    void commitInterrupt(GraphDefinition graph, InterruptCommit commit);
    Optional<LoadedSnapshot> loadSnapshot(GraphDefinition graph, String threadId, String ns, String checkpointId);
    Optional<LoadedSnapshot> loadLatestSnapshot(GraphDefinition graph, String threadId, String ns);
    List<TaskWrite> loadWrites(String threadId, String ns, String checkpointId);
}

public interface ExecutionEventListener {
    default void onStepStarted(ExecutionContext ctx, int superstep, List<String> nodeIds) {}
    default void onStepCommitted(ExecutionContext ctx, StepCommittedEvent event) {}
    default void onInterruptCommitted(ExecutionContext ctx, InterruptCommittedEvent event) {}
    default void onRunCompleted(ExecutionContext ctx, RunCompletedEvent event) {}
}

public interface ReferenceCatalog {
    boolean modelProfileExists(String modelProfileId);
    boolean promptVersionExists(String promptVersionId);
    boolean toolExists(String toolId);
    boolean publishedGraphExists(String graphVersionId);
}
```

### 3.2 L4 跨模块门面（`com.athena.workflow.api`）

`run`、`eval`、`approval`、`studio` 等模块通过两个门面接口与编排存储层交互，替代直接引用 `CheckpointMapper`、`CheckpointBlobMapper`、`GraphRunMapper` 与 `ThreadBranchMapper`。

```java
package com.athena.workflow.api;

import java.util.List;
import java.util.Map;
import java.util.Optional;

public interface WorkflowCommandFacade {
    RunSubmission submitRun(SubmitRunCommand command);
    void resumeRun(ResumeRunCommand command);
    void cancelRun(String runId, String reason);
    ForkBranchResult forkBranch(ForkBranchCommand command);
    ActivateBranchResult activateBranch(String threadId, String branchId, String actorId, boolean superAdmin);
}

public interface WorkflowQueryFacade {
    Optional<RunSummary> findRun(String runId);
    List<CheckpointSummary> listCheckpoints(String runId);
    Map<String, Object> loadCheckpointState(String threadId, String checkpointId);
    CheckpointDiff diffCheckpoints(String checkpointId, String checkpointNs, String compareToCheckpointId);
    List<StepMetricSummary> listStepMetrics(String runId);
    List<BranchSummary> listBranches(String threadId);
    Optional<BranchSummary> findActiveBranch(String threadId);
}
```

---

## 四、全量文件迁移与重组映射表

以下映射表覆盖 `com.athena.graph` 全部 17 个子包与 `com.athena.run.graph` 的 8 个文件。

| 原路径（相对 `backend/src/main/java/com/athena/`） | 文件数 | 行数 | 目标路径 | 重组动作与说明 |
| :--- | ---: | ---: | :--- | :--- |
| `graph/core` | 47 | 1,434 | `workflow/engine/model` | 迁入 L1；按聚合根合并 4–20 行小文件（`Edge`、`Node`、`Channel`、`Outcome` 使用 `sealed interface` 收口），移除对 `GraphStore`、`StepTelemetryCollector`、`GraphArtifactStore` 的引用 |
| `graph/runtime` | 20 | 2,681 | `workflow/engine/runtime` | 迁入 L1；删除 `ExecutionRuntimeScope`（`ThreadLocal`）；移除 `DefaultPregelRunner` 对 `CanonicalHistoryChannel`、`ToolAuditRecord`、`StepTelemetryCollector` 的直接引用，改为发射 `ExecutionEventListener` 事件 |
| `graph/dsl` | 2 | 400 | `workflow/engine/dsl` | 迁入 L1，用于测试与代码声明拓扑 |
| `graph/checkpoint` | 52 | 3,926 | `workflow/persistence` | 迁入 L2；保留检查点、Blob、Write、GraphRun、Thread、ThreadBranch 实体与 Mapper；将 `InterruptTicketEntity`、`InterruptTicketActionEntity` 及对应 Mapper 迁至 `approval`；`LeasedCheckpointStore` 移除对 `PostgresCqrsProjector` 与 `InterruptRoutingResolver` 的直接调用 |
| `graph/declarative` | 9 | 1,921 | `workflow/declarative` | 迁入 L2；`SpringGraphReferenceLookup` 拆至应用装配层实现 `ReferenceCatalog`；`DeclarativeGraphValidator`（590 行）拆分为独立规则列表 |
| `graph/timetravel` | 6 | 1,537 | `workflow/persistence/branch`<br>`workflow/api` | 核心分支与补丁逻辑留 L2；`TimeTravelService`（618 行）拆为 `BranchForkService`、`BranchQueryService`、`CheckpointPatchApplier`；对外经 `WorkflowCommandFacade`、`WorkflowQueryFacade` 暴露 |
| `graph/studio` | 5 | 1,409 | `workflow/studio` | 迁入 L4；`BuiltInCodeGraphBootstrap` 解耦 `BuiltInTopologies` 硬编码演示图，改为加载声明式模板或按需注册 |
| `graph/controller/ThreadBranchController.java` | 1 | 231 | `workflow/studio` 或 `workflow/api/web` | 迁入 L4，仅调用 `WorkflowCommandFacade` 与 `WorkflowQueryFacade` |
| `graph/controller/ApprovalTicketController.java` | 1 | 59 | `approval/controller` | 迁入 `com.athena.approval` |
| `graph/interrupt` | 5 | 1,162 | `approval` | 迁入 `com.athena.approval`；`ApprovalTicketService`（718 行）拆为 `ApprovalDecisionHandler`、`ApprovalEscalationService`、`ApprovalQueryService`；通过 `ExecutionEventListener` 监听中断事件创建工单 |
| `graph/context` | 11 | 890 | `conversation/context` | 迁入 `com.athena.conversation`；上下文压缩实现为标准 `NodeHandler` |
| `graph/projection` | 10 | 1,238 | `conversation/projection`<br>`tool/audit`<br>`workflow/persistence/metric` | 按归属拆分：`ConversationMessageView*` 归 `conversation`、`ToolCallAudit*` 归 `tool`、`RunStepMetric*` 归 `workflow/persistence`，均通过 `ExecutionEventListener` 订阅事件写入 |
| `graph/store` | 6 | 897 | `memory/store` | 合并入 `com.athena.memory`，消除与 `MemoryGraphStoreSync` 的双层同步 |
| `graph/scheduler` | 4 | 535 | `run/scheduler` | 迁入 `com.athena.run`，与 Worker 调度生命周期统一 |
| `graph/artifact` | 2 | 130 | `storage/artifact` 或 `tool/artifact` | 作为通用大产物卸载端口，供 `tool` 拦截器与 `studio` 调试读取使用 |
| `graph/middleware`（节点层） | 9 | 780 | `workflow/engine/middleware` | 保留通用 `NodeInterceptor`（预算、重试、计时事件），移除业务审计对象耦合 |
| `graph/middleware/tool` | 17 | 1,441 | `tool/pipeline` | 迁入 `com.athena.tool`；工具审批、熔断、产物卸载、参数绑定与幂等账本回归工具域 |
| `graph/nodes` | 12 | 1,556 | 各业务域 `handler` 包 | 删除 `NodeExecutionServices`（`ThreadLocal`）；各执行器迁回对应域并实现 `NodeHandler`：`LlmNodeHandler` -> `llm`、`ToolNodeHandler` -> `tool`、`SandboxNodeHandler` -> `sandbox`、`StoreNodeHandler` -> `memory`、`CompactNodeHandler` -> `conversation`、`SubgraphNodeHandler` -> `workflow/engine`、`BranchRouterNodeHandler` -> `workflow/declarative` |
| `graph/topology` | 2 | 1,080 | `conversation/workflow` | `ConversationGraphFactory`（828 行）拆解为拓扑组装配置，复用各业务域标准 `NodeHandler`；`BuiltInTopologies`（252 行）模板转为声明式 JSON 或按需保留 |
| `run/graph` | 8 | 1,530 | `conversation` / `tool` / `run` | 消除适配胶水层，`AthenaGraphRunRuntimeFactory`（350 行）缩减为纯依赖装配 |

---

## 五、大类拆解与双轨统一设计

在迁移过程中同步拆解超过 400 行的单体类，统一采用线性控制流：

1. **统一主对话与 Studio 节点执行（`ConversationGraphFactory`）**
   - 现状：828 行，内部直接编排 LLM 调用、上下文投影、工具恢复与子代理调用，与 `graph/nodes` 重复维护两套执行逻辑。
   - 目标：主对话流程与声明式图通过 `NodeHandlerRegistry` 复用同一组 `NodeHandler`（`LlmNodeHandler`、`ToolNodeHandler`、`CompactNodeHandler`、`HumanInputNodeHandler`），`ConversationGraphFactory` 仅保留节点拓扑与边条件声明，体量收敛至约 150–200 行。
2. **拆解审批服务（`ApprovalTicketService`）**
   - 现状：718 行，混杂单签/会签/改参决议、转交/升级/超时处理、收件箱与详情查询。
   - 目标：拆分为 `ApprovalDecisionHandler`（决议状态机）、`ApprovalEscalationService`（转交、升级与超时扫描）、`ApprovalQueryService`（收件箱与详情查询）。
3. **拆解分支与回溯服务（`TimeTravelService`）**
   - 现状：618 行，混杂分支创建、状态补丁校验与写入、分支树与消息前缀查询。
   - 目标：拆分为 `BranchForkService`（分叉与新 Run 创建）、`CheckpointPatchApplier`（状态补丁校验与写入）、`BranchQueryService`（分支树与消息前缀查询）。
4. **拆解声明式校验器（`DeclarativeGraphValidator`）**
   - 现状：590 行，单一类承载拓扑、通道、表达式与外部引用校验。
   - 目标：拆分为 `TopologyValidationRule`、`ChannelValidationRule`、`CelExpressionValidationRule`、`ExternalReferenceValidationRule` 四个无状态校验器，按列表线性遍历执行。
5. **收口 `graph/core` 小文件碎片**
   - 现状：47 个文件共 1,434 行，存在大量 4–20 行的单文件记录与接口。
   - 目标：按聚合根使用 `sealed interface` 与嵌套 `record` 收口（例如将 `EdgeDefinition`、`StaticEdge`、`ConditionalEdge`、`EdgeDescriptor` 合并为 `Edge`；将 `NodeDefinition`、`ActionNodeDefinition`、`SubgraphNodeDefinition`、`DynamicSubgraphNodeDefinition`、`NodeDescriptor` 合并为 `Node`）。

---

## 六、ArchUnit 架构守卫规则设计

在现有 `backend/src/test/java/com/athena/architecture/ArchitectureGuardrailTest.java` 基础上逐阶段增量启用以下规则，并与 `src/test/resources/architecture/` 下既有基线文件衔接：

| 规则名称 | 约束内容 | 生效阶段 |
| :--- | :--- | :--- |
| `approval_memory_scheduler_unidirectional` | `com.athena.approval`、`com.athena.memory`、`com.athena.run.scheduler` 与编排核心维持单向依赖，新增边不得引入顶层包环路 | 阶段 1 |
| `no_thread_local_service_locator_in_nodes` | 禁止节点执行器通过静态 `ThreadLocal` 容器获取 Spring 服务依赖 | 阶段 2 |
| `workflow_engine_must_be_framework_and_domain_free` | `com.athena.workflow.engine..` 对 `org.springframework..`、`org.apache.ibatis..`、`com.athena.web..`、`com.athena.security..` 及全部业务包依赖数为 0 | 阶段 3 |
| `workflow_declarative_must_not_depend_on_business_mappers` | `com.athena.workflow.declarative..` 对 `llm`、`tool`、`systemprompt` 具体 Mapper 依赖数为 0，仅允许依赖 `ReferenceCatalog` SPI | 阶段 3 |
| `no_external_access_to_workflow_persistence_internals` | 除 `com.athena.workflow.persistence..` 外，全仓库禁止访问 `com.athena.workflow.persistence.entity..` 与 `com.athena.workflow.persistence.mapper..` | 阶段 4 |

同时在阶段 4 清理 `src/test/resources/architecture/legacy-cross-module-mapper-baseline.txt` 中涉及原 `com.athena.graph` 的全部历史豁免条目，并更新 `legacy-cycle-edges-baseline.txt`。

---

## 七、四阶段实施路线与验收标准

每个阶段均保持编译通过、全量测试通过、HTTP API 与数据库表结构兼容。

### 阶段 1：确立 ArchUnit 边界基线并剥离三个独立业务域

- **改动范围**：
  - 在 `ArchitectureGuardrailTest.java` 中增加 `approval`、`memory`、`run.scheduler` 与编排核心的单向依赖校验规则。
  - 迁出 `graph/interrupt`、`graph/controller/ApprovalTicketController.java`、`InterruptTicket*Entity/Mapper` 至 `com.athena.approval`。
  - 迁出 `graph/store` 至 `com.athena.memory`。
  - 迁出 `graph/scheduler` 至 `com.athena.run.scheduler`。
- **验收标准**：
  - `mvn test`（含 `ArchitectureGuardrailTest`）全量通过。
  - `legacy-cycle-edges-baseline.txt` 环路边数量减少或持平。
  - 审批、记忆同步、调度恢复相关集成测试全部通过。

### 阶段 2：消除 `ThreadLocal` 与双轨节点实现

- **改动范围**：
  - 定义 `ExecutionContext`、`NodeHandler`、`NodeHandlerRegistry` SPI。
  - 将 `graph/nodes` 与 `graph/middleware/tool` 按领域迁回 `llm`、`tool`、`sandbox`、`memory`、`conversation`，全部改为构造函数注入，删除 `NodeExecutionServices`。
  - 重构 `ConversationGraphFactory` 复用标准 `NodeHandler`，简化 `com.athena.run.graph` 适配层。
- **验收标准**：
  - 仓库中不再存在 `NodeExecutionServices` 类及节点层 `ThreadLocal` 服务查找。
  - 主对话、工具调用、人工审批中断/恢复、子代理派发、Studio 声明式图试跑集成测试全量通过。

### 阶段 3：引擎内核纯化与事件驱动解耦

- **改动范围**：
  - 将 `graph/core`、`graph/runtime`、`graph/dsl` 重组为 `com.athena.workflow.engine`，删除 `ExecutionRuntimeScope`，按聚合根收口 `core` 碎片文件。
  - 引入 `ExecutionEventListener`，将 `PostgresCqrsProjector` 拆分为 `ConversationMessageProjector`（`conversation`）、`ToolAuditProjector`（`tool`）、`StepMetricProjector`（`workflow.persistence`）；审批工单创建改为监听 `InterruptCommittedEvent`。
  - `DeclarativeGraphCompiler` 与校验器改为依赖 `ReferenceCatalog` SPI，移除对业务 Mapper 的直接依赖。
  - 拆解 `ApprovalTicketService`、`TimeTravelService`、`DeclarativeGraphValidator`。
- **验收标准**：
  - ArchUnit 断言通过：`com.athena.workflow.engine..` 对 Spring、MyBatis、Web、Security 及全部业务包依赖数为 0。
  - ArchUnit 断言通过：`com.athena.workflow.declarative..` 对业务具体 Mapper 依赖数为 0。
  - 全量后端测试与 Checkstyle 检查通过。

### 阶段 4：收敛对外门面与跨模块隔离固化

- **改动范围**：
  - 补齐 `WorkflowCommandFacade` 与 `WorkflowQueryFacade`。
  - 改造 `com.athena.eval`（`GraphTrialEvidenceCollector`、`EvalBranchDiffService` 等）与 `com.athena.run`（`RunService`、`RunQueryService`、`RunStreamService` 等），移除对 `workflow.persistence.entity` 与 `workflow.persistence.mapper` 的直接引用。
  - 清理 `legacy-cross-module-mapper-baseline.txt` 中原 `graph` 模块相关豁免条目。
  - 将 `com.athena.workflow.engine` 拆为独立 Maven 子模块 `athena-workflow-engine`（可选步骤）。
- **验收标准**：
  - ArchUnit 断言通过：除 `com.athena.workflow.persistence..` 外，全仓库无任何类引用 `workflow.persistence.entity..` 或 `workflow.persistence.mapper..`。
  - 全量后端集成测试、评测模块测试与前端 E2E 测试（Graph Studio、审批收件箱、会话分支）全量通过。
