package com.athena.llm.model;

import com.athena.common.CommonUtils;
import com.athena.common.StrictJsonNodes;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.model.LlmModels.CompressionPolicyRequest;
import com.athena.llm.model.LlmModels.ModelProfileUpdatePatch;
import com.athena.llm.model.LlmModels.ProfileFieldValues;
import com.athena.llm.model.LlmModels.ValidatedProfileFields;
import com.athena.security.crypto.SecretCipher;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.Set;
import org.springframework.http.HttpStatus;

/**
 * LLM 模型配置与上下文压缩策略领域校验与 PATCH 解析辅助器。
 */
public final class LlmModelValidator {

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
            "temperature",
            "enabled",
            "visible_to_users",
            "scenario_label",
            "scenario_description",
            "supports_vision");

    private static final Set<String> PATCH_NULLABLE_FIELDS = Set.of(
            "expected_version",
            "api_key",
            "temperature",
            "scenario_label",
            "scenario_description");

    private LlmModelValidator() {
    }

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
                f.temperature(),
                requireOutputStrictlyLessThanContext);

        String normalizedLabel =
                normalizeOptionalScenarioText(f.scenarioLabel(), LlmModels.MAX_SCENARIO_LABEL_LENGTH);
        String normalizedDesc = normalizeOptionalScenarioText(
                f.scenarioDescription(), LlmModels.MAX_SCENARIO_DESCRIPTION_LENGTH);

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
            Double temperature,
            boolean requireOutputStrictlyLessThanContext) {
        if (!isInRange(contextWindowTokens, 1, LlmModels.MAX_CONTEXT_WINDOW_TOKENS)) {
            throw invalidProfile();
        }
        int outputUpper = requireOutputStrictlyLessThanContext
                ? Math.min(contextWindowTokens - 1, LlmModels.MAX_OUTPUT_TOKENS)
                : Math.min(contextWindowTokens, LlmModels.MAX_OUTPUT_TOKENS);
        if (!isInRange(maxOutputTokens, 1, outputUpper)) {
            throw invalidProfile();
        }
        if (!isInRange(requestTimeoutSeconds, 1, 3600)
                || !isInRange(executionTimeoutSeconds, 1, 3600)
                || !isInRange(maxConcurrency, 1, 128)) {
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
        return val != null && val >= 1L && val <= LlmModels.MAX_COMPRESSION_TOKEN_BUDGET;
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
