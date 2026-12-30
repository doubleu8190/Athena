package com.athena.llm.model;

import com.athena.common.CommonUtils;
import com.athena.common.StrictJsonNodes;
import com.athena.config.properties.LlmProperties;
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;
import com.athena.llm.entity.LlmModelProfileVersionEntity;
import com.athena.llm.entity.LlmProviderEntity;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.enums.LlmProviderSyncStatus;
import com.athena.llm.enums.LlmSyncSource;
import com.athena.llm.enums.LlmSyncStatus;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.security.crypto.SecretCipher;
import com.athena.web.DomainException;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

import org.springframework.http.HttpStatus;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** LLM 供应商、模型目录、压缩策略与运行时快照 DTO 及领域校验规则。 */
public final class LlmModels {

    public static final int MAX_PROVIDER_NAME_LENGTH = 120;
    public static final int MAX_CONTEXT_WINDOW_TOKENS = 1_048_576;
    public static final int MAX_OUTPUT_TOKENS = 1_000_000;
    public static final int MAX_RPM_LIMIT = 100_000;
    public static final int MAX_SCENARIO_LABEL_LENGTH = 64;
    public static final int MAX_SCENARIO_DESCRIPTION_LENGTH = 255;
    public static final long MAX_COMPRESSION_TOKEN_BUDGET = 2_000_000L;

    private LlmModels() {}

    // ==================== 供应商驱动与实例 DTO ====================

    public record LlmProviderDriverResponse(
            String key,
            String displayName,
            List<LlmProtocol> supportedProtocols,
            LlmProtocol defaultProtocol,
            Map<String, String> defaultBaseUrls,
            String defaultCatalogBaseUrl,
            boolean requiresBaseUrl,
            String authHint) {}

    public record LlmProviderDriverListResponse(List<LlmProviderDriverResponse> items) {}

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record LlmProviderCreateRequest(
            String name,
            String driverKey,
            String apiKey,
            String baseUrl,
            String catalogBaseUrl,
            Boolean autoSyncModels) {

        public boolean shouldAutoSyncModels() {
            return autoSyncModels == null || Boolean.TRUE.equals(autoSyncModels);
        }
    }

