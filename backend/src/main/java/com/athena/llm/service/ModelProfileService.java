package com.athena.llm.service;

import com.athena.auth.service.SuperAdminSessionVerifier;
import com.athena.common.Ids;
import com.athena.common.SecretCipherException;
import com.athena.common.enums.SecretPurpose;
import com.athena.config.properties.LlmProperties;
import com.athena.config.properties.McpProperties;
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;
import com.athena.llm.entity.LlmCurrentCompressionPolicyEntity;
import com.athena.llm.entity.LlmDefaultModelProfileEntity;
import com.athena.llm.entity.LlmModelProfileVersionEntity;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.mapper.LlmCompressionPolicyVersionMapper;
import com.athena.llm.mapper.LlmCurrentCompressionPolicyMapper;
import com.athena.llm.mapper.LlmDefaultModelProfileMapper;
import com.athena.llm.mapper.LlmModelProfileVersionMapper;
import com.athena.llm.model.LlmModels;
import com.athena.llm.model.LlmModels.CompressionPolicyRequest;
import com.athena.llm.model.LlmModels.CompressionPolicyResponse;
import com.athena.llm.model.LlmModels.ModelProfileCreateRequest;
import com.athena.llm.model.LlmModels.ModelProfileListResponse;
import com.athena.llm.model.LlmModels.ModelProfileResponse;
import com.athena.llm.model.LlmModels.ModelProfileUpdatePatch;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.llm.model.LlmModels.ProfileFieldValues;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.model.LlmModels.UserModelCatalogItemResponse;
import com.athena.llm.model.LlmModels.UserModelCatalogResponse;
import com.athena.llm.model.LlmModels.ValidatedProfileFields;
import com.athena.security.crypto.SecretCipher;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 模型配置版本、默认指针、压缩策略与运行时凭据解封服务。
 */
@Service
public class ModelProfileService {

    private final LlmModelProfileVersionMapper profileMapper;
    private final LlmDefaultModelProfileMapper defaultMapper;
    private final LlmCompressionPolicyVersionMapper policyVersionMapper;
    private final LlmCurrentCompressionPolicyMapper currentPolicyMapper;
    private final SuperAdminSessionVerifier sessionVerifier;
    private final SecretCipher secretCipher;
    private final LlmProperties llmProperties;
    private final Clock clock;

    @Autowired
    public ModelProfileService(
            LlmModelProfileVersionMapper profileMapper,
            LlmDefaultModelProfileMapper defaultMapper,
            LlmCompressionPolicyVersionMapper policyVersionMapper,
            LlmCurrentCompressionPolicyMapper currentPolicyMapper,
            SuperAdminSessionVerifier sessionVerifier,
            McpProperties mcpProperties,
            LlmProperties llmProperties,
            Clock clock) {
        this(
                profileMapper,
                defaultMapper,
                policyVersionMapper,
                currentPolicyMapper,
                sessionVerifier,
                SecretCipher.initCipher(mcpProperties),
                llmProperties,
                clock);
    }

    ModelProfileService(
            LlmModelProfileVersionMapper profileMapper,
            LlmDefaultModelProfileMapper defaultMapper,
            LlmCompressionPolicyVersionMapper policyVersionMapper,
            LlmCurrentCompressionPolicyMapper currentPolicyMapper,
            SuperAdminSessionVerifier sessionVerifier,
            SecretCipher secretCipher,
            LlmProperties llmProperties,
            Clock clock) {
        this.profileMapper = profileMapper;
        this.defaultMapper = defaultMapper;
        this.policyVersionMapper = policyVersionMapper;
        this.currentPolicyMapper = currentPolicyMapper;
        this.sessionVerifier = sessionVerifier;
        this.secretCipher = secretCipher;
        this.llmProperties = llmProperties != null ? llmProperties : LlmProperties.defaults();
        this.clock = clock;
    }

    public LlmProperties getLlmProperties() {
        return llmProperties;
    }

