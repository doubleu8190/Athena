# 通用多供应商 LLM 接入网关技术方案

## 1. 背景、定位与屏蔽边界

### 1.1 现状与问题

Athena 当前的 LLM 接入体系面向单一协议与单模型凭据设计，在接入多个异构 LLM 供应商（自建推理服务、商业模型 API、模型聚合/订阅网关等）时存在以下结构性限制：

- **凭据与端点冗余分散**：`llm_model_profile_versions` 表在每条模型记录上独立保存 `base_url` 与加密 `api_key`，缺少供应商实体层；同一供应商下的多个模型无法共享凭据，轮换 API Key 需逐条更新。
- **协议与 SDK 强耦合**：`protocol` 约束固定为 `chat_completions`，[LlmProtocol.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/llm/enums/LlmProtocol.java) 仅包含 `CHAT_COMPLETIONS`；[OpenAiStreamingClient.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/llm/client/OpenAiStreamingClient.java) 直接绑定 `com.openai:openai-java` SDK，同时承担协议编解码、限流、超时控制与取消轮询全部职责。
- **业务层穿透基础设施细节**：`RunExecutor`、`RunContextAssembler`、`ContextEpisodeEngine`、`AutoTitleService`、`LlmJudgeGrader`、`ApprovalSummaryTemplateGenerator` 均直接依赖具体类 `OpenAiStreamingClient`，新增协议或供应商差异时容易向业务代码扩散。
- **缺少供应商级模型同步与扩展头机制**：管理员需逐个手动录入模型 ID 与端点，无法按供应商批量拉取与增量同步模型列表，也缺少统一机制注入供应商要求的认证方式或路由请求头。

### 1.2 核心设计目标与业务闭环

本方案建立面向多供应商扩展的**进程内统一 LLM 网关**，实现「两级管理、统一调用、细节隔离」的四步业务闭环：

1. **供应商管理页注册供应商**：超级管理员在「LLM 供应商」（`/admin/providers`）注册供应商实例（选择供应商驱动、填写名称、端点与 API Key）。首次注册默认触发远端模型目录拉取，将该供应商全部可用模型入库。
2. **模型管理页按需启停与调参**：超级管理员在「模型与压缩策略」（`/admin/models`）按供应商浏览模型，选择开启或停用对应模型、配置用户可见性与场景展示信息、调整并发/超时/温度参数；后续上游模型更新时，管理员可手动触发「同步模型列表」执行增量更新。
3. **用户对话选择模型**：普通用户在对话页通过现有 `GET /api/v1/models` 选择任意已启用、用户可见且所属供应商已启用的模型。
4. **Run 运行时装配与统一调用**：上层业务只传入所选 `modelProfileId` 与中性对话参数；`ModelProfileService` 自动装配所属供应商的加密凭据、目标端点、协议类型与模型参数，透传 `sessionId` 后统一交由 `LlmClient` 执行路由、限流、超时控制与协议适配。

### 1.3 上层业务屏蔽边界

| 关注点 | 上层业务层是否感知 | 实际归属层 |
| --- | --- | --- |
| 模型业务标识（`modelProfileId`）、统一中性协议对象（`LlmRequest` / `LlmMessage` / `LlmToolDefinition` 等）、稳定 `sessionId` | 感知 | 上层业务模块 |
| 任何 `OpenAi*` / `Anthropic*` 类、底层官方 SDK（`com.openai..` / `com.anthropic..`）或专有消息/工具 JSON 结构 | **不感知（ArchUnit 强制拦截）** | `com.athena.llm.provider.protocol` |
| 所属供应商凭据（`api_key`）、启停状态、端点 `base_url`、模型参数补全 | 不感知 | `ModelProfileService` |
| 并发/RPM 限流、流式看门狗（取消轮询与总超时） | 不感知 | `LlmGatewayService` / `LlmStreamWatchdog` |
| 认证头方案（`Bearer` / `x-api-key`）与供应商扩展请求头 | 不感知 | `LlmProviderDriver` |
| 通信协议报文格式、角色交替约束、SSE 增量解析、错误码与结束原因归一化 | 不感知 | `LlmProtocolAdapter` |
| 远端模型目录拉取路径、鉴权方式、响应解析与 SSRF 防护 | 不感知 | `LlmProviderDriver` / `ProviderCatalogHttpSupport` |

### 1.4 范围边界

- **通信协议（`LlmProtocol`）**：本期内置 `chat_completions`、`anthropic_messages`。后续新增协议（如 OpenAI Responses、Google Gemini 原生协议）通过新增 `LlmProtocolAdapter` 扩展。
- **供应商驱动（`LlmProviderDriver`）**：分为两类：
  - **通用标准驱动**：`standard_openai`（适配任意遵循 OpenAI Chat Completions 标准的供应商或自建服务）、`standard_anthropic`（适配任意遵循 Anthropic Messages 标准的供应商或兼容网关）。
  - **专属网关驱动**：仅用于存在多协议分流、非标模型目录或专属请求头的供应商，首批内置 `opencode_go`（后续按需扩展 `azure_openai`、`openrouter` 等）。
- 本期在 Athena 后端进程内实现统一网关分层，不新增独立外部网关进程。
- 本期仅保留模型级并发与 RPM 限流（`LlmRateLimiter` 按 `modelProfileId` 维度计桶），**不支持供应商级共享限流**。
- **不兼容存量独立模型数据**：全部模型必须归属于已注册的供应商实例（`provider_id NOT NULL`），API Key 统一收口至 `llm_providers` 表管理，模型表不再保留自身密文列。升级前需清空或重建旧的模型配置相关表数据。

---

## 2. 总体架构设计

### 2.1 四层正交概念与分层架构

架构将以下四个概念正交分离：

| 层次 | 概念 | 职责与举例 | 载体 |
| --- | --- | --- | --- |
| 1. 协议层 | **协议（`LlmProtocol`）** | 定义网络报文格式与流式 SSE 规范。例如：`chat_completions`、`anthropic_messages`。 | `LlmProtocol` 枚举 + `LlmProtocolAdapter` |
| 2. 驱动层 | **供应商驱动（`LlmProviderDriver`）** | 定义与目标网关交互的接入规则（支持哪些协议、默认端点、模型目录拉取与解析、认证方案、扩展请求头）。例如：`standard_openai`、`standard_anthropic`、`opencode_go`。 | 代码注册的 `@Component` SPI Bean + `LlmProviderDriverRegistry` |
| 3. 供应商层 | **供应商实例（Provider）** | 管理员在页面注册的具体账号或渠道，绑定一个 `driver_key`，保存端点地址与加密 API Key。例如：「DeepSeek 生产」「Anthropic 官方」「OpenCode Go 订阅」。 | 数据库 `llm_providers` 表 |
| 4. 模型层 | **模型配置（Model Profile）** | 归属于某个供应商实例的具体可用模型，记录该模型使用的 `protocol`、`model` ID、运行参数、同步状态与启停开关。 | 数据库 `llm_model_profile_versions` 表 |

