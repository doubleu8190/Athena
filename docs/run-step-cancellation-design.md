# Run 执行步骤化与取消信号处理设计

## 1. 背景与目标

### 1.1 现状问题
在当前 [RunExecutor.java](../backend/src/main/java/com/athena/run/worker/RunExecutor.java) 实现中，取消与中止检测分散在入口守卫（`checkEntryGuards`）、轮次循环顶部（`runLlmRounds`）、循环结束后以及各异常捕获分支中，存在以下问题：
- **检测盲区**：准备阶段、挂起恢复后、上下文组装前、高水位压缩后、思考落库前、工具轮次派发前及最终完成落库前缺乏统一的前置取消拦截。
- **耗时调用不响应取消**：`RunContextAssembler`、`MidRunContextCompactor` 与 `ContextEpisodeEngine` 调用 `LlmClient.complete` 时未携带 `ExecutionControl`，摘要模型调用期间无法实时中止，且 `ContextEpisodeEngine.callCompressionModel` 会吞掉运行时异常并回退。
- **结构耦合**：执行流程以长方法顺序调用与嵌套循环组织，后续新增步骤容易遗漏取消检查与中止收尾逻辑。

### 1.2 设计目标
1. 将 `RunExecutor` 全流程拆分为显式的阶段状态机（`RunStep` 枚举 + 统一驱动循环）。
2. 在每次阶段分派前强制执行统一的取消与中止守卫，采用“内存 `ExecutionControl` 优先 + 数据库 `runMapper.isRunOrParentCancelled` 兜底”的判定策略。
3. 将 `ExecutionControl` 透传至 `RunContextAssembler`、`MidRunContextCompactor`、`ContextEpisodeEngine` 及 `LlmClient.complete`，使上下文压缩阶段的摘要模型调用能够响应取消与中止信号。
4. 明确区分用户主动取消（`USER_CANCELLED`）与非取消中止（`LEASE_LOST` / `SHUTDOWN`），防止在租约丢失或停机排空时覆写数据库状态。
5. 保持外部协议与数据模型不变，仅在内部结构化日志中记录阶段与取消拦截信息。

---

## 2. 架构与阶段划分

### 2.1 执行阶段（`RunStep`）

| 阶段 | 输入前提 | 核心职责 | 正常流转目标 |
| :--- | :--- | :--- | :--- |
| `PREPARE` | 已获取 `ExecutionControl`，已初始化 `ExecutionState` | 校验剩余轮次上限（`remainingRounds > 0`）、发布 `RUN_STARTED`、子 Run 通知父 Run 进入 `RUNNING`、解析 `RuntimeModelProfile` 与 `SessionEntity`、执行已审批的常规工具/子智能体委派（`selectApprovedCalls`，不再因 `WAITING_FOR_INPUT` 挂起）并汇合未收敛子智能体 | `ASSEMBLE_CONTEXT`（等待子智能体或中止时终止） |
| `ASSEMBLE_CONTEXT` | 模型配置、会话信息就绪且无待恢复工具或待汇合子 Run | 列举可用工具、调用 `RunContextAssembler.assembleInitialContext`（透传 `ExecutionControl`）组装初始上下文、初始化 `ToolFailureCircuitBreaker` 与 `MessageTokenCache` | `LLM_ROUND` |
| `LLM_ROUND` | 初始上下文或上一轮上下文已就绪 | 校验轮次边界（`remainingRounds > 0` 且 `usedRounds < maxRounds`）、执行高水位上下文压缩（透传 `ExecutionControl`）、通过 `runMapper.incrementLlmRequestCountIfOwner` 原子预占轮次并校验租约归属、调用 `llmClient.stream`（透传 `ExecutionControl`）并累计用量与提示词缓存命中日志、持久化思考内容并判定本轮输出 | `COMPLETE`（有效文本答案）/ `LLM_ROUND`（空响应首次重试）/ `TOOL_ROUND`（包含工具调用）/ 终止（轮次耗尽、空响应再次出现、租约丢失或取消） |
| `TOOL_ROUND` | 本轮 LLM 返回了工具调用 | 持久化用量检查点、校验轮次上限与单轮工具数量上限、委托 `ToolRoundCoordinator.executeRound` 执行本轮工具 | `LLM_ROUND`（挂起或中止时终止） |
| `COMPLETE` | 已产生最终回答文本 `finalAnswerText` | 事务内落库最终助手消息与执行消息、标记 `COMPLETED`、删除上下文快照、发布 `RUN_COMPLETED`、触发子 Run 终态回填或自动标题 | 终止（`DONE`） |