    /**
     * 管理员：列出全部未软删除模型配置与当前默认模型标识。
     */
    @SuppressWarnings("null")
    public ModelProfileListResponse listWithDefault(AuthContext actor) {
        requireSuperAdmin(actor);
        List<LlmModelProfileVersionEntity> rows = profileMapper.selectList(
                new LambdaQueryWrapper<LlmModelProfileVersionEntity>()
                        .isNull(LlmModelProfileVersionEntity::getDeletedAt)
                        .orderByAsc(
                                LlmModelProfileVersionEntity::getCreatedAt,
                                LlmModelProfileVersionEntity::getId));
        String defaultId = defaultMapper.selectActiveDefaultProfileId();
        List<ModelProfileResponse> items = rows.stream().map(ModelProfileResponse::fromEntity).toList();
        return new ModelProfileListResponse(items, defaultId);
    }

    /**
     * 普通用户：返回可见、启用且未软删除的场景化模型目录（严格脱敏）。
     */
    @SuppressWarnings("null")
    public UserModelCatalogResponse listUserCatalog() {
        List<LlmModelProfileVersionEntity> rows = profileMapper.selectList(
                new LambdaQueryWrapper<LlmModelProfileVersionEntity>()
                        .isNull(LlmModelProfileVersionEntity::getDeletedAt)
                        .eq(LlmModelProfileVersionEntity::getEnabled, true)
                        .eq(LlmModelProfileVersionEntity::getVisibleToUsers, true)
                        .orderByAsc(
                                LlmModelProfileVersionEntity::getCreatedAt,
                                LlmModelProfileVersionEntity::getId));
        String rawDefaultId = defaultMapper.selectActiveDefaultProfileId();
        String visibleDefaultId = rawDefaultId != null && rows.stream().anyMatch(r -> rawDefaultId.equals(r.getId()))
                ? rawDefaultId
                : null;
        List<UserModelCatalogItemResponse> items = rows.stream()
                .map(
                        r -> new UserModelCatalogItemResponse(
                                r.getId(),
                                r.getName(),
                                r.getScenarioLabel(),
                                r.getScenarioDescription(),
                                r.getId().equals(visibleDefaultId),
                                Boolean.TRUE.equals(r.getSupportsVision())))
                .toList();
        return new UserModelCatalogResponse(items, visibleDefaultId);
    }

    /**
     * 管理员：创建不可变模型配置版本并使用 SecretCipher 封装 API Key。
     */
    @Transactional(rollbackFor = Exception.class)
    public ModelProfileResponse create(AuthContext actor, ModelProfileCreateRequest rawRequest) {
        requireSuperAdmin(actor);
        if (rawRequest == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
        }
        ModelProfileCreateRequest req = rawRequest.withDefaults();
        ValidatedProfileFields validated = LlmModels.validateProfileFields(req.toFieldValues(), false);

        String profileId = Ids.newId("llmprof");
        SecretCipher.SealedSecrets sealed = sealApiKey(secretCipher, profileId, req.apiKey());
        Instant now = clock.instant();

        LlmModelProfileVersionEntity row = new LlmModelProfileVersionEntity();
        row.setId(profileId);
        row.setProtocol(LlmProtocol.CHAT_COMPLETIONS);
        row.setApiKeyCiphertext(sealed.ciphertext());
        row.setApiKeyNonce(sealed.nonce());
        row.setApiKeyEncryptionKeyVersion(sealed.keyVersion());
        applyValidatedFields(row, validated);
        row.setEnabled(true);
        row.setDeletedAt(null);
        row.setVersion(1);
        row.setCreatedAt(now);
        row.setUpdatedAt(now);

        profileMapper.insert(row);
        return ModelProfileResponse.fromEntity(row);
    }

