# LLM 流式消费取消检查改造方案

- 优先级：P0
- 涉及模块：`llm/client`、`run/worker`、`run/mapper`
- 行号基准：改造前 `HEAD`（`666c190d`）

## 1. 问题

### 1.1 现状调用链

`RunExecutor.streamLlmRound` 每轮构造 `() -> runMapper.isRunOrParentCancelled(ctx.run)`，与 `cancelPollInterval` 一起传入 `OpenAiStreamingClient.stream`（[RunExecutor.java](../backend/src/main/java/com/athena/run/worker/RunExecutor.java#L363-L368)）。`RunMapper.isRunOrParentCancelled` 先查当前 Run 状态，子 Run 再查父 Run 状态，因此主 Run 每次调用执行 1 条 SQL、子 Run 每次调用执行 2 条 SQL（[RunMapper.java](../backend/src/main/java/com/athena/run/mapper/RunMapper.java#L458-L473)、[RunMapper.java](../backend/src/main/java/com/athena/run/mapper/RunMapper.java#L299-L303)）。

`OpenAiStreamingClient.stream` 已经通过 `scheduleCancellationWatch` 按 `cancelPollInterval` 异步轮询该 supplier，命中后置位 `cancelled` 并取消在途 `Call`、关闭流（[OpenAiStreamingClient.java](../backend/src/main/java/com/athena/llm/client/OpenAiStreamingClient.java#L301-L307)、[OpenAiStreamingClient.java](../backend/src/main/java/com/athena/llm/client/OpenAiStreamingClient.java#L379-L415)）。同时 `consumeStream` 在 `while (it.hasNext())` 内对每个 SSE chunk 调用 `checkAbortState(cancellationCheck, cancelled, totalTimedOut)`，后者在第 459 行同步执行 `cancellationCheck.getAsBoolean()`（[OpenAiStreamingClient.java](../backend/src/main/java/com/athena/llm/client/OpenAiStreamingClient.java#L432-L466)）。

一轮流式请求内，同步执行取消查询的位置如下：

| 阶段 | 代码位置 | 同步 SQL 次数（主 Run / 子 Run） |
| --- | --- | --- |
| 流开始前校验 | `validateStreamPreconditions` L342-L351 | 1 / 2 |
| 限流等待 | `stream` L308-L309 → `LlmRateLimiter.acquire` L382、`LocalLlmRateLimiterBackend` L89-L108、L200-L248 | 入口 1 / 2；等待期间按 50 ms 等待切片或 Redis 退避周期重复查询 |
| 建立流后、进入循环前 | `consumeStream` L444 | 1 / 2 |
| 每个 SSE chunk | `consumeStream` L447 → `checkAbortState` L459 | 1 / 2 |
| 循环结束后 | `consumeStream` L450（传入 `null`） | 0 / 0 |

设一轮消耗 `N` 个 chunk，在未命中取消的正常完成路径上，主 Run 执行 `N + 3` 条取消相关 SQL，子 Run 执行 `2N + 6` 条，尚未计入限流等待期间的重复查询。按 `MAX_STREAM_CHUNKS = 65_536`（[OpenAiStreamingClient.java](../backend/src/main/java/com/athena/llm/client/OpenAiStreamingClient.java#L56)）计算，主 Run 为 65,539 条、子 Run 为 131,078 条。

### 1.2 影响

1. 每个 chunk 的消费路径包含一次数据库往返（子 Run 为两次）。流式输出的处理时间从“累积器 + 事件发布”变为“数据库 RTT + 累积器 + 事件发布”，首字后的持续输出延迟随 DB 延迟波动。
2. 每次查询短暂占用一条 HikariCP 连接。当前连接池默认 `maximum-pool-size: 20`、`connection-timeout: 10000`（[application.yml](../backend/src/main/resources/application.yml#L11-L14)），该连接池同时服务 HTTP 请求、Run 心跳、事件查询与流式消费。chunk 数越多，连接占用时间越长；DB 变慢时在途流停留在查询中，进一步占用连接。
3. 同步 supplier 抛出的数据库异常没有在 `checkAbortState` 内捕获，会直接中断正常流式响应。异步 Watchdog 路径已捕获异常并在下一周期重试，两条路径的失败语义不一致。
4. 逐 chunk 检查相对既有 Watchdog 只降低了“连续输出期间的取消感知延迟”，代价是每次流式响应新增数百至数千次查询。阻塞读取、首包等待、空闲期间的取消一直由 Watchdog 负责，逐 chunk 检查没有覆盖这些场景。

## 2. 目标与边界

### 2.1 目标

1. `consumeStream` 的 chunk 消费循环只读取本流内的原子标志，不执行数据库查询、阻塞 IO 或加锁。
2. 每个流只有一个异步取消采样源：已有的 `scheduleCancellationWatch`。`totalTimedOut` 继续由总超时定时器驱动。
3. 取消判定、错误码映射、流与限流许可的释放、终态写入语义保持不变。
4. 本次改造不修改 `OpenAiStreamingClient.stream` 的公开签名，不修改 `RunExecutor` 的取消检查入口与 `RunMapper` 的取消状态语义。

### 2.2 边界

1. 不引入 Redis 取消事件总线（既有性能优化计划的 P0-2「Run 取消检测事件化」），但保留 `BooleanSupplier` 契约，后续接入无需再改消费循环。
2. 不调整 Watchdog 轮询间隔默认值、限流算法、总超时计算与 SSE 协议。
3. 不删除轮次边界、工具执行边界、`execute` 收尾处的数据库取消检查。这些检查不在逐 chunk 热路径，并承担状态迁移与租约所有权校验。
4. 不新增表、索引或配置项。

## 3. 方案设计

### 3.1 信号与职责

```mermaid
flowchart LR
    DB["runs.status（权威状态）"] -- "每 P 轮询 1/2 条 SQL" --> WD["scheduleCancellationWatch"]
    WD -- "命中后先置位" --> C["abortActiveStream：call.cancel + 关闭流"]
    WD -- "写 cancelled=true" --> LOOP["consumeStream：只读 cancelled / totalTimedOut"]
    TT["总超时定时器"] -- "写 totalTimedOut=true" --> C
    LOOP -- "llm_cancelled / llm_timeout" --> RE["RunExecutor：flush 用量 + markCancelled / markFailed"]
```

每个流维护两个单调标志，二者只由异步任务写入：

| 标志 | 唯一写入方 | 读取方 |
| --- | --- | --- |
| `cancelled` | `scheduleCancellationWatch` 在命中取消时置位（L401-L403） | `consumeStream` 的检查、限流等待检查、SDK 拦截器、`mapSdkException` |
| `totalTimedOut` | 总超时任务（L370-L376） | `consumeStream` 的检查、SDK 拦截器、`mapSdkException` |

`cancellationCheck` supplier 只保留两个调用点：

1. `validateStreamPreconditions`：每个流开始前同步检查 1 次，用于在已取消时提前失败，避免申请限流许可和发起 HTTP 请求。
2. `scheduleCancellationWatch`：按 `cancelPollInterval` 异步轮询。`checkInFlight` 仍保证同一流不重叠查询；命中时先置 `cancelled`，再取消在途请求。

### 3.2 取消检查调用点调整

| 位置 | 当前实现 | 改造后 |
| --- | --- | --- |
| `validateStreamPreconditions` L342-L351 | 同步调用 supplier | 保留，每轮 1 次 SQL |
| `LlmRateLimiter.acquire`（`stream` L308-L309、`buildAcquireRequest` L330-L340） | 传入数据库 supplier，等待期间反复查库 | 传入 `cancelled::get`（仅 `cancellationCheck != null` 时），只读原子标志 |
| `scheduleCancellationWatch` L379-L415 | 异步周期查库 | 保持不变 |
| `consumeStream` 建立流后 L444 | `checkAbortState(cancellationCheck, ...)` | `checkAbortState(cancelled, totalTimedOut)` |
| `consumeStream` 每个 chunk L447 | 同步查库 | `checkAbortState(cancelled, totalTimedOut)` |
| `consumeStream` 循环后 L450 | 已传 `null` | 保持不变，仅读原子标志 |
| `RunExecutor` 轮次边界、工具边界、收尾 | 数据库检查 | 保持不变 |

改造后，`consumeStream` 没有 supplier 参数，`checkAbortState` 没有 supplier 参数，逐 chunk 路径不再具备执行取消查询的入口。

### 3.3 OpenAiStreamingClient 改动

1. `stream` 在创建 `cancelled` 后派生限流等待使用的标志读取器：

```java
BooleanSupplier rateLimitCancellation = cancellationCheck != null ? cancelled::get : null;
ScheduledFuture<?> cancelFuture = scheduleCancellationWatch(
        cancellationCheck,
        requestedCancelPollInterval,
        cancelled,
        activeCallRef,
        activeStreamRef);
try (LlmRateLimiter.Permit ignored = rateLimiter.acquire(
        buildAcquireRequest(modelProfile, false, rateLimitCancellation))) {
    totalTimeoutFuture = scheduleTotalTimeout(totalTimeoutSec, totalTimedOut, activeCallRef,
            activeStreamRef);
    return consumeStream(sdkClient, params, listener, cancelled, totalTimedOut, activeStreamRef);
}
```

`cancellationCheck == null` 时仍向限流器传 `null`，使三参数 `stream` 重载的限流等待路径保持原有行为，不引入无意义的 50 ms 轮询。Watchdog 与限流许可的启动顺序不变：Watchdog 仍先于 `rateLimiter.acquire` 调度，限流等待期间发生的取消由 Watchdog 置位标志后被限流器观察到。

2. `consumeStream` 删除 `BooleanSupplier cancellationCheck` 形参，循环内只保留标志检查：

```java
activeStreamRef.set(streamResponse);
checkAbortState(cancelled, totalTimedOut);
Iterator<ChatCompletionChunk> it = streamResponse.stream().iterator();
while (it.hasNext()) {
    checkAbortState(cancelled, totalTimedOut);
    accumulator.acceptChunk(it.next());
}
checkAbortState(cancelled, totalTimedOut);
return accumulator.toResult();
```

3. `checkAbortState` 只读取两个原子标志，不再调用 supplier，也不再写 `cancelled`：

```java
private static void checkAbortState(AtomicBoolean cancelled, AtomicBoolean totalTimedOut) {
    if (cancelled.get()) {
        throw new LlmClientException("llm_cancelled", "LLM stream cancelled");
    }
    if (totalTimedOut.get()) {
        throw new LlmClientException("llm_timeout", "LLM stream total timeout");
    }
}
```

`cancelled` 的置位只保留在 Watchdog 内。`totalTimedOut` 与 `cancelled` 同时为真时仍先判定 `llm_cancelled`，与当前 `checkAbortState` 的判断顺序一致。

4. `scheduleCancellationWatch`、`scheduleTotalTimeout`、`buildSdkClient` 的 Cancel 拦截器、`abortActiveStream`、`mapSdkException` 均不修改。Watchdog 的异常捕获、`checkInFlight` 去重与 20 ms 最小轮询间隔保持不变。

### 3.4 RunExecutor 与 RunMapper

`RunExecutor.streamLlmRound` 保持现状，继续把数据库 supplier 与 `cancelPollInterval` 传入 `llmClient.stream`。替换实现后，该 supplier 只在流的入口校验与 Watchdog 轮询中被调用；调用发生在 Watchdog 的虚拟线程（`WATCH_TASK_EXECUTOR`）或调用线程的入口校验中，MyBatis mapper 通过 `SqlSessionTemplate` 按线程获取会话，现有线程模型不变。`RunEntity` 上被 supplier 读取的 `id`、`depth`、`parentRunId` 在流开始后不再变化。

以下数据库取消检查保留：

| 位置 | 作用 |
| --- | --- |
| `runLlmRounds` L280 | 每轮开始前终止已取消的 Run |
| `execute` L185 | 流式轮次全部结束后核对取消状态 |
| `handleToolCallsAfterLlmRound`、`ToolRoundCoordinator` L499/L536/L573 | 工具执行前与并发工具等待期间终止取消 |
| `saveReasoningIfPresent` L413、`handleLlmClientException` L460 | 状态写入失败或中断后的取消归因 |

这些检查位于轮次、工具边界与终态写入前，频次与工具调用次数或轮次相关，与 chunk 数无关；它们同时承担“取消状态决定终态”的职责，本次不改为纯内存标志。

`RunMapper.isRunOrParentCancelled` 与 `selectStatusById` 不改。DB 仍是取消状态的权威来源，Watchdog 查询失败时不会用内存状态代替数据库作出终态迁移。

### 3.5 与 Redis 取消事件总线的衔接

`OpenAiStreamingClient` 不依赖 Run 模型或 Redis，取消契约只有 `BooleanSupplier`。后续实现既有性能优化计划 P0-2 的 `RunCancelSignalBus` 后，`RunExecutor` 可以把 supplier 换成“本地信号优先、长周期数据库兜底”的实现；Watchdog 仍按 `cancelPollInterval` 读取 supplier，但常规路径只访问内存，消费循环与 `checkAbortState` 不需要再次修改。事件通知负责提前置位与缩短响应时间，终态仍由数据库条件更新与现有轮次边界检查裁决；Redis 不可用或事件丢失时由数据库轮询兜底。本次改造不实现该总线。

### 3.6 轮询间隔与取消延迟

`RunExecutor` 使用的轮询间隔由 `athena.workers.run.cancel-poll-seconds` 解析（默认 `1.0`，最小 50 ms，见 [application.yml](../backend/src/main/resources/application.yml#L131)、[RunWorkerProperties.java](../backend/src/main/java/com/athena/config/properties/RunWorkerProperties.java#L14-L40)）。`athena.llm.cancel-poll-interval-millis`（默认 1000 ms）仅在调用方未显式传入 `requestedCancelPollInterval` 时作为客户端的默认值；`RunExecutor` 每轮都显式传值。`ToolRoundCoordinator` 的并发工具等待循环也读取同一 `RunWorkerProperties.cancelPollInterval`（[ToolRoundCoordinator.java](../backend/src/main/java/com/athena/run/worker/ToolRoundCoordinator.java#L534-L540)），调整该配置会同时改变工具阶段的取消检测频率与数据库查询频率。

改造后取消检测延迟的上界为“下一个 Watchdog 周期 + 一次状态查询与中止开销”：

| `cancel-poll-seconds` | 单流 Watchdog SQL QPS（主 Run / 子 Run） | 正常 DB 下的取消感知上界 |
| --- | --- | --- |
| 1.0（默认） | 1 / 2 | 约 1 s + 查询耗时 |
| 0.5 | 2 / 4 | 约 0.5 s + 查询耗时 |
| 0.25 | 4 / 8 | 约 0.25 s + 查询耗时 |
| 0.1 | 10 / 20 | 约 0.1 s + 查询耗时 |

连续输出期间，改造前的取消通常在下一次 chunk 检查时被捕获，间隔取决于 token 到达速度；改造后统一受轮询周期约束。空闲、首包等待、阻塞读取期间两者均由 Watchdog 驱动，延迟不变。单流 Watchdog 若单次查询耗时超过周期，受 `checkInFlight` 限制，下一次有效查询顺延到前一次完成之后。

本次改造保持默认 `1.0 s`，不改变已有延迟预期。需要更短取消延迟时，优先通过事件总线提供内存信号；仅调整轮询周期会将数据库 QPS 按比例提高，并同时提高工具阶段查询频率。

## 4. 正确性分析

### 4.1 不变量

1. `cancelled` 从 `false` 单向变为 `true`，仅由当前流的 Watchdog 写入，不重置、不跨流共享。`totalTimedOut` 同理，仅由当前流的总超时任务写入。
2. `consumeStream` 的取消与超时分支只执行 `AtomicBoolean.get()`、比较与抛异常，不执行数据库、Redis、网络或锁操作。
3. 限流许可与流资源分别在两个 `try-with-resources` 中释放；Watchdog 仍先于限流许可调度，`buildSdkClient` 的拦截器在请求发起前检查 `cancelled`/`totalTimedOut`，覆盖“标志已置位但 active call 尚未创建”的窗口。
4. `mapSdkException` 的错误码优先级与当前一致：`cancelled` 优先于 `totalTimedOut`，随后才是供应商错误、线程中断、传输错误。
5. Watchdog 不执行任何状态迁移，只置位标志、取消请求并关闭流；终态由 `RunExecutor` 中带 worker、epoch、status 条件的 SQL 决定。

### 4.2 场景

| 场景 | 处理路径 | 结果 |
| --- | --- | --- |
| 调用前 Run 已处于 `cancelling`/`cancelled`，或父 Run 已 `failed`/`cancelling`/`cancelled` | `validateStreamPreconditions` 同步查询命中 | 直接抛 `llm_cancelled`，不申请限流许可、不发起 HTTP；与现状一致 |
| 限流等待期间取消 | Watchdog 在周期内置位 `cancelled`；限流器通过 `cancelled::get` 在等待切片（本地后端 50 ms）或下一次 Redis 退避重试时读取到标志 | 抛 `llm_cancelled`，`recordCancelled` 计数；若在置位前已取得许可，则 `consumeStream` 的进入检查抛错，许可由 `try-with-resources` 释放 |
| 请求已发起、首包等待或流读取阻塞期间取消 | Watchdog 置位后调用 `call.cancel()` 并关闭流，阻塞迭代抛出异常；`mapSdkException` 读取 `cancelled=true` | 映射为 `llm_cancelled`；`onCompleted` 不执行；流与许可释放 |
| 连续输出期间取消 | 下一个 Watchdog 周期置位并中止；消费循环在下一次检查看到 `cancelled`，或由取消导致的迭代异常提前退出 | 已进入 `acceptChunk` 的当前 chunk 可能完成回调，后续 chunk 不再消费；检测在 `toResult()` 前完成时不触发 `onCompleted` |
| 流在取消被观察前自然结束 | 流返回结果；`RunExecutor` 的轮次边界、`execute` L185 或工具边界查询仍会看到 DB 取消状态；`completeRunWithAnswer` 的 `markCompletedIfOwner` 要求 `status='running'` | 取消状态不会被完成写入覆盖；与现有“取消到达晚于最后一次检查”的终态竞争一致 |
| 总超时 | 总超时任务置位 `totalTimedOut` 并中止请求；`consumeStream` 或 `mapSdkException` 读取标志 | 映射为 `llm_timeout`；取消与超时同时置位时仍返回 `llm_cancelled` |
| Watchdog 查询抛异常 | `scheduleCancellationWatch` 捕获并记录 warn，`finally` 复位 `checkInFlight`，下一周期重试 | 当前流不因该异常失败（与改造前的同步查询路径不同）；取消检测最多顺延一个周期。数据库持续不可用时，心跳续租（[RunWorkerScheduler.java](../backend/src/main/java/com/athena/run/worker/RunWorkerScheduler.java#L286-L327)）、总超时与带 owner 条件的写入仍限制错误状态写入 |
| 流返回后 Watchdog 才完成一次在途查询 | 只修改本流已无人读取的局部标志并调用幂等的取消/关闭 | 不影响已返回结果；无跨流共享状态 |

## 5. 性能收益

设单轮流式耗时（从 Watchdog 调度到流关闭，含限流等待）为 `T` 秒，轮询间隔为 `P` 秒，chunk 数为 `N`，限流等待期间的额外查询记为 `Qwait`：

| 指标 | 改造前（每轮主 Run） | 改造后（每轮主 Run） |
| --- | --- | --- |
| 同步取消 SQL | `N + 3 + Qwait` | 入口 `1` 条 + Watchdog 至多 `⌈T/P⌉` 条 |
| 每 chunk 阻塞数据库往返 | 1 次 | 0 次 |
| 限流等待期间数据库查询 | 按等待切片或退避周期反复执行 | 0 次（只读原子标志） |
| 取消检测 | 连续输出时约下一 chunk；空闲时轮询周期 | 统一为至多一个轮询周期加查询/中止开销 |

子 Run 的每次 `isRunOrParentCancelled` 需要 2 条 SQL，上述数据库次数按 2 倍计。示例（`P = 1 s`，未计限流等待的额外查询）：

| N | T | 改造前主 Run | 改造后主 Run | 改造前子 Run | 改造后子 Run |
| --- | --- | --- | --- | --- | --- |
| 1,000 | 30 s | ≥ 1,003 | ≤ 31 | ≥ 2,006 | ≤ 62 |
| 2,000 | 60 s | ≥ 2,003 | ≤ 61 | ≥ 4,006 | ≤ 122 |
| 65,536 | 60 s | ≥ 65,539 | ≤ 61 | ≥ 131,078 | ≤ 122 |

收益体现在三处：

1. token 消费路径不再包含数据库 RTT，chunk 处理耗时不再受数据库延迟影响。
2. 数据库连接占用从“每 chunk 一次短占用”降为“每 `P` 一次短占用”，释放的连接可供 HTTP 请求、心跳与事件写入使用。
3. 查询次数与 chunk 数解耦，长回答、工具参数流式输出等高 chunk 数场景的数据库负载不再随 token 数增长。

Watchdog 自身仍每周期产生 1 次（主 Run）或 2 次（子 Run）查询；该基线在改造前已存在，若要继续消除，由 3.5 的事件总线路径处理。

## 6. 测试与验收

### 6.1 测试用例

新增与调整的测试沿用现有测试设施：本地 HTTP SSE 服务、真实 `LlmRateLimiter`、PostgreSQL/Redis 集成测试环境与 Watchdog 调度辅助方法，不引入 Mock。

1. `OpenAiStreamingClientTest`
   - 逐 chunk 不触发数据库取消检查：本地 SSE 服务快速输出 200 个 chunk，传入计数 `BooleanSupplier` 与远大于流耗时的 `requestedCancelPollInterval`（如 30 s），断言 supplier 调用次数为 1（仅入口校验），所有增量正常累积；改造前该次数为 `N + 3`。再以 50 与 200 个 chunk 各跑一次，断言调用次数相同。
   - 流中取消：沿用 `realtimeCancellationThrowsLlmCancelledAndSuppressesSubsequentDeltas`（[OpenAiStreamingClientTest.java](../backend/src/test/java/com/athena/llm/client/OpenAiStreamingClientTest.java#L368-L422)）的 40 ms 轮询设置，断言 `llm_cancelled`、后续增量不再回调、`onCompleted` 未调用。
   - 首包前取消：现有 `preHeaderCancellationThrowsLlmCancelledWithoutWaitingForHeaders`（[OpenAiStreamingClientTest.java](../backend/src/test/java/com/athena/llm/client/OpenAiStreamingClientTest.java#L690-L737)）继续通过。
   - 限流等待期间取消：占用模型并发许可后启动第二条流，放大 `rateLimitAcquireTimeoutMillis`，100 ms 后翻转取消标志，使用 25-50 ms 轮询，断言在远小于 acquire 超时的时间内抛 `llm_cancelled`。该用例验证限流器等待使用原子标志读取取消状态。
2. `OpenAiStreamingClientWatchdogTest`
   - 现有“阻塞取消检查不饿死总超时、不重入”用例（[OpenAiStreamingClientWatchdogTest.java](../backend/src/test/java/com/athena/llm/client/OpenAiStreamingClientWatchdogTest.java#L17-L95)）保持通过。
   - 新增 supplier 首次抛异常、下一次返回 true 的用例：断言异常被捕获、后续周期仍能置位 `cancelled`。
3. `RunExecutorTest`
   - 流中取消：本地 SSE 服务持续输出多个 chunk，期间把 `runs.status` 更新为 `cancelling`（测试配置 `cancelPollSeconds=0.1`），断言 Run 迅速进入 `cancelled`、工作线程退出、无 `RUN_COMPLETED` 事件。
   - 子 Run 受父 Run 取消：将父 Run 置为 `cancelling`，断言子 Run 的流在轮询周期内中止并进入 `cancelled`。
   - 查询次数与 chunk 数解耦：在 `RunIntegrationTestSupport.createSqlSession` 注入测试用 MyBatis 拦截器，统计 `RunMapper.selectStatusById` 执行次数；在流耗时相近的前提下分别输出 50 与 500 个 chunk，断言两次取消检查 SQL 次数处于同一量级且远小于 chunk 数（改造前随 chunk 数线性增长）。
   - 现有并行工具取消用例（`cancelsInFlightParallelToolsWhenRunMarkedCancelling`，[RunExecutorTest.java](../backend/src/test/java/com/athena/run/worker/RunExecutorTest.java#L943-L999)）保持通过。
4. 相关回归范围：`RunWorkerSchedulerTest`、`SubagentRoundPgIntegrationTest`、`OpenAiStreamingClientTest`、`OpenAiStreamingClientWatchdogTest`、`LlmRateLimiterTest`、`LlmRateLimiterRedisIntegrationTest`。前端无代码改动，现有取消交互与 SSE 展示用例需要回归。

### 6.2 验收标准

1. `consumeStream` 的循环体只出现 `cancelled.get()`、`totalTimedOut.get()` 与 accumulator 调用，不出现 `BooleanSupplier`、`RunMapper` 或任何 IO 调用。
2. 相同流耗时与轮询间隔下，50 与 500 个 chunk 的流式请求的取消检查 SQL 次数一致（允许一个 Watchdog 周期的误差）；取消检查 SQL 次数不随 chunk 数增长。
3. 流中取消在“一个轮询周期 + 500 ms 测试余量”内以 `cancelled` 结束；总超时仍以 `llm_timeout` 结束；取消与超时同时触发时仍为 `llm_cancelled`。
4. 取消发生在调用前、首包前、流阻塞、连续输出、限流等待五种时机时，均能终止流并释放连接与许可；`onCompleted` 不在取消被观察后触发。
5. 入口预检、轮次边界、工具边界、终态条件更新的既有测试全部通过，终态写入不因异步取消出现新的覆盖路径。

### 6.3 运行方式

```bash
mvn -f backend/pom.xml -Dtest=OpenAiStreamingClientTest,OpenAiStreamingClientWatchdogTest test
mvn -f backend/pom.xml -Dtest=RunExecutorTest test
mvn -f backend/pom.xml test
```

`RunExecutorTest` 需要可连接的 PostgreSQL 与 Redis，缺失时 `RunIntegrationTestSupport` 按现有策略跳过。性能验收以 6.1 的 SQL 计数用例为准，不依赖生产压测环境。

## 7. 实施顺序与风险

### 7.1 实施顺序

生产代码改动范围：

| 文件 | 方法 | 改动 |
| --- | --- | --- |
| `OpenAiStreamingClient.java` | `stream` L276-L328 | 派生限流等待用的标志读取器，调用 `buildAcquireRequest` 时传入；`consumeStream` 调用不再传 supplier |
| `OpenAiStreamingClient.java` | `consumeStream` L432-L453 | 删除 `cancellationCheck` 形参，循环内只保留原子标志检查 |
| `OpenAiStreamingClient.java` | `checkAbortState` L455-L466 | 只读 `cancelled`、`totalTimedOut`，不调用 supplier、不写 `cancelled` |
| `RunExecutor.java` | `streamLlmRound` L363-L368 | 不修改 |
| `RunMapper.java` | `isRunOrParentCancelled` L458-L473 | 不修改 |

实施步骤：

1. 修改 `OpenAiStreamingClient`：移除 `consumeStream`/`checkAbortState` 的 supplier 参数，限流等待改读 `cancelled::get`，保留入口预检与 Watchdog。
2. 更新并新增客户端测试（6.1 第 1、2 项），确认 `OpenAiStreamingClientTest` 与 `OpenAiStreamingClientWatchdogTest` 通过。
3. 增加 `RunExecutorTest` 的流中取消与 SQL 计数用例，运行相关集成测试与全量后端测试。
4. 实施完成后按 6.2 核对，不包含 `RunMapper` 与 `RunExecutor` 生产代码修改。

本改造没有数据库迁移、配置变更或公开接口变更，回滚范围为上述客户端代码与测试的单一提交。

### 7.2 风险

| 风险 | 影响 | 措施 |
| --- | --- | --- |
| 连续输出时的取消延迟由“下一 chunk”变为“下一 Watchdog 周期” | 用户在取消后最多再看到约一个周期的增量输出 | 默认周期保持 1 s；需要更低延迟时使用 3.5 的事件总线，不通过逐 chunk 查库实现 |
| 限流等待期间的取消延迟受 Watchdog 周期约束 | 等待限流许可的请求较改造前更晚感知取消 | 限流等待仍按原子标志提前于 acquire 超时退出；缩短周期或接入事件总线 |
| Watchdog 数据库查询异常不再终止流 | 数据库故障时的取消感知延后，流继续消耗 token | 现有异常捕获与下一周期重试；总超时、执行截止时间、心跳续租与 owner 条件写入限制状态错误 |
| 每个活跃流仍按周期产生 1/2 条 SQL | 高并发长流场景仍存在轮询放大 | 由 P0-2 事件总线消除；本次改造已去除与 chunk 数成正比的部分 |
| `checkInFlight` 在单次查询阻塞时跳过后续周期 | 数据库慢查询期间取消检测延迟超过一个周期 | 保持现有并发保护；查询耗时纳入监控，提取事件总线后不再依赖数据库轮询 |

### 7.3 后续演进

1. 按既有性能优化计划 P0-2 实现 `RunCancelSignalBus`，将 Watchdog 的 supplier 替换为本地信号读取加数据库兜底，消除每流每周期 1/2 条 SQL，并可在内存路径上降低轮询周期。
2. 将子 Run 的两次 `selectStatusById` 合并为一条带 `EXISTS` 或自连接的单行查询，并由 `RunMapper.isRunOrParentCancelled` 统一委托；该优化影响所有取消检查调用点，需单独验证父状态组合与记录缺失语义。
3. 为 Watchdog 查询耗时、取消置位到中止的延迟增加指标；当前 `MetricsConfig` 已具备接入基础，不在本次范围内。
