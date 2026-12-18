# LLM 限流器重构设计方案

## 1. 背景与目标

### 1.1 现状问题

当前代码库中的 LLM 限流实现存在以下局限：

1. **单机状态隔离**：`backend/src/main/java/com/athena/llm/client/LlmRateLimiter.java` 采用单机内存结构（`Semaphore` 与 `ArrayDeque` 滑动窗口），在多实例部署时无法共享并发槽位与每分钟请求数（RPM）配额，整体流量上限随实例数量线性放大。
2. **模型级配置未生效**：`LlmModelProfileVersionEntity` 与管理后台前端（`ModelProfileDialogs.tsx`、`AdminModelsPage.tsx`）已具备 `max_concurrency` 字段（取值范围 `1..128`，默认 `4`），但 `OpenAiStreamingClient` 初始化 `LlmRateLimiter` 时统一使用 `LlmProperties.maxConcurrentPerModel`（默认 `16`）与 `LlmProperties.maxRpmPerModel`（默认 `0`），各模型配置未能独立生效。
3. **本地限流桶容量不可动态调整**：现有 `ModelBucket` 在首次创建时以固定容量实例化 `Semaphore`，后续在管理后台调整模型并发上限后，运行中实例的本地并发槽位容量无法同步变更。

### 1.2 设计目标

1. 将 `LlmRateLimiter` 升级为 **Redis 分布式优先 + 本地内存自动降级** 的双模式实现，支持多实例共享模型并发、模型 RPM 与后台任务全局并发配额。
2. 打通按 `ModelProfile` 独立配置的并发与 RPM 限流：并发上限复用 `ModelProfile.max_concurrency`，新增可选 `ModelProfile.max_rpm` 字段（含数据库迁移、后端接口与管理后台界面）。
3. 基于 Redis ZSET 租约与后台心跳续期（Watchdog）机制防止实例异常退出导致的并发槽位泄漏，同时保障长耗时流式调用在持有期间不被提前回收。

### 1.3 范围边界

以下能力不在本次重构范围内：

- 用户、组织或部门维度的业务配额与计费限流。
- TPM（每分钟 Token 数）维度的速率限制。
- 上游 LLM 返回 HTTP 429 时的跨实例冷却联动（上游 429 响应仍由 `OpenAiStreamingClient.mapServiceStatus` 映射为 `LlmClientException("llm_rate_limited", 429, ...)` 并交由调用方处理）。

---

## 2. 总体架构与组件职责

### 2.1 调用链路

```mermaid
flowchart TD
    Client["OpenAiStreamingClient (stream / complete)"] --> Limiter["LlmRateLimiter (@Component)"]
    Limiter --> Check{"Redis 可用且未处于降级冷却期"}
    Check -- "是" --> RedisBackend["RedisLlmRateLimiterBackend (Lua 原子脚本 + ZSET 租约)"]
    Check -- "否" --> LocalBackend["LocalLlmRateLimiterBackend (动态计数器 + 本地滑动窗口)"]
    RedisBackend -- "执行异常 (DataAccessException)" --> Fallback["记录结构化告警并进入短暂冷却期"]
    Fallback --> LocalBackend
    RedisBackend -- "获取成功" --> Watchdog["LeaseWatchdog (ScheduledExecutorService 定时续期)"]
```

### 2.2 组件职责与装配方式

| 组件 | 职责 | 装配方式 |
| --- | --- | --- |
| `OpenAiStreamingClient` | 在 `complete()` 与 `stream()` 执行前从 `RuntimeModelProfile` 提取限流参数并申请 `Permit`，调用结束或异常时通过 `try-with-resources` 释放 | 由 Spring 注入 `LlmRateLimiter` 单例 Bean；保留显式接收 `LlmRateLimiter` 的包级构造器供测试使用 |
| `LlmRateLimiter` | 统一限流入口，负责后端模式切换、降级冷却控制、等待退避轮询、取消状态检查与 `Permit` 生命周期管理 | 声明为 Spring `@Component`，实现 `DisposableBean` 在停机时关闭续期线程并清理残留租约 |
| `RedisLlmRateLimiterBackend` | 执行 Redis Lua 脚本完成并发与 RPM 原子校验、占用、心跳续期与显式释放 | 由 `LlmRateLimiter` 内部持有，依赖可选注入的 `StringRedisTemplate` |
| `LocalLlmRateLimiterBackend` | 在未配置 Redis 或 Redis 异常降级时提供进程内并发与 RPM 限流，支持按请求动态判定上限与空闲桶淘汰 | 由 `LlmRateLimiter` 内部持有，无需外部依赖 |

