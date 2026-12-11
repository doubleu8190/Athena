# 评测系统两阶段解耦与运行时隔离技术设计方案

状态：设计已确认，待实施。

---

## 1. 背景与现有问题诊断

结合当前评测模块与任务调度链路的代码实现（主要涉及 `EvalTrialRunner.java`、`EvalWorkerScheduler.java`、`EvalTrialMapper.java`、`LlmJudgeGrader.java`、`EvalRunService.java`、`RunWorkerScheduler.java`、`RunMapper.java`、`RunEventPublisher.java`），现行架构存在以下两类核心问题：

1. **阶段耦合与超时预算混用**：
   - `EvalTrialRunner.executeTrial` 在单次任务内顺序执行用例多轮对话与评分器（Grader / LLM Judge），两者共享同一个 `trialDeadline`（默认 `120s`）。
   - `LlmJudgeGrader` 硬编码单次裁判请求上限为 `60s` 且受剩余 `trialDeadline` 截断，导致长耗时用例挤占评判预算，或评判超时被混记为 `eval_trial_timeout`，无法精确区分执行慢与评判慢。
   - 阶段一产物（`sessionId`、`runIdsJson`、`latencyMs`、`trajectorySummary`）未在阶段间独立落库流转，无法独立控制执行与评判的并发度。
2. **调度与运行时隔离不彻底**：
   - `RunMapper` 中的 `reclaimExpiredCancellingRuns`、`failDeadlineExceededRuns`、`requeueExpiredRunningRuns` 与 `listReadyWaitingParentRunIds` 未过滤 `origin = 'user'`，导致线上 `RunWorkerScheduler` 的定时租约回收与父子 Run 唤醒会误触 `origin = 'eval'` 的评测 Run。
   - `RunExecutor` 与 `SubagentRunCoordinator` 在执行评测 Run 时仍通过 `RunEventPublisher.publish` 推送 Redis Stream 实时事件，对线上实时事件总线产生无意义负载。

### 本次设计范围与非目标（Non-Goals）

- **本次设计范围**：Trial 级异步两阶段拆分（状态机、双独立并发池、独立超时与耗时字段）、`RunWorkerScheduler` / `RunMapper` 严格 `origin = 'user'` 隔离、以及 `RunEventPublisher` 对 `origin = 'eval'` 保留落库但跳过 Redis/SSE 实时广播。
- **明确不做项**：
  - 不做评测 Worker 与线上 API/RunWorker 的进程/容器物理拆分。
  - 不做 `sessions` / `runs` / `messages` / `memories` 等主表的独立数据表或独立 Schema 拆分（继续沿用 `origin = 'eval'` 逻辑隔离）。
  - 不新增独立的 `OkHttpClient` 连接池，继续复用全局 `athenaOkHttpClient`（由评测双独立信号量控制并发上限）。
  - 暂不引入 Trial 级租约心跳与进程异常重启自愈。
  - 本次暂不新增「重新评判（Re-grade）」API/UI，但 `awaiting_grading` 状态与阶段一独立落库产物天然为后续重评留好扩展点。

---

## 2. 核心设计决策总览

| 维度 | 已确认设计决策 |
| --- | --- |
| **1. 两阶段粒度** | **Trial 级两阶段串行**：每个 Trial 独立拆分为阶段一（执行用例）与阶段二（评判），阶段一完成后立即落库进入待评判，无需等待同 `EvalRun` 下其他 Trial。 |
| **2. 调度衔接方式** | **数据库状态机驱动的异步两阶段**：阶段一完成后更新为 `awaiting_grading`，由 `EvalWorkerScheduler` 独立抢占进入阶段二评判。 |
| **3. 状态机流转** | `pending` -> `running`（阶段一执行中）-> `awaiting_grading`（待评判）-> `grading`（阶段二评判中）-> `completed` / `failed` / `timeout` / `cancelled`。阶段一失败或超时直接终态跳过阶段二；阶段二超时终态为 `timeout`（`error_message = "eval_grading_timeout"`），评分器异常终态为 `failed`。 |
| **4. 超时配置** | 保留 `trial_timeout_seconds`（默认 `120s`）专用于阶段一用例执行超时；新增 `grading_timeout_seconds`（默认 `120s`）专用于阶段二整体评判超时；移除 `LlmJudgeGrader` 的 `60s` 硬编码上限，改按 `gradingDeadline` 剩余时间约束。 |
| **5. 并发控制** | `EvalWorkerScheduler` 维护两套独立并发信号量：`maxConcurrency`（默认 `4`）控阶段一执行，`gradingMaxConcurrency`（默认 `4`）控阶段二评判，互不挤占。 |
| **6. 耗时指标** | `eval_trials` 新增 `grading_latency_ms` 列单独记录阶段二评判耗时；原有 `latency_ms` 保持仅记录阶段一用例执行耗时。 |
| **7. 调度隔离** | 补齐 `RunMapper` 租约回收与父子唤醒 SQL 的 `origin = 'user'` 过滤，彻底隔离 `RunWorkerScheduler` 与评测 Run；`EvalWorkerScheduler` 仅处理 `eval_trials` 与 `origin = 'eval'` 遗留产物回收。 |
| **8. 事件通道隔离** | 评测 Run（`origin = 'eval'`）保留 `run_events` 数据库落库以便排查明细，跳过 Redis Stream / SSE 实时广播与流式增量推送（`publishEphemeral`）。 |
| **9. 底层连接池** | 继续共用全局 `athenaOkHttpClient` 连接池，通过评测双并发信号量控制外部请求压力。 |

