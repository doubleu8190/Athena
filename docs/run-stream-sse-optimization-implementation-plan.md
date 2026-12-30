# Run SSE 流式订阅与 Redis 连接复用优化实施方案

## 1. 概述与实施原则

本文档基于 [run-stream-sse-optimization-design.md](file:///Users/xqy/Documents/code/athena/docs/run-stream-sse-optimization-design.md) 制定，提供从配置扩展、发布端改造、进程内唤醒中心与 Pub/Sub 装配、`RunStreamService` 重构到集成测试验证的详细落地步骤。

### 1.1 实施原则

1. **分阶段增量交付**：按「配置与协议层 -> 发布端原子通知 -> 唤醒中心与订阅装配 -> `RunStreamService` 重构 -> 集成测试与全量回归」五个阶段顺序推进，每阶段完成后独立验证编译或测试。
2. **集成测试规范**：遵循项目测试规范（禁用 Mock），测试连接真实 PostgreSQL 与 Redis 实例，使用独立表空间与 Key 前缀并在用例结束时清理测试数据。
3. **静态检查合规**：所有生产代码改动需满足 `backend/config/checkstyle/checkstyle.xml` 约束（缩进、导入顺序、方法长度与圈复杂度等）。

---

## 2. 阶段一：配置属性与协议层扩展

### 2.1 改动任务清单

#### Task 1.1：扩展 `RunStreamProperties`

- **目标文件**：`backend/src/main/java/com/athena/config/properties/RunStreamProperties.java`
- **改动内容**：
  1. 在 `RunStreamProperties` record 中新增带 `@DefaultValue` 的配置字段：
     - `@DefaultValue("15000") long heartbeatIntervalMs`
     - `@DefaultValue("0") long maxConnectionDurationMs`（`0` 表示默认不设连接时长上限，配置正值启用兜底上限）
     - `@DefaultValue("500") int maxConnections`
     - `@DefaultValue("10") int maxConnectionsPerUser`
     - `@DefaultValue("1") int notifyPubSubConnections`
  2. 同步更新 `RunStreamProperties.defaults()` 工厂方法，传入默认值 `15_000L, 0L, 500, 10, 1`。

#### Task 1.2：补充 `application.yml` 配置映射

- **目标文件**：`backend/src/main/resources/application.yml`
- **改动内容**：在 `athena.run-stream` 节点下新增：

```yaml
    heartbeat-interval-ms: ${ATHENA_RUN_STREAM_HEARTBEAT_INTERVAL_MS:15000}
    max-connection-duration-ms: ${ATHENA_RUN_STREAM_MAX_CONNECTION_DURATION_MS:0}
    max-connections: ${ATHENA_RUN_STREAM_MAX_CONNECTIONS:500}
    max-connections-per-user: ${ATHENA_RUN_STREAM_MAX_CONNECTIONS_PER_USER:10}
    notify-pub-sub-connections: ${ATHENA_RUN_STREAM_NOTIFY_PUB_SUB_CONNECTIONS:1}
```

#### Task 1.3：扩展 `RunStreamProtocol` 分片通知频道

- **目标文件**：`backend/src/main/java/com/athena/run/service/RunStreamProtocol.java`
- **改动内容**：
  1. 新增常量 `public static final String NOTIFY_CHANNEL_PREFIX = "athena:run:stream-notify";`。
  2. 新增方法 `public static String notifyChannelForShard(int shard)`，返回 `NOTIFY_CHANNEL_PREFIX + ":" + Math.max(0, shard)`。
  3. 新增方法 `public static String notifyChannel(String runId, int shardCount)`：
     - 将 `effectiveShards = Math.max(1, shardCount)`。
     - 当 `effectiveShards == 1` 或 `runId == null` 时返回 `notifyChannelForShard(0)`。
     - 否则计算 `int shard = Math.floorMod(runId.hashCode(), effectiveShards)` 并返回 `notifyChannelForShard(shard)`。

#### Task 1.4：同步测试属性构建器 `TestProperties`

- **目标文件**：`backend/src/test/java/com/athena/config/TestProperties.java`
- **改动内容**：在 `RunStreamPropertiesBuilder`（约 L1083）补充 `maxConnectionDurationMs`、`maxConnections`、`maxConnectionsPerUser`、`notifyPubSubConnections` 四个字段（使用与生产默认值一致的初始值）、链式 setter 方法及 `build()` 构造传参。

### 2.2 阶段一验证

```bash
cd backend && mvn test-compile && mvn test -Dtest=AthenaPropertiesConfigTest
```

---

## 3. 阶段二：发布端原子通知改造

### 3.1 改动任务清单

#### Task 2.1：改造 `RunEventPublisher` Lua 脚本

- **目标文件**：`backend/src/main/java/com/athena/run/service/RunEventPublisher.java`
- **改动内容**：
  1. 在 `RunEventPublisher` 成员变量中新增 `private final int notifyPubSubConnections;`，在构造器中初始化为 `Math.max(1, effective.notifyPubSubConnections())`。
  2. 更新 `APPEND_DELTA_SCRIPT`：
     - 注释补充 `[9]=notifyChannel`。
     - 在 `redis.call('HSET', KEYS[2], ...)` 之后追加 `redis.call('PUBLISH', ARGV[9], ARGV[8])`。
     - `publishEphemeral(...)` 调用 `redisTemplate.execute(...)` 时追加第 9 个参数 `RunStreamProtocol.notifyChannel(runId, notifyPubSubConnections)`。
  3. 更新 `APPEND_RUN_EVENT_SCRIPT`：
     - 注释补充 `[3]=notifyChannel`。
     - 在 `redis.call('XADD', KEYS[1], ...)` 之后追加 `redis.call('PUBLISH', ARGV[3], ARGV[1])`。
     - `publishRealtimeNotification(...)` 调用 `redisTemplate.execute(...)` 时追加第 3 个参数 `RunStreamProtocol.notifyChannel(event.getRunId(), notifyPubSubConnections)`。

#### Task 2.2：改造 `RunStreamEpochRegistry` Lua 脚本

- **目标文件**：`backend/src/main/java/com/athena/run/service/RunStreamEpochRegistry.java`
- **改动内容**：
  1. 在 `RunStreamEpochRegistry` 成员变量中新增 `private final int notifyPubSubConnections;`，在构造器中初始化为 `Math.max(1, effective.notifyPubSubConnections())`。
  2. 更新 `REGISTER_SCRIPT`：
     - 注释补充 `[6]=notifyChannel`。
     - 在 `redis.call('SET', KEYS[1], candidate, 'PX', ARGV[2])` 之后追加 `redis.call('PUBLISH', ARGV[6], ARGV[4])`。
     - `register(...)` 调用 `redisTemplate.execute(...)` 时追加第 6 个参数 `RunStreamProtocol.notifyChannel(runId, notifyPubSubConnections)`。

### 3.2 阶段二验证

```bash
cd backend && mvn test -Dtest=RunEventPublisherTest,RunStreamEpochRedisIntegrationTest
```

---

## 4. 阶段三：进程内唤醒中心与多连接 Pub/Sub 订阅配置

### 4.1 改动任务清单

#### Task 3.1：新建 `RunStreamNotificationHub`

- **目标文件**：`backend/src/main/java/com/athena/run/service/RunStreamNotificationHub.java`（新建）
- **改动内容**：
  1. 标注 `@Component`。
  2. 内部定义 `ConcurrentHashMap<String, Set<RunWakeupSignal>> subscribersByRunId = new ConcurrentHashMap<>()`。
  3. 实现 `Subscription register(String runId)`：
     - 创建 `RunWakeupSignal` 并加入 `subscribersByRunId.computeIfAbsent(runId, ignored -> ConcurrentHashMap.newKeySet())`。
     - 返回实现 `AutoCloseable` 的 `Subscription`（暴露 `await(long timeoutMs)` 与 `wake()` 方法），在 `close()` 时从集合移除信号，若集合为空则原子清理 map 条目。
  4. 实现 `void notifyRun(String runId)`：读取 `subscribersByRunId.get(runId)`，若非空则遍历调用 `signal.wake()`。
  5. 实现 `void wakeAll()`：遍历所有活跃信号调用 `signal.wake()`。
  6. 实现 `int activeSubscriberCount()`（供监控或测试断言使用）。
  7. `RunWakeupSignal` 使用 `Semaphore(0)` 与 `AtomicBoolean signaled` 实现单许可合并唤醒，并在 `await(long timeoutMs)` 中正确处理 `InterruptedException`（恢复中断状态或向上抛出）。

#### Task 3.2：重构 `RedisStreamConfig`

- **目标文件**：`backend/src/main/java/com/athena/config/RedisStreamConfig.java`
- **改动内容**：
  1. 删除 `BlockingRedisConnectionProvider` 静态内部类及 `runStreamBlockingConnectionProvider` Bean 方法，移除所有 `setShareNativeConnection(false)` 与独立 `LettuceConnectionFactory` 构建逻辑。
  2. 定义 `RunStreamPubSubRegistrar`（实现 `SmartLifecycle` 与 `DisposableBean`），接收：
     - `RedisConnectionFactory connectionFactory`
     - `RunStreamNotificationHub notificationHub`
     - `int notifyPubSubConnections`
  3. 在 `@Bean` 方法中注入 `ObjectProvider<RedisConnectionFactory>`、`ObjectProvider<RunStreamNotificationHub>` 与 `ObjectProvider<RunStreamProperties>`；若 `connectionFactory` 或 `notificationHub` 为 `null`，直接返回 `null`。
  4. `RunStreamPubSubRegistrar.start()` 为 `0 <= i < notifyPubSubConnections` 的每个分片创建 `RedisMessageListenerContainer`：
     - 设置 `setConnectionFactory(connectionFactory)`。
     - 调用 `addMessageListener(listener, ChannelTopic.of(RunStreamProtocol.notifyChannelForShard(i)))`，监听器将消息体 UTF-8 解码为 `runId` 后调用 `notificationHub.notifyRun(runId)`。
     - 调用 `afterPropertiesSet()` 与 `start()`。
  5. `RunStreamPubSubRegistrar.stop()` 与 `destroy()` 依次停止并销毁全部容器。
  6. 提供 `getContainerCount()` 方法供配置测试验证分片连接数量。

#### Task 3.3：更新 `RedisStreamConfigTest`

- **目标文件**：`backend/src/test/java/com/athena/config/RedisStreamConfigTest.java`
- **改动内容**：
  1. 移除对 `BlockingRedisConnectionProvider` 的断言。
  2. 验证默认配置下装配 `RunStreamPubSubRegistrar` 且容器数量为 `1`。
  3. 验证配置 `athena.run-stream.notify-pub-sub-connections=3` 时容器数量为 `3`。
  4. 验证未提供 `RedisConnectionFactory` 时 `RunStreamPubSubRegistrar` Bean 为 `null` 且上下文正常启动。

### 4.2 阶段三验证

```bash
cd backend && mvn test -Dtest=RedisStreamConfigTest
```

---

## 5. 阶段四：`RunStreamService` 非阻塞拉取、超时与限流改造

### 5.1 改动任务清单

#### Task 4.1：重构 `RunStreamService`

- **目标文件**：`backend/src/main/java/com/athena/run/service/RunStreamService.java`
- **改动内容**：
  1. **构造器与字段调整**：
     - 移除 `BlockingRedisConnectionProvider` 依赖，新增 `@Nullable RunStreamNotificationHub notificationHub` 依赖。
     - 从 `RunStreamProperties` 读取并下限规整：
       - `heartbeatIntervalMs = props.heartbeatIntervalMs() > 0L ? Math.max(1_000L, props.heartbeatIntervalMs()) : 0L`
       - `maxConnectionDurationMs = props.maxConnectionDurationMs() > 0L ? Math.max(1_000L, props.maxConnectionDurationMs()) : 0L`
       - `maxConnections = Math.max(1, props.maxConnections())`
       - `maxConnectionsPerUser = Math.max(1, props.maxConnectionsPerUser())`
     - 新增并发配额与停机字段：
       - `AtomicInteger activeConnections = new AtomicInteger(0)`
       - `ConcurrentHashMap<String, AtomicInteger> activeConnectionsByOwner = new ConcurrentHashMap<>()`
       - `Set<ActiveSseHandle> activeHandles = ConcurrentHashMap.newKeySet()`
       - `AtomicBoolean shuttingDown = new AtomicBoolean(false)`
  2. **并发配额申请与释放**：
     - 抽取私有辅助方法 `acquireConnectionPermit(String ownerId, String runId)` 与 `releaseConnectionPermit(String ownerId)`。
     - `streamRun` 在 `run == null` 校验之后调用 `acquireConnectionPermit`：
       - 单用户超限抛出 `DomainException(HttpStatus.TOO_MANY_REQUESTS, "sse_user_connection_limit_exceeded")`。
       - 全局超限回滚单用户计数并抛出 `DomainException(HttpStatus.SERVICE_UNAVAILABLE, "sse_connection_limit_exceeded")`。
     - 若服务已处于 `shuttingDown`，拒绝建连并抛出 `DomainException(HttpStatus.SERVICE_UNAVAILABLE, "sse_connection_limit_exceeded")`。
     - 构建幂等 `Runnable releaseOnce`（由 `AtomicBoolean` 保护），同时注册到 `emitter.onCompletion`、`emitter.onTimeout`、`emitter.onError` 以及 `pumpSseEvents` 的 `finally` 块。
  3. **连接超时与生命周期回调**：
     - 将 `new SseEmitter(0L)` 替换为 `new SseEmitter(maxConnectionDurationMs)`。
     - 创建 `ActiveSseHandle(emitter, closed)` 加入 `activeHandles`；回调及 `finally` 中置位 `closed = true`、触发 `handle.wake()`（如果已绑定唤醒信号）并从 `activeHandles` 移除。
     - `PumpState` 记录 `deadlineMs = System.currentTimeMillis() + maxConnectionDurationMs`。
  4. **非阻塞拉取与唤醒循环**：
     - 在 `pumpSseEvents` 进入 `runEventLoop` 前，通过 `notificationHub != null ? notificationHub.register(session.runId) : null` 获取订阅句柄并在 `try-with-resources` 中管理。
     - 将 `handle` 绑定该订阅句柄，确保外部关闭/超时/停机时能立即唤醒等待。
     - `runEventLoop` 每次循环检查 `System.currentTimeMillis() >= state.deadlineMs`，到期后记录日志 `sse_connection_timeout` 并调用 `session.emitter.complete()` 返回。
     - 重写 `pollRedisStep`：
       - `redisTemplate == null` 时沿用 `notifyRedisUnavailableAndBackoff`。
       - 使用 `redisTemplate.opsForStream().range(streamKey, range, Limit.limit().count(readCount))` 非阻塞拉取增量（`lastRedisId != null` 使用 `Range.rightUnbounded(Range.Bound.exclusive(lastRedisId))`，否则 `Range.unbounded()`）。
       - 若记录非空，调用 `processStreamBatch(session, records)` 推送帧；当需要 rebootstrap 时重做 bootstrap 并检查终态；若本次记录数达到 `readCount` 或字节数达到 `maxBatchBytes`，返回 `LoopAction.CONTINUE_IMMEDIATELY`。
       - 若记录为空，计算 `waitMs = Math.min(readBlockMs, Math.max(1L, state.deadlineMs - System.currentTimeMillis()))`；若订阅句柄存在则调用 `subscription.await(waitMs)`，否则 `Thread.sleep(waitMs)`。
     - 将原 `processXReadBatch(SseSession, List<ByteRecord>)` 替换为 `processStreamBatch(SseSession, List<MapRecord<String, Object, Object>>)`，复用 `toStringMap(rec.getValue())`；清理未再使用的 `decodeByteMap` 与 `closeQuietly(RedisConnection)`。
  5. **优雅停机**：
     - 实现 `DisposableBean`（或 `@PreDestroy` 方法 `shutdown()`）：设置 `shuttingDown.set(true)`，唤醒 `notificationHub.wakeAll()`，遍历 `activeHandles` 置位 `closed`、唤醒并调用 `emitter.complete()`。

#### Task 4.2：更新测试基础设施 `RunIntegrationTestSupport`

- **目标文件**：`backend/src/test/java/com/athena/run/RunIntegrationTestSupport.java`
- **改动内容**：
  1. 移除 `BlockingRedisConnectionProvider` 导入、字段、`createBlockingRedisProvider` 方法及注册代码（约 L15, L574, L1063, L1126, L1193-1195, L1714-1728）。
  2. 在创建 `RunStreamService` 的测试装配路径中，当存在 Redis 连接工厂时，创建 `RunStreamNotificationHub` 与 `RedisStreamConfig.RunStreamPubSubRegistrar`（随 `RunStreamProperties.notifyPubSubConnections()` 配置分片数）并启动；传入 `RunStreamService`、`RunEventPublisher`、`RunStreamEpochRegistry`。
  3. 在测试上下文 `close()` 时销毁 `RunStreamPubSubRegistrar` 并调用 `RunStreamService.destroy()`，确保测试结束后无残留线程与 Redis 连接。

---

## 6. 阶段五：集成测试补齐与全量回归验证

### 6.1 改动任务清单

#### Task 5.1：迁移 `RunStreamServiceTest`

- **目标文件**：`backend/src/test/java/com/athena/run/service/RunStreamServiceTest.java`
- **改动内容**：将 L259 与 L393 处 `processXReadBatch` 调用更新为 `processStreamBatch`，将测试夹具从 `ByteRecord` 调整为 `StreamRecords.mapBacked(...)` 构建的 `MapRecord<String, Object, Object>`。

#### Task 5.2：补充专项集成测试

- **目标文件**：`backend/src/test/java/com/athena/run/service/RunStreamServiceExtendedTest.java`（或同包新增 `RunStreamOptimizationIntegrationTest.java`）
- **测试用例清单**：
  1. **Pub/Sub 实时低延迟唤醒**：配置较长兜底间隔（如 `readBlockMs = 5000`），建立 SSE 连接后通过 `RunEventPublisher.publishEphemeral` 写入增量，验证客户端在显著低于 `5000ms` 的时间内（如 `< 500ms`）收到 `text_delta`。
  2. **多分片连接路由**：配置 `notifyPubSubConnections = 2`（或 `3`），针对不同 `runId`（覆盖不同哈希分片）建立 SSE 连接并发布增量，验证均能实时唤醒接收。
  3. **无 Pub/Sub 通知兜底拉取**：在 `notificationHub = null` 模式下写入 Redis Stream，验证 SSE 循环在 `readBlockMs` 周期内仍能通过非阻塞 `XRANGE` 兜底拉取并推送事件。
  4. **SSE 可选最大连接时长超时与心跳保活**：配置正值 `maxConnectionDurationMs`（如 `2500ms`）与短 `heartbeatIntervalMs`（如 `1000ms`），建立 SSE 连接后验证发送 `:keepalive` 心跳帧、到期后连接自动结束且活跃订阅计数归零。
  5. **单用户与全局并发连接上限**：
     - 配置 `maxConnectionsPerUser = 2, maxConnections = 5`：同一用户第 3 条建连抛出 `DomainException`（`HttpStatus.TOO_MANY_REQUESTS`，`"sse_user_connection_limit_exceeded"`）；关闭其中 1 条后可重新建连成功。
     - 配置 `maxConnections = 2, maxConnectionsPerUser = 5`：不同用户累计第 3 条建连抛出 `DomainException`（`HttpStatus.SERVICE_UNAVAILABLE`，`"sse_connection_limit_exceeded"`）；释放后可恢复建连。
  6. **优雅停机清理**：存在活跃 SSE 连接时调用 `RunStreamService.destroy()`，验证活跃句柄被终止且虚拟线程退出。

### 6.2 阶段五验证命令

1. 静态检查：

```bash
cd backend && mvn checkstyle:check
```

2. 目标测试套件回归：

```bash
cd backend && mvn test -Dtest=RedisStreamConfigTest,AthenaPropertiesConfigTest,RunEventPublisherTest,RunStreamEpochRedisIntegrationTest,RunStreamServiceTest,RunStreamServiceExtendedTest
```

3. 运行全部 `run` 模块测试确认无回归：

```bash
cd backend && mvn test -Dtest="com.athena.run.**.*Test"
```