---

## 3. 限流维度、Key 设计与配置优先级

### 3.1 限流桶粒度

1. **模型并发与 RPM 桶**：按 `RuntimeModelProfile.id` 独立建桶。若调用方传入的 `RuntimeModelProfile.id` 为空或空白，回退至 `normalizeBaseUrl(baseUrl) + "|" + model.strip()`。为避免 URL 中的特殊字符影响 Redis Key 格式，非 `id` 的回退标识统一做 SHA-256 摘要截断（取前 16 字节十六进制）后作为桶后缀。
2. **后台任务全局并发桶**：针对非实时后台请求（上下文压缩、自动标题生成、评测打分等 `background = true` 场景）设立独立的全局并发桶，与具体模型解耦，避免后台批处理占满实例或集群处理能力并保护主链路首字延迟（TTFT）。

### 3.2 Redis Key 规范

统一使用前缀 `athena:llm:rl:`：

| 限流维度 | Redis 数据结构 | Key 格式 | 说明 |
| --- | --- | --- | --- |
| 全局后台并发 | ZSET | `athena:llm:rl:conc:bg` | 跨实例共享后台任务并发槽位 |
| 模型并发 | ZSET | `athena:llm:rl:conc:profile:{bucketKey}` | 按模型 Profile 隔离的在途请求并发槽位 |
| 模型 RPM | ZSET | `athena:llm:rl:rpm:profile:{bucketKey}` | 按模型 Profile 隔离的 60 秒滑动窗口请求记录 |

### 3.3 配置优先级与校验规则

| 配置项 | 优先来源 | 回退来源 | 合法范围与默认值 |
| --- | --- | --- | --- |
| 模型最大并发 | `RuntimeModelProfile.maxConcurrency()` | `LlmProperties.maxConcurrentPerModel()` | 模型级 `1..128`（默认 `4`）；全局回退默认 `16` |
| 模型最大 RPM | `RuntimeModelProfile.maxRpm()` | `LlmProperties.maxRpmPerModel()` | 模型级 `1..100000` 或 `null`；全局回退默认 `0`（`0` 表示不限制 RPM） |
| 后台全局并发 | `LlmProperties.maxConcurrentBackground()` | — | 正整数，默认 `4` |
| 获取等待超时 | `LlmProperties.rateLimitAcquireTimeoutMillis()` | — | 正整数（毫秒），默认 `15000` |
| 并发租约时长 | `LlmProperties.rateLimitLeaseMillis()` | — | 正整数（毫秒），默认 `30000` |
| 心跳续期间隔 | `LlmProperties.rateLimitRenewIntervalMillis()` | — | 正整数（毫秒），默认 `10000`，约束 `renewInterval < leaseMillis / 2` |

---

## 4. Redis 分布式算法设计

### 4.1 数据结构与时间基准

- **并发桶（ZSET）**：`member` 为单次请求的唯一 `permitId`（格式 `{instanceId}:{monotonicSeq}`），`score` 为租约过期时间戳 `nowMs + leaseTtlMs`。
- **RPM 桶（ZSET）**：`member` 为 `permitId`，`score` 为请求准入时间戳 `nowMs`，滑动窗口固定为 `60000ms`。
- **统一时间基准**：所有 Lua 脚本内部均通过 `redis.call('TIME')` 计算当前 Redis 服务器毫秒时间戳 `nowMs = sec * 1000 + math.floor(usec / 1000)`，消除多台应用服务器之间系统时钟偏移对租约过期和滑动窗口判定的影响。

### 4.2 Lua 原子脚本设计

