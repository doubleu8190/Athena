package com.athena.llm.model;

import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.model.LlmModels.CompressionPolicyRequest;
import com.athena.llm.model.LlmModels.ModelProfileUpdatePatch;
import com.athena.llm.model.LlmModels.ValidatedProfileFields;
import com.athena.security.crypto.SecretCipher;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Set;
import org.springframework.http.HttpStatus;

/**
 * LLM 模型配置与上下文压缩策略领域校验与 PATCH 解析辅助器。
 */
final class LlmModelValidator {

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
        validatePatchEnvelope(node);
        Integer expectedVersion = parseExpectedVersion(node);
        ModelProfileUpdatePatch patch = new ModelProfileUpdatePatch(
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
            throw invalidProfile();
        }
        return patch;
    }

    static ValidatedProfileFields validateProfileFields(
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
        validateBasicProfileMeta(name, baseUrl, model, tokenizerEncoding);
        validateBooleanFlags(
                supportsStream,
                supportsTools,
                supportsParallelToolCalls,
                enabled,
                visibleToUsers,
                supportsVision);
        validateNumericLimits(
                contextWindowTokens,
                maxOutputTokens,
                requestTimeoutSeconds,
                executionTimeoutSeconds,
                maxConcurrency,
                temperature,
                requireOutputStrictlyLessThanContext);

        String normalizedLabel = normalizeOptionalScenarioText(scenarioLabel, LlmModels.MAX_SCENARIO_LABEL_LENGTH);
        String normalizedDesc = normalizeOptionalScenarioText(
                scenarioDescription, LlmModels.MAX_SCENARIO_DESCRIPTION_LENGTH);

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

    static void validateApiKey(String apiKey) {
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

    static void validateCompressionPolicy(CompressionPolicyRequest req) {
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

    static String normalizeOptionalScenarioText(String value, int maxLen) {
        if (value == null) {
            return null;
        }
        if (containsControlChar(value)) {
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

    private static void validatePatchEnvelope(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw invalidProfile();
        }
        Iterator<String> fieldNames = node.fieldNames();
        while (fieldNames.hasNext()) {
            String fieldName = fieldNames.next();
            if (!PATCH_ALLOWED_FIELDS.contains(fieldName)) {
                throw invalidProfile();
            }
            JsonNode val = node.get(fieldName);
            if (val.isNull() && !PATCH_NULLABLE_FIELDS.contains(fieldName)) {
                throw invalidProfile();
            }
        }
    }

    private static Integer parseExpectedVersion(JsonNode node) {
        if (!node.has("expected_version") || node.get("expected_version").isNull()) {
            return null;
        }
        int expectedVersion = requireInt(node.get("expected_version"));
        if (expectedVersion < 1) {
            throw invalidProfile();
        }
        return expectedVersion;
    }

    private static void validateBasicProfileMeta(
            String name, String baseUrl, String model, TokenizerEncoding tokenizerEncoding) {
        if (name == null || name.isBlank() || name.length() > 120 || containsControlChar(name)) {
            throw invalidProfile();
        }
        if (model == null
                || model.isBlank()
                || model.length() > 200
                || containsControlChar(model)) {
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
        String text = optionalText(val);
        if (text == null) {
            return null;
        }
        try {
            return TokenizerEncoding.fromValue(text);
        } catch (IllegalArgumentException e) {
            throw invalidProfile();
        }
    }

    private static String optionalText(JsonNode val) {
        if (val == null || val.isNull()) {
            return null;
        }
        if (!val.isTextual()) {
            throw invalidProfile();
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
            throw invalidProfile();
        }
        long longVal = val.asLong();
        if (longVal < Integer.MIN_VALUE || longVal > Integer.MAX_VALUE) {
            throw invalidProfile();
        }
        return (int) longVal;
    }

    private static Boolean optionalBool(JsonNode val) {
        if (val == null || val.isNull()) {
            return null;
        }
        if (!val.isBoolean()) {
            throw invalidProfile();
        }
        return val.asBoolean();
    }

    private static Double optionalDouble(JsonNode val) {
        if (val == null || val.isNull()) {
            return null;
        }
        if (!val.isNumber()) {
            throw invalidProfile();
        }
        return val.asDouble();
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

    private static boolean containsControlChar(String s) {
        for (int i = 0; i < s.length();) {
            int cp = s.codePointAt(i);
            if (Character.getType(cp) == Character.CONTROL) {
                return true;
            }
            i += Character.charCount(cp);
        }
        return false;
    }

    private static DomainException invalidProfile() {
        return new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
    }

    private static DomainException invalidCompressionPolicy() {
        return new DomainException(
                HttpStatus.UNPROCESSABLE_ENTITY, "llm_compression_policy_invalid");
    }
}
