package com.athena.llm.model;

import com.athena.config.properties.LlmProperties;
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;
import com.athena.llm.entity.LlmModelProfileVersionEntity;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.enums.TokenizerEncoding;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import java.time.Instant;
import java.util.List;

/**
 * LLM 模型目录、压缩策略与运行时快照 DTO 及领域校验规则。
 */
public final class LlmModels {

    public static final int MAX_CONTEXT_WINDOW_TOKENS = 1_048_576;
    public static final int MAX_OUTPUT_TOKENS = 1_000_000;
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
            return hasBasicUpdates() || hasRuntimeUpdates() || hasDisplayUpdates();
        }

        private boolean hasBasicUpdates() {
            return hasName || hasBaseUrl || hasModel || hasApiKey || hasEnabled;
        }

        private boolean hasRuntimeUpdates() {
            return hasContextWindowTokens
                    || hasTokenizerEncoding
                    || hasSupportsStream
                    || hasSupportsTools
                    || hasSupportsParallelToolCalls
                    || hasMaxOutputTokens
                    || hasRequestTimeoutSeconds
                    || hasExecutionTimeoutSeconds
                    || hasMaxConcurrency
                    || hasTemperature;
        }

        private boolean hasDisplayUpdates() {
            return hasVisibleToUsers
                    || hasScenarioLabel
                    || hasScenarioDescription
                    || hasSupportsVision;
        }

        /**
         * 从 JSON 对象解析局部更新补丁，严格复刻 Pydantic extra="forbid" 与非空字段约束。
         */
        public static ModelProfileUpdatePatch fromJsonNode(JsonNode node) {
            return LlmModelValidator.parseUpdatePatch(node);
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
                Double triggerRatio,
                Double recentRatio,
                Long recentTokenCap,
                Double summaryRatio,
                Long summaryTokenCap) {
            this(
                    compressionModelProfileId,
                    triggerTokens,
                    triggerRatio,
                    null,
                    recentRatio,
                    recentTokenCap,
                    summaryRatio,
                    summaryTokenCap);
        }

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

        public CompressionPolicyRequest withDefaults() {
            return withDefaults(new LlmProperties());
        }

        public CompressionPolicyRequest withDefaults(LlmProperties defaults) {
            LlmProperties effective = defaults != null ? defaults : new LlmProperties();
            double resolvedTriggerRatio =
                    triggerRatio != null ? triggerRatio : effective.getDefaultTriggerRatio();
            double resolvedTargetRatio =
                    targetRatio != null
                            ? targetRatio
                            : Math.min(effective.getDefaultTargetRatio(), resolvedTriggerRatio * 0.75);
            return new CompressionPolicyRequest(
                    compressionModelProfileId,
                    triggerTokens != null ? triggerTokens : effective.getDefaultTriggerTokens(),
                    resolvedTriggerRatio,
                    resolvedTargetRatio,
                    recentRatio != null ? recentRatio : effective.getDefaultRecentRatio(),
                    recentTokenCap != null ? recentTokenCap : effective.getDefaultRecentTokenCap(),
                    summaryRatio != null ? summaryRatio : effective.getDefaultSummaryRatio(),
                    summaryTokenCap != null
                            ? summaryTokenCap
                            : effective.getDefaultSummaryTokenCap());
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
                    new LlmProperties().getDefaultTriggerRatio(),
                    new LlmProperties().getDefaultTargetRatio(),
                    recentRatio,
                    recentTokenCap,
                    summaryRatio,
                    summaryTokenCap,
                    createdAt);
        }

        public static CompressionPolicyResponse empty() {
            return new CompressionPolicyResponse(
                    null, null, null, null, null, null, null, null, null, null);
        }

        public static CompressionPolicyResponse fromEntity(LlmCompressionPolicyVersionEntity row) {
            return fromEntity(row, new LlmProperties());
        }

        public static CompressionPolicyResponse fromEntity(
                LlmCompressionPolicyVersionEntity row, LlmProperties defaults) {
            if (row == null) {
                return empty();
            }
            LlmProperties effective = defaults != null ? defaults : new LlmProperties();
            double resolvedTriggerRatio = row.getTriggerRatio() != null
                    ? row.getTriggerRatio()
                    : effective.getDefaultTriggerRatio();
            double resolvedTargetRatio = row.getTargetRatio() != null
                    ? row.getTargetRatio()
                    : Math.min(effective.getDefaultTargetRatio(), resolvedTriggerRatio * 0.75);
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
            boolean supportsVision) {
    }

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
        return LlmModelValidator.validateProfileFields(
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
                scenarioLabel,
                scenarioDescription,
                supportsVision,
                requireOutputStrictlyLessThanContext);
    }

    /**
     * 校验 API Key 非空白、无 NUL 且序列化后不超过加密信封上限。
     */
    public static void validateApiKey(String apiKey) {
        LlmModelValidator.validateApiKey(apiKey);
    }

    public static void validateCompressionPolicy(CompressionPolicyRequest req) {
        LlmModelValidator.validateCompressionPolicy(req);
    }

    public static String normalizeOptionalScenarioText(String value, int maxLen) {
        return LlmModelValidator.normalizeOptionalScenarioText(value, maxLen);
    }
}