#### 1. `ACQUIRE_SCRIPT`（单次原子校验与占用）

在单条脚本内完成后台并发、模型并发与模型 RPM 的校验与写入，避免多步操作导致部分资源占用后阻塞或泄漏。

- **KEYS**：`[bgConcKey, modelConcKey, modelRpmKey]`
- **ARGV**：`[needBg(0/1), maxBg, maxConc, maxRpm, leaseTtlMs, rpmWindowMs, permitId]`
- **返回值**：`{acquired(0/1), reasonCode(0/1/2/3), waitHintMs}`
  - `{1, 0, 0}`：获取成功
  - `{0, 1, 0}`：后台全局并发已满
  - `{0, 2, 0}`：模型并发已满
  - `{0, 3, waitMs}`：模型 RPM 已满，附带距离最早记录滑出窗口的预计毫秒数

```lua
local t = redis.call('TIME')
local nowMs = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)

local needBg = tonumber(ARGV[1])
local maxBg = tonumber(ARGV[2])
local maxConc = tonumber(ARGV[3])
local maxRpm = tonumber(ARGV[4])
local leaseTtlMs = tonumber(ARGV[5])
local rpmWindowMs = tonumber(ARGV[6])
local permitId = ARGV[7]

if needBg == 1 then
  redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', nowMs)
  if redis.call('ZCARD', KEYS[1]) >= maxBg then
    return {0, 1, 0}
  end
end

redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', nowMs)
if redis.call('ZCARD', KEYS[2]) >= maxConc then
  return {0, 2, 0}
end

if maxRpm > 0 then
  local cutoff = nowMs - rpmWindowMs
  redis.call('ZREMRANGEBYSCORE', KEYS[3], '-inf', cutoff)
  if redis.call('ZCARD', KEYS[3]) >= maxRpm then
    local oldest = redis.call('ZRANGE', KEYS[3], 0, 0, 'WITHSCORES')
    local waitMs = 50
    if oldest[2] then
      waitMs = math.max(1, (tonumber(oldest[2]) + rpmWindowMs) - nowMs)
    end
    return {0, 3, waitMs}
  end
end

local leaseExpireAt = nowMs + leaseTtlMs
local concKeyTtl = leaseTtlMs * 2

if needBg == 1 then
  redis.call('ZADD', KEYS[1], leaseExpireAt, permitId)
  redis.call('PEXPIRE', KEYS[1], concKeyTtl)
end

redis.call('ZADD', KEYS[2], leaseExpireAt, permitId)
redis.call('PEXPIRE', KEYS[2], concKeyTtl)

if maxRpm > 0 then
  redis.call('ZADD', KEYS[3], nowMs, permitId)
  redis.call('PEXPIRE', KEYS[3], rpmWindowMs + 10000)
end

return {1, 0, 0}
```

#### 2. `RENEW_SCRIPT`（租约心跳续期）

仅当 `permitId` 仍存在于目标并发 ZSET 中时更新其过期时间，防止并发释放请求与定时续期任务交错时重新写入已释放的 `permitId`。

- **KEYS**：`[modelConcKey, bgConcKey]`（若未占用后台并发，`bgConcKey` 传空或仅传 1 个 Key）
- **ARGV**：`[needBg(0/1), leaseTtlMs, permitId]`

```lua
local t = redis.call('TIME')
local nowMs = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
local needBg = tonumber(ARGV[1])
local leaseTtlMs = tonumber(ARGV[2])
local permitId = ARGV[3]
local leaseExpireAt = nowMs + leaseTtlMs
local concKeyTtl = leaseTtlMs * 2

if redis.call('ZSCORE', KEYS[1], permitId) then
  redis.call('ZADD', KEYS[1], leaseExpireAt, permitId)
  redis.call('PEXPIRE', KEYS[1], concKeyTtl)
end

if needBg == 1 and redis.call('ZSCORE', KEYS[2], permitId) then
  redis.call('ZADD', KEYS[2], leaseExpireAt, permitId)
  redis.call('PEXPIRE', KEYS[2], concKeyTtl)
end

return 1
```