```mermaid
flowchart TB
    subgraph UI["前端界面（由后端元数据驱动）"]
        P_PROV["LLM 供应商管理页 (/admin/providers)"]
        P_MODEL["模型管理页 (/admin/models)"]
        P_CHAT["对话页 ModelSelectorPopover"]
    end

    subgraph API["HTTP 控制器与管理服务 com.athena.llm"]
        CTRL["LlmController"]
        PSVC["LlmProviderService (供应商实例 CRUD 与同步)"]
        MSVC["ModelProfileService (模型目录与运行时装配)"]
    end

    subgraph Upper["上层业务模块（仅依赖 LlmClient）"]
        RE["RunExecutor / AutoTitleService / ContextEpisodeEngine / LlmJudgeGrader / ApprovalSummaryTemplateGenerator"]
    end

    subgraph Core["统一调用门面 com.athena.llm.client"]
        IF["LlmClient"]
        GW["LlmGatewayService (@Primary: 限流 / 超时 / 驱动装配 / 协议路由)"]
        RL["LlmRateLimiter"]
        WD["LlmStreamWatchdog"]
    end

    subgraph SPI["正交双 SPI com.athena.llm.provider"]
        REG["LlmProviderDriverRegistry"]
        DRV["LlmProviderDriver (驱动层)"]
        D_OAI["StandardOpenAiDriver (standard_openai)"]
        D_ANT["StandardAnthropicDriver (standard_anthropic)"]
        D_GO["OpenCodeGoDriver (opencode_go)"]
        CAT["ProviderCatalogHttpSupport"]
        PA["LlmProtocolAdapter (协议层)"]
        A_OAI["OpenAiChatCompletionsAdapter (chat_completions)"]
        A_ANT["AnthropicMessagesAdapter (anthropic_messages)"]
    end

    P_PROV --> CTRL --> PSVC
    P_MODEL --> CTRL --> MSVC
    P_CHAT --> CTRL --> MSVC
    PSVC --> REG
    PSVC --> MSVC
    Upper --> MSVC
    Upper --> IF --> GW
    GW --> RL
    GW --> REG
    GW --> PA
    REG --> DRV
    DRV --- D_OAI
    DRV --- D_ANT
    DRV --- D_GO
    D_OAI --> CAT
    D_ANT --> CAT
    D_GO --> CAT
    PA --- A_OAI
    PA --- A_ANT
    A_OAI --> WD
    A_ANT --> WD
```

### 2.2 核心业务时序图

```mermaid
sequenceDiagram
    actor Admin as 超级管理员
    actor User as 普通用户
    participant UI as 前端管理台/对话页
    participant PSVC as LlmProviderService
    participant MSVC as ModelProfileService
    participant DB as PostgreSQL
    participant GW as LlmGatewayService
    participant Upstream as 供应商服务端点

    Admin->>UI: 注册供应商 (name, driver_key, api_key, auto_sync_models=true)
    UI->>PSVC: POST /api/v1/admin/llm/providers
    PSVC->>DB: 短事务插入 llm_providers (SecretCipher 加密)
    PSVC->>Upstream: 事务外按驱动规则拉取模型目录
    Upstream-->>PSVC: 模型列表
    PSVC->>DB: 独立短事务增量 Upsert llm_model_profile_versions (新模型默认 disabled)
    PSVC-->>UI: 供应商信息 + sync_summary

    Admin->>UI: 在模型管理页启用目标模型并配置可见性/默认路由
    UI->>MSVC: PUT /api/v1/admin/llm/model-profiles/{id}/enabled

    Admin->>UI: 后续手动点击「同步模型列表」
    UI->>PSVC: POST /api/v1/admin/llm/providers/{id}/sync-models
    PSVC->>Upstream: 拉取最新模型列表
    PSVC->>DB: 增量新增 / 更新元信息 / 标记缺失为 missing_upstream

    User->>UI: 选择模型发送消息
    UI->>MSVC: resolveRuntimeCredentials(profileId)
    MSVC->>DB: 查询模型 + 关联供应商，校验双方启用，解封供应商 API Key
    MSVC-->>GW: RuntimeModelProfile (含 driverKey, protocol, baseUrl, apiKey, 模型参数)
    GW->>GW: 解析驱动认证方案 + 构造扩展请求头 + 限流
    GW->>Upstream: 按 protocol 分发至对应协议适配器执行调用
```

### 2.3 接入新供应商的三档路径

| 场景 | 所需工作量 | 影响范围 |
| --- | --- | --- |
| 新供应商遵循标准 OpenAI 或 Anthropic 协议（如 DeepSeek、通义千问、硅基流动、vLLM、兼容代理网关） | **零代码**：管理员在「LLM 供应商」页面选择 `standard_openai` 或 `standard_anthropic` 驱动，填入名称、端点与 API Key 即可完成注册与模型同步。 | 无代码改动 |
| 新供应商复用已有协议，但具备非标目录接口、多协议分流或专属请求头（如 OpenRouter、Azure OpenAI） | 新增 1 个实现 `LlmProviderDriver` 的 `@Component` Bean，声明元数据、`resolveAuthScheme`、`buildExtraHeaders` 与目录拉取规则。 | 仅 `com.athena.llm.provider` 新增 1 个文件 |
| 新供应商使用全新通信协议（如 OpenAI Responses、Google Gemini 原生协议） | 1. `LlmProtocol` 增加枚举值并通过 Flyway 放宽 `ck_llm_profile_protocol`；<br>2. 新增 1 个实现 `LlmProtocolAdapter` 的 `@Component` Bean；<br>3. 新增 1 个对应的 `LlmProviderDriver` Bean。 | 仅 `com.athena.llm` 协议与驱动包 |

---

## 3. 数据模型与 Flyway 迁移

### 3.1 迁移脚本 `V18__add_llm_providers_and_protocol.sql`

当前 `backend/src/main/resources/db/migration/` 已存在 `V16__refine_main_agent_prompt.sql` 与 `V17__drop_mcp_tool_labels.sql`，本次迁移使用版本号 **`V18`**。

```sql
CREATE TABLE llm_providers (
    id VARCHAR(64) PRIMARY KEY,
    name VARCHAR(120) NOT NULL,
    driver_key VARCHAR(64) NOT NULL,
    base_url VARCHAR(2048),
    catalog_base_url VARCHAR(2048),
    api_key_ciphertext BYTEA NOT NULL,
    api_key_nonce BYTEA NOT NULL,
    api_key_encryption_key_version INTEGER NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT true,
    last_synced_at TIMESTAMPTZ,
    last_sync_status VARCHAR(32),
    last_sync_error VARCHAR(255),
    deleted_at TIMESTAMPTZ,
    version INTEGER NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT ck_llm_providers_sync_status CHECK (
        last_sync_status IS NULL OR last_sync_status IN ('success', 'failed')
    ),
    CONSTRAINT ck_llm_providers_version CHECK (version >= 1)
);

CREATE UNIQUE INDEX uq_llm_providers_name_active ON llm_providers (name) WHERE deleted_at IS NULL;
CREATE INDEX ix_llm_providers_active ON llm_providers (created_at, id) WHERE deleted_at IS NULL;

ALTER TABLE llm_model_profile_versions
    DROP CONSTRAINT ck_llm_profile_protocol;

ALTER TABLE llm_model_profile_versions
    ADD CONSTRAINT ck_llm_profile_protocol CHECK (protocol IN ('chat_completions', 'anthropic_messages'));

ALTER TABLE llm_model_profile_versions
    DROP COLUMN api_key_ciphertext,
    DROP COLUMN api_key_nonce,
    DROP COLUMN api_key_encryption_key_version,
    ADD COLUMN provider_id VARCHAR(64) NOT NULL REFERENCES llm_providers(id) ON DELETE RESTRICT,
    ADD COLUMN sync_source VARCHAR(16) NOT NULL DEFAULT 'manual',
    ADD COLUMN sync_status VARCHAR(32) NOT NULL DEFAULT 'active',
    ADD COLUMN last_synced_at TIMESTAMPTZ;

ALTER TABLE llm_model_profile_versions
    ADD CONSTRAINT ck_llm_profile_sync_source CHECK (sync_source IN ('manual', 'synced')),
    ADD CONSTRAINT ck_llm_profile_sync_status CHECK (sync_status IN ('active', 'missing_upstream'));

CREATE UNIQUE INDEX uq_llm_profile_provider_model_active
    ON llm_model_profile_versions (provider_id, model)
    WHERE deleted_at IS NULL;

CREATE INDEX ix_llm_profile_provider_active
    ON llm_model_profile_versions (provider_id)
    WHERE deleted_at IS NULL;
```