---

## 3. 评测两阶段异步架构设计（Trial 级串行）

### 3.1 Trial 状态机流转

```mermaid
flowchart LR
    P["pending (待执行)"] -->|"EvalWorkerScheduler 抢占 (阶段一信号量)"| R["running (阶段一: 用例执行中)"]
    P -->|"手动取消 / 预算熔断"| C["cancelled (已取消)"]

    R -->|"执行成功"| AG["awaiting_grading (待评判)"]
    R -->|"执行异常"| F1["failed (执行失败)"]
    R -->|"超过 trialDeadline"| T1["timeout (eval_trial_timeout)"]

    AG -->|"EvalWorkerScheduler 抢占 (阶段二信号量)"| G["grading (阶段二: 评判中)"]
    AG -->|"手动取消 / 预算熔断"| C

    G -->|"评判完成"| OK["completed (已完成)"]
    G -->|"评分器异常"| F2["failed (评判失败)"]
    G -->|"超过 gradingDeadline"| T2["timeout (eval_grading_timeout)"]
```

### 3.2 阶段一：用例执行阶段（`EvalTrialRunner.executeTrialPhase`）

1. **触发与校验**：
   - `EvalWorkerScheduler` 通过 `evalTrialMapper.claimNextPendingTrial()` 抢占 `status = 'pending'` 的 Trial（`FOR UPDATE SKIP LOCKED`），原子更新为 `running`。
   - 检查所属 `EvalRunEntity` 状态，若为 `cancelled` 或 `budget_exceeded`，直接标记 Trial 为 `cancelled`。
2. **上下文初始化与超时计算**：
   - 创建 `origin = 'eval'` 的隔离 `SessionEntity`，播种 `initialMemories` 与克隆附件。
   - 阶段一超时读取 `BudgetConfig.trialTimeoutSeconds()`，缺省使用 `AthenaProperties.Eval.defaultTrialTimeoutSeconds`（默认 `120s`），计算 `trialDeadline = trialStarted.plusSeconds(timeoutSeconds)`。
3. **多轮自驱动执行与落库**：
   - 顺序执行 `userTurns`，驱动 `RunExecutor` 与子 Agent（`executeEvalRunToTerminal`），自动处理工具 Mock 与审批/输入中断。
   - 统计 `latencyMs`（仅阶段一耗时）、`toolCalls`、`finalReply`、`trajectorySummary`、阶段一 `inputTokens` / `outputTokens` / `totalCostUsd`。
   - 若执行失败或超过 `trialDeadline`，直接置终态（`failed` 或 `timeout`，`errorMessage = "eval_trial_timeout"`），**跳过阶段二**。
   - 若执行成功，将上述产物连同 `status = 'awaiting_grading'` 落库（不写入 `finishedAt`）。
4. **资源回收与汇总**：
   - 在 `finally` 块中立即调用 `terminateUnfinishedEvalRuns(trialId)` 与 `cleanupEvalMemories(trialId)` 释放阶段一临时资源，确保记忆清理不拖延到阶段二。
   - 调用 `evalRunService.refreshRunSummary(evalRunId)` 更新已消耗 Token/费用，并检查是否触发 `budget_exceeded` 熔断。

### 3.3 阶段二：评判阶段（`EvalTrialRunner.gradeTrialPhase`）