阶段粒度说明：`LLM_ROUND` 内部不继续拆分。上下文压缩与流式模型调用均已透传 `ExecutionControl`，轮次预占（`incrementLlmRequestCountIfOwner`）与思考落库（`reasoningService.saveRound`）自带 `worker_id + execution_epoch` 条件校验，在 5 个阶段边界统一执行前置取消守卫已无取消盲区。

### 2.2 阶段流转图

```mermaid
flowchart TD
    Start["开始 execute()"] --> Prep["PREPARE"]
    Prep -->|"等待子智能体 / 租约丢失 / 取消"| Stop["退出"]
    Prep --> Assemble["ASSEMBLE_CONTEXT"]
    Assemble --> Llm["LLM_ROUND"]
    Llm -->|"轮次耗尽 / 空响应再次出现"| Fail["markFailed / 刷盘用量"]
    Llm -->|"租约丢失 / 取消"| Stop
    Llm -->|"有效文本答案"| Complete["COMPLETE"]
    Llm -->|"空响应首次重试"| Llm
    Llm -->|"包含工具调用"| Tool["TOOL_ROUND"]
    Tool -->|"挂起 / 租约丢失 / 取消"| Stop
    Tool -->|"继续下一轮"| Llm
    Complete --> Stop
    Fail --> Stop
```

### 2.3 状态载体（`ExecutionState`）

将原本拆分在 `ExecutionState` 与 `LoopContext` 中的运行时字段收敛到统一的 `ExecutionState` 中，供所有阶段读写：
- **基础标识与控制**：`run`、`runId`、`sessionId`、`subagentRun`、`workerId`、`epoch`、`control`、`options`、`startedNanos`。
- **预算与用量**：`maxRounds`、`usedRounds`、`usage`、`llmCallInFlight`、`emptyResponseRetried`。
- **流式推送状态**：`streamAllowed`、`streamOpen`、`deltaSequence`。
- **准备与上下文产物**：`modelProfile`、`session`、`tools`、`compressionListener`、`compressionPolicy`、`messages`、`executionPrefixEndIndex`、`toolsTokens`、`circuitBreaker`、`messageTokenCache`、`midRunState`、`rawToolOutputs`。
- **单轮临时产物**：`currentRound`（用于结构化日志与 `TOOL_ROUND`）、`lastLlmResult`、`finalAnswerText`。

说明：`remainingRounds` 改为由 `maxRounds - usedRounds` 动态计算，避免轮次推进后状态值失步。

### 2.4 前置约束与配套设计依赖

- 进入 `PREPARE` 阶段前，同批次的用户输入（`request_user_input`）与工具审批均已由用户统一决策并完成提交，因此 `PREPARE` 与 `ToolRoundCoordinator.executeApprovedTools` 不再包含 `WAITING_FOR_INPUT` 挂起分支。
- 用户输入与工具审批的同批次联合展示、统一等待状态与批量提交的全栈设计见配套文档 [unified-user-interaction-design.md](./unified-user-interaction-design.md)。

---

## 3. 阶段状态机驱动与前置取消守卫

### 3.1 驱动循环与流转指令（`StepTransition`）

定义内部流转结果 `StepTransition`，表达单个阶段的执行结局：
- `StepTransition.next(RunStep nextStep)`：推进至下一阶段。
- `StepTransition.done()`：正常结束、挂起退出或已处理终态/中止，退出驱动循环。

`RunExecutor.execute` 主体采用单层线性循环：

```java
RunStep currentStep = RunStep.PREPARE;
try {
    while (currentStep != null) {
        if (handleStopIfRequested(run, state, currentStep, shouldFlushUsage(currentStep))) {
            return;
        }
        StepTransition transition = dispatchStep(currentStep, state);
        currentStep = transition.nextStep();
    }
} catch (LlmClientException e) {
    handleLlmClientException(run, state, currentStep, e);
} catch (DomainException de) {
    handleDomainException(run, state, currentStep, de);
} catch (Exception e) {
    handleUnexpectedException(run, state, currentStep, e);
}
```

### 3.2 前置取消判定策略

`resolveStopReason(RunEntity run, ExecutionState state)` 统一遵循“内存优先 + DB 兜底”原则：
1. 读取 `state.control.stopReason()`。
2. 若返回非 `ExecutionStopReason.NONE`，直接采用该原因。
3. 若返回 `ExecutionStopReason.NONE`，查询 `runMapper.isRunOrParentCancelled(run)`：命中时返回 `ExecutionStopReason.USER_CANCELLED`，否则返回 `ExecutionStopReason.NONE`。

### 3.3 拦截后的收尾动作

