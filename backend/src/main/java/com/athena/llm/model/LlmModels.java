package com.athena.llm.model;

import com.athena.security.crypto.SecretCipher;
import com.athena.web.DomainException;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpStatus;
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;
import com.athena.llm.entity.LlmModelProfileVersionEntity;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.enums.TokenizerEncoding;

/**
 * LLM 模型目录、压缩策略与运行时快照 DTO 及领域校验规则。
 */
public final class LlmModels {

    public static final int MAX_CONTEXT_WINDOW_TOKENS = 1_048_576;
    public static final int MAX_OUTPUT_TOKENS = 1_000_000;
    public static final int MAX_SCENARIO_LABEL_LENGTH = 64;
    public static final int MAX_SCENARIO_DESCRIPTION_LENGTH = 255;

    public static final long DEFAULT_TRIGGER_TOKENS = 48_000L;
    public static final double DEFAULT_TRIGGER_RATIO = 0.75;
    public static final double DEFAULT_RECENT_RATIO = 0.25;
    public static final long DEFAULT_RECENT_TOKEN_CAP = 20_000L;
    public static final double DEFAULT_SUMMARY_RATIO = 0.08;
    public static final long DEFAULT_SUMMARY_TOKEN_CAP = 4_000L;
    public static final long MAX_COMPRESSION_TOKEN_BUDGET = 2_000_000L;

    private static final Set<String> PATCH_ALLOWED_FIELDS =
            Set.of(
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
                    "temperature",
                    "enabled",
                    "visible_to_users",
                    "scenario_label",
                    "scenario_description",
                    "supports_vision");

    private static final Set<String> PATCH_NULLABLE_FIELDS =
            Set.of("expected_version", "api_key", "temperature", "scenario_label", "scenario_description");