> [!WARNING]
> **重建库说明**：`V18` 会删除 `llm_model_profile_versions` 的三列旧密文并添加 `provider_id NOT NULL` 约束。发版直接重建数据库并清空 Redis 缓存，不编写存量数据迁移或过渡兼容逻辑。

### 3.2 加密用途隔离（`SecretPurpose`）

在 [SecretPurpose.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/common/enums/SecretPurpose.java) 中直接将原 `LLM_API_KEY` 替换为（不再保留废弃枚举值）：

```java
LLM_PROVIDER_API_KEY("llm_provider_api_key");
```

供应商实例凭据统一使用 `SecretPurpose.LLM_PROVIDER_API_KEY` 与 `providerId` 构造 AES-GCM AAD 加密；模型表不再保存 API Key。

### 3.3 实体与领域模型变更

1. **`LlmProtocol`**：新增 `ANTHROPIC_MESSAGES("anthropic_messages")`。
2. **`LlmProviderEntity`**：映射 `llm_providers` 表。
3. **`LlmModelProfileVersionEntity`**：移除 `apiKeyCiphertext`、`apiKeyNonce`、`apiKeyEncryptionKeyVersion`；新增非空 `providerId`、`syncSource`、`syncStatus` 及可空 `lastSyncedAt`。
4. **`LlmModels`**：
   - `ModelProfileCreateRequest` 中必填 `providerId`，移除 `apiKey` 与 `baseUrl`（`base_url` 由所属供应商及驱动 `driver.resolveBaseUrl(provider, protocol)` 自动推导，不允许单模型手工覆盖）；`protocol` 字段以 `String` 接收，在领域校验阶段显式调用 `LlmProtocol.fromValue(...)` 并校验所属供应商驱动 `supportedProtocols().contains(protocol)`，非法或不匹配时统一抛出 `DomainException(422, "llm_protocol_invalid")`，避免 POST 请求在 Jackson 反序列化阶段被 [GlobalExceptionHandler.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/web/GlobalExceptionHandler.java) 吞为 `422 request_invalid`，确保 POST 与 PATCH 错误码一致；同时按协议校验 `temperature` 上限（`anthropic_messages` 限制 `[0.0, 1.0]`，超限返回 `422`）。
   - `ModelProfileUpdatePatch` 移除 `api_key` 与 `base_url`（禁止单模型修改 `base_url`），仅允许编辑 `protocol`（不可为 `null`，须在所属驱动 `supportedProtocols()` 范围内）、`model`、运行参数（含按协议校验的 `temperature` 上限）与场景展示信息。
   - `ModelProfileResponse` 移除凭据标记，增加非空 `providerId`、`providerName`、`driverKey`、`providerEnabled` 及 `syncSource`、`syncStatus`、`lastSyncedAt`。
   - `RuntimeModelProfile` 明确携带非空 `LlmProtocol protocol`、`String providerId`、`String driverKey`（`apiKey` 统一由关联供应商运行时解封填入）。
   - `ModelSnapshot` 明确携带 `LlmProtocol protocol`、`String providerId` 与 `String driverKey`。

---

## 4. 模型同步策略与生命周期规则

### 4.1 首次注册自动同步与事务边界

- `POST /api/v1/admin/llm/providers` 支持可选布尔字段 `auto_sync_models`（默认 `true`）。
- **事务边界与并发串行化**：
  1. 在短事务内完成供应商参数校验、API Key 加密与 `llm_providers` 入库并提交。
  2. 事务外发起远端 HTTP `/models` 拉取，避免慢上游占用数据库连接与行锁。
  3. 写回阶段在独立短事务内先对目标 `llm_providers` 行加 `SELECT ... FOR UPDATE` 串行化同一供应商的并发同步，随后执行 `llm_model_profile_versions` 增量 Upsert 并更新 `llm_providers.last_synced_at` / `last_sync_status` / `last_sync_error`，防止重复点击或并发同步触发 `uq_llm_profile_provider_model_active` 冲突。
- 首次自动同步失败时，供应商记录仍保留并在响应中返回 `sync_summary`（含 `status: "failed"` 与错误码），管理员可修正凭据或网络恢复后直接点击「同步模型列表」重试。若上游 `/models` 返回 `404`/`405`，`last_sync_status` 仍记为 `failed` 但错误码细化为 `llm_provider_catalog_unsupported`，前端温和引导管理员前往模型管理页手动补录。

### 4.2 增量 Upsert 规则

按 `(provider_id, model)`（仅限 `deleted_at IS NULL`）与远端返回列表比对；单次目录拉取设置防御性上限（最多 10 页、累计最多 1000 个模型，防异常上游分页死循环或超大规模目录拖慢管理台）。由于比对仅面向未软删除记录，若管理员软删除了某条同步模型，下次同步会将其重新入库（管理台明确引导「停用而非删除」）：

| 场景 | 处理策略 |
| --- | --- |
| 远端新增模型（本地不存在活跃记录） | 插入新记录：`enabled = false`、`visible_to_users = false`、`sync_source = 'synced'`、`sync_status = 'active'`、`last_synced_at = now`；默认 `name` 按 `VARCHAR(120)` 安全截断；自动填充推荐的 `protocol`、按驱动推导的冗余 `base_url`、远端返回的 `context_window_tokens` / `max_output_tokens`（缺失时使用系统默认安全值：上下文 `128000`、输出上限 `8192`、请求超时 `120s`、执行超时 `300s`、并发 `4`、`supports_stream = true`、`supports_tools = true`、`tokenizer_encoding = o200k_base`）。 |
| 本地已存在活跃记录 | 保留管理员手工配置（`enabled`、`visible_to_users`、`name`、`scenario_label`、`scenario_description`、`temperature`、`max_concurrency`、`max_rpm`、`request_timeout_seconds`、`execution_timeout_seconds`、`supports_stream`、`supports_tools`、`supports_parallel_tool_calls`、`supports_vision`）；仅更新 `sync_status = 'active'`、`last_synced_at = now`（此前为 `missing_upstream` 时自动恢复）。 |
| 本地已存在但远端本次未返回（仅针对 `sync_source = 'synced'`） | 不物理删除、不自动停用，仅标记 `sync_status = 'missing_upstream'`，保证历史 `runs` 外键完好并在管理页提示管理员确认。 |

### 4.3 供应商停用、删除、端点变更与密钥轮换

- **端点变更级联更新**：`llm_model_profile_versions.base_url` 保持冗余存储且禁止单模型手工覆盖；当管理员通过 `PATCH /api/v1/admin/llm/providers/{provider_id}` 修改 `base_url` 时，在同一短事务内强级联更新该供应商下所有未软删除模型的 `base_url`（单协议驱动直接同步新端点，多协议驱动按 `driver.resolveBaseUrl(provider, model.protocol)` 重新推导）。
- **停用保护**：停用供应商前检查其下属活跃模型是否被「默认对话模型」或「当前上下文压缩策略」引用；存在引用时返回 `409 Conflict`（`llm_provider_in_use_by_default_model` / `llm_provider_in_use_by_compression_policy`）。
- **删除保护**：软删除供应商前额外检查其下属模型是否被活跃子智能体引用；存在引用时返回 `409 Conflict`。允许删除时同步软删除其下属未被引用的模型记录。
- **密钥轮换**：在供应商管理页编辑更新 API Key 后，所有绑定该供应商的模型在下次 Run 运行时立即生效。
- **全入口状态联动校验**：不仅 `GET /api/v1/models` 与 `resolveRuntimeCredentials()` 校验所属供应商未删除且已启用，`buildModelSnapshot()`、`setDefault()`、`setCompressionPolicy()` 亦统一校验所属供应商状态，避免已停用供应商的模型在创建 Run 或设为默认/压缩模型时被放行。

