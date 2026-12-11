package com.athena.llm.service;

import com.athena.auth.entity.AuthSessionEntity;
import com.athena.auth.mapper.AuthSessionMapper;
import com.athena.common.Ids;
import com.athena.common.SecretCipherException;
import com.athena.common.SecretPurpose;
import com.athena.config.AthenaProperties;
import com.athena.llm.model.LlmModels.CompressionPolicyRequest;
import com.athena.llm.model.LlmModels.CompressionPolicyResponse;
import com.athena.llm.model.LlmModels.ModelProfileCreateRequest;
import com.athena.llm.model.LlmModels.ModelProfileListResponse;
import com.athena.llm.model.LlmModels.ModelProfileResponse;
import com.athena.llm.model.LlmModels.ModelProfileUpdatePatch;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.model.LlmModels.UserModelCatalogItemResponse;
import com.athena.llm.model.LlmModels.UserModelCatalogResponse;
import com.athena.llm.model.LlmModels.ValidatedProfileFields;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.security.model.AuthContext;
import com.athena.security.crypto.SecretCipher;
import com.athena.security.model.UserRole;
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
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;
import com.athena.llm.entity.LlmCurrentCompressionPolicyEntity;
import com.athena.llm.entity.LlmDefaultModelProfileEntity;
import com.athena.llm.entity.LlmModelProfileVersionEntity;
import com.athena.llm.mapper.LlmCompressionPolicyVersionMapper;
import com.athena.llm.mapper.LlmCurrentCompressionPolicyMapper;
import com.athena.llm.mapper.LlmDefaultModelProfileMapper;
import com.athena.llm.mapper.LlmModelProfileVersionMapper;
import com.athena.llm.model.LlmModels;

/**
 * 模型配置版本、默认指针、压缩策略与运行时凭据解封服务。
 */
@Service
public class ModelProfileService {

    private final LlmModelProfileVersionMapper profileMapper;
    private final LlmDefaultModelProfileMapper defaultMapper;
    private final LlmCompressionPolicyVersionMapper policyVersionMapper;
    private final LlmCurrentCompressionPolicyMapper currentPolicyMapper;
    private final AuthSessionMapper authSessionMapper;
    private final UserMapper userMapper;
    private final SecretCipher secretCipher;
    private final Clock clock;

    @Autowired
    public ModelProfileService(
            LlmModelProfileVersionMapper profileMapper,
            LlmDefaultModelProfileMapper defaultMapper,
            LlmCompressionPolicyVersionMapper policyVersionMapper,
            LlmCurrentCompressionPolicyMapper currentPolicyMapper,
            AuthSessionMapper authSessionMapper,
            UserMapper userMapper,
            AthenaProperties properties,
            Clock clock) {
        this(
                profileMapper,
                defaultMapper,
                policyVersionMapper,
                currentPolicyMapper,
                authSessionMapper,
                userMapper,
                initCipher(properties),
                clock);
    }

    ModelProfileService(
            LlmModelProfileVersionMapper profileMapper,
            LlmDefaultModelProfileMapper defaultMapper,
            LlmCompressionPolicyVersionMapper policyVersionMapper,
            LlmCurrentCompressionPolicyMapper currentPolicyMapper,
            AuthSessionMapper authSessionMapper,
            UserMapper userMapper,
            SecretCipher secretCipher,
            Clock clock) {
        this.profileMapper = profileMapper;
        this.defaultMapper = defaultMapper;
        this.policyVersionMapper = policyVersionMapper;
        this.currentPolicyMapper = currentPolicyMapper;
        this.authSessionMapper = authSessionMapper;
        this.userMapper = userMapper;
        this.secretCipher = secretCipher;
        this.clock = clock;
    }

    private static SecretCipher initCipher(AthenaProperties properties) {
        if (properties == null || properties.getMcp() == null) {
            return null;
        }
        String key = properties.getMcp().getSecretKey();
        if (key == null || key.isBlank()) {
            return null;
        }
        return SecretCipher.fromEncodedKey(key, properties.getMcp().getSecretKeyVersion());
    }

