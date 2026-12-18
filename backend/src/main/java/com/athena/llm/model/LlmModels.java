package com.athena.llm.model;

import com.athena.common.CommonUtils;
import com.athena.common.StrictJsonNodes;
import com.athena.config.properties.LlmProperties;
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;
import com.athena.llm.entity.LlmModelProfileVersionEntity;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.security.crypto.SecretCipher;
import com.athena.web.DomainException;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpStatus;

/**
 * LLM 模型目录、压缩策略与运行时快照 DTO 及领域校验规则。
 */
public final class LlmModels {

    public static final int MAX_CONTEXT_WINDOW_TOKENS = 1_048_576;
    public static final int MAX_OUTPUT_TOKENS = 1_000_000;
    public static final int MAX_RPM_LIMIT = 100_000;
    public static final int MAX_SCENARIO_LABEL_LENGTH = 64;
    public static final int MAX_SCENARIO_DESCRIPTION_LENGTH = 255;
    public static final long MAX_COMPRESSION_TOKEN_BUDGET = 2_000_000L;

    private LlmModels() {
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record ModelProfileCreateRequest(
            String name,
            String baseUrl,
            String model,
            String apiKey,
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

        public ModelProfileCreateRequest(
                String name,
                String baseUrl,
                String model,
                String apiKey,
                Integer contextWindowTokens,
                TokenizerEncoding tokenizerEncoding,
                Boolean supportsStream,
                Boolean supportsTools,
                Boolean supportsParallelToolCalls,
                Integer maxOutputTokens,
                Integer requestTimeoutSeconds,
                Integer executionTimeoutSeconds,
                Integer maxConcurrency,
                Double temperature,
                Boolean visibleToUsers,
                String scenarioLabel,
                String scenarioDescription,
                Boolean supportsVision) {
            this(
                    name,
                    baseUrl,
                    model,
                    apiKey,
                    contextWindowTokens,
                    tokenizerEncoding,
                    supportsStream,
                    supportsTools,
                    supportsParallelToolCalls,
                    maxOutputTokens,
                    requestTimeoutSeconds,
                    executionTimeoutSeconds,
                    maxConcurrency,
                    null,
                    temperature,
                    visibleToUsers,
                    scenarioLabel,
                    scenarioDescription,
                    supportsVision);
        }

        public ModelProfileCreateRequest withDefaults() {
            return new ModelProfileCreateRequest(
                    name,
                    baseUrl,
                    model,
                    apiKey,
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

        public ProfileFieldValues toFieldValues() {
            return new ProfileFieldValues(
                    name, baseUrl, model, contextWindowTokens, tokenizerEncoding,
                    supportsStream, supportsTools, supportsParallelToolCalls,
                    maxOutputTokens, requestTimeoutSeconds, executionTimeoutSeconds,
                    maxConcurrency, maxRpm, temperature, Boolean.TRUE, visibleToUsers,
                    scenarioLabel, scenarioDescription, supportsVision);
        }
    }

    /**
     * 模型配置原始字段聚合载体（用于创建与局部编辑合并后的统一校验）。
     */
    public record ProfileFieldValues(
            String name,
            String baseUrl,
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
    }

    /**
     * 局部更新补丁：通过 presentFields 集合精确区分「未传」与「显式传 null」。
     */
    public record ModelProfileUpdatePatch(
            Integer expectedVersion,
            Set<String> presentFields,
            String name,
            String baseUrl,
            String model,
            String apiKey,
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

        /**
         * 从 JSON 对象解析局部更新补丁，严格复刻 Pydantic extra="forbid" 与非空字段约束。
         */
        public static ModelProfileUpdatePatch fromJsonNode(JsonNode node) {
            return parseUpdatePatch(node);
        }
    }

    public record ModelProfileResponse(
            String id,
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
            int version,
            Instant createdAt,
            Instant updatedAt) {

        public static ModelProfileResponse fromEntity(LlmModelProfileVersionEntity row) {
            return new ModelProfileResponse(
                    row.getId(),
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
                    row.getVersion() != null ? row.getVersion() : 1,
                    row.getCreatedAt(),
                    row.getUpdatedAt());
        }
    }

    public record ModelProfileListResponse(
            List<ModelProfileResponse> items, String defaultProfileId) {
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record ModelProfileEnabledRequest(Boolean enabled) {
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record ModelProfileDefaultRequest(String profileId) {
    }

    public record UserModelCatalogItemResponse(
            String id,
            String name,
            String scenarioLabel,
            String scenarioDescription,
            boolean isDefault,
            boolean supportsVision) {
    }

    public record UserModelCatalogResponse(
            List<UserModelCatalogItemResponse> items, String defaultModelId) {
    }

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
                    summaryTokenCap != null
                            ? summaryTokenCap
                            : effective.defaultSummaryTokenCap());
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
            double resolvedTriggerRatio = row.getTriggerRatio() != null
                    ? row.getTriggerRatio()
                    : effective.defaultTriggerRatio();
            double resolvedTargetRatio = row.getTargetRatio() != null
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

    /**
     * Run 创建时固化的脱敏模型快照（存入 runs.model_snapshot_json，绝不含 api_key 或密文）。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record ModelSnapshot(
            String id,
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

        public static ModelSnapshot fromEntity(LlmModelProfileVersionEntity row) {
            return new ModelSnapshot(
                    row.getId(),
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

    /**
     * 运行期解密后的模型配置与明文 API Key（严禁序列化输出或落盘）。
     */
    public record RuntimeModelProfile(
            String id,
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

        public RuntimeModelProfile(
                String id,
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
                Double temperature,
                boolean supportsVision,
                int version) {
            this(
                    id,
                    name,
                    baseUrl,
                    model,
                    apiKey,
                    contextWindowTokens,
                    tokenizerEncoding,
                    supportsStream,
                    supportsTools,
                    supportsParallelToolCalls,
                    maxOutputTokens,
                    requestTimeoutSeconds,
                    executionTimeoutSeconds,
                    maxConcurrency,
                    null,
                    temperature,
                    supportsVision,
                    version);
        }

        @Override
        public String toString() {
            return "RuntimeModelProfile[id=" + id + ", model=" + model + ", apiKey=***]";
        }
    }

    public record ValidatedProfileFields(
            String name,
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
            boolean supportsVision) {
    }

    private static final Set<String> PATCH_ALLOWED_FIELDS = Set.of(
            "expected_version",
            "name",
            "base_url",
            "model",
            "api_key",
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

    private static final Set<String> PATCH_NULLABLE_FIELDS = Set.of(
            "expected_version",
            "api_key",
            "max_rpm",
            "temperature",
            "scenario_label",
            "scenario_description");

    static ModelProfileUpdatePatch parseUpdatePatch(JsonNode node) {
        String err = "llm_model_profile_invalid";
        StrictJsonNodes.validateAllowedFields(node, PATCH_ALLOWED_FIELDS, PATCH_NULLABLE_FIELDS, err);
        Integer expectedVersion = StrictJsonNodes.optionalInt(node.get("expected_version"), err);
        if (expectedVersion != null && expectedVersion < 1) {
            throw invalidProfile();
        }
        Set<String> present = new LinkedHashSet<>();
        node.fieldNames().forEachRemaining(k -> {
            if (!"expected_version".equals(k)) {
                present.add(k);
            }
        });
        ModelProfileUpdatePatch patch = new ModelProfileUpdatePatch(
                expectedVersion,
                present,
                StrictJsonNodes.optionalText(node.get("name"), err),
                StrictJsonNodes.optionalText(node.get("base_url"), err),
                StrictJsonNodes.optionalText(node.get("model"), err),
                StrictJsonNodes.optionalText(node.get("api_key"), err),
                StrictJsonNodes.optionalInt(node.get("context_window_tokens"), err),
                optionalTokenizerEncoding(node.get("tokenizer_encoding")),
                StrictJsonNodes.optionalBoolean(node.get("supports_stream"), err),
                StrictJsonNodes.optionalBoolean(node.get("supports_tools"), err),
                StrictJsonNodes.optionalBoolean(node.get("supports_parallel_tool_calls"), err),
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

    /**
     * 校验全部模型配置领域不变量（用于创建与局部编辑合并后统一复核）。
     */
    public static ValidatedProfileFields validateProfileFields(
            ProfileFieldValues f, boolean requireOutputStrictlyLessThanContext) {
        validateBasicProfileMeta(f.name(), f.baseUrl(), f.model(), f.tokenizerEncoding());
        validateBooleanFlags(
                f.supportsStream(),
                f.supportsTools(),
                f.supportsParallelToolCalls(),
                f.enabled(),
                f.visibleToUsers(),
                f.supportsVision());
        validateNumericLimits(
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
        String normalizedDesc = normalizeOptionalScenarioText(
                f.scenarioDescription(), MAX_SCENARIO_DESCRIPTION_LENGTH);

        return new ValidatedProfileFields(
                f.name(),
                f.baseUrl(),
                f.model(),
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

    /**
     * 校验 API Key 非空白、无 NUL 且序列化后不超过加密信封上限。
     */
    public static void validateApiKey(String apiKey) {
        if (apiKey == null || apiKey.isBlank() || apiKey.indexOf('\0') >= 0) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_credential_invalid");
        }
        int approxBytes = "{\"api_key\":\"\"}".length() + apiKey.getBytes(StandardCharsets.UTF_8).length;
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
            String name, String baseUrl, String model, TokenizerEncoding tokenizerEncoding) {
        if (name == null || name.isBlank() || name.length() > 120 || CommonUtils.containsControlChar(name)) {
            throw invalidProfile();
        }
        if (model == null
                || model.isBlank()
                || model.length() > 200
                || CommonUtils.containsControlChar(model)) {
            throw invalidProfile();
        }
        if (!isValidHttpsBaseUrl(baseUrl) || tokenizerEncoding == null) {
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
        int outputUpper = requireOutputStrictlyLessThanContext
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
        if (temperature != null
                && (!Double.isFinite(temperature) || temperature < 0.0 || temperature > 2.0)) {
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

    private static boolean isValidHttpsBaseUrl(String raw) {
        if (raw == null || raw.length() < 8 || raw.length() > 2048) {
            return false;
        }
        try {
            URI uri = URI.create(raw);
            if (!"https".equalsIgnoreCase(uri.getScheme())) {
                return false;
            }
            if (uri.getHost() == null || uri.getHost().isBlank()) {
                return false;
            }
            if (uri.getRawUserInfo() != null
                    || uri.getRawQuery() != null
                    || uri.getRawFragment() != null) {
                return false;
            }
            int port = uri.getPort();
            return port == -1 || (port >= 1 && port <= 65535);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static DomainException invalidProfile() {
        return new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
    }

    private static DomainException invalidCompressionPolicy() {
        return new DomainException(
                HttpStatus.UNPROCESSABLE_ENTITY, "llm_compression_policy_invalid");
    }
}