---

## 5. 后端核心 SPI、运行时装配与协议适配器

### 5.1 统一内部 LLM 协议与门面（`com.athena.llm.client`）

彻底下线 `OpenAiStreamingClient`，由 LLM 层对外定义并暴露一套**中立、强类型、协议无关的统一内部协议**（位于 `com.athena.llm.client` 包），上层业务与供应商驱动均面向该协议编程，底层 OpenAI / Anthropic 协议细节完全隔离在适配器内部：

| 类型 | 职责与核心字段 |
| --- | --- |
| `LlmClient` | 唯一对外调用接口：`getCancelPollInterval()`、`complete(RuntimeModelProfile, LlmRequest)`、`stream(RuntimeModelProfile, LlmRequest, LlmStreamListener, ...)`。 |
| `LlmRequest` | 统一请求对象（使用 Builder 构造）：`messages`、`tools`、`toolChoice`、`maxTokens`、`temperature`、`topP`、`reasoningEffort`、`parallelToolCalls`、`responseFormat`、`timeoutSeconds`、`totalTimeoutSeconds`、`promptCacheKey`、`sessionId`。 |
| `LlmMessage` & `LlmRole` | 强类型消息：`role`（`SYSTEM` / `USER` / `ASSISTANT` / `TOOL`）、`parts`（`List<LlmContentPart>`）、`toolCallId`、`toolCalls`（`List<LlmToolCall>`）；提供 `ofText`、`ofParts`、`ofAssistantToolCalls`、`ofToolResult` 工厂方法。 |
| `LlmContentPart` | `sealed interface`，显式标注 Jackson 多态注解（`@JsonTypeInfo` / `@JsonSubTypes`）以支持 Redis 挂起快照反序列化；首批包含 `TextPart(String text)` 与 `ImageDataPart(String mediaType, String base64Data)`，替代原有非类型化的 `image_url` Map。 |
| `LlmToolDefinition` | 中性工具定义：`name`、`description`、`inputSchema`（`Map<String, Object>`），替代原有 OpenAI 专有的 `{"type":"function","function":{...}}` 嵌套 Map。 |
| `LlmToolCall` | 中性工具调用：`id`、`name`、`argumentsJson`。 |
| `LlmToolChoice` | 枚举：`AUTO`、`REQUIRED`、`NONE`。 |
| `LlmJsonSchemaFormat` | 结构化输出约束：`name`、`schema`、`strict`。 |
| `LlmFinishReason` | 归一化结束原因枚举：`STOP`、`TOOL_CALLS`、`LENGTH`、`CONTENT_FILTER`、`UNKNOWN`，标注 `@JsonValue` 输出小写蛇形值以兼容既有事件与评测契约。 |
| `LlmUsage` | 统一用量记录：`inputTokens`、`outputTokens`、`totalTokens`、`cachedInputTokens` 及 `isComplete()`。 |
| `LlmCompleteResult` / `LlmStreamResult` | 统一非流式/流式返回值：`LlmCompleteResult` 包含 `content`、`finishReason`（`LlmFinishReason`）、`usage`（`LlmUsage`）；`LlmStreamResult` 额外包含 `reasoningContent` 与 `toolCalls`（`List<LlmToolCall>`）。 |
| `LlmStreamListener` | 流式事件回调：`onContentDelta`、`onReasoningDelta`、`onToolCallDelta`、`onCompleted`。 |
| `LlmClientException` | 统一异常类型，归一化错误码（`llm_auth_failed`、`llm_rate_limited`、`llm_timeout`、`llm_cancelled`、`llm_provider_error`、`llm_protocol_error`、`llm_capability_error`、`llm_interrupted`）。 |

- **`LlmGatewayService`**（`@Primary @Service`，实现 `LlmClient`）：
  1. 执行流式前置校验与超时解析。
  2. 通过 `LlmRateLimiter` 获取并发与 RPM 许可。
  3. 按 `runtime.driverKey()` 从 `LlmProviderDriverRegistry` 精确解析供应商驱动（未注册时抛出 `LlmClientException("llm_provider_error", ...)`），计算 `ProviderAuthScheme` 与 `extraHeaders`。
  4. 按 `runtime.protocol()` 分发至对应的 `LlmProtocolAdapter` 执行，并在结构化日志与错误上下文中统一记录 `providerId`、`driverKey`、`protocol`、`modelProfileId` 及上游请求 ID。
- **`LlmStreamWatchdog`**：承载后台守护线程池、总超时定时任务、取消轮询定时任务与活跃连接关闭逻辑，供所有协议适配器共享。

### 5.2 供应商驱动 SPI（`LlmProviderDriver`）

位置：`backend/src/main/java/com/athena/llm/provider/LlmProviderDriver.java`

- **认证方案枚举（`ProviderAuthScheme`）**：`BEARER_TOKEN`（`Authorization: Bearer <apiKey>`）、`X_API_KEY`（`x-api-key: <apiKey>`）。所有协议适配器严格按该枚举输出单一确定认证头，避免多个认证头叠加触发上游冲突，不在通用 SPI 中出现特定协议命名。
- **核心接口方法**：
  - 元数据：`key()`、`displayName()`、`supportedProtocols()`、`defaultProtocol()`、`defaultBaseUrls()`、`defaultCatalogBaseUrl()`、`requiresBaseUrl()`、`authHint()`。
  - 运行时与端点策略：
    - `String resolveBaseUrl(LlmProviderEntity provider, LlmProtocol protocol)`（供首次/增量同步与 `PATCH provider.base_url` 级联更新复用，按协议推导模型实际端点）。
    - `ProviderAuthScheme resolveAuthScheme(LlmProtocol protocol)`（默认 `CHAT_COMPLETIONS` → `BEARER_TOKEN`，`ANTHROPIC_MESSAGES` → `X_API_KEY`）。
    - `Map<String, String> buildExtraHeaders(RuntimeModelProfile runtime, LlmRequest request)`（默认 `Map.of()`，用于注入供应商级扩展头，例如会话路由头、来源标识头等）。
  - 模型目录发现：
    - `RemoteModelCatalogResponse discoverModels(LlmProviderEntity provider, String resolvedApiKey)`。

#### 首批内置供应商驱动