    /**
     * 管理员：列出全部未软删除模型配置与当前默认模型标识。
     */
    public ModelProfileListResponse listWithDefault(AuthContext actor) {
        requireSuperAdmin(actor);
        List<LlmModelProfileVersionEntity> rows =
                profileMapper.selectList(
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
    public UserModelCatalogResponse listUserCatalog() {
        List<LlmModelProfileVersionEntity> rows =
                profileMapper.selectList(
                        new LambdaQueryWrapper<LlmModelProfileVersionEntity>()
                                .isNull(LlmModelProfileVersionEntity::getDeletedAt)
                                .eq(LlmModelProfileVersionEntity::getEnabled, true)
                                .eq(LlmModelProfileVersionEntity::getVisibleToUsers, true)
                                .orderByAsc(
                                        LlmModelProfileVersionEntity::getCreatedAt,
                                        LlmModelProfileVersionEntity::getId));
        String rawDefaultId = defaultMapper.selectActiveDefaultProfileId();
        String visibleDefaultId = null;
        if (rawDefaultId != null) {
            boolean defaultVisible =
                    rows.stream().anyMatch(r -> rawDefaultId.equals(r.getId()));
            if (defaultVisible) {
                visibleDefaultId = rawDefaultId;
            }
        }
        final String effectiveDefault = visibleDefaultId;
        List<UserModelCatalogItemResponse> items =
                rows.stream()
                        .map(
                                r ->
                                        new UserModelCatalogItemResponse(
                                                r.getId(),
                                                r.getName(),
                                                r.getScenarioLabel(),
                                                r.getScenarioDescription(),
                                                r.getId().equals(effectiveDefault),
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
        ValidatedProfileFields validated =
                LlmModels.validateProfileFields(
                        req.name(),
                        req.baseUrl(),
                        req.model(),
                        req.contextWindowTokens(),
                        req.tokenizerEncoding(),
                        req.supportsStream(),
                        req.supportsTools(),
                        req.supportsParallelToolCalls(),
                        req.maxOutputTokens(),
                        req.requestTimeoutSeconds(),
                        req.executionTimeoutSeconds(),
                        req.maxConcurrency(),
                        req.temperature(),
                        true,
                        req.visibleToUsers(),
                        req.scenarioLabel(),
                        req.scenarioDescription(),
                        req.supportsVision(),
                        false);
        LlmModels.validateApiKey(req.apiKey());
        if (secretCipher == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_secret_key_missing");
        }

        String profileId = Ids.newId("llmprof");
        SecretCipher.SealedSecrets sealed;
        try {
            sealed =
                    secretCipher.seal(
                            profileId, SecretPurpose.LLM_API_KEY, Map.of("api_key", req.apiKey()));
        } catch (SecretCipherException e) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_credential_invalid");
        }

        Instant now = clock.instant();
        LlmModelProfileVersionEntity row = new LlmModelProfileVersionEntity();
        row.setId(profileId);
        row.setName(validated.name());
        row.setProtocol("chat_completions");
        row.setBaseUrl(validated.baseUrl());
        row.setModel(validated.model());
        row.setApiKeyCiphertext(sealed.ciphertext());
        row.setApiKeyNonce(sealed.nonce());
        row.setApiKeyKeyVersion(sealed.keyVersion());
        row.setContextWindowTokens(validated.contextWindowTokens());
        row.setTokenizerEncoding(validated.tokenizerEncoding());
        row.setSupportsStream(validated.supportsStream());
        row.setSupportsTools(validated.supportsTools());
        row.setSupportsParallelToolCalls(validated.supportsParallelToolCalls());
        row.setMaxOutputTokens(validated.maxOutputTokens());
        row.setRequestTimeoutSeconds(validated.requestTimeoutSeconds());
        row.setExecutionTimeoutSeconds(validated.executionTimeoutSeconds());
        row.setMaxConcurrency(validated.maxConcurrency());
        row.setTemperature(validated.temperature());
        row.setEnabled(true);
        row.setVisibleToUsers(validated.visibleToUsers());
        row.setScenarioLabel(validated.scenarioLabel());
        row.setScenarioDescription(validated.scenarioDescription());
        row.setSupportsVision(validated.supportsVision());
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
            guardAgainstActiveReferences(profileId, false);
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

        ValidatedProfileFields merged =
                LlmModels.validateProfileFields(
                        patch.hasName() ? patch.name() : row.getName(),
                        patch.hasBaseUrl() ? patch.baseUrl() : row.getBaseUrl(),
                        patch.hasModel() ? patch.model() : row.getModel(),
                        patch.hasContextWindowTokens()
                                ? patch.contextWindowTokens()
                                : row.getContextWindowTokens(),
                        patch.hasTokenizerEncoding()
                                ? patch.tokenizerEncoding()
                                : row.getTokenizerEncoding(),
                        patch.hasSupportsStream() ? patch.supportsStream() : row.getSupportsStream(),
                        patch.hasSupportsTools() ? patch.supportsTools() : row.getSupportsTools(),
                        patch.hasSupportsParallelToolCalls()
                                ? patch.supportsParallelToolCalls()
                                : row.getSupportsParallelToolCalls(),
                        patch.hasMaxOutputTokens()
                                ? patch.maxOutputTokens()
                                : row.getMaxOutputTokens(),
                        patch.hasRequestTimeoutSeconds()
                                ? patch.requestTimeoutSeconds()
                                : row.getRequestTimeoutSeconds(),
                        patch.hasExecutionTimeoutSeconds()
                                ? patch.executionTimeoutSeconds()
                                : row.getExecutionTimeoutSeconds(),
                        patch.hasMaxConcurrency()
                                ? patch.maxConcurrency()
                                : row.getMaxConcurrency(),
                        patch.hasTemperature() ? patch.temperature() : row.getTemperature(),
                        patch.hasEnabled() ? patch.enabled() : row.getEnabled(),
                        patch.hasVisibleToUsers()
                                ? patch.visibleToUsers()
                                : row.getVisibleToUsers(),
                        patch.hasScenarioLabel() ? patch.scenarioLabel() : row.getScenarioLabel(),
                        patch.hasScenarioDescription()
                                ? patch.scenarioDescription()
                                : row.getScenarioDescription(),
                        patch.hasSupportsVision()
                                ? patch.supportsVision()
                                : row.getSupportsVision(),
                        true);

        // 活跃引用保护：禁止把默认模型降级为禁用或不支持流式/工具调用；禁止禁用压缩模型
        if (!merged.enabled() || !merged.supportsStream() || !merged.supportsTools()) {
            LlmDefaultModelProfileEntity defaultRow = defaultMapper.selectForUpdate();
            if (defaultRow != null && profileId.equals(defaultRow.getProfileId())) {
                throw new DomainException(HttpStatus.CONFLICT, "model_profile_in_use_as_default");
            }
        }
        if (!merged.enabled()) {
            LlmCurrentCompressionPolicyEntity currentPolicy = currentPolicyMapper.selectForUpdate();
            if (currentPolicy != null) {
                LlmCompressionPolicyVersionEntity pv =
                        policyVersionMapper.selectById(currentPolicy.getPolicyVersionId());
                if (pv != null && profileId.equals(pv.getCompressionModelProfileId())) {
                    throw new DomainException(
                            HttpStatus.CONFLICT, "model_profile_in_use_by_compression_policy");
                }
            }
        }

        // 密钥保留边界：未传 api_key 或传 null 时绝不改动原密文；仅传入非 null 时校验并重加密
        if (patch.hasApiKey() && patch.apiKey() != null) {
            LlmModels.validateApiKey(patch.apiKey());
            if (secretCipher == null) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "llm_secret_key_missing");
            }
            try {
                SecretCipher.SealedSecrets sealed =
                        secretCipher.seal(
                                row.getId(),
                                SecretPurpose.LLM_API_KEY,
                                Map.of("api_key", patch.apiKey()));
                row.setApiKeyCiphertext(sealed.ciphertext());
                row.setApiKeyNonce(sealed.nonce());
                row.setApiKeyKeyVersion(sealed.keyVersion());
            } catch (SecretCipherException e) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_credential_invalid");
            }
        }

        row.setName(merged.name());
        row.setBaseUrl(merged.baseUrl());
        row.setModel(merged.model());
        row.setContextWindowTokens(merged.contextWindowTokens());
        row.setTokenizerEncoding(merged.tokenizerEncoding());
        row.setSupportsStream(merged.supportsStream());
        row.setSupportsTools(merged.supportsTools());
        row.setSupportsParallelToolCalls(merged.supportsParallelToolCalls());
        row.setMaxOutputTokens(merged.maxOutputTokens());
        row.setRequestTimeoutSeconds(merged.requestTimeoutSeconds());
        row.setExecutionTimeoutSeconds(merged.executionTimeoutSeconds());
        row.setMaxConcurrency(merged.maxConcurrency());
        row.setTemperature(merged.temperature());
        row.setEnabled(merged.enabled());
        row.setVisibleToUsers(merged.visibleToUsers());
        row.setScenarioLabel(merged.scenarioLabel());
        row.setScenarioDescription(merged.scenarioDescription());
        row.setSupportsVision(merged.supportsVision());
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
        guardAgainstActiveReferences(profileId, true);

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
                || unwrapRuntime(row) == null) {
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
        return CompressionPolicyResponse.fromEntity(row);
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
        CompressionPolicyRequest req = rawRequest.withDefaults();
        LlmModels.validateCompressionPolicy(req);

        LlmModelProfileVersionEntity profile =
                profileMapper.selectEnabledByIdForShare(req.compressionModelProfileId());
        if (profile == null || unwrapRuntime(profile) == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "llm_model_profile_not_found");
        }