    public record LlmProviderUpdatePatch(
            Integer expectedVersion,
            Set<String> presentFields,
            String name,
            String baseUrl,
            String catalogBaseUrl,
            String apiKey) {

        public LlmProviderUpdatePatch {
            presentFields = presentFields != null ? Set.copyOf(presentFields) : Set.of();
        }

        public boolean has(String field) {
            return presentFields.contains(field);
        }

        public boolean hasUpdates() {
            return !presentFields.isEmpty();
        }

        public static LlmProviderUpdatePatch fromJsonNode(JsonNode node) {
            return parseProviderUpdatePatch(node);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record LlmProviderEnabledRequest(Boolean enabled) {}

    public record LlmProviderResponse(
            String id,
            String name,
            String driverKey,
            String driverDisplayName,
            String baseUrl,
            String catalogBaseUrl,
            boolean enabled,
            long totalModels,
            long enabledModels,
            Instant lastSyncedAt,
            LlmProviderSyncStatus lastSyncStatus,
            String lastSyncError,
            int version,
            Instant createdAt,
            Instant updatedAt) {

        public static LlmProviderResponse fromEntity(
                LlmProviderEntity row,
                String driverDisplayName,
                long totalModels,
                long enabledModels) {
            return new LlmProviderResponse(
                    row.getId(),
                    row.getName(),
                    row.getDriverKey(),
                    driverDisplayName,
                    row.getBaseUrl(),
                    row.getCatalogBaseUrl(),
                    Boolean.TRUE.equals(row.getEnabled()),
                    totalModels,
                    enabledModels,
                    row.getLastSyncedAt(),
                    row.getLastSyncStatus(),
                    row.getLastSyncError(),
                    row.getVersion() != null ? row.getVersion() : 1,
                    row.getCreatedAt(),
                    row.getUpdatedAt());
        }
    }

    public record LlmProviderListResponse(List<LlmProviderResponse> items) {}

    public record LlmProviderSyncSummary(
            int fetchedCount,
            int addedCount,
            int updatedCount,
            int missingCount,
            LlmProviderSyncStatus status,
            String error) {}

    public record LlmProviderCreateResponse(
            LlmProviderResponse provider, LlmProviderSyncSummary syncSummary) {}

    public record RemoteModelCatalogItem(
            String id,
            String displayName,
            LlmProtocol recommendedProtocol,
            Integer contextWindowTokens,
            Integer maxOutputTokens,
            Boolean supportsVision,
            Boolean supportsTools) {}

    public record RemoteModelCatalogResponse(List<RemoteModelCatalogItem> items) {

        public RemoteModelCatalogResponse {
            items = items != null ? List.copyOf(items) : List.of();
        }
    }

    // ==================== 模型配置 DTO ====================

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record ModelProfileCreateRequest(
            String providerId,
            String name,
            String protocol,
            String model,
            Integer contextWindowTokens,
            TokenizerEncoding tokenizerEncoding,
            Boolean supportsStream,
            Boolean supportsTools,
            Boolean supportsParallelToolCalls,
            Integer maxOutputTokens,
            Integer requestTimeoutSeconds,
            Integer executionTimeoutSeconds,
            Integer maxConcurrency,
            Integer maxRpm,
            Double temperature,
            Boolean visibleToUsers,
            String scenarioLabel,
            String scenarioDescription,
            Boolean supportsVision) {

        public ModelProfileCreateRequest withDefaults() {
            return new ModelProfileCreateRequest(
                    providerId,
                    name,
                    protocol,
                    model,
                    contextWindowTokens,
                    tokenizerEncoding != null ? tokenizerEncoding : TokenizerEncoding.O200K_BASE,
                    supportsStream != null ? supportsStream : Boolean.TRUE,
                    supportsTools != null ? supportsTools : Boolean.TRUE,
                    supportsParallelToolCalls != null ? supportsParallelToolCalls : Boolean.FALSE,
                    maxOutputTokens,
                    requestTimeoutSeconds != null ? requestTimeoutSeconds : 120,
                    executionTimeoutSeconds != null ? executionTimeoutSeconds : 300,
                    maxConcurrency != null ? maxConcurrency : 4,
                    maxRpm,
                    temperature,
                    visibleToUsers != null ? visibleToUsers : Boolean.TRUE,
                    scenarioLabel,
                    scenarioDescription,
                    supportsVision != null ? supportsVision : Boolean.FALSE);
        }

        public ProfileFieldValues toFieldValues(LlmProtocol resolvedProtocol) {
            return new ProfileFieldValues(
                    name,
                    resolvedProtocol,
                    model,
                    contextWindowTokens,
                    tokenizerEncoding,
                    supportsStream,
                    supportsTools,
                    supportsParallelToolCalls,
                    maxOutputTokens,
                    requestTimeoutSeconds,
                    executionTimeoutSeconds,
                    maxConcurrency,
                    maxRpm,
                    temperature,
                    Boolean.TRUE,
                    visibleToUsers,
                    scenarioLabel,
                    scenarioDescription,
                    supportsVision);
        }
    }

    /** 模型配置原始字段聚合载体（用于创建与局部编辑合并后的统一校验）。 */
    public record ProfileFieldValues(
            String name,
            LlmProtocol protocol,
            String model,
            Integer contextWindowTokens,
            TokenizerEncoding tokenizerEncoding,
            Boolean supportsStream,
            Boolean supportsTools,
            Boolean supportsParallelToolCalls,
            Integer maxOutputTokens,
            Integer requestTimeoutSeconds,
            Integer executionTimeoutSeconds,
            Integer maxConcurrency,
            Integer maxRpm,
            Double temperature,
            Boolean enabled,
            Boolean visibleToUsers,
            String scenarioLabel,
            String scenarioDescription,
            Boolean supportsVision) {}

    /** 局部更新补丁：通过 presentFields 集合精确区分「未传」与「显式传 null」。 */
    public record ModelProfileUpdatePatch(
            Integer expectedVersion,
            Set<String> presentFields,
            String name,
            String protocol,
            String model,
            Integer contextWindowTokens,
            TokenizerEncoding tokenizerEncoding,
            Boolean supportsStream,
            Boolean supportsTools,
            Boolean supportsParallelToolCalls,
            Integer maxOutputTokens,
            Integer requestTimeoutSeconds,
            Integer executionTimeoutSeconds,
            Integer maxConcurrency,
            Integer maxRpm,
            Double temperature,
            Boolean enabled,
            Boolean visibleToUsers,
            String scenarioLabel,
            String scenarioDescription,
            Boolean supportsVision) {

        public ModelProfileUpdatePatch {
            presentFields = presentFields != null ? Set.copyOf(presentFields) : Set.of();
        }

        public boolean has(String field) {
            return presentFields.contains(field);
        }

        public boolean hasUpdates() {
            return !presentFields.isEmpty();
        }

        public static ModelProfileUpdatePatch fromJsonNode(JsonNode node) {
            return parseUpdatePatch(node);
        }
    }

    public record ModelProfileResponse(
            String id,
            String providerId,
            String providerName,
            String driverKey,
            boolean providerEnabled,
            String name,
            LlmProtocol protocol,
            String baseUrl,
            String model,
            int contextWindowTokens,
            TokenizerEncoding tokenizerEncoding,
            boolean supportsStream,
            boolean supportsTools,
            boolean supportsParallelToolCalls,
            int maxOutputTokens,
            int requestTimeoutSeconds,
            int executionTimeoutSeconds,
            int maxConcurrency,
            Integer maxRpm,
            Double temperature,
            boolean enabled,
            boolean visibleToUsers,
            String scenarioLabel,
            String scenarioDescription,
            boolean supportsVision,
            LlmSyncSource syncSource,
            LlmSyncStatus syncStatus,
            Instant lastSyncedAt,
            int version,
            Instant createdAt,
            Instant updatedAt) {

        public static ModelProfileResponse fromEntity(
                LlmModelProfileVersionEntity row, LlmProviderEntity provider) {
            String providerName = provider != null ? provider.getName() : null;
            String driverKey = provider != null ? provider.getDriverKey() : null;
            boolean providerEnabled =
                    provider != null
                            && provider.getDeletedAt() == null
                            && Boolean.TRUE.equals(provider.getEnabled());
            return new ModelProfileResponse(
                    row.getId(),
                    row.getProviderId(),
                    providerName,
                    driverKey,
                    providerEnabled,
                    row.getName(),
                    row.getProtocol(),
                    row.getBaseUrl(),
                    row.getModel(),
                    row.getContextWindowTokens(),
                    row.getTokenizerEncoding(),
                    Boolean.TRUE.equals(row.getSupportsStream()),
                    Boolean.TRUE.equals(row.getSupportsTools()),
                    Boolean.TRUE.equals(row.getSupportsParallelToolCalls()),
                    row.getMaxOutputTokens(),
                    row.getRequestTimeoutSeconds(),
                    row.getExecutionTimeoutSeconds(),
                    row.getMaxConcurrency(),
                    row.getMaxRpm(),
                    row.getTemperature(),
                    Boolean.TRUE.equals(row.getEnabled()),
                    Boolean.TRUE.equals(row.getVisibleToUsers()),
                    row.getScenarioLabel(),
                    row.getScenarioDescription(),
                    Boolean.TRUE.equals(row.getSupportsVision()),
                    row.getSyncSource() != null ? row.getSyncSource() : LlmSyncSource.MANUAL,
                    row.getSyncStatus() != null ? row.getSyncStatus() : LlmSyncStatus.ACTIVE,
                    row.getLastSyncedAt(),
                    row.getVersion() != null ? row.getVersion() : 1,
                    row.getCreatedAt(),
                    row.getUpdatedAt());
        }
    }

    public record ModelProfileListResponse(
            List<ModelProfileResponse> items, String defaultProfileId) {}

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record ModelProfileEnabledRequest(Boolean enabled) {}

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record ModelProfileDefaultRequest(String profileId) {}

    public record UserModelCatalogItemResponse(
            String id,
            String name,
            String scenarioLabel,
            String scenarioDescription,
            boolean isDefault,
            boolean supportsVision) {}

    public record UserModelCatalogResponse(
            List<UserModelCatalogItemResponse> items, String defaultModelId) {}

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record CompressionPolicyRequest(
            String compressionModelProfileId,
            Long triggerTokens,
            Double triggerRatio,
            Double targetRatio,
            Double recentRatio,
            Long recentTokenCap,
            Double summaryRatio,
            Long summaryTokenCap) {

        public CompressionPolicyRequest(
                String compressionModelProfileId,
                Long triggerTokens,
                Double recentRatio,
                Long recentTokenCap,
                Double summaryRatio,
                Long summaryTokenCap) {
            this(
                    compressionModelProfileId,
                    triggerTokens,
                    null,
                    null,
                    recentRatio,
                    recentTokenCap,
                    summaryRatio,
                    summaryTokenCap);
        }

        public CompressionPolicyRequest withDefaults(LlmProperties defaults) {
            LlmProperties effective = defaults != null ? defaults : LlmProperties.defaults();
            double resolvedTriggerRatio =
                    triggerRatio != null ? triggerRatio : effective.defaultTriggerRatio();
            double resolvedTargetRatio =
                    targetRatio != null
                            ? targetRatio
                            : Math.min(effective.defaultTargetRatio(), resolvedTriggerRatio * 0.75);
            return new CompressionPolicyRequest(
                    compressionModelProfileId,
                    triggerTokens != null ? triggerTokens : effective.defaultTriggerTokens(),
                    resolvedTriggerRatio,
                    resolvedTargetRatio,
                    recentRatio != null ? recentRatio : effective.defaultRecentRatio(),
                    recentTokenCap != null ? recentTokenCap : effective.defaultRecentTokenCap(),
                    summaryRatio != null ? summaryRatio : effective.defaultSummaryRatio(),
                    summaryTokenCap != null ? summaryTokenCap : effective.defaultSummaryTokenCap());
        }
    }

    public record CompressionPolicyResponse(
            String id,
            String compressionModelProfileId,
            Long triggerTokens,
            Double triggerRatio,
            Double targetRatio,
            Double recentRatio,
            Long recentTokenCap,
            Double summaryRatio,
            Long summaryTokenCap,
            Instant createdAt) {

        public static CompressionPolicyResponse empty() {
            return new CompressionPolicyResponse(
                    null, null, null, null, null, null, null, null, null, null);
        }

        public static CompressionPolicyResponse fromEntity(
                LlmCompressionPolicyVersionEntity row, LlmProperties defaults) {
            if (row == null) {
                return empty();
            }
            LlmProperties effective = defaults != null ? defaults : LlmProperties.defaults();
            double resolvedTriggerRatio =
                    row.getTriggerRatio() != null
                            ? row.getTriggerRatio()
                            : effective.defaultTriggerRatio();
            double resolvedTargetRatio =
                    row.getTargetRatio() != null
                            ? row.getTargetRatio()
                            : Math.min(effective.defaultTargetRatio(), resolvedTriggerRatio * 0.75);
            return new CompressionPolicyResponse(
                    row.getId(),
                    row.getCompressionModelProfileId(),
                    row.getTriggerTokens(),
                    resolvedTriggerRatio,
                    resolvedTargetRatio,
                    row.getRecentRatio(),
                    row.getRecentTokenCap(),
                    row.getSummaryRatio(),
                    row.getSummaryTokenCap(),
                    row.getCreatedAt());
        }
    }

    /** 模型 Profile 的脱敏快照，不包含 api_key 或密文。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record ModelSnapshot(
            String id,
            String providerId,
            String driverKey,
            LlmProtocol protocol,
            String name,
            String model,
            String scenarioLabel,
            boolean supportsVision,
            int version,
            int contextWindowTokens,
            TokenizerEncoding tokenizerEncoding,
            boolean supportsStream,
            boolean supportsTools,
            boolean supportsParallelToolCalls,
            int maxOutputTokens,
            int requestTimeoutSeconds,
            int executionTimeoutSeconds,
            int maxConcurrency,
            Double temperature) {

        public static ModelSnapshot fromEntity(
                LlmModelProfileVersionEntity row, LlmProviderEntity provider) {
            return new ModelSnapshot(
                    row.getId(),
                    row.getProviderId(),
                    provider != null ? provider.getDriverKey() : null,
                    row.getProtocol(),
                    row.getName(),
                    row.getModel(),
                    row.getScenarioLabel(),
                    Boolean.TRUE.equals(row.getSupportsVision()),
                    row.getVersion() != null ? row.getVersion() : 1,
                    row.getContextWindowTokens(),
                    row.getTokenizerEncoding(),
                    Boolean.TRUE.equals(row.getSupportsStream()),
                    Boolean.TRUE.equals(row.getSupportsTools()),
                    Boolean.TRUE.equals(row.getSupportsParallelToolCalls()),
                    row.getMaxOutputTokens(),
                    row.getRequestTimeoutSeconds(),
                    row.getExecutionTimeoutSeconds(),
                    row.getMaxConcurrency(),
                    row.getTemperature());
        }
    }

    /** 运行期解密后的模型配置与明文 API Key（严禁序列化输出或落盘）。 */
    public record RuntimeModelProfile(
            String id,
            String providerId,
            String driverKey,
            LlmProtocol protocol,
            String name,
            String baseUrl,
            String model,
            String apiKey,
            int contextWindowTokens,
            TokenizerEncoding tokenizerEncoding,
            boolean supportsStream,
            boolean supportsTools,
            boolean supportsParallelToolCalls,
            int maxOutputTokens,
            int requestTimeoutSeconds,
            int executionTimeoutSeconds,
            int maxConcurrency,
            Integer maxRpm,
            Double temperature,
            boolean supportsVision,
            int version) {

        @Override
        public String toString() {
            return "RuntimeModelProfile[id="
                    + id
                    + ", providerId="
                    + providerId
                    + ", driverKey="
                    + driverKey
                    + ", protocol="
                    + protocol
                    + ", model="
                    + model
                    + ", apiKey=***]";
        }
    }

    public record ValidatedProfileFields(
            String name,
            LlmProtocol protocol,
            String model,
            int contextWindowTokens,
            TokenizerEncoding tokenizerEncoding,
            boolean supportsStream,
            boolean supportsTools,
            boolean supportsParallelToolCalls,
            int maxOutputTokens,
            int requestTimeoutSeconds,
            int executionTimeoutSeconds,
            int maxConcurrency,
            Integer maxRpm,
            Double temperature,
            boolean enabled,
            boolean visibleToUsers,
            String scenarioLabel,
            String scenarioDescription,
            boolean supportsVision) {}

    // ==================== 补丁解析与领域校验 ====================

    private static final Set<String> PROVIDER_PATCH_ALLOWED_FIELDS =
            Set.of("expected_version", "name", "base_url", "catalog_base_url", "api_key");

    private static final Set<String> PROVIDER_PATCH_NULLABLE_FIELDS =
            Set.of("expected_version", "base_url", "catalog_base_url", "api_key");

    private static final Set<String> PATCH_ALLOWED_FIELDS =
            Set.of(
                    "expected_version",
                    "name",
                    "protocol",
                    "model",
                    "context_window_tokens",
                    "tokenizer_encoding",
                    "supports_stream",
                    "supports_tools",
                    "supports_parallel_tool_calls",
                    "max_output_tokens",
                    "request_timeout_seconds",
                    "execution_timeout_seconds",
                    "max_concurrency",
                    "max_rpm",
                    "temperature",
                    "enabled",
                    "visible_to_users",
                    "scenario_label",
                    "scenario_description",
                    "supports_vision");

    private static final Set<String> PATCH_NULLABLE_FIELDS =
            Set.of(
                    "expected_version",
                    "max_rpm",
                    "temperature",
                    "scenario_label",
                    "scenario_description");

    static LlmProviderUpdatePatch parseProviderUpdatePatch(JsonNode node) {
        String err = "llm_provider_invalid";
        StrictJsonNodes.validateAllowedFields(
                node, PROVIDER_PATCH_ALLOWED_FIELDS, PROVIDER_PATCH_NULLABLE_FIELDS, err);
        Integer expectedVersion = StrictJsonNodes.optionalInt(node.get("expected_version"), err);
        if (expectedVersion != null && expectedVersion < 1) {
            throw invalidProvider();
        }
        Set<String> present = new LinkedHashSet<>();
        node.fieldNames()
                .forEachRemaining(k -> {
                    if (!"expected_version".equals(k)) {
                        present.add(k);
                    }
                });
        LlmProviderUpdatePatch patch =
                new LlmProviderUpdatePatch(
                        expectedVersion,
                        present,
                        StrictJsonNodes.optionalText(node.get("name"), err),
                        StrictJsonNodes.optionalText(node.get("base_url"), err),
                        StrictJsonNodes.optionalText(node.get("catalog_base_url"), err),
                        StrictJsonNodes.optionalText(node.get("api_key"), err));
        if (!patch.hasUpdates()) {
            throw invalidProvider();
        }
        return patch;
    }

    static ModelProfileUpdatePatch parseUpdatePatch(JsonNode node) {
        String err = "llm_model_profile_invalid";
        StrictJsonNodes.validateAllowedFields(
                node, PATCH_ALLOWED_FIELDS, PATCH_NULLABLE_FIELDS, err);
        Integer expectedVersion = StrictJsonNodes.optionalInt(node.get("expected_version"), err);
        if (expectedVersion != null && expectedVersion < 1) {
            throw invalidProfile();
        }
        Set<String> present = new LinkedHashSet<>();
        node.fieldNames()
                .forEachRemaining(k -> {
                    if (!"expected_version".equals(k)) {
                        present.add(k);
                    }
                });
        ModelProfileUpdatePatch patch =
                new ModelProfileUpdatePatch(
                        expectedVersion,
                        present,
                        StrictJsonNodes.optionalText(node.get("name"), err),
                        StrictJsonNodes.optionalText(node.get("protocol"), "llm_protocol_invalid"),
                        StrictJsonNodes.optionalText(node.get("model"), err),
                        StrictJsonNodes.optionalInt(node.get("context_window_tokens"), err),
                        optionalTokenizerEncoding(node.get("tokenizer_encoding")),
                        StrictJsonNodes.optionalBoolean(node.get("supports_stream"), err),
                        StrictJsonNodes.optionalBoolean(node.get("supports_tools"), err),
                        StrictJsonNodes.optionalBoolean(
                                node.get("supports_parallel_tool_calls"), err),
                        StrictJsonNodes.optionalInt(node.get("max_output_tokens"), err),
                        StrictJsonNodes.optionalInt(node.get("request_timeout_seconds"), err),
                        StrictJsonNodes.optionalInt(node.get("execution_timeout_seconds"), err),
                        StrictJsonNodes.optionalInt(node.get("max_concurrency"), err),
                        StrictJsonNodes.optionalInt(node.get("max_rpm"), err),
                        StrictJsonNodes.optionalDouble(node.get("temperature"), err),
                        StrictJsonNodes.optionalBoolean(node.get("enabled"), err),
                        StrictJsonNodes.optionalBoolean(node.get("visible_to_users"), err),
                        StrictJsonNodes.optionalText(node.get("scenario_label"), err),
                        StrictJsonNodes.optionalText(node.get("scenario_description"), err),
                        StrictJsonNodes.optionalBoolean(node.get("supports_vision"), err));
        if (!patch.hasUpdates()) {
            throw invalidProfile();
        }
        return patch;
    }

    public static String validateAndNormalizeProviderName(String rawName) {
        if (rawName == null || rawName.isBlank() || CommonUtils.containsControlChar(rawName)) {
            throw invalidProvider();
        }
        String trimmed = rawName.strip();
        if (trimmed.isEmpty() || trimmed.length() > MAX_PROVIDER_NAME_LENGTH) {
            throw invalidProvider();
        }
        return trimmed;
    }

    public static LlmProtocol parseProtocolStrict(String rawProtocol) {
        if (rawProtocol == null || rawProtocol.isBlank()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_protocol_invalid");
        }
        try {
            return LlmProtocol.fromValue(rawProtocol.strip());
        } catch (IllegalArgumentException e) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_protocol_invalid");
        }
    }

    /** 校验全部模型配置领域不变量（用于创建与局部编辑合并后统一复核）。 */
    public static ValidatedProfileFields validateProfileFields(
            ProfileFieldValues f, boolean requireOutputStrictlyLessThanContext) {
        validateBasicProfileMeta(f.name(), f.protocol(), f.model(), f.tokenizerEncoding());
        validateBooleanFlags(
                f.supportsStream(),
                f.supportsTools(),
                f.supportsParallelToolCalls(),
                f.enabled(),
                f.visibleToUsers(),
                f.supportsVision());
        validateNumericLimits(
                f.protocol(),
                f.contextWindowTokens(),
                f.maxOutputTokens(),
                f.requestTimeoutSeconds(),
                f.executionTimeoutSeconds(),
                f.maxConcurrency(),
                f.maxRpm(),
                f.temperature(),
                requireOutputStrictlyLessThanContext);

        String normalizedLabel =
                normalizeOptionalScenarioText(f.scenarioLabel(), MAX_SCENARIO_LABEL_LENGTH);
        String normalizedDesc =
                normalizeOptionalScenarioText(
                        f.scenarioDescription(), MAX_SCENARIO_DESCRIPTION_LENGTH);

        return new ValidatedProfileFields(
                f.name().strip(),
                f.protocol(),
                f.model().strip(),
                f.contextWindowTokens(),
                f.tokenizerEncoding(),
                f.supportsStream(),
                f.supportsTools(),
                f.supportsParallelToolCalls(),
                f.maxOutputTokens(),
                f.requestTimeoutSeconds(),
                f.executionTimeoutSeconds(),
                f.maxConcurrency(),
                f.maxRpm(),
                f.temperature(),
                f.enabled(),
                f.visibleToUsers(),
                normalizedLabel,
                normalizedDesc,
                f.supportsVision());
    }

    /** 校验 API Key 非空白、无 NUL 且序列化后不超过加密信封上限。 */
    public static void validateApiKey(String apiKey) {
        if (apiKey == null || apiKey.isBlank() || apiKey.indexOf('\0') >= 0) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_credential_invalid");
        }
        int approxBytes =
                "{\"api_key\":\"\"}".length() + apiKey.getBytes(StandardCharsets.UTF_8).length;
        if (approxBytes > SecretCipher.MAX_SECRET_BYTES) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_credential_invalid");
        }
    }

    public static void validateCompressionPolicy(CompressionPolicyRequest req) {
        if (req == null) {
            throw invalidCompressionPolicy();
        }
        String modelId = req.compressionModelProfileId();
        if (modelId == null || modelId.isBlank() || modelId.length() > 64) {
            throw invalidCompressionPolicy();
        }
        if (!isValidTokenBudget(req.triggerTokens())
                || !isValidTokenBudget(req.recentTokenCap())
                || !isValidTokenBudget(req.summaryTokenCap())) {
            throw invalidCompressionPolicy();
        }
        if (!isValidRatio(req.triggerRatio())
                || !isValidRatio(req.targetRatio())
                || req.targetRatio() >= req.triggerRatio()
                || !isValidRatio(req.recentRatio())
                || !isValidRatio(req.summaryRatio())
                || req.recentRatio() + req.summaryRatio() >= 1.0) {
            throw invalidCompressionPolicy();
        }
    }

    public static String normalizeOptionalScenarioText(String value, int maxLen) {
        if (value == null) {
            return null;
        }
        if (CommonUtils.containsControlChar(value)) {
            throw invalidProfile();
        }
        String trimmed = value.strip();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > maxLen) {
            throw invalidProfile();
        }
        return trimmed;
    }

    private static void validateBasicProfileMeta(
            String name, LlmProtocol protocol, String model, TokenizerEncoding tokenizerEncoding) {
        if (name == null
                || name.isBlank()
                || name.length() > 120
                || CommonUtils.containsControlChar(name)) {
            throw invalidProfile();
        }
        if (protocol == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_protocol_invalid");
        }
        if (model == null
                || model.isBlank()
                || model.length() > 200
                || CommonUtils.containsControlChar(model)) {
            throw invalidProfile();
        }
        if (tokenizerEncoding == null) {
            throw invalidProfile();
        }
    }

    private static void validateBooleanFlags(
            Boolean supportsStream,
            Boolean supportsTools,
            Boolean supportsParallelToolCalls,
            Boolean enabled,
            Boolean visibleToUsers,
            Boolean supportsVision) {
        if (supportsStream == null
                || supportsTools == null
                || supportsParallelToolCalls == null
                || enabled == null
                || visibleToUsers == null
                || supportsVision == null) {
            throw invalidProfile();
        }
        if (supportsParallelToolCalls && !supportsTools) {
            throw invalidProfile();
        }
    }

    private static void validateNumericLimits(
            LlmProtocol protocol,
            Integer contextWindowTokens,
            Integer maxOutputTokens,
            Integer requestTimeoutSeconds,
            Integer executionTimeoutSeconds,
            Integer maxConcurrency,
            Integer maxRpm,
            Double temperature,
            boolean requireOutputStrictlyLessThanContext) {
        if (!isInRange(contextWindowTokens, 1, MAX_CONTEXT_WINDOW_TOKENS)) {
            throw invalidProfile();
        }
        int outputUpper =
                requireOutputStrictlyLessThanContext
                        ? Math.min(contextWindowTokens - 1, MAX_OUTPUT_TOKENS)
                        : Math.min(contextWindowTokens, MAX_OUTPUT_TOKENS);
        if (!isInRange(maxOutputTokens, 1, outputUpper)) {
            throw invalidProfile();
        }
        if (!isInRange(requestTimeoutSeconds, 1, 3600)
                || !isInRange(executionTimeoutSeconds, 1, 3600)
                || !isInRange(maxConcurrency, 1, 128)) {
            throw invalidProfile();
        }
        if (maxRpm != null && !isInRange(maxRpm, 1, MAX_RPM_LIMIT)) {
            throw invalidProfile();
        }
        double maxTemp = protocol == LlmProtocol.ANTHROPIC_MESSAGES ? 1.0 : 2.0;
        if (temperature != null
                && (!Double.isFinite(temperature) || temperature < 0.0 || temperature > maxTemp)) {
            throw invalidProfile();
        }
    }

    private static boolean isInRange(Integer val, int min, int max) {
        return val != null && val >= min && val <= max;
    }

    private static boolean isValidTokenBudget(Long val) {
        return val != null && val >= 1L && val <= MAX_COMPRESSION_TOKEN_BUDGET;
    }

    private static boolean isValidRatio(Double val) {
        return val != null && Double.isFinite(val) && val > 0.0 && val < 1.0;
    }

    private static TokenizerEncoding optionalTokenizerEncoding(JsonNode val) {
        String text = StrictJsonNodes.optionalText(val, "llm_model_profile_invalid");
        if (text == null) {
            return null;
        }
        try {
            return TokenizerEncoding.fromValue(text);
        } catch (IllegalArgumentException e) {
            throw invalidProfile();
        }
    }

    private static DomainException invalidProvider() {
        return new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_provider_invalid");
    }

    private static DomainException invalidProfile() {
        return new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
    }

    private static DomainException invalidCompressionPolicy() {
        return new DomainException(
                HttpStatus.UNPROCESSABLE_ENTITY, "llm_compression_policy_invalid");
    }
}