| `driverKey` | 驱动类别 | `displayName` | 支持协议 | 默认端点 | 目录发现策略 | 认证与扩展头策略 |
| --- | --- | --- | --- | --- | --- | --- |
| `standard_openai` | 通用标准驱动 | `OpenAI 标准协议` | `chat_completions` | 管理员填写 `base_url` | `GET {catalogBaseUrl或baseUrl}/models`（规范化尾部 `/` 与 `/v1`，HTTPS + `SafePublicDns` 校验） | `BEARER_TOKEN`；无附加头 |
| `standard_anthropic` | 通用标准驱动 | `Anthropic 标准协议` | `anthropic_messages` | 默认 `https://api.anthropic.com`（允许覆盖为兼容端点） | `GET {catalogBaseUrl或baseUrl}/v1/models`（规范化尾部 `/` 与 `/v1` 防重复路径，支持 `limit=100` + `after_id=<last_id>` 分页拉取至 `has_more == false`，上限 10 页 / 1000 模型；HTTPS + `SafePublicDns` 校验） | `X_API_KEY`；目录拉取走原生 OkHttp 时由驱动显式附带 `anthropic-version: 2023-06-01`，推理调用由 Anthropic SDK 自动维护该头避免重复或版本覆盖 |
| `opencode_go` | 专属网关驱动 | `OpenCode Go` | `chat_completions`, `anthropic_messages` | `chat_completions`: `https://opencode.ai/inference/go/openai/v1`<br>`anthropic_messages`: `https://opencode.ai/inference/go/anthropic` | `GET {catalogBaseUrl}/models`（默认 `https://opencode.ai/inference/go/v1`，Host 白名单 `opencode.ai`，路径前缀 `/inference/go` 或 `/zen/go`）；按元数据与模型 ID 前缀推荐协议 | 注入 `x-opencode-session`（优先 `sessionId`，其次 `promptCacheKey`，兜底 `"athena-" + UUID`）；`anthropic_messages` 的单一认证方案（`X_API_KEY` 或 `BEARER_TOKEN`）与 `/models` 返回结构在实施前通过 Spike 针对真实端点实测确认 |

### 5.3 协议适配器 SPI 与首批实现

`LlmProtocolAdapter`（`com.athena.llm.provider.protocol.LlmProtocolAdapter`）是对称的双向协议转换器：输入统一接收中性 `LlmRequest`、`ProviderAuthScheme authScheme` 与 `Map<String, String> extraHeaders`，输出统一归一化为 `LlmCompleteResult` / `LlmStreamResult`（含 `LlmFinishReason` 与 `LlmUsage`），不耦合任何具体驱动或供应商。

#### 5.3.1 `OpenAiChatCompletionsAdapter`

- 将中性 `LlmRequest`（`LlmMessage`、`LlmContentPart`、`LlmToolDefinition`、`LlmToolChoice`、`LlmJsonSchemaFormat`）映射为 OpenAI Java SDK 参数；将 `image_url` data URL 封装与 `{"type":"function","function":{...}}` 结构完全收敛在适配器内部。
- 将 OpenAI 响应与流式块归一化为 `LlmCompleteResult` / `LlmStreamResult`、`LlmFinishReason` 与 `LlmUsage`。
- 禁用 `followRedirects` 与 `followSslRedirects`，并挂载共享的自定义 `SafePublicDns`（`okhttp3.Dns`）实现推理调用侧私网拦截。
- 在 OkHttp Interceptor 中先显式 `removeHeader("Authorization")` 与 `removeHeader("x-api-key")`（消除 OpenAI SDK 默认注入的 Bearer 头冲突），再按 `authScheme` 写入单一认证头并合并 `extraHeaders`（禁止覆盖 `Content-Type` 与认证头）；异常日志记录上游 `x-request-id`。

#### 5.3.2 `AnthropicMessagesAdapter`

基于官方 **`com.anthropic:anthropic-java`** SDK（与项目已有的 `com.openai:openai-java` 同源，通过 `AnthropicOkHttpClient.builder().okHttpClient(...).baseUrl(...).maxRetries(0)` 复用共享 `OkHttpClient` 连接池、自定义 `SafePublicDns`、禁用重定向与请求头拦截器）实现，省去手写请求/响应 DTO 与 SSE 行解析逻辑：

| 适配项 | 实现规则 |
| --- | --- |
| 目标 URL | 规范化 `baseUrl`（去除尾部 `/`；SDK 自动拼接 `/v1/messages`，若传入地址已以 `/v1` 结尾需先剥离避免重复 `/v1/v1/messages`）。 |
| 请求头与单一认证头 | SDK 自动设置 `Content-Type: application/json` 与 `anthropic-version`。在 OkHttp Interceptor 中按 `authScheme` 确保单一认证头：`X_API_KEY` 保留 SDK 写入的 `x-api-key` 并移除 `Authorization`；`BEARER_TOKEN` 移除 `x-api-key` 并写入 `Authorization: Bearer <apiKey>`；随后合并 `extraHeaders`（忽略空值且禁止覆盖 `Content-Type` 与认证头）；异常日志记录上游 `request-id`。 |
| `system` 消息与 Prompt Caching | 提取全部 `LlmRole.SYSTEM` 文本以 `\n\n` 合并，输出为顶层 `system` `TextBlockParam` 数组并设置 `cache_control: {"type": "ephemeral"}`，本期默认开启 Prompt Caching。 |
| `responseFormat` | 当前仅 `ContextEpisodeEngine` 传入 `LlmJsonSchemaFormat`。存在该字段时，在顶层 `system` 文本末尾追加“仅输出合法 JSON 对象，不要使用 Markdown 代码块”及 JSON Schema 约束；同时与 `CompressionModels.parseEpisodeResponse()` 内置的代码围栏剥离逻辑形成双重兜底。 |
| `assistant` 消息 | `TextPart` 转为 `text` 块；`LlmToolCall` 转为 `tool_use` 块（非法 JSON 或解析结果非 JSON Object 一律兜底 `{}`）。 |
| `tool` 消息与角色合并 | `LlmRole.TOOL` 转为 `user` 角色下的 `tool_result` 块。转换末尾执行通用规范化：合并任意相邻的同角色消息（覆盖连续 `tool`、连续 `user`、`tool` 后紧跟 `user` 如 `RunExecutor` 空响应重试场景，以及连续 `assistant`）；对上下文截断或异常重试产生的孤立 `tool_result` 或缺失配对的 `tool_use` 做降级/清理兜底（避免触发 HTTP 400）；空内容块补齐非空占位文本；首条消息若为 `assistant` 则在头部补齐占位 `user`。 |
| 多模态 `user` 消息 | `TextPart` 原样映射；`ImageDataPart` 直接转为 SDK Base64 `ImageBlockParam`。 |
| 工具定义与并行调用 | `LlmToolDefinition` 映射为 SDK `Tool`（`input_schema`），并在存在 `tools` 时默认对最后一个 `tool` 附加 `cache_control: {"type": "ephemeral"}`；`LlmToolChoice`：`AUTO`→`auto`、`REQUIRED`→`any`、`NONE`→跳过 `tools`。存在 `tools` 且 `Boolean.FALSE.equals(parallelToolCalls)` 时，在 `tool_choice` 中设置 `disableParallelToolUse(true)`。 |
| 采样与推理参数 | `max_tokens` 必填（优先 `request.maxTokens()`，其次 `runtime.maxOutputTokens()`，兜底 `4096`）。`temperature` 除管理端限制 `<= 1.0` 外，运行时兜底 clamp 到 `[0.0, 1.0]`；`temperature` 与 `top_p` 同时非空时仅透传 `temperature`（避免部分端点返回 400）。`reasoningEffort` 本期显式忽略（规避与 `temperature` 互斥及 `budget_tokens` 约束），上游主动返回的 `thinking_delta` 仍正常透传。 |
| `finishReason` 归一化 | 统一映射为 `LlmFinishReason`：`end_turn` / `stop_sequence` / `pause_turn` → `STOP`、`tool_use` → `TOOL_CALLS`、`max_tokens` → `LENGTH`、`refusal` → `CONTENT_FILTER`、其余 → `UNKNOWN`。 |
| Usage 统计口径 | 统一映射为 `LlmUsage`，对齐 `RunExecutor.UsageAccumulator` 的 `isComplete()` 要求：`totalInputTokens = input_tokens + cache_creation_input_tokens + cache_read_input_tokens`（缺失项按 0 计），`cachedInputTokens = cache_read_input_tokens`，`totalTokens = totalInputTokens + output_tokens`。流式合并 `message_start` 与 `message_delta`。 |
| 流式 SSE 与看门狗中断 | 调用 `client.messages().createStreaming(params)` 获取强类型 `StreamResponse<RawMessageStreamEvent>`，处理 `message_start`、`content_block_start`、`content_block_delta`（`text_delta` / `thinking_delta` / `input_json_delta`）、`message_delta` 与流内错误事件；内部维护 `contentBlockIndex -> toolCallOrdinal` 独立映射（避免 `thinking`/`text`/`tool_use` 混排触发 `MAX_TOOL_CALLS = 8` 误越界）；无参工具空 `input_json_delta` 归一化为 `"{}"`；执行 `MAX_STREAM_CHUNKS = 65536`、`MAX_TOOL_CALLS = 8`、`MAX_TOOL_ARGUMENT_BYTES = 64 KiB`、`MAX_ACCUMULATED_TEXT_CHARS = 2M` 上限控制；并将 `StreamResponse` 与 OkHttp `Call` 统一纳入 `LlmStreamWatchdog` 中断机制，确保取消或总超时立即打断阻塞读。 |
| 错误码映射 | `AnthropicServiceException` 按状态码映射：`401`/`403` → `llm_auth_failed`、`429` → `llm_rate_limited`；超时 → `llm_timeout`；取消 → `llm_cancelled`；其他 → `llm_provider_error`。 |

