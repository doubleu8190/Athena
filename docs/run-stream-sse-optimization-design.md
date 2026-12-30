# Run SSE 流式订阅与 Redis 连接复用优化设计方案

## 1. 背景与目标

### 1.1 现状问题

当前代码库中的 Run SSE 流式订阅实现存在以下问题：

| 问题 | 定位 | 影响 |
| :--- | :--- | :--- |
| SSE 长连接无超时 | [RunStreamService.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/service/RunStreamService.java#L173) | `new SseEmitter(0L)` 永不超时；客户端异常半开连接、代理滞留或长耗时异常 Run 会长期占用虚拟线程与内存。 |
| 每 SSE 独占非共享物理 Redis 连接 | [RedisStreamConfig.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/config/RedisStreamConfig.java#L53-L55)、[RunStreamService.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/service/RunStreamService.java#L336-L352) | 每个活跃 SSE 会话通过 `setShareNativeConnection(false)` 独立占用 1 条物理 Redis 连接执行 `XREAD BLOCK`，并发 SSE 连接数与 Redis 物理连接数呈 1:1 线性增长；同一 `runId` 多标签页打开时重复占用多条阻塞连接。 |
| 缺乏并发连接上限 | [RunStreamService.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/service/RunStreamService.java#L165-L189) | 缺少单实例全局与单用户维度的并发连接配额，突发重连或单用户多开会持续消耗实例异步连接、数据库连接池与 Redis 连接资源。 |

### 1.2 设计目标

1. 将 SSE 实时订阅所需的物理 Redis 连接数从 $O(N_{\text{SSE}})$ 降至可配置的固定常数 $O(M)$（默认 `1` 条 Pub/Sub 订阅连接 + 全局共享非阻塞 `StringRedisTemplate` 连接）。
2. 为单次 SSE 长连接引入可配置的最大生命周期上限，到期后服务端主动结束连接，由前端携带 `Last-Event-ID` 自动续传。
3. 引入单实例全局与单用户维度的 SSE 并发连接上限及超限拒绝策略。
4. 兼容单机 Redis、Redis Sentinel、Redis Cluster 及后端多实例水平扩展。

### 1.3 范围边界

以下内容不在本次优化范围内：

- 前端 [sse.ts](file:///Users/xqy/Documents/code/athena/frontend/src/shared/api/sse.ts) 与 [useRunStream.ts](file:///Users/xqy/Documents/code/athena/frontend/src/features/chat/useRunStream.ts) 的客户端实现（保持零改动，复用现有重连、退避与游标续传逻辑）。
- 跨后端实例的分布式 SSE 并发配额计数。
- 既有 SSE 帧格式与版本化游标协议（`v1:{instanceId}:{redisStreamId}`）。

---

## 2. 总体架构与组件职责

### 2.1 数据流

采用 **Redis Pub/Sub 分片通知唤醒 + 共享连接非阻塞拉取** 架构：

```mermaid
flowchart TD
    Publisher["RunEventPublisher / RunStreamEpochRegistry"] -->|"Lua 脚本原子执行 XADD + PUBLISH(channel, runId)"| Redis["Redis Stream + 分片 Pub/Sub 频道"]
    Redis -->|"M 条固定 Pub/Sub 连接 (默认 M = 1)"| Hub["RunStreamNotificationHub (进程内按 runId 维护订阅者)"]
    Hub -->|"O(1) 唤醒对应 runId 的内存信号"| Loop["RunStreamService SSE 虚拟线程循环"]
    Loop -->|"被唤醒或超时 (readBlockMs) 后非阻塞 XRANGE"| SharedRedis["全局共享 StringRedisTemplate"]
    SharedRedis --> Loop
    Loop -->|"推送 SSE 帧"| Emitter["SseEmitter -> 前端 sse.ts"]
```

### 2.2 核心组件职责与装配方式

| 组件 | 职责 | 装配方式 |
| :--- | :--- | :--- |
| `RunStreamProtocol` | 定义分片 Pub/Sub 通知频道命名规则与路由计算方法 | 静态工具类 |
| `RunEventPublisher` | 在 `APPEND_DELTA_SCRIPT` 与 `APPEND_RUN_EVENT_SCRIPT` Lua 脚本中执行 `XADD` 后同步执行 `PUBLISH` | Spring `@Component`，注入 `RunStreamProperties` |
| `RunStreamEpochRegistry` | 在 `REGISTER_SCRIPT` Lua 脚本中写入 `epoch_started` 后同步执行 `PUBLISH` | Spring `@Service`，注入 `RunStreamProperties` |
| `RunStreamNotificationHub` | 进程内按 `runId` 维护订阅句柄集合，接收 Pub/Sub 消息后合并唤醒本地 SSE 会话 | Spring `@Component` |
| `RedisStreamConfig` | 移除 `BlockingRedisConnectionProvider`，通过 `RunStreamPubSubRegistrar` 创建并管理 `M` 个分片 `RedisMessageListenerContainer` | Spring `@Configuration` |
| `RunStreamService` | 执行并发配额校验、超时控制、非阻塞 `XRANGE` 增量拉取、周期数据库对账、心跳发送与停机清理 | Spring `@Service`，实现停机清理钩子 |

---

## 3. Redis Pub/Sub 分片唤醒与共享非阻塞拉取设计

### 3.1 分片频道命名与路由

在 [RunStreamProtocol.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/service/RunStreamProtocol.java) 中定义通知频道协议：

- 频道前缀：`athena:run:stream-notify`
- 分片频道格式：`athena:run:stream-notify:{shard}`
- 路由规则：
  - 当 `notifyPubSubConnections == 1` 时，固定使用 `athena:run:stream-notify:0`。
  - 当 `notifyPubSubConnections > 1` 时，分片号为 `Math.floorMod(runId.hashCode(), notifyPubSubConnections)`。
- 消息负载：UTF-8 编码的 `runId` 字符串（约 30~60 字节）。

单条通知负载体积小，回调内仅执行 `ConcurrentHashMap` 查找与内存信号释放。默认配置 `notifyPubSubConnections = 1` 即可满足常规吞吐；当单实例推送频率进一步升高时，可通过配置将 `notifyPubSubConnections` 调整为 `2` 或 `4` 等正整数，使多条物理连接并行利用多个 Netty EventLoop 线程，降低单连接读取排队延迟。

### 3.2 发布端原子 Lua 脚本改造

在写入 Redis Stream 的三处 Lua 脚本中追加 `PUBLISH` 指令，在单次原子脚本内完成写入与通知，避免额外网络 RTT：

1. [RunEventPublisher.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/service/RunEventPublisher.java#L64-L101) — `APPEND_DELTA_SCRIPT`：
   - 新增参数 `ARGV[9]` 传入 `RunStreamProtocol.notifyChannel(runId, notifyPubSubConnections)`。
   - 在 `XADD` 与 `HSET` 完成后执行 `redis.call('PUBLISH', ARGV[9], ARGV[8])`。
   - `DUP` 幂等重放分支不重复执行 `PUBLISH`。
2. [RunEventPublisher.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/service/RunEventPublisher.java#L107-L113) — `APPEND_RUN_EVENT_SCRIPT`：
   - 新增参数 `ARGV[3]` 传入分片通知频道名。
   - 在 `XADD` 完成后执行 `redis.call('PUBLISH', ARGV[3], ARGV[1])`。
3. [RunStreamEpochRegistry.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/service/RunStreamEpochRegistry.java#L31-L75) — `REGISTER_SCRIPT`：
   - 新增参数 `ARGV[6]` 传入分片通知频道名。
   - 在 `XADD`（`epoch_started`）与 `SET` 完成后执行 `redis.call('PUBLISH', ARGV[6], ARGV[4])`。

### 3.3 进程内唤醒中心（`RunStreamNotificationHub`）

新增 `com.athena.run.service.RunStreamNotificationHub`：

- 订阅索引：`ConcurrentHashMap<String, Set<RunWakeupSignal>> subscribersByRunId`，使用 `ConcurrentHashMap.newKeySet()` 存储同一 `runId` 下的多个活跃 SSE 会话信号。
- 信号合并（`RunWakeupSignal`）：内部持有 `Semaphore(0)` 与 `AtomicBoolean signaled`。`wake()` 通过 `signaled.compareAndSet(false, true)` 仅在未置位时释放 1 个许可，将高频连续到达的 `PUBLISH` 通知合并为单次唤醒；`await(long timeoutMs)` 等待前重置 `signaled` 状态。
- 订阅句柄（`Subscription`）：实现 `AutoCloseable`，注销时从集合移除对应信号，并在集合为空时通过 `subscribersByRunId.computeIfPresent(...)` 原子清理空条目。
- 广播接口：`notifyRun(String runId)` 按 `runId` O(1) 唤醒所有本地订阅会话；`wakeAll()` 用于进程停机或连接状态变更时批量唤醒。

### 3.4 订阅连接管理（`RedisStreamConfig`）

改造 [RedisStreamConfig.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/config/RedisStreamConfig.java)：

- 移除 `BlockingRedisConnectionProvider` 以及 `setShareNativeConnection(false)` 的独立 `LettuceConnectionFactory`。
- 新增 `RunStreamPubSubRegistrar`（实现 `SmartLifecycle` 与 `DisposableBean`），依赖注入 `ObjectProvider<RedisConnectionFactory>`、`ObjectProvider<RunStreamNotificationHub>` 与 `ObjectProvider<RunStreamProperties>`。
- 在启动阶段，若 `RedisConnectionFactory` 与 `RunStreamNotificationHub` 均可用，按 `notifyPubSubConnections` 创建对应数量的 `RedisMessageListenerContainer`。
- 第 `i` 个容器（`0 <= i < notifyPubSubConnections`）静态订阅 `ChannelTopic.of(RunStreamProtocol.notifyChannelForShard(i))`，监听器从消息体解析 `runId` 并调用 `notificationHub.notifyRun(runId)`。
- 无 Redis（`RedisConnectionFactory` 为 `null`）时跳过容器创建，系统自动以数据库周期对账模式运行。

### 3.5 非阻塞拉取与兜底机制

在 [RunStreamService.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/service/RunStreamService.java) 的事件循环中：

1. 进入 `runEventLoop` 前，通过 `notificationHub.register(session.runId)` 注册唤醒句柄并置于 `try-with-resources` 中，覆盖初始化快照之后到来的实时事件。
2. `pollRedisStep` 复用全局共享 `StringRedisTemplate` 执行非阻塞 `XRANGE`：
   - 当 `session.lastRedisId != null` 时，构造 `Range.rightUnbounded(Range.Bound.exclusive(session.lastRedisId))`；否则使用 `Range.unbounded()`。
   - 调用 `redisTemplate.opsForStream().range(streamKey, range, Limit.limit().count(readCount))`。
3. 拉取结果处理：
   - 若返回非空记录列表，调用 `processStreamBatch`（由原 `processXReadBatch` 适配 `MapRecord<String, Object, Object>`）推送帧。若发现新代次或批次达到 `readCount` / `maxBatchBytes` 上限，返回 `LoopAction.CONTINUE_IMMEDIATELY` 立即继续拉取积压数据。
   - 若返回空列表，计算等待时长 `waitMs = Math.min(readBlockMs, remainingUntilDeadlineMs)` 并调用 `wakeupSignal.await(waitMs)` 挂起虚拟线程。
4. 兜底与降级：
   - 即使 Pub/Sub 通知因网络抖动丢失，线程在 `readBlockMs`（默认 `1000ms`）后自动醒来执行下一轮非阻塞 `XRANGE` 兜底拉取。
   - 当 `redisTemplate` 不可用或执行异常时，沿用 `notifyRedisUnavailableAndBackoff` 向客户端发送 `stream_interrupted(redis_unavailable)` 并由 `runPeriodicReconcile` 通过 PostgreSQL 补齐状态与事件。

---

## 4. SSE 长连接超时与生命周期管理

### 4.1 可选超时控制与心跳保活

1. **容器层与业务循环超时**：`athena.run-stream.max-connection-duration-ms` 默认为 `0`（表示不设连接时长上限，连接由 Run 终态、等待交互或客户端断开结束）；当配置为正值时，容器层 `new SseEmitter(emitterTimeoutMs)`（下限 `1000ms`）与业务循环 `deadlineMs` 同步生效。
2. **周期性心跳保活**：`athena.run-stream.heartbeat-interval-ms` 默认为 `15000` ms（`0` 表示禁用）。在无事件写入达到该间隔时发送 SSE 注释帧 `: keepalive`，用于探测 TCP 半开断连并及时触发 `IOException` 清理资源。

### 4.2 到期关闭契约

达到 `deadlineMs` 后，服务端记录结构化日志 `sse_connection_timeout run_id={} owner_id={}` 并直接调用 `emitter.complete()` 正常结束本次 HTTP 响应，不发送 `stream_interrupted` 帧。前端 [sse.ts](file:///Users/xqy/Documents/code/athena/frontend/src/shared/api/sse.ts#L399-L403) 在活跃阶段收到正常 EOF 后，保留当前已确认的 `Last-Event-ID` 进入有界指数退避重连，服务端通过 `tryResumeFromCursor` 完成断点续传。

### 4.3 优雅停机

`RunStreamService` 实现 `DisposableBean`（或标注 `@PreDestroy`）：

- 维护并发活跃会话句柄集合 `Set<ActiveSseHandle> activeHandles`。
- 进程关闭时置位停机标记，遍历 `activeHandles` 置位 `closed`、触发对应 `RunWakeupSignal.wake()` 并调用 `emitter.complete()`，确保虚拟线程立即退出，不阻塞应用停机或测试上下文关闭。

---

## 5. 并发连接上限与限流设计

### 5.1 限流维度与响应契约

| 维度 | 配置项 | 默认值 | 超限 HTTP 状态码 | 错误码 |
| :--- | :--- | :--- | :--- | :--- |
| 单用户（`ownerId`） | `maxConnectionsPerUser` | `10` | `429 Too Many Requests` | `sse_user_connection_limit_exceeded` |
| 单实例全局 | `maxConnections` | `500` | `503 Service Unavailable` | `sse_connection_limit_exceeded` |

采用「超限直接拒绝」策略，避免驱逐旧连接后与前端自动重连机制形成互相抢占循环。

### 5.2 原子申请与幂等释放

1. **申请顺序**：`streamRun` 在完成 Run 存在性与归属校验之后、调用 `runSnapshotService.hydrate(run)` 之前执行配额申请：
   - 先对 `activeConnectionsByOwner` 中该 `ownerId` 的计数器执行原子递增与上限判定；若超出 `maxConnectionsPerUser`，回滚计数并抛出 `DomainException(HttpStatus.TOO_MANY_REQUESTS, "sse_user_connection_limit_exceeded")`。
   - 再对全局 `activeConnections` 执行原子递增与上限判定；若超出 `maxConnections`，同时回滚全局计数与单用户计数，并抛出 `DomainException(HttpStatus.SERVICE_UNAVAILABLE, "sse_connection_limit_exceeded")`。
   - 拒绝请求时记录结构化日志 `sse_connection_rejected reason={} owner_id={} run_id={} active_global={} active_user={}`。
2. **幂等释放**：将配额释放逻辑封装为由 `AtomicBoolean released` 保护的 `releasePermit` 动作，绑定至 `SseEmitter` 的 `onCompletion`、`onTimeout`、`onError` 回调以及 `pumpSseEvents` 的 `finally` 块。释放时递减全局与单用户计数，并在单用户计数归零时通过 `ConcurrentHashMap.computeIfPresent` 原子移除对应 `ownerId` 条目。

### 5.3 前后端契约核对

| 服务端场景 | 服务端输出 | 前端 [sse.ts](file:///Users/xqy/Documents/code/athena/frontend/src/shared/api/sse.ts) 现有行为 |
| :--- | :--- | :--- |
| 单用户并发超限 | HTTP `429` (`sse_user_connection_limit_exceeded`) | 视为瞬态限流（`isNonTransientClientStatus` 放行 429），执行有界指数退避重连 |
| 全局并发超限 | HTTP `503` (`sse_connection_limit_exceeded`) | 视为瞬态服务端故障，执行有界指数退避重连 |
| 最大连接时长到期 | 服务端主动 `emitter.complete()`（正常 EOF） | 保留 `Last-Event-ID`，触发 `stream_closed` 有界退避重连并续传 |
| Redis 不可用 | 发送 `stream_interrupted(redis_unavailable)` 并走 DB 对账 | 展示提示并等待权威快照同步 |

---

## 6. 配置项规范

在 [RunStreamProperties.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/config/properties/RunStreamProperties.java) 与 [application.yml](file:///Users/xqy/Documents/code/athena/backend/src/main/resources/application.yml#L52-L60) 中新增以下配置项：

| 配置键（`athena.run-stream.*`） | 环境变量 | 默认值 | 校验下限 | 说明 |
| :--- | :--- | :--- | :--- | :--- |
| `heartbeat-interval-ms` | `ATHENA_RUN_STREAM_HEARTBEAT_INTERVAL_MS` | `15000` | `0`（启用时下限 `1000`） | SSE `: keepalive` 心跳间隔（毫秒，默认 15 秒，`0` 表示禁用） |
| `max-connection-duration-ms` | `ATHENA_RUN_STREAM_MAX_CONNECTION_DURATION_MS` | `0` | `0`（启用时下限 `1000`） | 单次 SSE 长连接最大存活时长（毫秒，默认 `0` 表示不限制） |
| `max-connections` | `ATHENA_RUN_STREAM_MAX_CONNECTIONS` | `500` | `1` | 单实例允许的最大并发 SSE 连接数 |
| `max-connections-per-user` | `ATHENA_RUN_STREAM_MAX_CONNECTIONS_PER_USER` | `10` | `1` | 单用户在该实例上允许的最大并发 SSE 连接数 |
| `notify-pub-sub-connections` | `ATHENA_RUN_STREAM_NOTIFY_PUB_SUB_CONNECTIONS` | `1` | `1` | 静态订阅的 Redis Pub/Sub 物理连接与分片频道数量 |

---

## 7. 风险与前置约束

1. **多实例分片配置一致性**：集群内所有后端实例必须配置相同的 `athena.run-stream.notify-pub-sub-connections` 值。若发布端与订阅端实例的分片数量不一致，部分 `runId` 的通知会落入未订阅分片，对应会话将退化为按 `readBlockMs` 周期执行兜底 `XRANGE` 拉取。
2. **单实例内存限流边界**：`maxConnections` 与 `maxConnectionsPerUser` 为单 JVM 实例级内存配额，多实例水平部署下的实际单用户总并发上限为「实例数 × `maxConnectionsPerUser`」。
3. **Redis Cluster Pub/Sub 广播特性**：标准 `PUBLISH`/`SUBSCRIBE` 在 Redis Cluster 中会在集群节点间广播；当前分片机制主要提升客户端侧并发读取与 Netty EventLoop 处理能力。若未来在 Redis 7.0+ Cluster 下出现节点间广播压力，可将通知频道调整为包含 `{run_id}` hash tag 的键名并切换为 `SPUBLISH`/`SSUBSCRIBE`。
