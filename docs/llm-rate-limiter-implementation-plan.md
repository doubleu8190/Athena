# LLM 限流器重构实施方案

## 1. 概述与前置约束

本文档基于 [llm-rate-limiter-design.md](file:///Users/xqy/Documents/code/athena/docs/llm-rate-limiter-design.md) 制定，给出从数据库迁移、后端核心重构、客户端接入到前端管理界面适配的完整落地步骤与验证清单。

### 1.1 实施原则

1. **分阶段增量交付**：按「持久化与模型层 -> 限流器核心 -> 客户端接入 -> 前端管理界面 -> 集成测试与回归」五个阶段顺序推进，每个阶段完成后均需独立编译并通过对应测试。
2. **保持构造器向后兼容**：为 `ModelProfileCreateRequest`、`RuntimeModelProfile`、`OpenAiStreamingClient` 提供兼容重载构造器，避免大面积修改既有测试文件中的调用点。
3. **集成测试规范**：遵循项目测试约定（禁用 Mock），测试连接真实 PostgreSQL 与 Redis 实例，分布式限流测试使用独立 Key 前缀并在用例结束时清理测试数据。

---

## 2. 阶段一：数据库迁移与模型配置层支持 `max_rpm`

### 2.1 变更任务清单

#### Task 1.1：新增数据库迁移脚本

- **目标文件**：`backend/src/main/resources/db/migration/V8__add_llm_model_profile_max_rpm.sql`（新建）
- **改动内容**：在 `llm_model_profile_versions` 表新增可空列 `max_rpm` 及范围检查约束。

```sql
ALTER TABLE llm_model_profile_versions
    ADD COLUMN max_rpm INTEGER NULL;

ALTER TABLE llm_model_profile_versions
    ADD CONSTRAINT ck_llm_profile_max_rpm
        CHECK (max_rpm IS NULL OR (max_rpm > 0 AND max_rpm <= 100000));
```

#### Task 1.2：更新持久化实体

- **目标文件**：`backend/src/main/java/com/athena/llm/entity/LlmModelProfileVersionEntity.java`
- **改动内容**：
  - 新增字段 `private Integer maxRpm;` 并标注 `@TableField(updateStrategy = FieldStrategy.ALWAYS)`（参照 `temperature` 字段做法，确保通过 Patch 接口清空为 `null` 时 MyBatis-Plus 正确更新数据库列为 `NULL`）。
  - 新增 `getMaxRpm()` 与 `setMaxRpm(Integer maxRpm)` 访问器方法。

#### Task 1.3：扩展领域模型与校验规则

- **目标文件**：`backend/src/main/java/com/athena/llm/model/LlmModels.java`
- **改动内容**：
  1. 新增常量 `public static final int MAX_RPM_LIMIT = 100_000;`。
  2. `ModelProfileCreateRequest` 新增 `Integer maxRpm` 字段，并提供不含 `maxRpm` 参数的重载构造器（默认传 `null`）；同步更新 `withDefaults()`（保留 `maxRpm` 原值，不强制填充默认值）与 `toFieldValues()`。
  3. `ProfileFieldValues`、`ModelProfileUpdatePatch`、`ModelProfileResponse`、`RuntimeModelProfile`、`ValidatedProfileFields` 均新增 `Integer maxRpm` 字段。
  4. 为 `RuntimeModelProfile` 提供不含 `maxRpm` 的重载构造器（默认传 `null`），保持 `OpenAiStreamingClientTest`、`MidRunContextCompactorTest`、`ContextBudgetCalculatorTest`、`ContextEpisodeEngineIntegrationTest` 等既有测试文件无需改动即可编译。
  5. `PATCH_ALLOWED_FIELDS` 与 `PATCH_NULLABLE_FIELDS` 均新增 `"max_rpm"`，支持局部更新设置或显式传 `null` 清空。
  6. `parseUpdatePatch(JsonNode)` 读取 `StrictJsonNodes.optionalInt(node.get("max_rpm"), err)`。
  7. `validateNumericLimits(...)` 新增 `Integer maxRpm` 参数并校验：`if (maxRpm != null && !isInRange(maxRpm, 1, MAX_RPM_LIMIT)) { throw invalidProfile(); }`。

#### Task 1.4：更新模型配置服务映射

- **目标文件**：`backend/src/main/java/com/athena/llm/service/ModelProfileService.java`
- **改动内容**：
  1. `mergePatch`（约 L445-L472）：通过 `pick(patch.has("max_rpm"), patch.maxRpm(), row.getMaxRpm())` 合并 `maxRpm`。
  2. `applyValidatedFields`（约 L474-L494）：调用 `row.setMaxRpm(fields.maxRpm())`。
  3. `toResponse` 与 `unwrapRuntime`（约 L510-L553）：将 `row.getMaxRpm()` 透传至 `ModelProfileResponse` 与 `RuntimeModelProfile`。

### 2.2 阶段一验证

```bash
cd backend && mvn test -Dtest=ModelProfileServiceTest,ModelProfileServiceUpdateTest,ModelProfileServiceExtendedTest
```

---

## 3. 阶段二：`LlmProperties` 扩展与 `LlmRateLimiter` 核心重构

### 3.1 变更任务清单

#### Task 2.1：扩展全局 LLM 配置属性

- **目标文件**：`backend/src/main/java/com/athena/config/properties/LlmProperties.java`
- **改动内容**：
  1. Record 新增两个配置项：
     - `@DefaultValue("30000") long rateLimitLeaseMillis`
     - `@DefaultValue("10000") long rateLimitRenewIntervalMillis`
  2. 在紧凑构造器中添加规整校验：
     - `rateLimitLeaseMillis <= 0L` 时回退为 `30_000L`。
     - `rateLimitRenewIntervalMillis <= 0L` 时回退为 `10_000L`。
     - 若 `rateLimitRenewIntervalMillis >= rateLimitLeaseMillis / 2` 则规整为 `Math.max(50L, rateLimitLeaseMillis / 3)`，保证续期间隔严格小于租约时长的一半。
  3. 同步更新 `LlmProperties.defaults()` 工厂方法。

#### Task 2.2：同步测试属性构建器

- **目标文件**：`backend/src/test/java/com/athena/config/TestProperties.java`
- **改动内容**：在 `LlmPropertiesBuilder`（约 L653）中补充 `rateLimitLeaseMillis`（默认 `30_000L`）与 `rateLimitRenewIntervalMillis`（默认 `10_000L`）字段及对应构建方法，确保全部测试套件编译通过。

#### Task 2.3：重构 `LlmRateLimiter` 及包内后端实现

- **目标文件**：`backend/src/main/java/com/athena/llm/client/LlmRateLimiter.java`（可按职责拆分为同包 `package-private` 辅助类，保持高内聚与线性控制流）
- **改动内容**：
  1. **Spring Bean 与生命周期**：
     - 标注 `@Component` 并实现 `DisposableBean`。
     - `@Autowired` 构造器接收 `ObjectProvider<StringRedisTemplate> redisTemplateProvider, LlmProperties properties, Clock clock`。
     - 保留或提供包级/测试构造器，支持显式注入 `@Nullable StringRedisTemplate`、自定义 Redis Key 前缀、`leaseMillis`、`renewIntervalMillis`、`maxBuckets` 与 `Clock`，便于集成测试隔离与短周期租约验证。
  2. **公共调用契约**：
     - 定义 `AcquireRequest(String bucketKey, int maxConcurrency, int maxRpm, boolean background, BooleanSupplier cancellationCheck)`。
     - 保留 `modelKey(String normalizedBaseUrl, String model)` 静态方法，新增 `profileBucketKey(String profileId, String normalizedBaseUrl, String model)`：优先返回 `profileId.strip()`；当 `profileId` 为空或空白时，对 `modelKey(normalizedBaseUrl, model)` 计算 SHA-256 并取前 16 字节十六进制编码作为桶标识。
     - 保留 `acquire(String bucketKey, boolean background, BooleanSupplier cancellationCheck)` 兼容重载方法，内部以构造期默认 `maxConcurrentPerModel` 与 `maxRpmPerModel` 构造 `AcquireRequest` 并委托执行。
  3. **本地内存后端（`LocalLlmRateLimiterBackend`）**：
     - 全局后台并发：使用 `ReentrantLock + Condition` 配合 `int bgInFlight` 计数器，按 `maxConcurrentBackground` 判定准入。
     - 模型并发与 RPM 桶（`LocalModelBucket`）：内部使用 `ReentrantLock + Condition`、`int inFlight` 与 `Deque<Long> requestTimestamps`，每次申请动态依据 `req.maxConcurrency()` 与 `req.maxRpm()` 校验，支持运行期配置热变更。
     - 空闲桶淘汰：保持 `maxBuckets = 1024` 上限，超限触发清理 `inFlight == 0 && !hasActiveRpmEntries(now)` 的空闲桶。
     - 释放与幂等：`Permit.close()` 使用 `AtomicBoolean` 保证幂等，释放并发计数后调用 `Condition.signalAll()` 唤醒等待线程。
  4. **Redis 分布式后端（`RedisLlmRateLimiterBackend`）**：
     - 持有 `ACQUIRE_SCRIPT`、`RENEW_SCRIPT`、`RELEASE_SCRIPT` 三条 Lua 脚本（详见设计文档第 4.2 节）。
     - `acquireOnce(...)` 返回结构化结果 `RedisAcquireResult(boolean acquired, int reasonCode, long waitHintMs)`。
     - 维护 `ConcurrentHashMap<String, ActiveLease> activeLeases` 与单线程守护调度器 `ScheduledExecutorService`（线程名 `athena-llm-rl-renew`），按 `rateLimitRenewIntervalMillis` 定期遍历 `activeLeases` 执行 `RENEW_SCRIPT`。
     - `destroy()` 关闭续期调度器并遍历 `activeLeases` 尽力执行 `RELEASE_SCRIPT` 释放残留租约。
  5. **等待退避与降级恢复编排**：
     - 维护 `AtomicLong redisFallbackUntilNanos`（故障冷却期 `5_000ms`）与 `AtomicBoolean inRedisFallback`。
     - 等待轮询策略：并发满（`reasonCode` 为 `1` 或 `2`）时采用 `50ms` 起步、`1.5x` 递增至 `250ms`、附加 `±20%` 随机抖动的退避睡眠；RPM 满（`reasonCode = 3`）时等待 `min(waitHintMs, 250ms)`；每次轮询前检查 `cancellationCheck` 与线程中断状态。
     - 捕获 `DataAccessException | IllegalStateException` 时，记录故障冷却截止时间、输出结构化日志 `WARN llm_rate_limit_redis_fallback` 并立即回退至 `LocalLlmRateLimiterBackend`。
     - 冷却期结束后 Redis 再次执行成功且 `inRedisFallback` 为 `true` 时，重置标记并输出 `INFO llm_rate_limit_redis_recovered`。

### 3.2 阶段二验证

```bash
cd backend && mvn test -Dtest=LlmRateLimiterTest,LlmRateLimiterRedisIntegrationTest
```

---

## 4. 阶段三：`OpenAiStreamingClient` 接入按模型配置限流

### 4.1 变更任务清单

#### Task 3.1：改造 `OpenAiStreamingClient` 装配与调用入口

- **目标文件**：`backend/src/main/java/com/athena/llm/client/OpenAiStreamingClient.java`
- **改动内容**：
  1. **构造器装配**：将 `@Autowired` 标注在 3 参数构造器 `public OpenAiStreamingClient(OkHttpClient httpClient, LlmProperties llmProperties, LlmRateLimiter rateLimiter)` 上，由 Spring 容器注入全局唯一的 `LlmRateLimiter` Bean；保留 2 参数构造器 `public OpenAiStreamingClient(OkHttpClient httpClient, LlmProperties llmProperties)` 供单机测试实例化。
  2. **参数提取辅助方法**：新增 `buildAcquireRequest(RuntimeModelProfile profile, boolean background, BooleanSupplier cancellationCheck)`：
     - `bucketKey`：`LlmRateLimiter.profileBucketKey(profile.id(), normalizeBaseUrl(profile.baseUrl()), profile.model())`
     - `maxConcurrency`：`profile.maxConcurrency() > 0 ? profile.maxConcurrency() : defaultMaxConcurrentPerModel`
     - `maxRpm`：`profile.maxRpm() != null ? profile.maxRpm() : defaultMaxRpmPerModel`
  3. **调用点接入**：将 `complete()`（约 L236-L238）与 `stream()`（约 L302-L303）中的 `rateLimiter.acquire(modelKey, ...)` 替换为 `rateLimiter.acquire(buildAcquireRequest(...))`。

### 4.2 阶段三验证

```bash
cd backend && mvn test -Dtest=OpenAiStreamingClientTest,OpenAiStreamingClientCachingTest,OpenAiStreamingClientWatchdogTest
```

---

## 5. 阶段四：前端契约与管理后台界面适配

### 5.1 变更任务清单

#### Task 4.1：更新 OpenAPI TypeScript 契约

- **目标文件**：`frontend/src/shared/api/schema.d.ts`
- **改动内容**：在 `ModelProfileResponse`、`ModelProfileCreateRequest`、`ModelProfileUpdateRequest` 类型定义中补充 `max_rpm?: number | null;`（后端启动后可通过 `npm run generate:api` 与运行时 OpenAPI Schema 校验一致）。

#### Task 4.2：更新模型配置表单类型与校验

- **目标文件**：`frontend/src/features/admin/modelLlm.ts`
- **改动内容**：
  1. 新增常量 `export const MAX_RPM_LIMIT = 100_000;`。
  2. `ModelProfileFormValues` 新增 `max_rpm: string;`；`ValidatedModelProfileCommon` 新增 `max_rpm: number | null;`。
  3. `validateModelProfileFields` 新增 `max_rpm` 校验：去空白后为空字符串时解析为 `null`；非空时解析为整数并检查范围 `1..100_000`，非法时设置 `errors.max_rpm = "每分钟最大请求数需为 1–100,000 的整数，或留空。"`。
  4. 同步更新表单初始值构建函数（空表单默认为 `""`，编辑表单为 `profile.max_rpm != null ? String(profile.max_rpm) : ""`）与提交请求载荷转换函数（输出 `number | null`）。

#### Task 4.3：更新创建/编辑模型弹窗组件

- **目标文件**：`frontend/src/features/admin/ModelProfileDialogs.tsx`
- **改动内容**：在「最大并发」输入框旁（约 L614-L637）新增「每分钟最大请求数（RPM，可留空）」数字输入框（`min={1}`、`max={100_000}`、`placeholder="继承全局默认"`），并在 `FieldError` 中联动展示 `errors.max_rpm`。

#### Task 4.4：更新模型列表展示

- **目标文件**：`frontend/src/features/admin/AdminModelsPage.tsx`
- **改动内容**：在模型列表并发展示区域（约 L340）补充 RPM 配额展示，当 `profile.max_rpm` 为 `null` 时显示「全局默认」。

#### Task 4.5：更新前端测试夹具与单元测试

- **目标文件**：`frontend/src/test/adminFixtures.ts`、`frontend/src/features/admin/adminApi.test.ts`（及表单校验测试）
- **改动内容**：示例夹具补充 `max_rpm: null`；测试用例覆盖合法 `max_rpm` 提交、留空转换为 `null` 清空以及越界数值（`0`、`100001`、小数）拦截逻辑。

### 5.2 阶段四验证

```bash
cd frontend && npm run typecheck && npm run lint && npm test && npm run build
```

---

## 6. 阶段五：集成测试与全量回归清单

### 6.1 专项集成测试矩阵

| 测试类 | 运行前提 | 核心验证场景 |
| --- | --- | --- |
| `LlmRateLimiterTest` | 无外部依赖（本地内存模式） | 并发上限与 `Permit.close()` 幂等释放；同一桶动态调高/调低 `maxConcurrency` 即时生效；RPM 滑动窗口限流与过期恢复；`background = true` 全局并发隔离；`cancellationCheck` 中止等待；`maxBuckets` 上限触发空闲桶淘汰 |
| `LlmRateLimiterRedisIntegrationTest` | 连接真实 Redis（通过 `ATHENA_REDIS_URL` 或本地 `compose` 基础设施），使用唯一测试 Key 前缀并在 `@AfterEach` 清理 | 双 `LlmRateLimiter` 实例跨实例共享模型并发与 RPM 配额；模拟实例崩溃（跳过 `close()` 且不续期）在 `rateLimitLeaseMillis` 到期后槽位自动回收；长任务心跳续期（`leaseMillis=400ms`、`renewIntervalMillis=100ms`、持有 `1000ms`）期间槽位不被抢占；RPM 满时原子脚本不残留未释放的并发或后台槽位；Redis 指向未监听端口时自动降级本地限流并在恢复后切回 |
| `ModelProfileServiceTest` / `ModelProfileServiceUpdateTest` | 真实 PostgreSQL（含 Flyway `V8` 迁移） | 创建带 `max_rpm` 的模型配置；局部更新 `max_rpm`；显式传 `null` 清空 `max_rpm`；越界值（`0`、`100001`）返回 `422 llm_model_profile_invalid` |
| `OpenAiStreamingClientTest` | 本地集成测试服务器 | 按 `RuntimeModelProfile.id`、`maxConcurrency` 与 `maxRpm` 隔离限流；同一底层模型不同 Profile 互不干扰 |

### 6.2 全量回归命令

```bash
cd backend && mvn test
cd frontend && npm run typecheck && npm run lint && npm test && npm run build
```

---

## 7. 风险与回滚预案

| 风险项 | 影响 | 缓解与回滚措施 |
| --- | --- | --- |
| `RuntimeModelProfile`、`ModelProfileCreateRequest`、`LlmProperties` 构造器新增参数 | 既有测试或辅助构造器编译失败 | 为 `RuntimeModelProfile` 与 `ModelProfileCreateRequest` 保留不含 `maxRpm` 的重载构造器；同步更新 `TestProperties.java` 的 `LlmPropertiesBuilder` |
| `LlmModelProfileVersionEntity.maxRpm` 更新为 `null` 被忽略 | 管理后台清空模型级 RPM 时无法回退全局默认值 | 在实体字段标注 `@TableField(updateStrategy = FieldStrategy.ALWAYS)`，并在 `ModelProfileServiceUpdateTest` 中覆盖显式置 `null` 用例 |
| 多 Key Redis Lua 脚本在 Redis Cluster 下的跨槽限制 | 若未来切换至 Redis Cluster 会触发 `CROSSSLOT` 错误 | 当前项目 `compose.yml` 为单节点 Redis，Lua 多 Key 脚本直接生效；在代码注释中保留后续拆分为单 Key 顺序校验加补偿释放的扩展说明 |
| 数据库迁移回滚 | 旧版应用代码兼容问题 | `V8` 迁移仅新增可空列 `max_rpm`，旧版本应用忽略未知列即可正常运行，回滚应用版本时无需删除列 |

---

## 8. 遗留技术债与后续演进

| 编号 | 技术债项 | 现状与原因 | 后续计划 |
| --- | --- | --- | --- |
| TD-RL-01 | Micrometer / Actuator 监控指标导出 | 当前 `backend/pom.xml` 尚未引入 `spring-boot-starter-actuator` 与 `micrometer-core`（无 `MeterRegistry`）。`LlmRateLimiter` 已内置零依赖进程内原子指标快照 `metricsSnapshot()`（覆盖获取/拒绝/取消计数、按 `bucketKey` 与 `reason` 分维度拒绝计数、Redis 降级次数与状态、活跃 Redis 租约数、累计与最大等待耗时）。 | 待项目统一接入 Spring Boot Actuator + Micrometer + Prometheus 后，将 `LlmRateLimiter` 绑定至 `MeterRegistry`：暴露获取等待耗时 `Timer`（P50/P95/P99 分位）、拒绝与降级 `Counter`（按 `bucketKey` / `reason` / `backend` 标签）、以及降级状态与活跃租约 `Gauge`，并配置告警阈值。 |