### 5.4 SSRF 防护（`SafePublicDns` 与 `ProviderCatalogHttpSupport`）

- **自定义 `okhttp3.Dns` 建连期拦截（消除 DNS Rebinding）**：新增共享的 `SafePublicDns implements okhttp3.Dns`，在 OkHttp 实际建连解析 IP 时同步拦截回环（`127.0.0.0/8`、`::1`）、私网（`10.0.0.0/8`、`172.16.0.0/12`、`192.168.0.0/16`、`fc00::/7`）、链路本地/云元数据（`169.254.0.0/16`、`fe80::/10`）、未指定地址及多播 IP。目录拉取（`ProviderCatalogHttpSupport`）与推理调用（`OpenAiChatCompletionsAdapter` / `AnthropicMessagesAdapter`）**同步启用**该 `SafePublicDns`。
- **私有化部署白名单与测试放行**：在 `LlmProperties` 提供受控私网放行配置（如 `allowPrivateEndpoints` / `allowedPrivateHosts`，默认关闭）以支持企业内网自建 vLLM/Ollama；包级测试构造允许注入受控本地测试白名单以支持 JDK `HttpServer` 无 Mock 集成测试。
- **URL 语法与分页查询参数边界**：**公网端点严格强制 `https`；仅当命中 `allowedPrivateHosts` 或包级测试白名单时允许明文 `http`**；**管理员输入的 `base_url` / `catalog_base_url` 严格拒绝携带 `userInfo`、`query` 或 `fragment`**；驱动内部发起分页请求（如 Anthropic `/v1/models`）时，仅允许在校验通过的基址后追加受控分页查询参数（`limit`、`after_id`）。
- **路径与 Host 校验**：拒绝路径穿越字符（`..`、`%2e`、`%2f`、`\`），并对 `URI.normalize()` 后的路径执行驱动允许前缀校验；专属网关驱动（如 `opencode_go`）额外强制精确 Host 白名单。
- **传输护栏**：强制 `followRedirects(false)`、`followSslRedirects(false)`；目录拉取强制 `connectTimeout(10s)`、`readTimeout(15s)`、`callTimeout(15s)`，单页响应体读取上限 `2 MiB`。

### 5.5 运行时凭据装配与 `sessionId` 全链路透传

1. `ModelProfileService` 全入口状态校验与运行时装配逻辑：
   - `resolveActiveProfileEntity()`（被 `buildModelSnapshot()` 与 `resolveRuntimeCredentials()` 共享）及 `setDefault()`、`setCompressionPolicy()` 在加载模型后，统一校验其关联的 `llm_providers` 记录未软删除且 `enabled == true`（否则抛 `422 llm_provider_disabled`）。
   - `resolveRuntimeCredentials()` 统一使用 `SecretPurpose.LLM_PROVIDER_API_KEY` 解封关联供应商的 API Key。
   - 合并模型 `protocol`、`baseUrl`、`model`、`contextWindowTokens`、`maxOutputTokens`、`temperature`、`maxConcurrency`、`maxRpm` 与供应商 `providerId`、`driverKey`、`apiKey` 构建 `RuntimeModelProfile`。
2. 全部上层业务类移除对 `OpenAiStreamingClient` 及 OpenAI 专有工具/消息 Map 结构的引用，统一迁移至 `com.athena.llm.client.*` 中性统一协议：
   - 调用并透传 `sessionId` 的 3 个业务类：[RunExecutor.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/RunExecutor.java)（`ctx.run.getSessionId()`，为空回退 `ctx.run.getId()`）、[ContextEpisodeEngine.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/worker/compression/ContextEpisodeEngine.java)（透传参数 `sessionId`）、[AutoTitleService.java](file:///Users/xqy/Documents/code/athena/backend/src/main/java/com/athena/run/service/AutoTitleService.java)（透传参数 `sessionId`）。
   - 其余调用与上下文组装类：`RunContextAssembler`、`LlmJudgeGrader`、`ApprovalSummaryTemplateGenerator`、`RunContextSnapshotStore`、`MessageTokenCache`、`ContextBudgetCalculator`、`MidRunContextCompactor`、`ToolRoundCoordinator`。
   - **挂起快照与 Token 估算适配**：`RunContextSnapshotStore` 直接切换为读写 `LlmMessage`（依赖 `LlmContentPart` 的 Jackson 多态注解完成正常序列化与反序列化，重建库时同步清空 Redis，不做旧版快照兼容分支）；`MessageTokenCache` 显式适配 `ImageDataPart`（按非 Base64 文本方式估算，禁止将 Base64 原文计入文本 token）与 `LlmToolCall`（`TokenCounter` 仅接收纯字符串，无需改动）。

---

## 6. HTTP API 契约设计

所有管理端接口均要求 Super Admin 权限。

### 6.1 查询已注册供应商驱动列表

- **`GET /api/v1/admin/llm/provider-drivers`**
- 响应示例：

```json
{
  "items": [
    {
      "key": "standard_openai",
      "display_name": "OpenAI 标准协议",
      "supported_protocols": ["chat_completions"],
      "default_protocol": "chat_completions",
      "default_base_urls": {},
      "default_catalog_base_url": null,
      "requires_base_url": true,
      "auth_hint": "填写服务商提供的 Bearer API Key"
    },
    {
      "key": "standard_anthropic",
      "display_name": "Anthropic 标准协议",
      "supported_protocols": ["anthropic_messages"],
      "default_protocol": "anthropic_messages",
      "default_base_urls": {
        "anthropic_messages": "https://api.anthropic.com"
      },
      "default_catalog_base_url": "https://api.anthropic.com/v1",
      "requires_base_url": false,
      "auth_hint": "填写 Anthropic 或兼容服务提供的 API Key"
    },
    {
      "key": "opencode_go",
      "display_name": "OpenCode Go",
      "supported_protocols": ["chat_completions", "anthropic_messages"],
      "default_protocol": "chat_completions",
      "default_base_urls": {
        "chat_completions": "https://opencode.ai/inference/go/openai/v1",
        "anthropic_messages": "https://opencode.ai/inference/go/anthropic"
      },
      "default_catalog_base_url": "https://opencode.ai/inference/go/v1",
      "requires_base_url": false,
      "auth_hint": "填写 OpenCode Go 订阅 API Key（oc_sk_...）"
    }
  ]
}
```

### 6.2 供应商实例管理与模型同步接口

| 方法与路径 | 说明 |
| --- | --- |
| `GET /api/v1/admin/llm/providers` | 列出所有未软删除供应商实例，含 `driver_key`、`version`、`total_models`、`enabled_models`、`last_synced_at`、`last_sync_status`、`last_sync_error`。 |
| `POST /api/v1/admin/llm/providers` | 注册供应商（参数：`name`、`driver_key`、`api_key`、可选 `base_url`、`catalog_base_url`、可选 `auto_sync_models` 默认 `true`）。返回 `201 Created`，含 `provider` 与可选 `sync_summary`。 |
| `PATCH /api/v1/admin/llm/providers/{provider_id}` | 局部更新名称、端点或轮换 `api_key`（留空或 `null` 保留原密文）；支持可选 `expected_version` 乐观锁校验（冲突返回 `409 llm_provider_version_conflict`）；修改 `base_url` 时在同一短事务内级联更新下属活跃模型的 `base_url`。 |
| `PUT /api/v1/admin/llm/providers/{provider_id}/enabled` | 启停供应商（受默认模型与压缩策略引用保护）。 |
| `DELETE /api/v1/admin/llm/providers/{provider_id}` | 软删除供应商（受活跃引用保护）。 |
| `POST /api/v1/admin/llm/providers/{provider_id}/sync-models` | 手动触发拉取并增量同步该供应商全部模型，返回 `sync_summary`（`fetched_count`、`added_count`、`updated_count`、`missing_count`、`status`、`error`）。 |

### 6.3 模型管理接口增量字段与过滤

- `GET /api/v1/admin/llm/model-profiles`：支持可选查询参数 `provider_id` 与 `enabled` 筛选。
- `POST /api/v1/admin/llm/model-profiles`：手工补录模型时必填 `provider_id`（不接受 `api_key` 与 `base_url`，`base_url` 由所属供应商及驱动自动推导）；`protocol` 以字符串校验且须在所属驱动 `supportedProtocols()` 范围内，非法或不匹配统一返回 `422 llm_protocol_invalid`；按协议校验 `temperature` 上限（`anthropic_messages` 限制 `[0.0, 1.0]`）。
- `PATCH /api/v1/admin/llm/model-profiles/{profile_id}`：支持修改 `protocol`（不可为 `null`，须在所属驱动 `supportedProtocols()` 范围内）、`model`、参数（含按协议校验的 `temperature` 上限）与场景文案，不接受 `api_key`；**禁止修改 `provider_id` 与 `base_url`**。
- `GET /api/v1/models`：通过 `INNER JOIN llm_providers` 仅返回模型与所属供应商均处于启用且未删除状态的可见模型。

### 6.4 新增错误码汇总

| HTTP 状态 | 错误码 | 触发场景 |
| --- | --- | --- |
| `404` | `llm_provider_not_found` | 供应商实例不存在。 |
| `409` | `llm_provider_name_conflict` | 活跃供应商名称重复。 |
| `409` | `llm_provider_version_conflict` | `PATCH` 提交的 `expected_version` 与当前版本不匹配。 |
| `409` | `llm_provider_in_use_by_default_model` | 试图停用/删除包含默认模型的供应商。 |
| `409` | `llm_provider_in_use_by_compression_policy` | 试图停用/删除包含压缩策略模型的供应商。 |
| `409` | `llm_provider_in_use_by_subagent` | 试图删除包含子智能体引用模型的供应商。 |
| `422` | `llm_provider_driver_invalid` | `POST /providers` 提交的 `driver_key` 未注册或非法。 |
| `422` | `llm_protocol_invalid` | POST/PATCH 传入非法协议值或该协议不在所属供应商驱动支持范围内。 |
| `422` | `llm_provider_base_url_invalid` | 公网端点 URL 非 HTTPS（未命中白名单）、含非法组件、路径穿越或未通过 Host/IP 校验。 |
| `422` | `llm_provider_disabled` | 所选模型所属供应商已被停用（覆盖 Run 创建快照、默认/压缩策略设置与运行时解封）。 |
| `422` | `llm_provider_catalog_auth_failed` | 同步模型时上游返回 `401`/`403`。 |
| `422` | `llm_provider_catalog_unsupported` | 同步模型时上游返回 `404`/`405`（未提供模型目录接口，引导手动补录）。 |
| `502` | `llm_provider_catalog_unavailable` | 同步模型时上游超时、5xx、响应超限或非合法 JSON。 |

---

## 7. 前端管理后台与导航设计

### 7.1 导航与路由

- [navigation.ts](file:///Users/xqy/Documents/code/athena/frontend/src/app/shell/navigation.ts)：在 `SUPER_ADMIN_NAVIGATION` 中位于「模型与压缩策略」上方新增入口：`{ icon: "providers", label: "LLM 供应商", to: "/admin/providers" }`。
- [AppRoutes.tsx](file:///Users/xqy/Documents/code/athena/frontend/src/app/AppRoutes.tsx)：在 `SuperAdminRoute` 下新增懒加载路由 `/admin/providers` → `AdminProvidersPage`。

### 7.2 供应商管理页（`AdminProvidersPage.tsx` + `ProviderDialogs.tsx`）

- 顶部「注册供应商」按钮打开弹窗：动态加载 `GET /api/v1/admin/llm/provider-drivers` 渲染「接入驱动」下拉框、认证提示与默认端点说明（零驱动硬编码）；默认勾选「注册后自动拉取全部模型」。
- 供应商卡片展示：名称、驱动名称标签、启停状态徽章、模型统计（`已启用 X / 共 Y`）、最近同步时间与状态（失败时显示错误说明；当错误码为 `llm_provider_catalog_unsupported` 时以温和引导提示「该供应商未提供模型目录接口，请手动添加模型」而非致命标红）、操作按钮（**同步模型列表**、编辑/轮换 Key、启停、删除）；编辑弹窗在修改端点时明确提示“修改供应商端点将同步更新下属所有模型端点”。
- 同步完成后通过 Toast/摘要展示本次结果（新增 N 个、更新 N 个、标记上游缺失 N 个），并刷新模型列表缓存。

### 7.3 模型管理页（`AdminModelsPage.tsx` + `ModelProfileDialogs.tsx`）

- 顶部增加按「所属供应商」与「启用状态」筛选栏。
- 模型卡片展示所属供应商名称徽章、调用协议标签（`OpenAI Chat Completions` / `Anthropic Messages`）、同步状态徽章（`missing_upstream` 时显示警告色「上游已下线」），并提供一键启用/停用开关；删除同步模型时明确提示「同步模型建议停用而非删除，删除后下次同步将重新入库」。
- 创建/编辑弹窗：彻底移除 API Key 与 `base_url` 输入框（凭据与端点统一在「LLM 供应商」页面维护，模型表单仅只读展示所属供应商推导端点）；创建时必选所属供应商实例与协议（按驱动过滤），`anthropic_messages` 协议温度输入提示并限制 `<= 1.0`，切换弹窗或关闭弹窗时及时清理临时筛选/错误状态。
- 对话页 `ModelSelectorPopover.tsx` 继续消费 `GET /api/v1/models`，无需改动交互。

---

## 8. 安全与架构护栏

- **单点凭据加密收口**：API Key 统一保存于 `llm_providers` 表并使用 `SecretPurpose.LLM_PROVIDER_API_KEY` 加密；`ModelSnapshot`、`ModelProfileResponse` 与 `RuntimeModelProfile.toString()` 均不包含明文密钥。
- **长 HTTP 与 DB 事务分离**：供应商首次同步与手动同步的远端 HTTP 请求均在数据库事务外执行，避免慢上游拖垮连接池。
- **排障可观测性**：`LlmGatewayService` 及两类协议适配器在结构化日志与错误上下文中统一记录 `providerId`、`driverKey`、`protocol`、`modelProfileId` 与上游请求 ID（`x-request-id` / `request-id`）。
- **静态检查与架构护栏约束**：
  - 遵循 [checkstyle.xml](file:///Users/xqy/Documents/code/athena/backend/config/checkstyle/checkstyle.xml)（方法 ≤ 100 行、圈复杂度 ≤ 15、嵌套深度限制）；
  - 所有新增后端类放在 `com.athena.llm.*` 子包内，满足 [ArchitectureGuardrailTest.java](file:///Users/xqy/Documents/code/athena/backend/src/test/java/com/athena/architecture/ArchitectureGuardrailTest.java)；
  - **在 `ArchitectureGuardrailTest` 中新增协议隔离规则**：禁止 `com.athena.llm` 之外的任何业务包直接依赖 `com.athena.llm.provider..`、`com.openai..` 或 `com.anthropic..` SDK，确保上层业务只能通过 `com.athena.llm.client.*` 统一协议访问 LLM 能力；
  - 新增测试严禁使用 Mockito / MockWebServer / Proxy，满足 [TestStrategyGuardrailTest.java](file:///Users/xqy/Documents/code/athena/backend/src/test/java/com/athena/architecture/TestStrategyGuardrailTest.java)。

---

## 9. 实施阶段与验证计划

### 9.1 实施阶段

1. **阶段 1 — 数据库与加密用途**：新增 `V18__add_llm_providers_and_protocol.sql`、`SecretPurpose.LLM_PROVIDER_API_KEY`、`LlmProtocol.ANTHROPIC_MESSAGES`、`LlmProviderEntity`、`LlmModelProfileVersionEntity`。
2. **阶段 2 — 统一内部协议、双 SPI 层与适配器**：在 `backend/pom.xml` 引入 `com.anthropic:anthropic-java`；在 `com.athena.llm.client` 新增 `LlmClient`、`LlmRequest`、`LlmMessage`、`LlmRole`、`LlmContentPart`、`LlmToolDefinition`、`LlmToolCall`、`LlmToolChoice`、`LlmJsonSchemaFormat`、`LlmFinishReason`、`LlmUsage`、`LlmCompleteResult`、`LlmStreamResult`、`LlmStreamListener`、`LlmClientException`、`LlmStreamWatchdog`、`LlmGatewayService`；新增 `LlmProtocolAdapter`、`OpenAiChatCompletionsAdapter`、`AnthropicMessagesAdapter`、`ProviderAuthScheme`、`LlmProviderDriver`、`ProviderCatalogHttpSupport`、`StandardOpenAiDriver`、`StandardAnthropicDriver`、`OpenCodeGoDriver`、`LlmProviderDriverRegistry`；删除 `OpenAiStreamingClient`。
3. **阶段 3 — 供应商与模型服务及业务层迁移**：新增 `LlmProviderMapper`、`LlmProviderService`（CRUD、首次自动同步与增量 Upsert、引用保护），改造 `ModelProfileService`（联动供应商凭据解封、用户目录过滤）、`LlmController` 及全部上层业务类迁移至 `com.athena.llm.client.*` 统一协议。
4. **阶段 4 — 前端契约与页面**：更新 `schema.d.ts`、`navigation.ts`、`AppRoutes.tsx`、`api.ts`、`hooks.ts`、`queryKeys.ts`、`modelLlm.ts`、`display.ts`、`errorMessages.ts`，新增 `AdminProvidersPage.tsx` / `ProviderDialogs.tsx`，改造 `AdminModelsPage.tsx` / `ModelProfileDialogs.tsx`。
5. **阶段 5 — 测试与全量验证**：补齐后端无 Mock 集成测试（PostgreSQL + `com.sun.net.httpserver.HttpServer`）与前端测试，执行完整构建。

### 9.2 自动化验证命令

```bash
mvn -f backend/pom.xml test
cd frontend && npm run lint && npm run typecheck && npm test && npm run build
```

核心测试覆盖：

- **后端**：`ArchitectureGuardrailTest` 协议隔离规则校验（业务包零 `com.athena.llm.provider..` / `com.openai..` / `com.anthropic..` 依赖）、驱动注册中心与精确路由解析、各驱动 `resolveAuthScheme` 单一认证头与扩展头注入（含 OpenAI / Anthropic Interceptor 清除 SDK 默认头与禁止覆盖认证头）、供应商注册与首次自动同步（含事务外失败容错、404/405 映射 `llm_provider_catalog_unsupported` 与并发同步 `FOR UPDATE` 串行化）、增量 Upsert（新增默认 disabled / 默认 `name` 120 字符截断 / 已有保留管理配置 / 缺失标记 `missing_upstream` / 再次出现自动恢复 / Anthropic `/v1/models` 分页与上限保护）、`PATCH provider.base_url` 级联更新下属模型端点与 `expected_version` 乐观锁、单模型 `POST/PATCH` 禁止自定义 `base_url` 与驱动-协议一致性校验、Anthropic `temperature > 1.0` 校验拦截与运行时 clamp、停用/删除引用保护与全入口供应商启用校验（`buildModelSnapshot` / `setDefault` / `setCompressionPolicy` / `resolveRuntimeCredentials`）、供应商停用拦截运行时解封、`OpenAiChatCompletionsAdapterTest` 与 `AnthropicMessagesAdapterTest`（统一 `LlmRequest` → 底层报文 → `LlmCompleteResult` / `LlmStreamResult` 双向转换、`LlmFinishReason` `@JsonValue` 归一化、`LlmUsage.isComplete()` 口径对齐、`system` 与末位 `tool` 的 `cache_control: ephemeral` 注入、通用同角色合并与孤立 `tool_result` 兜底、`tool_use.input` 非对象兜底 `{}`、`temperature`/`top_p` 互斥、`parallelToolCalls`、围栏 JSON、流式 SSE `contentBlockIndex -> toolCallOrdinal` 映射、无参工具 `"{}"` 归一化与 `LlmStreamWatchdog` 取消超时）、`RunContextSnapshotStore` 含 `LlmContentPart` 多态序列化与反序列化、`MessageTokenCache` 对 `ImageDataPart` 非 Base64 估算、自定义 `SafePublicDns` 在目录拉取与推理调用双侧的私网拦截及白名单 `http://` 放行、POST/PATCH 非法 `protocol` 返回 `422 llm_protocol_invalid` 与非法 `driver_key` 返回 `422 llm_provider_driver_invalid`、`LlmGatewayServiceTest` 多供应商路由与限流验证。
- **前端**：动态驱动下拉渲染、注册与首次同步摘要展示、手动同步交互、模型页按供应商筛选与一键启停、上游下线徽章提示、模型表单无 API Key 输入框与供应商必选校验。

### 9.3 手工端到端验收

1. 进入「管理后台 → LLM 供应商」，至少注册两个使用不同驱动/协议的供应商实例（例如 1 个 `OpenAI 标准协议` 渠道与 1 个 `Anthropic 标准协议` 或 `OpenCode Go` 渠道），确认首次注册后自动拉取各自全部模型且均处于未启用状态。
2. 进入「管理后台 → 模型与压缩策略」，按供应商筛选，分别开启不同供应商/协议的模型并设为对用户可见。
3. 在对话页依次切换不同供应商的模型发送消息，确认 Run 均能自动装配对应凭据与协议参数完成流式正文、思考输出与工具调用，上层业务行为一致。
4. 回到供应商管理页手动触发「同步模型列表」，确认已开启模型配置不被覆盖，且同步统计与状态展示正确。