        LlmCompressionPolicyVersionEntity version = new LlmCompressionPolicyVersionEntity();
        version.setId(Ids.newId("cmpol"));
        version.setCompressionModelProfileId(profile.getId());
        version.setTriggerTokens(req.triggerTokens());
        version.setTriggerRatio(req.triggerRatio());
        version.setRecentRatio(req.recentRatio());
        version.setRecentTokenCap(req.recentTokenCap());
        version.setSummaryRatio(req.summaryRatio());
        version.setSummaryTokenCap(req.summaryTokenCap());
        version.setCreatedAt(clock.instant());
        policyVersionMapper.insert(version);

        currentPolicyMapper.upsertCurrent(version.getId());
        return CompressionPolicyResponse.fromEntity(version);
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
        RuntimeModelProfile runtime = unwrapRuntime(row);
        if (runtime == null) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_credential_invalid");
        }
        return runtime;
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
        if (row == null
                || row.getDeletedAt() != null
                || !Boolean.TRUE.equals(row.getEnabled())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "llm_model_profile_not_found");
        }
        if (requireStreamAndTools
                && (!Boolean.TRUE.equals(row.getSupportsStream())
                        || !Boolean.TRUE.equals(row.getSupportsTools()))) {
            throw new DomainException(HttpStatus.NOT_FOUND, "llm_model_profile_not_found");
        }
        return row;
    }

    private RuntimeModelProfile unwrapRuntime(LlmModelProfileVersionEntity row) {
        if (row == null
                || row.getDeletedAt() != null
                || !Boolean.TRUE.equals(row.getEnabled())
                || secretCipher == null) {
            return null;
        }
        try {
            Map<String, String> secrets =
                    secretCipher.open(
                            row.getId(),
                            SecretPurpose.LLM_API_KEY,
                            row.getApiKeyCiphertext(),
                            row.getApiKeyNonce(),
                            row.getApiKeyKeyVersion() != null ? row.getApiKeyKeyVersion() : 1);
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

    private void guardAgainstActiveReferences(String profileId, boolean checkSubagents) {
        LlmDefaultModelProfileEntity defaultRow = defaultMapper.selectForUpdate();
        if (defaultRow != null && profileId.equals(defaultRow.getProfileId())) {
            throw new DomainException(HttpStatus.CONFLICT, "model_profile_in_use_as_default");
        }
        LlmCurrentCompressionPolicyEntity currentPolicy = currentPolicyMapper.selectForUpdate();
        if (currentPolicy != null) {
            LlmCompressionPolicyVersionEntity pv =
                    policyVersionMapper.selectById(currentPolicy.getPolicyVersionId());
            if (pv != null && profileId.equals(pv.getCompressionModelProfileId())) {
                throw new DomainException(
                        HttpStatus.CONFLICT, "model_profile_in_use_by_compression_policy");
            }
        }
        if (checkSubagents) {
            long subagentRefs = profileMapper.countActiveSubagentsByModelProfileId(profileId);
            if (subagentRefs > 0) {
                throw new DomainException(HttpStatus.CONFLICT, "model_profile_in_use_by_subagent");
            }
        }
    }

    private void requireSuperAdmin(AuthContext actor) {
        if (actor == null || actor.user() == null || actor.user().role() != UserRole.SUPER_ADMIN) {
            throw new DomainException(HttpStatus.FORBIDDEN, "llm_model_profile_forbidden");
        }
        Instant now = clock.instant();
        AuthSessionEntity session =
                authSessionMapper.selectOne(
                        new LambdaQueryWrapper<AuthSessionEntity>()
                                .eq(AuthSessionEntity::getId, actor.sessionId())
                                .eq(AuthSessionEntity::getUserId, actor.user().id())
                                .isNull(AuthSessionEntity::getRevokedTime)
                                .gt(AuthSessionEntity::getExpiresAt, now));
        if (session == null) {
            throw new DomainException(HttpStatus.FORBIDDEN, "llm_model_profile_forbidden");
        }
        UserEntity user =
                userMapper.selectOne(
                        new LambdaQueryWrapper<UserEntity>()
                                .eq(UserEntity::getId, actor.user().id())
                                .eq(UserEntity::getStatus, "active")
                                .isNull(UserEntity::getDeletedAt));
        if (user == null || !UserRole.SUPER_ADMIN.value().equals(user.getRole())) {
            throw new DomainException(HttpStatus.FORBIDDEN, "llm_model_profile_forbidden");
        }
    }

    private static void validateProfileId(String profileId) {
        if (profileId == null || profileId.isBlank() || profileId.length() > 64) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
        }
    }
}