`handleStopIfRequested(RunEntity run, ExecutionState state, RunStep step, boolean flushUsage)` 命中停止原因时按以下规则处理：
1. 调用 `Thread.interrupted()` 清除当前线程中断标志位，防止后续 JDBC 或 Redis 操作触发二次中断异常。
2. **`USER_CANCELLED`**：
   - 记录结构化日志：`run_cancelled_before_step run_id={} step={} round={} worker_id={} epoch={}`。
   - 若 `flushUsage` 为 `true`（用量已可能产生或发生变更的阶段：`LLM_ROUND`、`TOOL_ROUND`、`COMPLETE`），安全刷盘脏用量（`flushUsageIfDirtySafely`）。
   - 调用 `markCancelled(run)`，通过 `runMapper.markCancelledIfOwner` 条件更新状态并发布 `RUN_CANCELLED`。
3. **`LEASE_LOST` / `SHUTDOWN`**：
   - 记录结构化日志：`run_execution_aborted_without_cancel run_id={} step={} round={} worker_id={} epoch={} reason={}`。
   - 直接返回并退出执行线程，不覆写数据库中的 Run 状态。

### 3.4 异常出口统一收口

- **`LlmClientException`**：
  - 当错误码为 `llm_interrupted` 或 `llm_cancelled` 时，先执行 `Thread.interrupted()`，再调用 `resolveStopReason`。若为 `USER_CANCELLED`，记录包含 `step` 的日志、刷盘（`flushAfterException`）并调用 `markCancelled`；否则仅记录 `run_llm_interrupted_abort`（附带 `step` 与 `reason`）并退出。
  - 其余错误码按失败处理：刷盘并调用 `markFailed`。
- **`DomainException` 与通用 `Exception`**：
  - 若 `state.control.isAbortedWithoutUserCancel()`，先清除线程中断标志，记录包含 `step` 与 `reason` 的日志并直接退出。
  - 若 `resolveStopReason(run, state) == ExecutionStopReason.USER_CANCELLED`，先清除线程中断标志，刷盘后调用 `markCancelled`。
  - 其余情况按失败处理：刷盘并调用 `markFailed`。

---

## 4. 耗时步骤内部取消信号透传

### 4.1 `LlmClient` 与底层协议适配器

- [LlmClient.java](../backend/src/main/java/com/athena/llm/client/LlmClient.java)：
  - 新增 `LlmCompleteResult complete(RuntimeModelProfile runtime, LlmRequest request, ExecutionControl control)`。
  - 原有 `complete(RuntimeModelProfile runtime, LlmRequest request)` 保留为 `default` 方法，转发至 `complete(runtime, request, ExecutionControl.NONE)`。
- [LlmGatewayService.java](../backend/src/main/java/com/athena/llm/client/LlmGatewayService.java)：
  - 实现 `complete(..., ExecutionControl control)`：入口检查 `effectiveControl.isCancelled()`，命中时抛出 `LlmClientException("llm_cancelled", "LLM complete cancelled")`。
  - 在 `rateLimiter.acquire(buildAcquireRequest(runtime, true, effectiveControl::isCancelled))` 中传入取消判定谓词，支持限流排队期间即时中止。
  - 调用 `adapter.complete(...)` 时透传 `effectiveControl`。
- `LlmProtocolAdapter` 及其协议实现类（OpenAI / Anthropic 等）：
  - 为 `complete` 增加接收 `ExecutionControl` 的参数（保留转发重载以兼容现有测试）。
  - 在发起同步 HTTP 请求前绑定中止钩子（`control.bind(...)`），在取消或中断时立即取消/关闭底层连接并抛出 `llm_cancelled` 或 `llm_interrupted`。

### 4.2 上下文组装与压缩调用链

- [RunContextAssembler.java](../backend/src/main/java/com/athena/run/worker/RunContextAssembler.java)：
  - `assembleInitialContext` 及相关内部压缩入口新增 `ExecutionControl` 参数（保留原签名转发 `ExecutionControl.NONE`）。
  - 向下游 `ContextEpisodeEngine` 传递 `ExecutionControl`。
- [MidRunContextCompactor.java](../backend/src/main/java/com/athena/run/worker/MidRunContextCompactor.java)：
  - `compactIfNeeded` 新增 `ExecutionControl` 参数（保留原签名转发 `ExecutionControl.NONE`）。
  - 在 Microcompact、Autocompact 切换点检查 `control.isCancelled()`，若已取消则提前终止并抛出 `LlmClientException("llm_cancelled", "Context compaction cancelled")`；调用 `ContextEpisodeEngine` 时透传 `ExecutionControl`。
- [ContextEpisodeEngine.java](../backend/src/main/java/com/athena/run/worker/compression/ContextEpisodeEngine.java)：
  - 沿 `compressTurns` / `foldEpisodes` / `callCompressionModel` 等调用链透传 `ExecutionControl`。
  - 调用 `llmClient.complete(compProfile, req, effectiveControl)`。
  - 异常透传规则：在 `callCompressionModel` 中，若捕获到 `LlmClientException` 且错误码为 `llm_cancelled` 或 `llm_interrupted`，直接重新抛出；在进入回退逻辑前若 `effectiveControl.isCancelled()` 为 `true`，同样直接抛出 `LlmClientException("llm_cancelled", "Compression cancelled")`，避免取消场景误走摘要降级回退。