    private LlmModels() {}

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
            Double temperature,
            Boolean visibleToUsers,
            String scenarioLabel,
            String scenarioDescription,
            Boolean supportsVision) {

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
                    temperature,
                    visibleToUsers != null ? visibleToUsers : Boolean.TRUE,
                    scenarioLabel,
                    scenarioDescription,
                    supportsVision != null ? supportsVision : Boolean.FALSE);
        }
    }

    /**
     * 局部更新补丁：通过显式字段存在位区分「未传」与「显式传 null」。
     */
    public record ModelProfileUpdatePatch(
            Integer expectedVersion,
            boolean hasName,
            String name,
            boolean hasBaseUrl,
            String baseUrl,
            boolean hasModel,
            String model,
            boolean hasApiKey,
            String apiKey,
            boolean hasContextWindowTokens,
            Integer contextWindowTokens,
            boolean hasTokenizerEncoding,
            TokenizerEncoding tokenizerEncoding,
            boolean hasSupportsStream,
            Boolean supportsStream,
            boolean hasSupportsTools,
            Boolean supportsTools,
            boolean hasSupportsParallelToolCalls,
            Boolean supportsParallelToolCalls,
            boolean hasMaxOutputTokens,
            Integer maxOutputTokens,
            boolean hasRequestTimeoutSeconds,
            Integer requestTimeoutSeconds,
            boolean hasExecutionTimeoutSeconds,
            Integer executionTimeoutSeconds,
            boolean hasMaxConcurrency,
            Integer maxConcurrency,
            boolean hasTemperature,
            Double temperature,
            boolean hasEnabled,
            Boolean enabled,
            boolean hasVisibleToUsers,
            Boolean visibleToUsers,
            boolean hasScenarioLabel,
            String scenarioLabel,
            boolean hasScenarioDescription,
            String scenarioDescription,
            boolean hasSupportsVision,
            Boolean supportsVision) {

        public boolean hasUpdates() {
            return hasName
                    || hasBaseUrl
                    || hasModel
                    || hasApiKey
                    || hasContextWindowTokens
                    || hasTokenizerEncoding
                    || hasSupportsStream
                    || hasSupportsTools
                    || hasSupportsParallelToolCalls
                    || hasMaxOutputTokens
                    || hasRequestTimeoutSeconds
                    || hasExecutionTimeoutSeconds
                    || hasMaxConcurrency
                    || hasTemperature
                    || hasEnabled
                    || hasVisibleToUsers
                    || hasScenarioLabel
                    || hasScenarioDescription
                    || hasSupportsVision;
        }

        /**
         * 从 JSON 对象解析局部更新补丁，严格复刻 Pydantic extra="forbid" 与非空字段约束。
         */
        public static ModelProfileUpdatePatch fromJsonNode(JsonNode node) {
            if (node == null || !node.isObject()) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
            }
            Iterator<String> fieldNames = node.fieldNames();
            while (fieldNames.hasNext()) {
                String fieldName = fieldNames.next();
                if (!PATCH_ALLOWED_FIELDS.contains(fieldName)) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
                }
                JsonNode val = node.get(fieldName);
                if (val.isNull() && !PATCH_NULLABLE_FIELDS.contains(fieldName)) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
                }
            }

            Integer expectedVersion = null;
            if (node.has("expected_version") && !node.get("expected_version").isNull()) {
                expectedVersion = requireInt(node.get("expected_version"));
                if (expectedVersion < 1) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
                }
            }

            ModelProfileUpdatePatch patch =
                    new ModelProfileUpdatePatch(
                            expectedVersion,
                            node.has("name"),
                            optionalText(node.get("name")),
                            node.has("base_url"),
                            optionalText(node.get("base_url")),
                            node.has("model"),
                            optionalText(node.get("model")),
                            node.has("api_key"),
                            optionalText(node.get("api_key")),
                            node.has("context_window_tokens"),
                            optionalInt(node.get("context_window_tokens")),
                            node.has("tokenizer_encoding"),
                            optionalTokenizerEncoding(node.get("tokenizer_encoding")),
                            node.has("supports_stream"),
                            optionalBool(node.get("supports_stream")),
                            node.has("supports_tools"),
                            optionalBool(node.get("supports_tools")),
                            node.has("supports_parallel_tool_calls"),
                            optionalBool(node.get("supports_parallel_tool_calls")),
                            node.has("max_output_tokens"),
                            optionalInt(node.get("max_output_tokens")),
                            node.has("request_timeout_seconds"),
                            optionalInt(node.get("request_timeout_seconds")),
                            node.has("execution_timeout_seconds"),
                            optionalInt(node.get("execution_timeout_seconds")),
                            node.has("max_concurrency"),
                            optionalInt(node.get("max_concurrency")),
                            node.has("temperature"),
                            optionalDouble(node.get("temperature")),
                            node.has("enabled"),
                            optionalBool(node.get("enabled")),
                            node.has("visible_to_users"),
                            optionalBool(node.get("visible_to_users")),
                            node.has("scenario_label"),
                            optionalText(node.get("scenario_label")),
                            node.has("scenario_description"),
                            optionalText(node.get("scenario_description")),
                            node.has("supports_vision"),
                            optionalBool(node.get("supports_vision")));
            if (!patch.hasUpdates()) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
            }
            return patch;
        }

        private static TokenizerEncoding optionalTokenizerEncoding(JsonNode val) {
            String text = optionalText(val);
            if (text == null) {
                return null;
            }
            try {
                return TokenizerEncoding.fromValue(text);
            } catch (IllegalArgumentException e) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
            }
        }

        private static String optionalText(JsonNode val) {
            if (val == null || val.isNull()) {
                return null;
            }
            if (!val.isTextual()) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
            }
            return val.asText();
        }

        private static Integer optionalInt(JsonNode val) {
            if (val == null || val.isNull()) {
                return null;
            }
            return requireInt(val);
        }

        private static int requireInt(JsonNode val) {
            if (!val.isIntegralNumber()) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
            }
            long longVal = val.asLong();
            if (longVal < Integer.MIN_VALUE || longVal > Integer.MAX_VALUE) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
            }
            return (int) longVal;
        }

        private static Boolean optionalBool(JsonNode val) {
            if (val == null || val.isNull()) {
                return null;
            }
            if (!val.isBoolean()) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
            }
            return val.asBoolean();
        }

        private static Double optionalDouble(JsonNode val) {
            if (val == null || val.isNull()) {
                return null;
            }
            if (!val.isNumber()) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
            }
            return val.asDouble();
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
                    recentRatio,
                    recentTokenCap,
                    summaryRatio,
                    summaryTokenCap);
        }

        public CompressionPolicyRequest withDefaults() {
            return new CompressionPolicyRequest(
                    compressionModelProfileId,
                    triggerTokens != null ? triggerTokens : DEFAULT_TRIGGER_TOKENS,
                    triggerRatio != null ? triggerRatio : DEFAULT_TRIGGER_RATIO,
                    recentRatio != null ? recentRatio : DEFAULT_RECENT_RATIO,
                    recentTokenCap != null ? recentTokenCap : DEFAULT_RECENT_TOKEN_CAP,
                    summaryRatio != null ? summaryRatio : DEFAULT_SUMMARY_RATIO,
                    summaryTokenCap != null ? summaryTokenCap : DEFAULT_SUMMARY_TOKEN_CAP);
        }
    }

    public record CompressionPolicyResponse(
            String id,
            String compressionModelProfileId,
            Long triggerTokens,
            Double triggerRatio,
            Double recentRatio,
            Long recentTokenCap,
            Double summaryRatio,
            Long summaryTokenCap,
            Instant createdAt) {

        public CompressionPolicyResponse(
                String id,
                String compressionModelProfileId,
                Long triggerTokens,
                Double recentRatio,
                Long recentTokenCap,
                Double summaryRatio,
                Long summaryTokenCap,
                Instant createdAt) {
            this(
                    id,
                    compressionModelProfileId,
                    triggerTokens,
                    DEFAULT_TRIGGER_RATIO,
                    recentRatio,
                    recentTokenCap,
                    summaryRatio,
                    summaryTokenCap,
                    createdAt);
        }

        public static CompressionPolicyResponse empty() {
            return new CompressionPolicyResponse(
                    null, null, null, null, null, null, null, null, null);
        }

        public static CompressionPolicyResponse fromEntity(LlmCompressionPolicyVersionEntity row) {
            if (row == null) {
                return empty();
            }
            return new CompressionPolicyResponse(
                    row.getId(),
                    row.getCompressionModelProfileId(),
                    row.getTriggerTokens(),
                    row.getTriggerRatio() != null ? row.getTriggerRatio() : DEFAULT_TRIGGER_RATIO,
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
            Double temperature,
            boolean supportsVision,
            int version) {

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
            Double temperature,
            boolean enabled,
            boolean visibleToUsers,
            String scenarioLabel,
            String scenarioDescription,
            boolean supportsVision) {}

    /**
     * 校验全部模型配置领域不变量（用于创建与局部编辑合并后统一复核）。
     */
    public static ValidatedProfileFields validateProfileFields(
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
            Double temperature,
            Boolean enabled,
            Boolean visibleToUsers,
            String scenarioLabel,
            String scenarioDescription,
            Boolean supportsVision,
            boolean requireOutputStrictlyLessThanContext) {

        if (name == null || name.isBlank() || name.length() > 120 || containsControlChar(name)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
        }
        if (model == null
                || model.isBlank()
                || model.length() > 200
                || containsControlChar(model)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
        }
        if (!isValidHttpsBaseUrl(baseUrl)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
        }
        if (contextWindowTokens == null
                || contextWindowTokens < 1
                || contextWindowTokens > MAX_CONTEXT_WINDOW_TOKENS) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
        }
        if (tokenizerEncoding == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
        }
        if (supportsStream == null
                || supportsTools == null
                || supportsParallelToolCalls == null
                || enabled == null
                || visibleToUsers == null
                || supportsVision == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
        }
        if (supportsParallelToolCalls && !supportsTools) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
        }
        int outputUpper =
                requireOutputStrictlyLessThanContext
                        ? Math.min(contextWindowTokens - 1, MAX_OUTPUT_TOKENS)
                        : Math.min(contextWindowTokens, MAX_OUTPUT_TOKENS);
        if (maxOutputTokens == null || maxOutputTokens < 1 || maxOutputTokens > outputUpper) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
        }
        if (requestTimeoutSeconds == null
                || requestTimeoutSeconds < 1
                || requestTimeoutSeconds > 3600) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
        }
        if (executionTimeoutSeconds == null
                || executionTimeoutSeconds < 1
                || executionTimeoutSeconds > 3600) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
        }
        if (maxConcurrency == null || maxConcurrency < 1 || maxConcurrency > 128) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
        }
        if (temperature != null
                && (!Double.isFinite(temperature) || temperature < 0.0 || temperature > 2.0)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
        }

        String normalizedLabel = normalizeOptionalScenarioText(scenarioLabel, MAX_SCENARIO_LABEL_LENGTH);
        String normalizedDesc =
                normalizeOptionalScenarioText(scenarioDescription, MAX_SCENARIO_DESCRIPTION_LENGTH);

        return new ValidatedProfileFields(
                name,
                baseUrl,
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
                temperature,
                enabled,
                visibleToUsers,
                normalizedLabel,
                normalizedDesc,
                supportsVision);
    }

    /**
     * 校验 API Key 非空白、无 NUL 且序列化后不超过加密信封上限。
     */
    public static void validateApiKey(String apiKey) {
        if (apiKey == null || apiKey.isBlank() || apiKey.indexOf('\0') >= 0) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_credential_invalid");
        }
        // 近似紧凑 JSON {"api_key":"..."} 字节上限复核
        int approxBytes = "{\"api_key\":\"\"}".length() + apiKey.getBytes(StandardCharsets.UTF_8).length;
        if (approxBytes > SecretCipher.MAX_SECRET_BYTES) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_credential_invalid");
        }
    }

    public static void validateCompressionPolicy(CompressionPolicyRequest req) {
        if (req == null
                || req.compressionModelProfileId() == null
                || req.compressionModelProfileId().isBlank()
                || req.compressionModelProfileId().length() > 64
                || req.triggerTokens() == null
                || req.triggerTokens() < 1
                || req.triggerTokens() > MAX_COMPRESSION_TOKEN_BUDGET
                || req.triggerRatio() == null
                || !Double.isFinite(req.triggerRatio())
                || req.triggerRatio() <= 0.0
                || req.triggerRatio() >= 1.0
                || req.recentRatio() == null
                || !Double.isFinite(req.recentRatio())
                || req.recentRatio() <= 0.0
                || req.recentRatio() >= 1.0
                || req.recentTokenCap() == null
                || req.recentTokenCap() < 1
                || req.recentTokenCap() > MAX_COMPRESSION_TOKEN_BUDGET
                || req.summaryRatio() == null
                || !Double.isFinite(req.summaryRatio())
                || req.summaryRatio() <= 0.0
                || req.summaryRatio() >= 1.0
                || req.summaryTokenCap() == null
                || req.summaryTokenCap() < 1
                || req.summaryTokenCap() > MAX_COMPRESSION_TOKEN_BUDGET
                || req.recentRatio() + req.summaryRatio() >= 1.0) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "llm_compression_policy_invalid");
        }
    }

    public static String normalizeOptionalScenarioText(String value, int maxLen) {
        if (value == null) {
            return null;
        }
        if (containsControlChar(value)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
        }
        String trimmed = value.strip();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > maxLen) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
        }
        return trimmed;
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
            if (uri.getRawUserInfo() != null) {
                return false;
            }
            if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
                return false;
            }
            int port = uri.getPort();
            return port == -1 || (port >= 1 && port <= 65535);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean containsControlChar(String s) {
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            if (Character.getType(cp) == Character.CONTROL) {
                return true;
            }
            i += Character.charCount(cp);
        }
        return false;
    }

}