1. **触发与重建上下文**：
   - `EvalWorkerScheduler` 通过新增的 `evalTrialMapper.claimNextAwaitingGradingTrial()` 抢占 `status = 'awaiting_grading'` 的 Trial（`FOR UPDATE SKIP LOCKED`），原子更新为 `grading`。
   - 从数据库重建 `TrialEvidence`：加载 `EvalRunEntity`（获取 `judgeConfig` 与 `budgetConfig`）、`EvalVersionCaseEntity`（获取 `payload`、`turns`、`graders`）、按 `sessionId` 查询 `RunToolCallEntity` 列表与 `finalReply`。
2. **独立超时控制**：
   - 读取 `BudgetConfig.gradingTimeoutSeconds()`，缺省使用 `AthenaProperties.Eval.defaultGradingTimeoutSeconds`（默认 `120s`），计算 `gradingDeadline = gradingStarted.plusSeconds(gradingTimeoutSeconds)`。
   - `LlmJudgeGrader` 移除原有的 `Math.min(60, ...)` 硬编码上限，单次裁判请求超时直接按 `Duration.between(now, evidence.deadline())` 计算剩余秒数；若剩余时间 `<= 0` 直接抛出 `eval_grading_timeout`。
3. **评分汇总与终态落库**：
   - 调用 `graderEngine.evaluateAndPersist(evidence)` 执行规则断言与 LLM Judge。
   - 累加阶段二产生的 `llm_judge` 输入/输出 Token 及 `totalCostUsd` 到 Trial 现有累计值。
   - 记录 `gradingLatencyMs = (System.nanoTime() - gradingStartNs) / 1_000_000L`。
   - 若超过 `gradingDeadline` 或触发 `eval_grading_timeout`，置 `status = 'timeout'`、`autoScore = 0`、`autoPassed = false`、`finalPassed = false`、`errorMessage = "eval_grading_timeout"`。
   - 若 `outcome.hasGraderError()`，置 `status = 'failed'`、`errorMessage = outcome.graderErrorMessage()`。
   - 否则置 `status = 'completed'`，写入 `autoScore`、`autoPassed`、`finalPassed` 与 `finishedAt`。
   - 在 `finally` 块中调用 `evalRunService.refreshRunSummary(evalRunId)` 刷新聚合指标并在全部 Trial 终态时流转 `EvalRunEntity` 状态。

### 3.4 取消与预算熔断处理

- `EvalTrialMapper` 中的取消方法（`cancelPendingTrials` 扩展或重命名为 `cancelUnfinishedQueuedTrials`）更新条件由 `status = 'pending'` 扩展为 `status IN ('pending', 'awaiting_grading')`，确保手动取消或触发 `budget_exceeded` 时，尚未进入阶段二评判的 Trial 也能立即被取消。
- `EvalRunService.TERMINAL_TRIAL_STATUSES` 保持 `Set.of("completed", "failed", "timeout", "cancelled")` 不变，`pending`、`running`、`awaiting_grading`、`grading` 均视为非终态。

---

## 4. 评测与普通任务的调度及运行时隔离设计

### 4.1 隔离架构图

```mermaid
flowchart TB
    subgraph UserPath["普通任务链路 (origin = 'user')"]
        RWS["RunWorkerScheduler<br/>(仅抢占与回收 origin = 'user')"]
        RE_U["RunExecutor / SubagentRunCoordinator"]
        PUB_U["RunEventPublisher<br/>(写 run_events + 推 Redis Stream/SSE)"]
        RWS --> RE_U --> PUB_U
    end

    subgraph EvalPath["评测任务链路 (origin = 'eval')"]
        EWS["EvalWorkerScheduler<br/>(双独立信号量 + eval 产物回收)"]
        S1["阶段一信号量 (maxConcurrency=4)<br/>claim status='pending'"]
        S2["阶段二信号量 (gradingMaxConcurrency=4)<br/>claim status='awaiting_grading'"]
        TR1["EvalTrialRunner.executeTrialPhase<br/>(自驱动 RunExecutor, streamAllowed=false)"]
        TR2["EvalTrialRunner.gradeTrialPhase<br/>(EvalGraderEngine / LlmJudgeGrader)"]
        PUB_E["RunEventPublisher<br/>(仅写 run_events, 跳过 Redis Stream/SSE)"]

        EWS --> S1 --> TR1 --> PUB_E
        EWS --> S2 --> TR2
    end

    subgraph SharedInfra["受控共享基础设施"]
        DB[("PostgreSQL<br/>(runs / eval_trials / run_events)")]
        HTTP["全局 OkHttpClient<br/>(受评测信号量限流)"]
    end

    PUB_U --> DB
    PUB_E --> DB
    RE_U --> HTTP
    TR1 --> HTTP
    TR2 --> HTTP
```