#### 3. `RELEASE_SCRIPT`（显式释放并发槽位）

请求完成或中断时立即移除并发槽位；RPM 桶记录保留至 60 秒窗口自然滑出。

- **KEYS**：`[modelConcKey, bgConcKey]`
- **ARGV**：`[needBg(0/1), permitId]`

```lua
redis.call('ZREM', KEYS[1], ARGV[2])
if tonumber(ARGV[1]) == 1 then
  redis.call('ZREM', KEYS[2], ARGV[2])
end
return 1
```

### 4.3 心跳续期器（Watchdog）机制

- `LlmRateLimiter` 内部维护 `ConcurrentHashMap<String, ActiveLease> activeLeases`，记录当前实例持有的所有活跃 Redis `Permit`。
- 由单个守护调度线程（线程名 `athena-llm-rl-renew`）按 `rateLimitRenewIntervalMillis`（默认 `10000ms`）周期性遍历 `activeLeases` 并调用 `RENEW_SCRIPT`。
- `Permit.close()` 先从 `activeLeases` 中移除记录，再执行 `RELEASE_SCRIPT`；由于 `RENEW_SCRIPT` 校验成员存在性，即使在移除前一瞬触发的续期也不会复活已释放槽位。
- 续期过程中若发生 Redis 异常，仅记录结构化告警日志，不中断当前正在进行的业务请求。
- 实现 `DisposableBean`：应用优雅停机时关闭调度线程池，并遍历清理当前 `activeLeases` 中的残留租约。

### 4.4 Redis Cluster 部署兼容性说明

上述多 Key Lua 脚本默认假设部署架构为单机或哨兵模式（`compose.yml` 中当前接入单节点 Redis）。若后续基础设施切换为 Redis Cluster，多 Key 脚本要求所有 `KEYS` 位于同一 Hash Slot；届时可通过以下两种方式之一适配：

1. 将单次多 Key 原子脚本拆分为「后台并发获取 -> 模型并发获取 -> RPM 获取」三步独立单 Key Lua 调用，任一步骤失败时立即触发前序步骤的补偿释放。
2. 对同一集群内关联 Key 使用一致的 Hash Tag。

---

## 5. 超限等待、取消感知与本地降级设计

### 5.1 等待队列与退避轮询

主链路（`background = false`）与后台任务（`background = true`）统一在 `rateLimitAcquireTimeoutMillis`（默认 `15000ms`）窗口内排队等待：

1. **并发满退避（`reasonCode = 1` 或 `2`）**：采用指数退避加随机抖动策略，初始等待 `50ms`，按 `1.5x` 递增至上限 `250ms`，并附加 `±20%` 随机抖动，分散多实例并发冲突时的 Redis 轮询压力。
2. **RPM 满等待（`reasonCode = 3`）**：取 `min(waitHintMs, 250ms)` 作为下次尝试间隔，确保配额窗口滑出后及时获准。
3. **取消与超时处理**：
   - 每次轮询前调用 `cancellationCheck`（若非空）并检查线程中断状态。
   - 若检测到取消信号，立即抛出 `LlmClientException("llm_cancelled", "LLM stream cancelled")`。
   - 若超出 `acquireTimeoutMillis`，抛出 `LlmClientException("llm_rate_limited", 429, reasonMessage, null)`。

### 5.2 本地内存降级模式

#### 动态容量模型桶

重构本地内存桶实现，替代原有的固定容量 `Semaphore`：

- `LocalModelBucket` 内部采用 `ReentrantLock` 与 `Condition`，维护 `int inFlight` 计数与 `Deque<Long> requestTimestamps` 滑动窗口。
- 每次请求按传入的 `maxConcurrency` 动态判定准入条件（`inFlight < maxConcurrency`），使管理后台对 `ModelProfile.max_concurrency` 或 `max_rpm` 的修改在降级模式下同样即时生效。
- 保留 `maxBuckets = 1024` 上限与空闲桶淘汰机制（仅当 `inFlight == 0` 且无未过期 RPM 记录时回收）。

#### 降级触发与自动恢复

