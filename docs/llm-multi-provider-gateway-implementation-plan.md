# 通用多供应商 LLM 接入网关实施方案

本实施方案对应定稿设计文档 [llm-multi-provider-gateway-design.md](file:///Users/xqy/Documents/code/athena/docs/llm-multi-provider-gateway-design.md)，按依赖顺序划分为 Stage 0 ~ Stage 5 六个阶段。Stage 0 为外部端点只读探针；Stage 1 ~ Stage 3 涉及破坏性字段清理与全量业务协议迁移，作为同一原子分支/提交推进并在 Stage 3 末尾统一执行后端编译与 Checkstyle 检查；Stage 4 ~ Stage 5 各自具备独立校验检查点。

---

## 1. 阶段总览与依赖关系

```mermaid
flowchart LR
    S0["Stage 0: 上游端点 Spike 验证"] --> S1["Stage 1: 依赖、迁移与持久层"]
    S1 --> S2["Stage 2: 统一协议、双 SPI 与适配器"]
    S2 --> S3["Stage 3: 服务层、控制器、业务迁移与护栏"]
    S3 --> S4["Stage 4: 前端契约、路由与管理页面"]
    S4 --> S5["Stage 5: 自动化测试与端到端验收"]
```

| 阶段 | 交付内容 | 主要涉及范围 | 阶段验证命令 |
| --- | --- | --- | --- |
| Stage 0 | 实测确认 OpenCode Go Anthropic 认证方案与 `/models` 结构 | 外部端点只读探针（不改代码） | 记录 curl 返回状态与 JSON 字段 |
| Stage 1 | 引入 `com.anthropic:anthropic-java`、Flyway `V18`、`LlmProperties` 扩展、实体与 Mapper | `backend/pom.xml`、`db/migration/`、`com.athena.common/config/llm` | 随 Stage 3 统一验证（Stage 1–3 为原子后端迁移，因删除旧密文字段与 `LLM_API_KEY`，不单独要求编过） |
| Stage 2 | 统一内部 LLM 协议、SSRF 防护、供应商驱动 SPI、双协议适配器与 `LlmGatewayService`，删除 `OpenAiStreamingClient` | `com.athena.llm.client`、`com.athena.llm.provider` | 随 Stage 3 统一验证（Stage 1–3 为原子后端迁移，待业务类迁移与删除 `OpenAiStreamingClient` 后统一编过） |
| Stage 3 | `LlmModels`、`LlmProviderService`、`ModelProfileService`、`LlmController`、11 个业务类迁移、`ArchitectureGuardrailTest` | `com.athena.llm`、`run`、`eval`、`tool`、`architecture` | `mvn -f backend/pom.xml -DskipTests test-compile checkstyle:check` |
| Stage 4 | OpenAPI 契约、导航路由、`AdminProvidersPage`、`AdminModelsPage` 改造 | `frontend/src/` | `cd frontend && npm run lint && npm run typecheck` |
| Stage 5 | 后端无 Mock 集成测试（PostgreSQL + `HttpServer`）、前端测试迁移与新增、全量构建与手工验收 | `backend/src/test`、`frontend/src` | `mvn -f backend/pom.xml test` 与前端全量校验 |

---

## 2. Stage 0 — 上游端点 Spike 验证

已完成对真实 OpenCode Go 上游端点的三项只读验证（均返回 `HTTP 200`），结论固化如下：

1. **模型目录端点与 JSON 结构**：
   - `GET https://opencode.ai/inference/go/v1/models` 与 `/zen/go/v1/models` 均返回 `HTTP 200`。
   - 顶层为 `{"object": "list", "data": [...]}`，共 40 个模型，**无分页字段**。
   - 单模型关键字段：`id`、`name`、`limit.context`、`limit.output`、`modalities.input`（含 `image/*` 表示支持视觉）、`capabilities.tools.supported`，以及 `recommended_api` 与 `api` 映射表（`chat-completions` → `https://opencode.ai/inference/go/openai/v1`，`messages` → `https://opencode.ai/inference/go/anthropic/v1`，其余如 `responses`/`interactions`/`systemone`/`embeddings` 属非本期协议）。
   - **落地规则**：`OpenCodeGoDriver.discoverModels()` 仅同步 `api` 中包含 `chat-completions` 或 `messages` 的模型，按 `recommended_api`（`messages` → `anthropic_messages`，`chat-completions` → `chat_completions`）决定推荐协议，并读取 `limit`、`modalities` 与 `capabilities` 回填模型元信息。
2. **Anthropic 端点单一认证头**：以 `claude-haiku-5-5` 测试 `x-api-key` 与 `Authorization: Bearer` 均返回 `HTTP 200`；固化 `OpenCodeGoDriver.resolveAuthScheme(LlmProtocol.ANTHROPIC_MESSAGES)` 返回 **`ProviderAuthScheme.X_API_KEY`**，与标准 Anthropic 协议默认策略保持一致。
3. **`system` / `tool` 的 `cache_control: {"type": "ephemeral"}` 兼容性**：返回 `HTTP 200`，响应 `usage` 标准返回 `input_tokens`、`output_tokens`、`cache_creation_input_tokens`、`cache_read_input_tokens`，完全兼容 Prompt Caching 与 `LlmUsage` 统计口径。

---

## 3. Stage 1 — 依赖、数据库迁移与基础持久层

### 3.1 Maven 依赖

#### [MODIFY] [pom.xml](file:///Users/xqy/Documents/code/athena/backend/pom.xml)

- 在 `<properties>` 增加 `<anthropic-java.version>3.25.0</anthropic-java.version>`（以 Maven 仓库解析成功的最新 3.x 稳定版为准，确保与 `okhttp 4.12.0` 无冲突）。
- 在 `<dependencies>` 增加：
  ```xml
  <dependency>
      <groupId>com.anthropic</groupId>
      <artifactId>anthropic-java</artifactId>
      <version>${anthropic-java.version}</version>
  </dependency>
  ```

### 3.2 Flyway 迁移

#### [NEW] `backend/src/main/resources/db/migration/V18__add_llm_providers_and_protocol.sql`

严格按设计文档第 3.1 节 DDL 编写：
- 新建 `llm_providers` 表、`uq_llm_providers_name_active`、`ix_llm_providers_active`。
- 放宽 `llm_model_profile_versions.ck_llm_profile_protocol` 为 `CHECK (protocol IN ('chat_completions', 'anthropic_messages'))`。
- 删除 `api_key_ciphertext`、`api_key_nonce`、`api_key_encryption_key_version`。
- 新增 `provider_id NOT NULL REFERENCES llm_providers(id) ON DELETE RESTRICT`、`sync_source`、`sync_status`、`last_synced_at` 及对应检查约束与部分唯一索引 `uq_llm_profile_provider_model_active`、`ix_llm_profile_provider_active`。

### 3.3 配置属性与枚举

#### [MODIFY] [LlmProperties.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/config/properties/LlmProperties.java)

- 新增字段：
  - `@DefaultValue("false") boolean allowPrivateEndpoints`
  - `List<String> allowedPrivateHosts`（紧凑构造中归一化为不可变小写域名/IP 集合，缺省为空列表）
- 更新 `LlmProperties.defaults()` 与受影响的单测构造调用。

#### [MODIFY] [SecretPurpose.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/common/enums/SecretPurpose.java)

- 将原 `LLM_API_KEY` 直接替换为 `LLM_PROVIDER_API_KEY("llm_provider_api_key")`（不再保留废弃枚举值）。

#### [MODIFY] [LlmProtocol.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/llm/enums/LlmProtocol.java)

- 新增 `ANTHROPIC_MESSAGES("anthropic_messages")`。

#### [NEW] `com.athena.llm.enums.LlmSyncSource` & `LlmSyncStatus` & `LlmProviderSyncStatus`

- `LlmSyncSource`：`MANUAL("manual")`、`SYNCED("synced")`
- `LlmSyncStatus`：`ACTIVE("active")`、`MISSING_UPSTREAM("missing_upstream")`
- `LlmProviderSyncStatus`：`SUCCESS("success")`、`FAILED("failed")`

### 3.4 实体与 Mapper

#### [NEW] `backend/src/main/java/com/athena/llm/entity/LlmProviderEntity.java`

- 映射 `llm_providers` 表全部字段；`baseUrl`、`catalogBaseUrl`、`lastSyncError` 标注 `@TableField(updateStrategy = FieldStrategy.ALWAYS)` 以支持 PATCH 显式清空。

#### [NEW] `backend/src/main/java/com/athena/llm/mapper/LlmProviderMapper.java`

- 继承 `BaseMapper<LlmProviderEntity>`，新增自定义查询：
  - `selectActiveByIdForUpdate(String providerId)`（`SELECT ... FOR UPDATE`，用于串行化并发同步、启停、PATCH 与删除）
  - `selectActiveById(String providerId)`
  - `countActiveModelsByProviderId(String providerId)` / `countEnabledModelsByProviderId(String providerId)`
  - `countActiveSubagentsByProviderId(String providerId)`
  - `isDefaultModelInProvider(String providerId)`
  - `isCompressionModelInProvider(String providerId)`

#### [MODIFY] [LlmModelProfileVersionEntity.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/llm/entity/LlmModelProfileVersionEntity.java)

- 删除 `apiKeyCiphertext`、`apiKeyNonce`、`apiKeyEncryptionKeyVersion` 及其 getter/setter。
- 新增 `providerId`、`syncSource`、`syncStatus`、`lastSyncedAt` 及其 getter/setter。

#### [MODIFY] [LlmModelProfileVersionMapper.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/llm/mapper/LlmModelProfileVersionMapper.java)

- 新增：
  - `selectActiveByProviderId(String providerId)`
  - `selectActiveByProviderIdForUpdate(String providerId)`
  - `softDeleteActiveByProviderId(String providerId, Instant now)`（前置校验已拦截默认模型、压缩策略与活跃子智能体引用后，软删除该供应商下全部活跃模型，历史 `runs` 外键不阻塞软删除）
  - `selectVisibleUserCatalogModels()`（`INNER JOIN llm_providers` 过滤模型与供应商双方均 `deleted_at IS NULL AND enabled = true` 且 `visible_to_users = true`）

---

## 4. Stage 2 — 统一内部 LLM 协议、SSRF 护栏、双 SPI 与适配器

### 4.1 统一内部协议（`com.athena.llm.client`）

新建以下强类型、协议无关的顶层契约文件：

| 文件 | 核心定义 |
| --- | --- |
| `LlmRole.java` | 枚举：`SYSTEM`、`USER`、`ASSISTANT`、`TOOL`（含 `@JsonValue` / `@JsonCreator` 小写序列化） |
| `LlmContentPart.java` | `sealed interface`：`TextPart(String text)`、`ImageDataPart(String mediaType, String base64Data)`（标注 Jackson 多态 `@JsonTypeInfo` + `@JsonSubTypes`，供 `RunContextSnapshotStore` 持久化与反序列化） |
| `LlmToolCall.java` | `record LlmToolCall(String id, String name, String argumentsJson)` |
| `LlmToolDefinition.java` | `record LlmToolDefinition(String name, String description, Map<String, Object> inputSchema)` |
| `LlmToolChoice.java` | 枚举：`AUTO`、`REQUIRED`、`NONE` |
| `LlmJsonSchemaFormat.java` | `record LlmJsonSchemaFormat(String name, Map<String, Object> schema, boolean strict)` |
| `LlmFinishReason.java` | 枚举：`STOP`、`TOOL_CALLS`、`LENGTH`、`CONTENT_FILTER`、`UNKNOWN`（含 `@JsonValue` 小写序列化） |
| `LlmUsage.java` | `record LlmUsage(Integer inputTokens, Integer outputTokens, Integer totalTokens, Integer cachedInputTokens)` 与 `isComplete()` |
| `LlmMessage.java` | `record LlmMessage(LlmRole role, List<LlmContentPart> parts, String toolCallId, List<LlmToolCall> toolCalls)` 与工厂方法 `ofText`、`ofParts`、`ofAssistantToolCalls`、`ofToolResult`、`plainText()` |
| `LlmRequest.java` | 不可变请求对象与 `Builder`（`messages`、`tools`、`toolChoice`、`maxTokens`、`temperature`、`topP`、`reasoningEffort`、`parallelToolCalls`、`responseFormat`、`timeoutSeconds`、`totalTimeoutSeconds`、`promptCacheKey`、`sessionId`） |
| `LlmCompleteResult.java` | `record LlmCompleteResult(String content, LlmFinishReason finishReason, LlmUsage usage)` |
| `LlmStreamResult.java` | `record LlmStreamResult(String content, String reasoningContent, List<LlmToolCall> toolCalls, LlmFinishReason finishReason, LlmUsage usage)` |
| `LlmStreamListener.java` | 接口：`onContentDelta`、`onReasoningDelta`、`onToolCallDelta`、`onCompleted` |
| `LlmClientException.java` | 统一运行时异常，含 `errorCode`、`statusCode` 与可选 `upstreamRequestId`（供网关层错误上下文与结构化日志透传）；完整覆盖 8 个归一化错误码：`llm_auth_failed`、`llm_rate_limited`、`llm_timeout`、`llm_cancelled`、`llm_provider_error`、`llm_protocol_error`、`llm_capability_error`、`llm_interrupted` |
| `LlmClient.java` | 唯一对外接口：`getCancelPollInterval()`、`complete(...)`、`stream(...)`（含取消与轮询重载） |

### 4.2 看门狗与统一门面（`com.athena.llm.client`）

#### [NEW] `LlmStreamWatchdog.java`

- 承载守护调度线程池 `WATCHDOG_EXECUTOR` 与虚拟线程执行器 `WATCH_TASK_EXECUTOR`。
- 方法：`scheduleTotalTimeout(...)`、`scheduleTotalTimeoutMillis(...)`、`scheduleCancellationWatch(...)`、`abortActiveStream(AtomicReference<Call>, AtomicReference<AutoCloseable>)`、`cancelFutureSafely(ScheduledFuture<?>)`。

#### [NEW] `LlmGatewayService.java`

- `@Primary @Service`，实现 `LlmClient`。
- 构造注入 `List<LlmProtocolAdapter>`、`LlmProviderDriverRegistry`、`LlmProperties`、`LlmRateLimiter`。
- 执行链路：
  1. 流式前置校验（`supportsStream`、取消信号）。
  2. 超时解析（`resolveCompleteTimeoutSeconds` / `resolveStreamTotalTimeoutSeconds` / `resolveStreamReadTimeoutSeconds`）。
  3. 通过 `LlmRateLimiter.acquire(...)` 获取并发与 RPM 许可（复用 `LlmRateLimiter.profileBucketKey(profileId, baseUrl, model)`，优先按 `modelProfileId` 计桶，缺失时回退 `baseUrl|model` 摘要；同步将 `LlmRateLimiter` 对 `OpenAiStreamingClient.LlmClientException` 的引用切换至顶层 `LlmClientException`）。
  4. 按 `runtime.driverKey()` 从 `LlmProviderDriverRegistry` 精确获取 `LlmProviderDriver`，解析 `ProviderAuthScheme` 与 `extraHeaders`。
  5. 按 `runtime.protocol()` 分发至对应 `LlmProtocolAdapter`。
  6. 结构化日志与错误上下文统一记录 `providerId`、`driverKey`、`protocol`、`modelProfileId` 及上游请求 ID（从 `LlmClientException.upstreamRequestId` 或适配器异常上下文透传）。

#### [DELETE] `OpenAiStreamingClient.java`

- 移除原单体实现（在 Stage 3 同步完成全部调用方迁移后再从工作区删除，或在同一提交内完成替换）。

### 4.3 SSRF 防护与供应商驱动 SPI（`com.athena.llm.provider`）

| 文件 | 核心职责 |
| --- | --- |
| `SafePublicDns.java` | 实现 `okhttp3.Dns`。解析全部 IP 后拦截回环、私网、链路本地/云元数据、未指定与多播地址；支持 `LlmProperties.allowPrivateEndpoints()` / `allowedPrivateHosts()` 受控放行以及包级测试白名单注入。 |
| `ProviderCatalogHttpSupport.java` | 校验 URL 语法（公网强制 `https`，仅白名单/测试放行 `http`；管理员输入基址严格拒绝 `userInfo`/`query`/`fragment`/路径穿越 `..`/`%2e`/`%2f`/`\`，驱动内部发起分页请求时仅允许在校验通过的基址后追加受控分页查询参数 `limit`/`after_id`），执行 `URI.normalize()` 前缀校验与可选 Host 白名单；发起禁重定向 `GET` 请求（connect 10s / read 15s / call 15s / 响应上限 2 MiB）；映射 HTTP `401`/`403`→`llm_provider_catalog_auth_failed`、`404`/`405`→`llm_provider_catalog_unsupported`、其他异常/超时/5xx/非 JSON→`llm_provider_catalog_unavailable`。 |
| `ProviderAuthScheme.java` | 枚举：`BEARER_TOKEN`、`X_API_KEY`。 |
| `LlmProviderDriver.java` | SPI 接口：元数据方法 + `resolveBaseUrl(provider, protocol)` + `resolveAuthScheme(protocol)` + `buildExtraHeaders(runtime, request)` + `discoverModels(provider, apiKey)`。 |
| `StandardOpenAiDriver.java` | `key="standard_openai"`；支持 `chat_completions`；`requiresBaseUrl=true`；目录端点 `{catalogBaseUrl或baseUrl}/models`（规范化尾部 `/` 与 `/v1`）；认证 `BEARER_TOKEN`。 |
| `StandardAnthropicDriver.java` | `key="standard_anthropic"`；支持 `anthropic_messages`；默认 `https://api.anthropic.com`；目录端点 `{catalogBaseUrl或baseUrl}/v1/models`（规范化尾部 `/` 与 `/v1` 防重复路径，支持 `limit=100` + `after_id` 分页，上限 10 页 / 1000 模型）；认证 `X_API_KEY`（目录拉取走原生 OkHttp 时由驱动显式附带 `anthropic-version: 2023-06-01`，推理调用由 Anthropic SDK 自动维护该头避免重复或版本覆盖）。 |
| `OpenCodeGoDriver.java` | `key="opencode_go"`；支持 `chat_completions`、`anthropic_messages`；默认端点 `/inference/go/openai/v1` 与 `/inference/go/anthropic`；目录默认 `/inference/go/v1`（Host 白名单 `opencode.ai`、路径前缀 `/inference/go` 或 `/zen/go`），解析 `data[]` 并过滤仅保留 `api` 含 `chat-completions`/`messages` 的模型，按 `recommended_api` 决定协议并读取 `limit`/`modalities`/`capabilities`；注入 `x-opencode-session`（优先级：`sessionId` → `promptCacheKey` → `"athena-" + UUID`）；`resolveAuthScheme(ANTHROPIC_MESSAGES)` 固定返回 `X_API_KEY`。 |
| `LlmProviderDriverRegistry.java` | `@Component`，聚合全部 `LlmProviderDriver` Bean，按稳定顺序（`standard_openai`、`standard_anthropic`、`opencode_go`、其余按 `key` 排序）暴露 `listAll()`、`findByKey()`、`requireByKey()`、`supportsProtocol()`。 |

### 4.4 协议适配器 SPI 与实现（`com.athena.llm.provider.protocol`）

#### [NEW] `LlmProtocolAdapter.java`

- `LlmProtocol protocol()`
- `LlmCompleteResult complete(RuntimeModelProfile runtime, LlmRequest request, ProviderAuthScheme authScheme, Map<String, String> extraHeaders, int timeoutSeconds)`
- `LlmStreamResult stream(RuntimeModelProfile runtime, LlmRequest request, LlmStreamListener listener, ProviderAuthScheme authScheme, Map<String, String> extraHeaders, int readTimeoutSeconds, int totalTimeoutSeconds, BooleanSupplier cancellationCheck, Duration cancelPollInterval)`

#### [NEW] `OpenAiChatCompletionsAdapter.java`

- 基于项目现有 `com.openai:openai-java` 实现。
- OkHttp 派生配置：`followRedirects(false)`、`followSslRedirects(false)`、挂载 `SafePublicDns`；Interceptor 先 `removeHeader("Authorization")` 与 `removeHeader("x-api-key")`，再按 `authScheme` 写入单一认证头并合并 `extraHeaders`（禁止覆盖 `Content-Type` 与认证头）；异常日志记录上游 `x-request-id`。
- 双向转换：`LlmRequest` → `ChatCompletionCreateParams`（`ImageDataPart` → `image_url` data URL，`LlmToolDefinition` → `function` 定义，`LlmJsonSchemaFormat` → `response_format`）；响应与流式块 → `LlmCompleteResult` / `LlmStreamResult`、`LlmFinishReason`、`LlmUsage`。
- 接入 `LlmStreamWatchdog` 控制总超时与取消中断。

#### [NEW] `AnthropicMessagesAdapter.java`

- 基于新引入的 `com.anthropic:anthropic-java` 实现。
- 剥离 `baseUrl` 尾部 `/` 及多余的 `/v1` 后传给 `AnthropicOkHttpClient.builder()`，复用共享 `OkHttpClient` 连接池、`SafePublicDns`、禁重定向、`maxRetries(0)`。
- Interceptor 先执行单一认证头重写（`X_API_KEY` 保留并移除 `Authorization`，`BEARER_TOKEN` 移除 `x-api-key` 并写入 `Authorization: Bearer <apiKey>`），再合并 `extraHeaders`（禁止覆盖 `Content-Type` 与认证头）；异常日志记录上游 `request-id`。
- 严格落实设计文档第 5.3.2 节全部语义规则：
  - `system` 输出为带 `cache_control: {"type": "ephemeral"}` 的 `TextBlockParam` 数组；
  - `responseFormat` 在 `system` 末尾追加纯 JSON 输出与 Schema 约束；
  - 多模态 `user` 消息中 `ImageDataPart` 直接转为 SDK Base64 `ImageBlockParam`；
  - `assistant` 消息中 `LlmToolCall` 转为 `tool_use` 块（非法 JSON 或解析结果非 JSON Object 一律兜底 `{}`）；通用相邻同角色消息合并、孤立 `tool_result`/未配对 `tool_use` 降级清理、空内容占位、首条非 `user` 补齐占位 `user`；
  - `LlmToolChoice` 映射（`AUTO`→`auto`、`REQUIRED`→`any`、`NONE`→跳过 `tools`），末位 `tool` 附加 `cache_control: {"type": "ephemeral"}`，`parallelToolCalls == false` 设置 `disableParallelToolUse(true)`；
  - `max_tokens` 必填（优先 `request.maxTokens()`，其次 `runtime.maxOutputTokens()`，兜底 `4096`）；`temperature` 运行时 clamp 到 `[0.0, 1.0]`，`temperature` 与 `top_p` 互斥时优先 `temperature`，`reasoningEffort` 显式忽略；
  - `finishReason` 归一化为 `LlmFinishReason`；
  - `LlmUsage` 显式计算 `totalInputTokens = input + cache_creation + cache_read` 与 `totalTokens = totalInputTokens + output`；
  - 流式维护 `contentBlockIndex -> toolCallOrdinal` 独立映射、无参工具空参数归一化 `"{}"`，严格执行 `MAX_STREAM_CHUNKS = 65536`、`MAX_TOOL_CALLS = 8`、`MAX_TOOL_ARGUMENT_BYTES = 64 KiB`、`MAX_ACCUMULATED_TEXT_CHARS = 2M` 四项安全上限控制，并接入 `LlmStreamWatchdog` 中断 `StreamResponse` 与 OkHttp `Call`；
  - 错误码映射：`AnthropicServiceException` 的 `401`/`403`→`llm_auth_failed`、`429`→`llm_rate_limited`、其他→`llm_provider_error`；超时→`llm_timeout`；取消→`llm_cancelled`；流式超限/响应协议异常→`llm_protocol_error`；能力不支持（如网关层 `supportsStream=false` 校验）→`llm_capability_error`；线程中断→`llm_interrupted`。
  - 注：若单个类方法数或复杂度接近 Checkstyle 限制（方法 ≤ 100 行、圈复杂度 ≤ 15），将消息规范化逻辑拆分为同包内的包级辅助类 `AnthropicMessageNormalizer.java`。

---

## 5. Stage 3 — 业务服务、HTTP 控制器、上层业务迁移与架构护栏

### 5.1 DTO 与领域校验

#### [MODIFY] [LlmModels.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/llm/model/LlmModels.java)

- **供应商相关 DTO**：`LlmProviderDriverResponse`、`LlmProviderDriverListResponse`、`LlmProviderCreateRequest`（`name`、`driverKey`、`apiKey`、`baseUrl`、`catalogBaseUrl`、`autoSyncModels` 默认 `true`）、`LlmProviderUpdatePatch`（支持 `expectedVersion` 乐观锁与保留原密文）、`LlmProviderEnabledRequest`、`LlmProviderResponse`（含 `totalModels`、`enabledModels`、`lastSyncedAt`、`lastSyncStatus`、`lastSyncError`、`version`）、`LlmProviderListResponse`、`LlmProviderSyncSummary`、`LlmProviderCreateResponse`、`RemoteModelCatalogItem`、`RemoteModelCatalogResponse`。
- **模型配置 DTO**：
  - `ModelProfileCreateRequest`：必填 `providerId`，移除 `apiKey` 与 `baseUrl`（端点由所属供应商及驱动自动推导，不允许单模型手工覆盖）；`protocol` 以 `String` 接收并在校验中统一抛出 `DomainException(422, "llm_protocol_invalid")`。
  - `ModelProfileUpdatePatch`：移除 `api_key`、`provider_id`、`base_url`（禁止跨供应商迁移与单模型覆盖端点）；支持 `protocol`（不可为 `null`）与全部运行参数/场景字段。
  - `ModelProfileResponse`：移除凭据字段，增加 `providerId`、`providerName`、`driverKey`、`providerEnabled`、`syncSource`、`syncStatus`、`lastSyncedAt`。
  - `ModelSnapshot` & `RuntimeModelProfile`：携带 `LlmProtocol protocol`、`String providerId`、`String driverKey`；`RuntimeModelProfile.toString()` 继续掩码 `apiKey=***`。
- **参数校验**：Anthropic 协议下校验 `temperature <= 1.0`。

### 5.2 核心管理服务

#### [NEW] `backend/src/main/java/com/athena/llm/service/LlmProviderService.java`

- `listDrivers(AuthContext actor)`
- `listProviders(AuthContext actor)`（聚合活跃/启用模型计数）
- `createProvider(AuthContext actor, LlmProviderCreateRequest req)`：短事务插入 `llm_providers` → 事务外按驱动拉取远端模型（`autoSyncModels == true` 时）→ 独立短事务 `FOR UPDATE` 串行化写入增量 Upsert 结果。
- `updateProvider(AuthContext actor, String providerId, LlmProviderUpdatePatch patch)`：校验 `expected_version` 乐观锁、名称唯一性；留空/null `api_key` 保留原密文；变更 `base_url` 时同一短事务内按 `driver.resolveBaseUrl(provider, model.protocol)` 级联更新下属活跃模型 `base_url`。
- `setProviderEnabled(AuthContext actor, String providerId, Boolean enabled)`：停用前检查默认模型与压缩策略引用（`409`）。
- `deleteProvider(AuthContext actor, String providerId)`：检查默认模型、压缩策略与子智能体引用（`409`）；允许时调用 `softDeleteActiveByProviderId` 级联软删除下属全部活跃模型（历史 `runs` 外键不受软删除影响）。
- `syncProviderModels(AuthContext actor, String providerId)`：事务外拉取（最多 10 页 / 1000 模型）→ `FOR UPDATE` 短事务增量 Upsert（新增默认 `enabled=false, visible_to_users=false`，`name` 截断 120 字符，远端缺失元信息时回填系统默认安全值：`context_window_tokens = 128000`、`max_output_tokens = 8192`、`request_timeout_seconds = 120`、`execution_timeout_seconds = 300`、`max_concurrency = 4`、`supports_stream = true`、`supports_tools = true`、`tokenizer_encoding = o200k_base`；已有保留管理配置并恢复 `active`；远端缺失且 `sync_source='synced'` 标记 `missing_upstream`）。

#### [MODIFY] [ModelProfileService.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/llm/service/ModelProfileService.java)

- 注入 `LlmProviderMapper` 与 `LlmProviderDriverRegistry`。
- `listWithDefault(actor, providerId, enabled)` 支持按供应商与启停状态筛选，填充供应商元信息。
- `listUserCatalog()` 改为调用 `profileMapper.selectVisibleUserCatalogModels()`（`INNER JOIN llm_providers`）。
- `create()` / `update()` 强制校验所属供应商存在且未删除、驱动支持所选协议，端点统一由 `driver.resolveBaseUrl(provider, protocol)` 推导，不接受单模型 `api_key` 与自定义 `base_url`。
- `resolveActiveProfileEntity()`、`setDefault()`、`setCompressionPolicy()` 统一校验关联供应商未删除且 `enabled == true`（否则抛 `422 llm_provider_disabled`）。
- `resolveRuntimeCredentials()` 统一使用 `SecretPurpose.LLM_PROVIDER_API_KEY` 解封关联供应商 API Key。

#### [MODIFY] [LlmController.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/llm/controller/LlmController.java)

新增 7 个端点并更新 `GET /api/v1/admin/llm/model-profiles` 可选查询参数（`provider_id`、`enabled`）：
- `GET /api/v1/admin/llm/provider-drivers`
- `GET /api/v1/admin/llm/providers`
- `POST /api/v1/admin/llm/providers`
- `PATCH /api/v1/admin/llm/providers/{provider_id}`
- `PUT /api/v1/admin/llm/providers/{provider_id}/enabled`
- `DELETE /api/v1/admin/llm/providers/{provider_id}`
- `POST /api/v1/admin/llm/providers/{provider_id}/sync-models`

### 5.3 上层 11 个业务类全面迁移至中性统一协议

全部移除对 `OpenAiStreamingClient` 的引用及 OpenAI 专有 Map 结构，改用 `com.athena.llm.client.*`：

| 类 | 关键改动 |
| --- | --- |
| `RunExecutor.java` | 注入 `LlmClient`，使用 `LlmRequest` / `LlmMessage` / `LlmStreamListener` / `LlmFinishReason` / `LlmUsage`，透传 `sessionId`（`ctx.run.getSessionId()`，为空回退 `ctx.run.getId()`） |
| `ContextEpisodeEngine.java` | 注入 `LlmClient`，使用 `LlmJsonSchemaFormat`，透传参数 `sessionId` |
| `AutoTitleService.java` | 注入 `LlmClient`，透传参数 `sessionId` |
| `RunContextAssembler.java` | 注入 `LlmClient`，工具定义构建改为 `LlmToolDefinition`，图片消息改为 `ImageDataPart` |
| `LlmJudgeGrader.java` | 注入 `LlmClient`，使用 `LlmRequest` / `LlmCompleteResult` |
| `ApprovalSummaryTemplateGenerator.java` | 注入 `LlmClient`，使用 `LlmRequest` / `LlmCompleteResult` |
| `RunContextSnapshotStore.java` | 快照序列化/反序列化改用 `LlmMessage` 与多态 `LlmContentPart` |
| `MessageTokenCache.java` | 对 `TextPart` 按 jtokkit 计数，对 `ImageDataPart` 按固定图像估算值计数（避免按 Base64 字符串长度高估 token），并适配 `LlmToolCall` 的 token 估算 |
| `ContextBudgetCalculator.java` | 消息与工具预算计算切换为 `LlmMessage` / `LlmToolDefinition` |
| `MidRunContextCompactor.java` | 迁移消息列表类型至 `LlmMessage` |
| `ToolRoundCoordinator.java` | 迁移 `MergedToolCall` 至 `LlmToolCall`、`ChatMessage` 至 `LlmMessage` |

### 5.4 架构护栏

#### [MODIFY] [ArchitectureGuardrailTest.java](file:///Users/xqy/Documents/code/athena/backend/src/test/java/com/athena/architecture/ArchitectureGuardrailTest.java)

新增测试方法 `business_packages_must_not_depend_on_llm_provider_or_sdks()`：
- 禁止 `com.athena.llm` 之外的任何类直接依赖 `com.athena.llm.provider..`、`com.openai..` 或 `com.anthropic..`。

---

## 6. Stage 4 — 前端契约、导航路由与双管理页面

### 6.1 契约与基础层

- **[MODIFY]** [schema.d.ts](file:///Users/xqy/Documents/code/athena/frontend/src/shared/api/schema.d.ts)：同步 `LlmProtocol`、`LlmProviderDriver*`、`LlmProvider*`、`LlmProviderSyncSummary`、`ModelProfile*` 全部新契约与 7 个新端点路径。
- **[MODIFY]** [queryKeys.ts](file:///Users/xqy/Documents/code/athena/frontend/src/features/admin/queryKeys.ts)：新增 `llmProviderDrivers()`、`llmProviders()`。
- **[MODIFY]** [modelLlm.ts](file:///Users/xqy/Documents/code/athena/frontend/src/features/admin/modelLlm.ts)：导出驱动/供应商/同步摘要类型、供应商注册与编辑表单校验；`ModelProfileFormValues` 移除 `api_key` 与 `base_url` 手填项，新增必选 `provider_id` 与 `protocol`，并在 `anthropic_messages` 协议下校验 `temperature <= 1.0`。
- **[MODIFY]** [api.ts](file:///Users/xqy/Documents/code/athena/frontend/src/features/admin/api.ts) & [hooks.ts](file:///Users/xqy/Documents/code/athena/frontend/src/features/admin/hooks.ts)：封装 7 个供应商接口函数与对应 TanStack Query / Mutation Hooks；`createProvider` / `syncModels` / `setEnabled` / `delete` / `update` 成功后同步刷新 `adminKeys.llmProviders()` 与 `adminKeys.modelProfiles()`。
- **[MODIFY]** [display.ts](file:///Users/xqy/Documents/code/athena/frontend/src/features/admin/display.ts)：新增 `modelProtocolLabel(protocol)`、`providerSyncStatusLabel(status)`、`modelSyncStatusLabel(status)`。
- **[MODIFY]** [errorMessages.ts](file:///Users/xqy/Documents/code/athena/frontend/src/features/admin/errorMessages.ts)：补齐设计文档第 6.4 节全部新增错误码的中文提示。

### 6.2 导航与路由

- **[MODIFY]** [navigation.ts](file:///Users/xqy/Documents/code/athena/frontend/src/app/shell/navigation.ts)：`ShellAdminIconKey` 增加 `"providers"`；`SUPER_ADMIN_NAVIGATION` 顶部新增 `{ icon: "providers", label: "LLM 供应商", to: "/admin/providers" }`。
- **[MODIFY]** `frontend/src/app/shell/SidebarWorkspaceNav.tsx`：映射 `"providers"` 图标（如 `lucide-react` 的 `Server` 或 `Plug`）。
- **[MODIFY]** [AppRoutes.tsx](file:///Users/xqy/Documents/code/athena/frontend/src/app/AppRoutes.tsx)：在 `SuperAdminRoute` 下新增懒加载路由 `/admin/providers` → `AdminProvidersPage`。

### 6.3 页面组件

- **[NEW]** `frontend/src/features/admin/AdminProvidersPage.tsx` & `ProviderDialogs.tsx`：
  - 列表页展示每个供应商的名称、驱动标签、启停状态、模型统计（`已启用 X / 共 Y`）、最近同步时间与状态（失败附错误说明；当错误码为 `llm_provider_catalog_unsupported` 时以温和引导提示「该供应商未提供模型目录接口，请手动添加模型」而非致命标红）、操作按钮（**同步模型列表**、编辑/轮换 Key、启停、删除）。
  - 注册弹窗由 `useLlmProviderDrivers()` 动态驱动，默认勾选「注册后自动拉取全部模型」，根据 `requires_base_url` 控制端点必填校验。
  - 编辑弹窗留空 API Key 保留原密文；修改 `base_url` 时显示级联更新下属模型端点提示。
  - 同步结果摘要 Banner / Toast 显示新增、更新、缺失数量。
- **[MODIFY]** [AdminModelsPage.tsx](file:///Users/xqy/Documents/code/athena/frontend/src/features/admin/AdminModelsPage.tsx) & [ModelProfileDialogs.tsx](file:///Users/xqy/Documents/code/athena/frontend/src/features/admin/ModelProfileDialogs.tsx)：
  - 列表页顶部新增「所属供应商」与「启用状态」筛选控件；卡片展示所属供应商徽章、协议标签与 `missing_upstream` 警告徽章，提供一键启用/停用开关；删除同步模型时明确提示「同步模型建议停用而非删除，删除后下次同步将重新入库」。
  - 创建/编辑弹窗彻底移除 API Key 输入框与自定义 `base_url` 输入框，仅只读展示所属供应商推导端点；创建时必选供应商并按驱动支持的协议动态过滤 `protocol` 下拉框，`anthropic_messages` 协议下温度输入提示并限制 `<= 1.0`；编辑态禁止修改 `provider_id`，关闭/切换弹窗及时清理临时筛选与错误状态。

---

## 7. Stage 5 — 自动化测试、护栏检查与端到端验收

### 7.1 后端测试（严格无 Mock，基于 `HttpServer` + PostgreSQL）

- **新增测试**：
  - `LlmProviderDriverRegistryTest`：驱动排序、精确查找、协议支持校验。
  - `SafePublicDnsTest`：公网放行、回环/私网/链路本地/云元数据拦截、`allowedPrivateHosts` 白名单及白名单 `http://` 放行，并在目录拉取与推理调用双侧生效。
  - `ProviderCatalogHttpSupportTest`：HTTPS 强制、管理员输入拒绝 `query`/`userInfo`/`fragment` 但受控分页参数（`limit`/`after_id`）放行、路径穿越拦截、Host 白名单、401/403/404/405/5xx/超限映射。
  - `OpenAiChatCompletionsAdapterTest`：双向契约转换、Interceptor 清除默认头并注入单一认证头 + 扩展头（禁止 `extraHeaders` 覆盖 `Content-Type` 与认证头）、流式增量与工具调用、取消与总超时、`x-request-id` 日志。
  - `AnthropicMessagesAdapterTest`：`com.anthropic:anthropic-java` SDK 对接本地 `HttpServer`；校验 `/v1` 剥离防重复路径、Interceptor 单一认证头重写与禁止 `extraHeaders` 覆盖 `Content-Type`/认证头、`system` 与末位 `tool` 的 `cache_control`、`responseFormat` 围栏 JSON、`ImageDataPart` Base64 转换、通用同角色合并与孤立 `tool_result` 兜底、`tool_use.input` 非对象兜底 `{}`、`LlmToolChoice`（`AUTO`/`REQUIRED`/`NONE`）、`max_tokens` 兜底链（`4096`）、`temperature`/`top_p` 互斥、运行时 `temperature` clamp、`reasoningEffort` 显式忽略但 `thinking_delta` 正常透传、`parallelToolCalls`、`LlmFinishReason` `@JsonValue` 归一化、`LlmUsage.isComplete()` 口径、`contentBlockIndex -> toolCallOrdinal` 映射、无参工具 `"{}"`、4 项流式上限控制、取消与总超时中断、`AnthropicServiceException` 错误码映射与 `request-id` 日志。
  - `StandardAnthropicDriverTest`：尾部 `/` 与 `/v1` 路径规范化（防 `/v1/v1/models`）、分页拉取（`limit=100` + `after_id`）与 10 页 / 1000 模型上限保护。
  - `OpenCodeGoDriverTest`：`x-opencode-session` 优先级与兜底、协议推荐逻辑、Host 白名单拦截。
  - `LlmGatewayServiceTest`：按 `driverKey` 与 `protocol` 精确路由、未注册驱动报错、限流生效。
  - `LlmProviderServiceTest`：PostgreSQL 集成测试覆盖注册与事务外自动同步（含失败容错、404/405 映射 `llm_provider_catalog_unsupported`）、非法 `driver_key` 返回 `422 llm_provider_driver_invalid`、`FOR UPDATE` 并发同步串行化、增量 Upsert（新增 disabled / 120 字符截断 / 8 项默认安全值 / 保留人工配置 / `missing_upstream` / 自动恢复）、`PATCH base_url` 级联更新与 `expected_version` 乐观锁、停用/删除活跃引用保护、`SecretPurpose.LLM_PROVIDER_API_KEY` 加密解封。
- **迁移与扩展既有测试**：
  - 将引用 `OpenAiStreamingClient` 的既有测试文件（`RunIntegrationTestSupport`、`EvalIntegrationTestSupport`、`ToolIntegrationTestSupport`、`RunExecutorPromptCacheTest`、`ContextBudgetCalculatorTest`、`MessageTokenCacheTest`、`RunContextSnapshotStoreTest` 等）迁移至 `LlmClient` / 中性协议 DTO，并新增 `RunContextSnapshotStore` 含 `LlmContentPart` 多态序列化/反序列化断言，以及 `MessageTokenCache` 对 `ImageDataPart` 非 Base64 估算与 `LlmToolCall` 估算断言。
  - 扩展 `ModelProfileServiceTest`、`ModelProfileServiceUpdateTest`、`LlmControllerTest` 覆盖 `provider_id` 必填、禁止单模型 `api_key`/`base_url`、Anthropic `temperature > 1.0` 返回 `422`、全入口供应商启用校验、POST/PATCH 统一返回 `422 llm_protocol_invalid`、7 个新端点的 Super Admin 鉴权。

### 7.2 前端测试

- **[MODIFY]** [adminFixtures.ts](file:///Users/xqy/Documents/code/athena/frontend/src/test/adminFixtures.ts)：为 `makeModelProfile` 补齐 `provider_id`、`provider_name`、`driver_key`、`provider_enabled`、`sync_source`、`sync_status`、`last_synced_at`；新增 `makeLlmProviderDriver`、`makeLlmProvider`。
- **[NEW]** `frontend/src/features/admin/adminProviders.test.tsx`：测试动态驱动渲染、注册供应商与首次自动同步摘要、`llm_provider_catalog_unsupported` 温和引导、手动同步、编辑轮换 Key（留空保留）、启停与删除冲突提示。
- **[MODIFY]** [adminModels.test.tsx](file:///Users/xqy/Documents/code/athena/frontend/src/features/admin/adminModels.test.tsx)、[adminModel.test.ts](file:///Users/xqy/Documents/code/athena/frontend/src/features/admin/adminModel.test.ts)、[AppShell.test.tsx](file:///Users/xqy/Documents/code/athena/frontend/src/app/AppShell.test.tsx)：覆盖按供应商筛选、一键启停开关、上游下线徽章、同步模型删除防误删提示、无 API Key/`base_url` 输入框与只读端点展示、Anthropic 温度上限校验及「LLM 供应商」导航入口。

### 7.3 全量验证命令与验收清单

```bash
mvn -f backend/pom.xml test
cd frontend && npm run lint && npm run typecheck && npm test && npm run build
```

手工端到端验收：

1. 重建数据库并清空 Redis 缓存后启动前后端服务。
2. 以 Super Admin 进入「LLM 供应商」，至少注册两个不同驱动/协议的供应商实例（例如 `OpenAI 标准协议` 搭配 `Anthropic 标准协议` 或 `OpenCode Go`），确认首次注册自动拉取模型且全部默认未启用。
3. 进入「模型与压缩策略」，按供应商筛选，分别启用不同协议的模型并设为对用户可见。
4. 在对话页依次切换不同供应商模型发起对话与工具调用，验证流式正文、思考输出与工具调用均正常完成。
5. 返回「LLM 供应商」手动触发「同步模型列表」，确认已开启模型的自定义配置未被覆盖且同步统计正确。

---

## 8. 风险与缓解

| 风险 | 缓解措施 |
| --- | --- |
| `com.anthropic:anthropic-java` 内部 `okhttp` 传递依赖版本与项目 `4.12.0` 不一致 | 在 `backend/pom.xml` 中显式固定 `okhttp.version` 并执行 `mvn -f backend/pom.xml dependency:tree` 核验。 |
| `OpenAiStreamingClient` 删除导致 20+ 既有测试一次性编译报错 | 在 Stage 2~3 先建齐新协议与适配器，通过批量脚本/清单迁移上层类与测试夹具后，在同一提交中删除 `OpenAiStreamingClient` 并运行全量编译。 |
| `AnthropicMessagesAdapter` 单文件超过 Checkstyle 限制 | 按职责拆分为 `AnthropicMessagesAdapter`（客户端/流式消费）与 `AnthropicMessageNormalizer`（消息/工具转换与规范化），确保方法 ≤ 100 行、圈复杂度 ≤ 15。 |
| OpenCode Go Anthropic 网关与官方 Anthropic 在认证头或 `cache_control` 上存在细微差异 | 通过 Stage 0 真实端点 Spike 提前确认后再固化 `OpenCodeGoDriver` 配置。 |