### 4.2 `RunMapper` 与 `RunWorkerScheduler` 严格隔离

当前 `RunMapper.claimNextQueuedRun` 已包含 `AND origin = 'user'`，但租约回收与父子唤醒 SQL 仍会扫描全表。需为以下 4 个 SQL 补齐 `origin = 'user'` 过滤：

1. `reclaimExpiredCancellingRuns`：增加 `AND origin = 'user'`。
2. `failDeadlineExceededRuns`：增加 `AND origin = 'user'`。
3. `requeueExpiredRunningRuns`：增加 `AND origin = 'user'`。
4. `listReadyWaitingParentRunIds`：增加 `AND p.origin = 'user'`。

由此保证线上 `RunWorkerScheduler` 在任何场景下都不会触碰、修改或误唤醒 `origin = 'eval'` 的评测 Run。`EvalWorkerScheduler` 保持独立调度，仅通过 `reclaimOrphanedEvalArtifacts` 清理终态 Trial 遗留的 `origin = 'eval'` 工件。

### 4.3 `EvalWorkerScheduler` 双独立并发池

- 在 `EvalWorkerScheduler` 中维护两个独立的 `Semaphore`：
  - `executionConcurrencyLimiter`：容量取 `athena.eval.max-concurrency`（默认 `4`），负责轮询派发 `claimNextPendingTrial()`。
  - `gradingConcurrencyLimiter`：容量取 `athena.eval.grading-max-concurrency`（默认 `4`），负责轮询派发 `claimNextAwaitingGradingTrial()`。
- 每次 `pollAndDispatch()` 先执行 `reclaimOrphanedEvalArtifacts()`，再分别尝试填满阶段一与阶段二并发槽位，使用独立命名的虚拟线程（`eval-trial-exec-<id>` 与 `eval-trial-grade-<id>`）执行，互不阻塞。

### 4.4 `RunEventPublisher` 事件通道隔离

- 目标：对 `origin = 'eval'` 的 Run **保留 `run_events` 表落库**（方便排查评测过程明细），**跳过 Redis Stream / SSE 实时广播与流式增量事件**。
- 实现方式：
  - 在 `RunEventPublisher` 中提供控制实时广播的重载或上下文开关（例如 `publish(runId, sessionId, type, payload, boolean realtimeBroadcast)`，默认 `true`），并在 `RunExecutor` 与 `SubagentRunCoordinator` 中根据 `!"eval".equals(run.getOrigin())` 传入 `realtimeBroadcast` 标志，避免每次发事件额外查询数据库。
  - `EvalTrialRunner` 在驱动 `RunExecutor` 时固定保持 `streamAllowed = false`，且 `RunEventPublisher.publishEphemeral` 仅在允许流式广播时执行。

---

## 5. 数据库变更与代码改动清单

### 5.1 Flyway 数据库迁移脚本（`V2__eval_two_phase_grading.sql`）

```sql
ALTER TABLE eval_trials
    DROP CONSTRAINT ck_eval_trials_status,
    ADD CONSTRAINT ck_eval_trials_status
        CHECK (status IN ('pending', 'running', 'awaiting_grading', 'grading', 'completed', 'failed', 'timeout', 'cancelled'));

ALTER TABLE eval_trials
    ADD COLUMN grading_latency_ms BIGINT;
```

### 5.2 后端文件改动清单