- **触发条件**：`StringRedisTemplate` 未注入，或执行 `ACQUIRE_SCRIPT` 时抛出 `DataAccessException` / `IllegalStateException`。
- **冷却保护**：运行期发生 Redis 异常时，记录最近一次故障时间戳并进入 `5000ms` 降级冷却期；冷却期内的后续请求直接走本地内存后端，避免 Redis 不可用期间每次请求都经历网络连接超时。
- **自动恢复**：冷却期满后的首个请求重新尝试执行 Redis 后端，若执行成功则恢复分布式模式并输出 `INFO` 恢复日志。

---

## 6. 数据库、后端 API 与前端管理界面变更清单

### 6.1 数据库迁移

新增 Flyway 迁移脚本 `backend/src/main/resources/db/migration/V8__add_llm_model_profile_max_rpm.sql`：

```sql
ALTER TABLE llm_model_profile_versions
    ADD COLUMN max_rpm INTEGER NULL;

ALTER TABLE llm_model_profile_versions
    ADD CONSTRAINT ck_llm_profile_max_rpm
        CHECK (max_rpm IS NULL OR (max_rpm > 0 AND max_rpm <= 100000));
```

### 6.2 后端模型、配置与服务

| 文件 | 变更内容 |
| --- | --- |
| `backend/src/main/java/com/athena/llm/entity/LlmModelProfileVersionEntity.java` | 新增 `private Integer maxRpm;` 并标注 `@TableField(updateStrategy = FieldStrategy.ALWAYS)`，支持通过 Patch 接口将 `max_rpm` 重置为 `null`（回退全局默认值） |
| `backend/src/main/java/com/athena/llm/model/LlmModels.java` | 在 `ModelProfileCreateRequest`、`ModelProfileUpdateRequest`、`ModelProfileResponse`、`RuntimeModelProfile`、`ValidatedProfileFields`、`ParsedProfilePatch` 与 JSON 字段白名单中增加 `max_rpm`（校验规则：可为 `null`，非空时须在 `1..100000` 之间） |
| `backend/src/main/java/com/athena/llm/service/ModelProfileService.java` | 在创建、更新（Patch 语义区分未传字段与显式传 `null`）以及实体转 `ModelProfileResponse` / `RuntimeModelProfile` 映射中透传 `maxRpm` |
| `backend/src/main/java/com/athena/config/properties/LlmProperties.java` | 新增 `rateLimitLeaseMillis`（默认 `30000`）与 `rateLimitRenewIntervalMillis`（默认 `10000`），在紧凑构造器中校正规整并确保 `rateLimitRenewIntervalMillis < rateLimitLeaseMillis / 2` |
| `backend/src/main/java/com/athena/llm/client/LlmRateLimiter.java` | 重构为 Spring `@Component`；定义 `AcquireRequest(String bucketKey, int maxConcurrency, int maxRpm, boolean background, BooleanSupplier cancellationCheck)`；整合 Redis 后端、Watchdog 续期与本地降级后端 |
| `backend/src/main/java/com/athena/llm/client/OpenAiStreamingClient.java` | 构造器注入 `LlmRateLimiter` Bean；`complete()` 与 `stream()` 从 `RuntimeModelProfile` 提取 `bucketKey`（优先 `id`）、`maxConcurrency` 与 `maxRpm`（为空时回退 `LlmProperties.maxRpmPerModel()`）发起限流申请 |

### 6.3 前端管理界面与契约

| 文件 | 变更内容 |
| --- | --- |
| `frontend/src/shared/api/schema.d.ts` | 为 `ModelProfileResponse`、`ModelProfileCreateRequest`、`ModelProfileUpdateRequest` 补充 `max_rpm?: number | null` |
| `frontend/src/features/admin/modelLlm.ts` | 在 `ModelProfileFormValues`、表单初始值转换、提交载荷转换与 `validateModelProfileFields` 中新增 `max_rpm`（留空输出 `null`，填写时校验为 `1..100000` 整数） |
| `frontend/src/features/admin/ModelProfileDialogs.tsx` | 在创建与编辑模型弹窗中新增「每分钟最大请求数（RPM）」可选数字输入框，提示留空时继承全局默认配置 |
| `frontend/src/features/admin/AdminModelsPage.tsx` | 在模型列表并发列或限流展示区域增加 RPM 配额展示（`null` 时显示「全局默认」） |