---

## 5. 可观测性与持久化边界

- **数据库**：不修改 `runs` 表结构，不新增阶段持久化字段。
- **事件流（SSE）**：不新增 `RunEventType` 枚举值，保持现有 `RUN_STARTED`、`RUN_COMPLETED`、`RUN_CANCELLED`、`RUN_FAILED` 事件契约。
- **日志**：在以下关键节点输出结构化日志（包含 `run_id`、`step`、`round`、`worker_id`、`epoch`、`reason`）：
  - 步骤前置守卫拦截用户取消（`run_cancelled_before_step`）。
  - 步骤前置守卫拦截租约丢失或停机中止（`run_execution_aborted_without_cancel`）。
  - LLM 取消/中断异常中止（`run_llm_cancelled`、`run_llm_interrupted_abort`）。

---

## 6. 涉及文件清单

| 文件 | 变更说明 |
| :--- | :--- |
| `backend/src/main/java/com/athena/run/worker/RunExecutor.java` | 引入 `RunStep`、`StepTransition`、统一 `ExecutionState` 与状态机驱动循环；将现有流程拆分为 5 个阶段方法；统一前置取消检查与异常出口；`PREPARE` 阶段移除 `WAITING_FOR_INPUT` 挂起分支。 |
| `backend/src/main/java/com/athena/run/worker/ToolRoundCoordinator.java` | `executeApprovedTools` 移除 `isRequestUserInputCall` 与 `handleApprovedUserInput` 分支，不再返回 `WAITING_FOR_INPUT`（同批次统一挂起改造见配套文档）。 |
| `backend/src/main/java/com/athena/llm/client/LlmClient.java` | `complete` 新增 `ExecutionControl` 重载。 |
| `backend/src/main/java/com/athena/llm/client/LlmGatewayService.java` | `complete` 接入入口取消检查、限流排队取消谓词与适配器透传。 |
| `backend/src/main/java/com/athena/llm/provider/protocol/LlmProtocolAdapter.java` 及实现类 | `complete` 支持 `ExecutionControl` 绑定中止钩子。 |
| `backend/src/main/java/com/athena/run/worker/RunContextAssembler.java` | 透传 `ExecutionControl` 至上下文压缩调用链。 |
| `backend/src/main/java/com/athena/run/worker/MidRunContextCompactor.java` | 透传 `ExecutionControl` 并在压缩分层边界响应取消。 |
| `backend/src/main/java/com/athena/run/worker/compression/ContextEpisodeEngine.java` | 透传 `ExecutionControl` 至 `llmClient.complete`，取消/中断异常直接上抛不触发回退。 |

---

## 7. 测试验证策略

均采用现有集成测试基础设施（真实 PostgreSQL、本地流式/同步 HTTP 模拟服务，不使用 Mock）：

1. **阶段前置取消拦截**：
   - 在 `PREPARE`、`ASSEMBLE_CONTEXT`、`LLM_ROUND`、`TOOL_ROUND`、`COMPLETE` 5 个阶段前分别触发用户取消（内存 `ExecutionControl` 与仅修改 DB 为 `cancelling` 两种路径），验证任务均在进入下一阶段前终止、状态收敛为 `cancelled`、不发布 `RUN_COMPLETED`。
2. **上下文压缩实时取消**：
   - 构造触发 `ContextEpisodeEngine` 摘要模型调用的上下文，在摘要请求阻塞期间触发 `ExecutionControl` 取消，验证 `LlmClient.complete` 被及时中止、`callCompressionModel` 不进入回退路径、`RunExecutor` 收敛为 `cancelled`。
3. **非取消中止隔离**：
   - 在步骤边界及 LLM/压缩调用中触发 `LEASE_LOST` 或 `SHUTDOWN`，验证执行线程退出且不覆写数据库中当前 Run 的状态（避免脑裂覆盖新 owner 状态）。
4. **状态查询次数回归**：
   - 回归现有 `RunExecutorTest.cancellationStatusQueriesDoNotScaleWithChunkCount`，确认状态机重构后状态查询次数仍仅随执行阶段/轮次增长，不随流式分块数量增长。
5. **回归测试范围**：
   - 运行 `RunExecutor`、`ToolRoundCoordinator`、`RunContextAssembler`、`MidRunContextCompactor`、`ContextEpisodeEngine` 及 `LlmGatewayService` 相关集成测试套件。