| 文件路径 | 改动要点 |
| --- | --- |
| `backend/src/main/java/com/athena/config/AthenaProperties.java` | `Eval` 配置类新增 `gradingMaxConcurrency`（默认 `4`）与 `defaultGradingTimeoutSeconds`（默认 `120`）。 |
| `backend/src/main/java/com/athena/eval/model/EvalRunModels.java` | `BudgetConfig` 新增 `@Min(1) Integer gradingTimeoutSeconds`。 |
| `backend/src/main/java/com/athena/eval/entity/EvalTrialEntity.java` | 新增 `gradingLatencyMs` 字段及 getter/setter。 |
| `backend/src/main/java/com/athena/eval/model/EvalTrialModels.java` | Trial 详情/列表响应 DTO 新增 `gradingLatencyMs` 映射。 |
| `backend/src/main/java/com/athena/eval/mapper/EvalTrialMapper.java` | 新增 `claimNextAwaitingGradingTrial()`；`cancelPendingTrials` 扩展取消 `pending` 与 `awaiting_grading`；`reclaimOrphanedEval*` 保持终态回收语义不变。 |
| `backend/src/main/java/com/athena/eval/worker/EvalWorkerScheduler.java` | 拆分为双独立 `Semaphore`（执行池 + 评判池），分别派发 `executeTrialPhase` 与 `gradeTrialPhase`。 |
| `backend/src/main/java/com/athena/eval/worker/EvalTrialRunner.java` | 将 `executeTrial` 拆分为 `executeTrialPhase` 与 `gradeTrialPhase`；支持从 DB 重建 `TrialEvidence`；使用独立 `trialDeadline` 与 `gradingDeadline`，分别产出 `eval_trial_timeout` 与 `eval_grading_timeout`。 |
| `backend/src/main/java/com/athena/eval/grader/LlmJudgeGrader.java` | 移除 `60s` 硬编码上限，按 `evidence.deadline()` 剩余时间计算裁判超时，超时抛出 `eval_grading_timeout`。 |
| `backend/src/main/java/com/athena/eval/service/EvalRunService.java` | `budget_exceeded` 校验与手动取消同步作用于 `awaiting_grading` 状态；预算校验允许 `gradingTimeoutSeconds > 0`。 |
| `backend/src/main/java/com/athena/run/mapper/RunMapper.java` | `reclaimExpiredCancellingRuns`、`failDeadlineExceededRuns`、`requeueExpiredRunningRuns`、`listReadyWaitingParentRunIds` 补齐 `origin = 'user'` 过滤。 |
| `backend/src/main/java/com/athena/run/service/RunEventPublisher.java` | 支持跳过 Redis Stream 实时广播（保留 `run_events` 落库）。 |
| `backend/src/main/java/com/athena/run/worker/RunExecutor.java` & `SubagentRunCoordinator.java` | 发布事件时根据 `!"eval".equals(run.getOrigin())` 控制是否推送实时广播。 |

### 5.3 前端文件改动清单

| 文件路径 | 改动要点 |
| --- | --- |
| `frontend/src/features/evals/model.ts` | `EvalTrial` 模型补充 `grading_latency_ms?: number \| null`；状态徽章/文案支持 `awaiting_grading`（待评判）与 `grading`（评判中）。 |
| `frontend/src/features/evals/AdminEvalsPage.tsx` | Trial 详情展示 `grading_latency_ms`（评判耗时）；预算 JSON 示例 placeholder 补充 `"grading_timeout_seconds": 120`。 |
| `frontend/src/features/evals/adminEvals.test.tsx` | 补充新状态渲染与评判耗时展示测试断言。 |

---

## 6. 实施步骤与测试验证计划

### 6.1 分阶段实施顺序

1. **数据库与配置模型**：新增 `V2__eval_two_phase_grading.sql`，更新 `AthenaProperties`、`EvalRunModels`、`EvalTrialEntity`、`EvalTrialModels`。
2. **运行时隔离改造**：更新 `RunMapper`（补全 `origin = 'user'` 过滤）、`RunEventPublisher`、`RunExecutor` 与 `SubagentRunCoordinator`（`origin = 'eval'` 跳过 Redis/SSE 广播）。
3. **两阶段执行与调度**：更新 `EvalTrialMapper`、`LlmJudgeGrader`、`EvalTrialRunner`、`EvalWorkerScheduler`、`EvalRunService`。
4. **前端适配与测试**：更新 `frontend/src/features/evals/*` 并补充前后端自动化测试。

### 6.2 关键测试验证点

- **阶段一与阶段二超时隔离**：
  - 阶段一耗时接近 `trial_timeout_seconds` 但未超时时，进入 `awaiting_grading`，阶段二仍拥有完整的 `grading_timeout_seconds` 预算。
  - 阶段一超时直接进入 `timeout`（`error_message = "eval_trial_timeout"`），不触发阶段二评判。
  - 阶段二超时进入 `timeout`（`error_message = "eval_grading_timeout"`），保留阶段一已记录的 `latency_ms` 并记录 `grading_latency_ms`。
- **取消与预算熔断**：处于 `awaiting_grading` 状态的 Trial 在手动取消或触发 `budget_exceeded` 时能正确转为 `cancelled`。
- **双并发池隔离**：阶段一并发池打满时，已处于 `awaiting_grading` 的 Trial 仍可被阶段二并发池正常抢占评判，互不阻塞。
- **普通任务与评测任务隔离**：
  - `RunWorkerScheduler` 租约回收与父子唤醒 SQL 不触碰 `origin = 'eval'` 的 Run。
  - 评测 Run 执行过程中 `run_events` 正常写入数据库，但不触发 Redis Stream 广播。