---

## 7. 可观测性与日志规范

延续项目现有 SLF4J 结构化键值日志规范：

| 日志级别 | 事件标识 | 触发时机 | 关键字段 |
| --- | --- | --- | --- |
| `WARN` | `llm_rate_limit_redis_fallback` | Redis 执行异常触发降级冷却 | `operation`, `errorType`, `cooldownMillis` |
| `WARN` | `llm_rate_limit_renew_failed` | Watchdog 续期租约失败 | `bucketKey`, `permitId`, `errorType` |
| `WARN` | `llm_rate_limit_rejected` | 超过等待超时拒绝请求 | `bucketKey`, `background`, `reason`, `waitMillis` |
| `INFO` | `llm_rate_limit_redis_recovered` | 降级冷却结束且 Redis 恢复可用 | `bucketKey` |

---

## 8. 测试与验证方案

遵循项目集成测试规范（禁用 Mock，连接真实基础设施或内存容器）：

1. **本地内存后端测试（`LlmRateLimiterTest`）**：
   - 验证并发上限控制及同一模型桶动态修改 `maxConcurrency` 后立即生效。
   - 验证 RPM 滑动窗口限流与窗口滑出后的恢复。
   - 验证 `background = true` 任务的全局并发隔离。
   - 验证等待超时抛出 `llm_rate_limited`（429）以及 `cancellationCheck` 触发抛出 `llm_cancelled`。
   - 验证 `maxBuckets` 达到上限后的空闲桶淘汰行为。
2. **Redis 分布式集成测试**：
   - 连接真实 Redis 实例（测试结束清理专用前缀测试 Key）。
   - 多实例共享配额：构造两个独立的 `LlmRateLimiter` 实例，验证跨实例并发槽位与 RPM 配额共同受限于单模型上限。
   - 异常崩溃租约回收：模拟实例获取 `Permit` 后不调用 `close()` 且停止 Watchdog，验证超过 `rateLimitLeaseMillis` 后后续请求可正常获取槽位。
   - 长流式连接心跳续期：以短租约（如 `400ms`）与高频续期（如 `100ms`）配置持有 `Permit` `1000ms`，验证期间并发槽位保持有效且不被其他请求抢占。
   - 原子性验证：当模型并发未满但 RPM 已满时，验证脚本拒绝后不会残留已占用的并发或后台槽位。
   - Redis 不可用自动降级：传入指向不可达端口的 `StringRedisTemplate`，验证请求自动降级至本地限流且不返回 500。
3. **模型配置端到端与前端测试**：
   - 验证 Flyway `V8` 迁移脚本执行与约束生效。
   - 验证 `ModelProfileService` 创建、更新 `max_rpm` 及显式传 `null` 清空回退逻辑。
   - 验证 `OpenAiStreamingClient` 正确传递 `RuntimeModelProfile` 的并发与 RPM 配置至 `LlmRateLimiter`。
   - 更新并运行前端 `adminApi.test.ts` 与表单校验单元测试。

---

## 9. 实施里程碑

1. **阶段一（模型与持久化层）**：编写 Flyway `V8` 迁移脚本，完成 `LlmModelProfileVersionEntity`、`LlmModels`、`ModelProfileService` 的 `max_rpm` 字段支持与集成测试。
2. **阶段二（限流器核心重构）**：扩展 `LlmProperties`，重构 `LlmRateLimiter` 实现动态本地桶、Redis Lua 原子脚本、Watchdog 心跳续期与异常降级，完成本地与 Redis 集成测试。
3. **阶段三（客户端接入）**：改造 `OpenAiStreamingClient` 注入 `LlmRateLimiter` Bean 并透传 `RuntimeModelProfile` 维度参数。
4. **阶段四（前端管理后台）**：更新 OpenAPI 类型定义、表单校验与模型配置管理界面，完成前端测试验证。
