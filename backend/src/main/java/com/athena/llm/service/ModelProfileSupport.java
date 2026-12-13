package com.athena.llm.service;

import com.athena.common.SecretCipherException;
import com.athena.common.enums.SecretPurpose;
import com.athena.config.properties.McpProperties;
import com.athena.llm.entity.LlmModelProfileVersionEntity;
import com.athena.llm.model.LlmModels;
import com.athena.llm.model.LlmModels.ModelProfileUpdatePatch;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.model.LlmModels.ValidatedProfileFields;
import com.athena.security.crypto.SecretCipher;
import com.athena.web.DomainException;
import java.util.Map;
import org.springframework.http.HttpStatus;

/**
 * 模型配置字段合并、实体映射与凭据加解密辅助器。
 */
final class ModelProfileSupport {

    private ModelProfileSupport() {
    }

    static SecretCipher initCipher(McpProperties mcpProperties) {
        if (mcpProperties == null) {
            return null;
        }
        String key = mcpProperties.getSecretKey();
        if (key == null || key.isBlank()) {
            return null;
        }
        return SecretCipher.fromEncodedKey(key, mcpProperties.getSecretKeyVersion());
    }

    static ValidatedProfileFields mergeAndValidatePatch(
            LlmModelProfileVersionEntity row, ModelProfileUpdatePatch patch) {
        return LlmModels.validateProfileFields(
                pick(patch.hasName(), patch.name(), row.getName()),
                pick(patch.hasBaseUrl(), patch.baseUrl(), row.getBaseUrl()),
                pick(patch.hasModel(), patch.model(), row.getModel()),
                pick(
                        patch.hasContextWindowTokens(),
                        patch.contextWindowTokens(),
                        row.getContextWindowTokens()),
                pick(
                        patch.hasTokenizerEncoding(),
                        patch.tokenizerEncoding(),
                        row.getTokenizerEncoding()),
                pick(patch.hasSupportsStream(), patch.supportsStream(), row.getSupportsStream()),
                pick(patch.hasSupportsTools(), patch.supportsTools(), row.getSupportsTools()),
                pick(
                        patch.hasSupportsParallelToolCalls(),
                        patch.supportsParallelToolCalls(),
                        row.getSupportsParallelToolCalls()),
                pick(patch.hasMaxOutputTokens(), patch.maxOutputTokens(), row.getMaxOutputTokens()),
                pick(
                        patch.hasRequestTimeoutSeconds(),
                        patch.requestTimeoutSeconds(),
                        row.getRequestTimeoutSeconds()),
                pick(
                        patch.hasExecutionTimeoutSeconds(),
                        patch.executionTimeoutSeconds(),
                        row.getExecutionTimeoutSeconds()),
                pick(patch.hasMaxConcurrency(), patch.maxConcurrency(), row.getMaxConcurrency()),
                pick(patch.hasTemperature(), patch.temperature(), row.getTemperature()),
                pick(patch.hasEnabled(), patch.enabled(), row.getEnabled()),
                pick(patch.hasVisibleToUsers(), patch.visibleToUsers(), row.getVisibleToUsers()),
                pick(patch.hasScenarioLabel(), patch.scenarioLabel(), row.getScenarioLabel()),
                pick(
                        patch.hasScenarioDescription(),
                        patch.scenarioDescription(),
                        row.getScenarioDescription()),
                pick(patch.hasSupportsVision(), patch.supportsVision(), row.getSupportsVision()),
                true);
    }

    static void applyValidatedFields(
            LlmModelProfileVersionEntity row, ValidatedProfileFields fields) {
        row.setName(fields.name());
        row.setBaseUrl(fields.baseUrl());
        row.setModel(fields.model());
        row.setContextWindowTokens(fields.contextWindowTokens());
        row.setTokenizerEncoding(fields.tokenizerEncoding());
        row.setSupportsStream(fields.supportsStream());
        row.setSupportsTools(fields.supportsTools());
        row.setSupportsParallelToolCalls(fields.supportsParallelToolCalls());
        row.setMaxOutputTokens(fields.maxOutputTokens());
        row.setRequestTimeoutSeconds(fields.requestTimeoutSeconds());
        row.setExecutionTimeoutSeconds(fields.executionTimeoutSeconds());
        row.setMaxConcurrency(fields.maxConcurrency());
        row.setTemperature(fields.temperature());
        row.setEnabled(fields.enabled());
        row.setVisibleToUsers(fields.visibleToUsers());
        row.setScenarioLabel(fields.scenarioLabel());
        row.setScenarioDescription(fields.scenarioDescription());
        row.setSupportsVision(fields.supportsVision());
    }

    static SecretCipher.SealedSecrets sealApiKey(
            SecretCipher secretCipher, String profileId, String apiKey) {
        LlmModels.validateApiKey(apiKey);
        if (secretCipher == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_secret_key_missing");
        }
        try {
            return secretCipher.seal(profileId, SecretPurpose.LLM_API_KEY, Map.of("api_key", apiKey));
        } catch (SecretCipherException e) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_credential_invalid");
        }
    }

    static RuntimeModelProfile unwrapRuntime(
            SecretCipher secretCipher, LlmModelProfileVersionEntity row) {
        if (row == null
                || row.getDeletedAt() != null
                || !Boolean.TRUE.equals(row.getEnabled())
                || secretCipher == null) {
            return null;
        }
        try {
            int keyVer = row.getApiKeyEncryptionKeyVersion() != null
                    ? row.getApiKeyEncryptionKeyVersion()
                    : 1;
            Map<String, String> secrets = secretCipher.open(
                    row.getId(),
                    SecretPurpose.LLM_API_KEY,
                    row.getApiKeyCiphertext(),
                    row.getApiKeyNonce(),
                    keyVer);
            String apiKey = secrets.get("api_key");
            if (apiKey == null || apiKey.isBlank()) {
                return null;
            }
            return new RuntimeModelProfile(
                    row.getId(),
                    row.getName(),
                    row.getBaseUrl(),
                    row.getModel(),
                    apiKey,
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
                    Boolean.TRUE.equals(row.getSupportsVision()),
                    row.getVersion() != null ? row.getVersion() : 1);
        } catch (SecretCipherException e) {
            return null;
        }
    }

    private static <T> T pick(boolean hasValue, T patchValue, T existingValue) {
        return hasValue ? patchValue : existingValue;
    }
}