    /**
     * 管理员：启用或停用指定模型配置（受默认模型与压缩策略强引用保护）。
     */
    @Transactional(rollbackFor = Exception.class)
    public ModelProfileResponse setEnabled(AuthContext actor, String profileId, Boolean enabled) {
        requireSuperAdmin(actor);
        validateProfileId(profileId);
        if (enabled == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
        }
        LlmModelProfileVersionEntity row = profileMapper.selectActiveByIdForUpdate(profileId);
        if (row == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "llm_model_profile_not_found");
        }
        if (!enabled) {
            guardActiveReferences(profileId, true, true, false);
        }
        row.setEnabled(enabled);
        row.setVersion((row.getVersion() != null ? row.getVersion() : 1) + 1);
        row.setUpdatedAt(clock.instant());
        profileMapper.updateById(row);
        return ModelProfileResponse.fromEntity(row);
    }

    /**
     * 管理员：局部 PATCH 更新模型配置；未传或传入 null 的 api_key 严格保留原加密凭据。
     */
    @Transactional(rollbackFor = Exception.class)
    public ModelProfileResponse update(
            AuthContext actor, String profileId, ModelProfileUpdatePatch patch) {
        requireSuperAdmin(actor);
        validateProfileId(profileId);
        if (patch == null || !patch.hasUpdates()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
        }
        LlmModelProfileVersionEntity row = profileMapper.selectActiveByIdForUpdate(profileId);
        if (row == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "model_profile_not_found");
        }
        int currentVersion = row.getVersion() != null ? row.getVersion() : 1;
        if (patch.expectedVersion() != null && currentVersion != patch.expectedVersion()) {
            throw new DomainException(HttpStatus.CONFLICT, "model_profile_version_conflict");
        }

        ValidatedProfileFields merged = mergeAndValidatePatch(row, patch);
        guardActiveReferences(
                profileId,
                !merged.enabled() || !merged.supportsStream() || !merged.supportsTools(),
                !merged.enabled(),
                false);
        resealApiKeyIfProvided(row, patch);

        applyValidatedFields(row, merged);
        row.setVersion(currentVersion + 1);
        row.setUpdatedAt(clock.instant());
        profileMapper.updateById(row);
        return ModelProfileResponse.fromEntity(row);
    }

    /**
     * 管理员：软删除未被引用的模型配置（保留历史 Run 外键完好）。
     */
    @Transactional(rollbackFor = Exception.class)
    public void delete(AuthContext actor, String profileId) {
        requireSuperAdmin(actor);
        validateProfileId(profileId);
        LlmModelProfileVersionEntity row = profileMapper.selectActiveByIdForUpdate(profileId);
        if (row == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "model_profile_not_found");
        }
        guardActiveReferences(profileId, true, true, true);

        Instant now = clock.instant();
        row.setDeletedAt(now);
        row.setEnabled(false);
        row.setUpdatedAt(now);
        row.setVersion((row.getVersion() != null ? row.getVersion() : 1) + 1);
        profileMapper.updateById(row);
    }

    /**
     * 管理员：将默认模型切换为指定已启用且支持流式和工具调用的模型版本。
     */
    @Transactional(rollbackFor = Exception.class)
    public ModelProfileResponse setDefault(AuthContext actor, String profileId) {
        requireSuperAdmin(actor);
        validateProfileId(profileId);
        LlmModelProfileVersionEntity row = profileMapper.selectActiveByIdForUpdate(profileId);
        if (row == null
                || !Boolean.TRUE.equals(row.getEnabled())
                || !Boolean.TRUE.equals(row.getSupportsStream())
                || !Boolean.TRUE.equals(row.getSupportsTools())
                || unwrapRuntime(secretCipher, row) == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "llm_model_profile_not_found");
        }
        defaultMapper.upsertDefault(profileId);
        return ModelProfileResponse.fromEntity(row);
    }

    /**
     * 管理员：读取当前上下文压缩策略（未配置时各字段为 null）。
     */
    public CompressionPolicyResponse getCompressionPolicy(AuthContext actor) {
        requireSuperAdmin(actor);
        LlmCompressionPolicyVersionEntity row = currentPolicyMapper.selectCurrentPolicyVersion();
        return CompressionPolicyResponse.fromEntity(row, llmProperties);
    }

    /**
     * 内部读取当前上下文压缩策略实体（供 Run 创建与执行器使用）。
     */
    public LlmCompressionPolicyVersionEntity getCurrentCompressionPolicyEntity() {
        return currentPolicyMapper.selectCurrentPolicyVersion();
    }

    /**
     * 内部读取指定 ID 的压缩策略版本实体。
     */
    public LlmCompressionPolicyVersionEntity getCompressionPolicyEntity(String policyId) {
        if (policyId == null || policyId.isBlank()) {
            return null;
        }
        return policyVersionMapper.selectById(policyId);
    }

    /**
     * 管理员：创建不可变压缩策略版本并切换当前生效指针。
     */
    @Transactional(rollbackFor = Exception.class)
    public CompressionPolicyResponse setCompressionPolicy(
            AuthContext actor, CompressionPolicyRequest rawRequest) {
        requireSuperAdmin(actor);
        if (rawRequest == null) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "llm_compression_policy_invalid");
        }
        CompressionPolicyRequest req = rawRequest.withDefaults(llmProperties);
        LlmModels.validateCompressionPolicy(req);

        LlmModelProfileVersionEntity profile = profileMapper.selectEnabledByIdForShare(req.compressionModelProfileId());
        if (profile == null
                || unwrapRuntime(secretCipher, profile) == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "llm_model_profile_not_found");
        }

        LlmCompressionPolicyVersionEntity version = new LlmCompressionPolicyVersionEntity();
        version.setId(Ids.newId("cmpol"));
        version.setCompressionModelProfileId(profile.getId());
        version.setTriggerTokens(req.triggerTokens());
        version.setTriggerRatio(req.triggerRatio());
        version.setTargetRatio(req.targetRatio());
        version.setRecentRatio(req.recentRatio());
        version.setRecentTokenCap(req.recentTokenCap());
        version.setSummaryRatio(req.summaryRatio());
        version.setSummaryTokenCap(req.summaryTokenCap());
        version.setCreatedAt(clock.instant());
        policyVersionMapper.insert(version);

        currentPolicyMapper.upsertCurrent(version.getId());
        return CompressionPolicyResponse.fromEntity(version, llmProperties);
    }

    /**
     * 为 Run 创建构建脱敏模型快照（profileId 为空时自动取系统默认模型；绝不含 api_key）。
     */
    public ModelSnapshot buildModelSnapshot(String profileId) {
        LlmModelProfileVersionEntity row = resolveActiveProfileEntity(profileId, true);
        return ModelSnapshot.fromEntity(row);
    }

    /**
     * 运行期解封指定模型配置的明文 API Key（严禁将返回值持久化或序列化对外暴露）。
     */
    public RuntimeModelProfile resolveRuntimeCredentials(String profileId) {
        LlmModelProfileVersionEntity row = resolveActiveProfileEntity(profileId, false);
        RuntimeModelProfile runtime = unwrapRuntime(secretCipher, row);
        if (runtime == null) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_credential_invalid");
        }
        return runtime;
    }

    private void resealApiKeyIfProvided(
            LlmModelProfileVersionEntity row, ModelProfileUpdatePatch patch) {
        // 密钥保留边界：未传 api_key 或传 null 时绝不改动原密文；仅传入非 null 时校验并重加密
        if (!patch.has("api_key") || patch.apiKey() == null) {
            return;
        }
        SecretCipher.SealedSecrets sealed = sealApiKey(secretCipher, row.getId(), patch.apiKey());
        row.setApiKeyCiphertext(sealed.ciphertext());
        row.setApiKeyNonce(sealed.nonce());
        row.setApiKeyEncryptionKeyVersion(sealed.keyVersion());
    }

    private LlmModelProfileVersionEntity resolveActiveProfileEntity(
            String profileId, boolean requireStreamAndTools) {
        String targetId = profileId;
        if (targetId == null || targetId.isBlank()) {
            targetId = defaultMapper.selectActiveDefaultProfileId();
            if (targetId == null || targetId.isBlank()) {
                throw new DomainException(HttpStatus.NOT_FOUND, "llm_model_profile_not_found");
            }
        }
        LlmModelProfileVersionEntity row = profileMapper.selectById(targetId);
        if (row == null || row.getDeletedAt() != null || !Boolean.TRUE.equals(row.getEnabled())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "llm_model_profile_not_found");
        }
        if (requireStreamAndTools
                && (!Boolean.TRUE.equals(row.getSupportsStream())
                        || !Boolean.TRUE.equals(row.getSupportsTools()))) {
            throw new DomainException(HttpStatus.NOT_FOUND, "llm_model_profile_not_found");
        }
        return row;
    }

    private void guardActiveReferences(
            String profileId, boolean checkDefault, boolean checkCompression, boolean checkSubagents) {
        // 活跃引用保护：禁止把默认模型降级为禁用或不支持流式/工具调用；禁止禁用或删除压缩模型及子智能体引用模型
        if (checkDefault) {
            LlmDefaultModelProfileEntity defaultRow = defaultMapper.selectForUpdate();
            if (defaultRow != null && profileId.equals(defaultRow.getModelProfileId())) {
                throw new DomainException(HttpStatus.CONFLICT, "model_profile_in_use_as_default");
            }
        }
        if (checkCompression) {
            guardCompressionPolicyReference(profileId);
        }
        if (checkSubagents && profileMapper.countActiveSubagentsByModelProfileId(profileId) > 0) {
            throw new DomainException(HttpStatus.CONFLICT, "model_profile_in_use_by_subagent");
        }
    }

    private void guardCompressionPolicyReference(String profileId) {
        LlmCurrentCompressionPolicyEntity currentPolicy = currentPolicyMapper.selectForUpdate();
        if (currentPolicy == null) {
            return;
        }
        LlmCompressionPolicyVersionEntity pv = policyVersionMapper.selectById(currentPolicy.getPolicyVersionId());
        if (pv != null && profileId.equals(pv.getCompressionModelProfileId())) {
            throw new DomainException(
                    HttpStatus.CONFLICT, "model_profile_in_use_by_compression_policy");
        }
    }

    private void requireSuperAdmin(AuthContext actor) {
        sessionVerifier.requireSuperAdmin(actor, "llm_model_profile_forbidden");
    }

    private static void validateProfileId(String profileId) {
        if (profileId == null || profileId.isBlank() || profileId.length() > 64) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
        }
    }

    static ValidatedProfileFields mergeAndValidatePatch(
            LlmModelProfileVersionEntity row, ModelProfileUpdatePatch patch) {
        ProfileFieldValues merged = new ProfileFieldValues(
                pick(patch.has("name"), patch.name(), row.getName()),
                pick(patch.has("base_url"), patch.baseUrl(), row.getBaseUrl()),
                pick(patch.has("model"), patch.model(), row.getModel()),
                pick(patch.has("context_window_tokens"), patch.contextWindowTokens(), row.getContextWindowTokens()),
                pick(patch.has("tokenizer_encoding"), patch.tokenizerEncoding(), row.getTokenizerEncoding()),
                pick(patch.has("supports_stream"), patch.supportsStream(), row.getSupportsStream()),
                pick(patch.has("supports_tools"), patch.supportsTools(), row.getSupportsTools()),
                pick(
                        patch.has("supports_parallel_tool_calls"),
                        patch.supportsParallelToolCalls(),
                        row.getSupportsParallelToolCalls()),
                pick(patch.has("max_output_tokens"), patch.maxOutputTokens(), row.getMaxOutputTokens()),
                pick(
                        patch.has("request_timeout_seconds"),
                        patch.requestTimeoutSeconds(),
                        row.getRequestTimeoutSeconds()),
                pick(
                        patch.has("execution_timeout_seconds"),
                        patch.executionTimeoutSeconds(),
                        row.getExecutionTimeoutSeconds()),
                pick(patch.has("max_concurrency"), patch.maxConcurrency(), row.getMaxConcurrency()),
                pick(patch.has("max_rpm"), patch.maxRpm(), row.getMaxRpm()),
                pick(patch.has("temperature"), patch.temperature(), row.getTemperature()),
                pick(patch.has("enabled"), patch.enabled(), row.getEnabled()),
                pick(patch.has("visible_to_users"), patch.visibleToUsers(), row.getVisibleToUsers()),
                pick(patch.has("scenario_label"), patch.scenarioLabel(), row.getScenarioLabel()),
                pick(
                        patch.has("scenario_description"),
                        patch.scenarioDescription(),
                        row.getScenarioDescription()),
                pick(patch.has("supports_vision"), patch.supportsVision(), row.getSupportsVision()));
        return LlmModels.validateProfileFields(merged, true);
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
        row.setMaxRpm(fields.maxRpm());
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
                    row.getMaxRpm(),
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
