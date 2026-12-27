package com.athena.llm.service;

import com.athena.auth.service.SuperAdminSessionVerifier;
import com.athena.common.Ids;
import com.athena.config.properties.LlmProperties;
import com.athena.config.properties.McpProperties;
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;
import com.athena.llm.entity.LlmCurrentCompressionPolicyEntity;
import com.athena.llm.entity.LlmDefaultModelProfileEntity;
import com.athena.llm.entity.LlmModelProfileVersionEntity;
import com.athena.llm.entity.LlmProviderEntity;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.enums.LlmSyncSource;
import com.athena.llm.enums.LlmSyncStatus;
import com.athena.llm.mapper.LlmCompressionPolicyVersionMapper;
import com.athena.llm.mapper.LlmCurrentCompressionPolicyMapper;
import com.athena.llm.mapper.LlmDefaultModelProfileMapper;
import com.athena.llm.mapper.LlmModelProfileVersionMapper;
import com.athena.llm.mapper.LlmProviderMapper;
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
import com.athena.llm.provider.LlmProviderDriver;
import com.athena.llm.provider.LlmProviderDriverRegistry;
import com.athena.security.crypto.SecretCipher;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ModelProfileService {

    private static final String PROFILE_ID_PREFIX = "llmprof";
    private static final String COMPRESSION_POLICY_ID_PREFIX = "cmpol";
    private static final int MAX_PROFILE_ID_LENGTH = 64;
    private static final int INITIAL_VERSION = 1;

    private final LlmModelProfileVersionMapper profileMapper;
    private final LlmProviderMapper providerMapper;
    private final LlmProviderDriverRegistry driverRegistry;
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
            LlmProviderMapper providerMapper,
            LlmProviderDriverRegistry driverRegistry,
            LlmDefaultModelProfileMapper defaultMapper,
            LlmCompressionPolicyVersionMapper policyVersionMapper,
            LlmCurrentCompressionPolicyMapper currentPolicyMapper,
            SuperAdminSessionVerifier sessionVerifier,
            McpProperties mcpProperties,
            LlmProperties llmProperties,
            Clock clock) {
        this(
                profileMapper,
                providerMapper,
                driverRegistry,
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
            LlmProviderMapper providerMapper,
            LlmProviderDriverRegistry driverRegistry,
            LlmDefaultModelProfileMapper defaultMapper,
            LlmCompressionPolicyVersionMapper policyVersionMapper,
            LlmCurrentCompressionPolicyMapper currentPolicyMapper,
            SuperAdminSessionVerifier sessionVerifier,
            SecretCipher secretCipher,
            LlmProperties llmProperties,
            Clock clock) {
        this.profileMapper = profileMapper;
        this.providerMapper = providerMapper;
        this.driverRegistry = driverRegistry;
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

    public ModelProfileListResponse listWithDefault(
            AuthContext actor, String providerId, Boolean enabled) {
        requireSuperAdmin(actor);
        LambdaQueryWrapper<LlmModelProfileVersionEntity> query = new LambdaQueryWrapper<LlmModelProfileVersionEntity>()
                .isNull(LlmModelProfileVersionEntity::getDeletedAt);
        if (providerId != null && !providerId.isBlank()) {
            query.eq(LlmModelProfileVersionEntity::getProviderId, providerId.strip());
        }
        if (enabled != null) {
            query.eq(LlmModelProfileVersionEntity::getEnabled, enabled);
        }
        query.orderByAsc(
                LlmModelProfileVersionEntity::getCreatedAt,
                LlmModelProfileVersionEntity::getId);
        List<LlmModelProfileVersionEntity> rows = profileMapper.selectList(query);
        Map<String, LlmProviderEntity> providersById = loadProvidersMap(rows);
        String defaultId = defaultMapper.selectActiveDefaultProfileId();
        List<ModelProfileResponse> items = rows.stream()
                .map(profile -> ModelProfileResponse.fromEntity(profile, providersById.get(profile.getProviderId())))
                .toList();
        return new ModelProfileListResponse(items, defaultId);
    }

    public UserModelCatalogResponse listUserCatalog() {
        List<LlmModelProfileVersionEntity> rows = profileMapper.selectVisibleUserCatalogModels();
        String rawDefaultId = defaultMapper.selectActiveDefaultProfileId();
        String visibleDefaultId = rawDefaultId != null
                && rows.stream().anyMatch(profile -> rawDefaultId.equals(profile.getId()))
                        ? rawDefaultId
                        : null;
        List<UserModelCatalogItemResponse> items = rows.stream()
                .map(profile -> new UserModelCatalogItemResponse(
                        profile.getId(),
                        profile.getName(),
                        profile.getScenarioLabel(),
                        profile.getScenarioDescription(),
                        profile.getId().equals(visibleDefaultId),
                        Boolean.TRUE.equals(profile.getSupportsVision())))
                .toList();
        return new UserModelCatalogResponse(items, visibleDefaultId);
    }

    @Transactional(rollbackFor = Exception.class)
    public ModelProfileResponse create(AuthContext actor, ModelProfileCreateRequest rawRequest) {
        requireSuperAdmin(actor);
        if (rawRequest == null || rawRequest.providerId() == null || rawRequest.providerId().isBlank()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
        }
        LlmProviderEntity provider = providerMapper.selectActiveById(rawRequest.providerId().strip());
        if (provider == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "llm_provider_not_found");
        }
        LlmProviderDriver driver = driverRegistry.requireByKey(provider.getDriverKey());
        LlmProtocol protocol = resolveCreateProtocol(rawRequest.protocol(), driver);

        ModelProfileCreateRequest request = rawRequest.withDefaults();
        ValidatedProfileFields validated = LlmModels.validateProfileFields(request.toFieldValues(protocol), false);
        String derivedBaseUrl = driver.resolveBaseUrl(provider, validated.protocol());

        Instant now = clock.instant();
        LlmModelProfileVersionEntity row = new LlmModelProfileVersionEntity();
        row.setId(Ids.newId(PROFILE_ID_PREFIX));
        row.setProviderId(provider.getId());
        row.setBaseUrl(derivedBaseUrl);
        applyValidatedFields(row, validated);
        row.setEnabled(true);
        row.setSyncSource(LlmSyncSource.MANUAL);
        row.setSyncStatus(LlmSyncStatus.ACTIVE);
        row.setLastSyncedAt(null);
        row.setDeletedAt(null);
        row.setVersion(INITIAL_VERSION);
        row.setCreatedAt(now);
        row.setUpdatedAt(now);

        runProfileMutation(() -> profileMapper.insert(row));
        return ModelProfileResponse.fromEntity(row, provider);
    }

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
            guardActiveReferences(profileId, ReferenceGuard.forDisable());
        }
        row.setEnabled(enabled);
        row.setVersion(currentVersion(row) + 1);
        row.setUpdatedAt(clock.instant());
        profileMapper.updateById(row);
        LlmProviderEntity provider = providerMapper.selectById(row.getProviderId());
        return ModelProfileResponse.fromEntity(row, provider);
    }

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
        int version = currentVersion(row);
        if (patch.expectedVersion() != null && version != patch.expectedVersion()) {
            throw new DomainException(HttpStatus.CONFLICT, "model_profile_version_conflict");
        }
        LlmProviderEntity provider = providerMapper.selectActiveById(row.getProviderId());
        if (provider == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "llm_provider_not_found");
        }
        LlmProviderDriver driver = driverRegistry.requireByKey(provider.getDriverKey());

        ValidatedProfileFields merged = mergeAndValidatePatch(row, patch, driver);
        guardActiveReferences(profileId, ReferenceGuard.forPatch(merged));

        applyValidatedFields(row, merged);
        row.setBaseUrl(driver.resolveBaseUrl(provider, merged.protocol()));
        row.setVersion(version + 1);
        row.setUpdatedAt(clock.instant());
        runProfileMutation(() -> profileMapper.updateById(row));
        return ModelProfileResponse.fromEntity(row, provider);
    }

    @Transactional(rollbackFor = Exception.class)
    public void delete(AuthContext actor, String profileId) {
        requireSuperAdmin(actor);
        validateProfileId(profileId);
        LlmModelProfileVersionEntity row = profileMapper.selectActiveByIdForUpdate(profileId);
        if (row == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "model_profile_not_found");
        }
        guardActiveReferences(profileId, ReferenceGuard.forDelete());

        // 采用软删除以保留历史 Run 的外键完整性。
        Instant now = clock.instant();
        row.setDeletedAt(now);
        row.setEnabled(false);
        row.setUpdatedAt(now);
        row.setVersion(currentVersion(row) + 1);
        profileMapper.updateById(row);
    }

    @Transactional(rollbackFor = Exception.class)
    public ModelProfileResponse setDefault(AuthContext actor, String profileId) {
        requireSuperAdmin(actor);
        validateProfileId(profileId);
        LlmModelProfileVersionEntity row = profileMapper.selectActiveByIdForUpdate(profileId);
        if (!isProfileActive(row) || !supportsStreamAndTools(row)) {
            throw new DomainException(HttpStatus.NOT_FOUND, "llm_model_profile_not_found");
        }
        LlmProviderEntity provider = requireEnabledProvider(row.getProviderId());
        if (unwrapRuntime(secretCipher, row, provider) == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "llm_model_profile_not_found");
        }
        defaultMapper.upsertDefault(profileId);
        return ModelProfileResponse.fromEntity(row, provider);
    }

    public CompressionPolicyResponse getCompressionPolicy(AuthContext actor) {
        requireSuperAdmin(actor);
        LlmCompressionPolicyVersionEntity row = currentPolicyMapper.selectCurrentPolicyVersion();
        return CompressionPolicyResponse.fromEntity(row, llmProperties);
    }

    public LlmCompressionPolicyVersionEntity getCurrentCompressionPolicyEntity() {
        return currentPolicyMapper.selectCurrentPolicyVersion();
    }

    public LlmCompressionPolicyVersionEntity getCompressionPolicyEntity(String policyId) {
        if (policyId == null || policyId.isBlank()) {
            return null;
        }
        return policyVersionMapper.selectById(policyId);
    }

    @Transactional(rollbackFor = Exception.class)
    public CompressionPolicyResponse setCompressionPolicy(
            AuthContext actor, CompressionPolicyRequest rawRequest) {
        requireSuperAdmin(actor);
        if (rawRequest == null) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "llm_compression_policy_invalid");
        }
        CompressionPolicyRequest request = rawRequest.withDefaults(llmProperties);
        LlmModels.validateCompressionPolicy(request);

        LlmModelProfileVersionEntity profile = profileMapper
                .selectEnabledByIdForShare(request.compressionModelProfileId());
        if (profile == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "llm_model_profile_not_found");
        }
        LlmProviderEntity provider = requireEnabledProvider(profile.getProviderId());
        if (unwrapRuntime(secretCipher, profile, provider) == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "llm_model_profile_not_found");
        }

        LlmCompressionPolicyVersionEntity version = new LlmCompressionPolicyVersionEntity();
        version.setId(Ids.newId(COMPRESSION_POLICY_ID_PREFIX));
        version.setCompressionModelProfileId(profile.getId());
        version.setTriggerTokens(request.triggerTokens());
        version.setTriggerRatio(request.triggerRatio());
        version.setTargetRatio(request.targetRatio());
        version.setRecentRatio(request.recentRatio());
        version.setRecentTokenCap(request.recentTokenCap());
        version.setSummaryRatio(request.summaryRatio());
        version.setSummaryTokenCap(request.summaryTokenCap());
        version.setCreatedAt(clock.instant());
        policyVersionMapper.insert(version);

        currentPolicyMapper.upsertCurrent(version.getId());
        return CompressionPolicyResponse.fromEntity(version, llmProperties);
    }

    public ModelSnapshot buildModelSnapshot(String profileId) {
        ActiveProfileWithProvider resolved = resolveActiveProfileWithProvider(profileId, true);
        return ModelSnapshot.fromEntity(resolved.profile(), resolved.provider());
    }

    public RuntimeModelProfile resolveRuntimeCredentials(String profileId) {
        ActiveProfileWithProvider resolved = resolveActiveProfileWithProvider(profileId, false);
        RuntimeModelProfile runtime = unwrapRuntime(secretCipher, resolved.profile(), resolved.provider());
        if (runtime == null) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_credential_invalid");
        }
        return runtime;
    }

    private ActiveProfileWithProvider resolveActiveProfileWithProvider(
            String profileId, boolean requireStreamAndTools) {
        String targetId = profileId;
        if (targetId == null || targetId.isBlank()) {
            targetId = defaultMapper.selectActiveDefaultProfileId();
            if (targetId == null || targetId.isBlank()) {
                throw new DomainException(HttpStatus.NOT_FOUND, "llm_model_profile_not_found");
            }
        }
        LlmModelProfileVersionEntity row = profileMapper.selectById(targetId);
        if (!isProfileActive(row)) {
            throw new DomainException(HttpStatus.NOT_FOUND, "llm_model_profile_not_found");
        }
        if (requireStreamAndTools && !supportsStreamAndTools(row)) {
            throw new DomainException(HttpStatus.NOT_FOUND, "llm_model_profile_not_found");
        }
        LlmProviderEntity provider = requireEnabledProvider(row.getProviderId());
        return new ActiveProfileWithProvider(row, provider);
    }

    private LlmProviderEntity requireEnabledProvider(String providerId) {
        LlmProviderEntity provider = providerMapper.selectActiveById(providerId);
        if (!isProviderActive(provider)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_provider_disabled");
        }
        return provider;
    }

    private Map<String, LlmProviderEntity> loadProvidersMap(
            List<LlmModelProfileVersionEntity> rows) {
        Set<String> providerIds = rows.stream()
                .map(LlmModelProfileVersionEntity::getProviderId)
                .filter(id -> id != null && !id.isBlank())
                .collect(Collectors.toSet());
        if (providerIds.isEmpty()) {
            return Map.of();
        }
        Map<String, LlmProviderEntity> map = new HashMap<>();
        for (LlmProviderEntity provider : providerMapper.selectBatchIds(providerIds)) {
            if (provider != null) {
                map.put(provider.getId(), provider);
            }
        }
        return map;
    }

    private void guardActiveReferences(String profileId, ReferenceGuard guard) {
        if (guard.checkDefault()) {
            LlmDefaultModelProfileEntity defaultRow = defaultMapper.selectForUpdate();
            if (defaultRow != null && profileId.equals(defaultRow.getModelProfileId())) {
                throw new DomainException(HttpStatus.CONFLICT, "model_profile_in_use_as_default");
            }
        }
        if (guard.checkCompression()) {
            guardCompressionPolicyReference(profileId);
        }
        if (guard.checkSubagents() && profileMapper.countActiveSubagentsByModelProfileId(profileId) > 0) {
            throw new DomainException(HttpStatus.CONFLICT, "model_profile_in_use_by_subagent");
        }
    }

    private void guardCompressionPolicyReference(String profileId) {
        LlmCurrentCompressionPolicyEntity currentPolicy = currentPolicyMapper.selectForUpdate();
        if (currentPolicy == null) {
            return;
        }
        LlmCompressionPolicyVersionEntity policyVersion = policyVersionMapper
                .selectById(currentPolicy.getPolicyVersionId());
        if (policyVersion != null && profileId.equals(policyVersion.getCompressionModelProfileId())) {
            throw new DomainException(
                    HttpStatus.CONFLICT, "model_profile_in_use_by_compression_policy");
        }
    }

    private static void runProfileMutation(Runnable mutation) {
        try {
            mutation.run();
        } catch (DataIntegrityViolationException exception) {
            throw new DomainException(HttpStatus.CONFLICT, "model_profile_model_conflict");
        }
    }

    private void requireSuperAdmin(AuthContext actor) {
        sessionVerifier.requireSuperAdmin(actor, "llm_model_profile_forbidden");
    }

    private static LlmProtocol resolveCreateProtocol(String rawProtocol, LlmProviderDriver driver) {
        LlmProtocol protocol = rawProtocol == null
                ? driver.defaultProtocol()
                : LlmModels.parseProtocolStrict(rawProtocol);
        if (!driver.supportedProtocols().contains(protocol)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_protocol_invalid");
        }
        return protocol;
    }

    private static void validateProfileId(String profileId) {
        if (profileId == null || profileId.isBlank() || profileId.length() > MAX_PROFILE_ID_LENGTH) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_profile_invalid");
        }
    }

    private static int currentVersion(LlmModelProfileVersionEntity profile) {
        return profile.getVersion() != null ? profile.getVersion() : INITIAL_VERSION;
    }

    private static boolean isProfileActive(LlmModelProfileVersionEntity profile) {
        return profile != null
                && profile.getDeletedAt() == null
                && Boolean.TRUE.equals(profile.getEnabled());
    }

    private static boolean supportsStreamAndTools(LlmModelProfileVersionEntity profile) {
        return Boolean.TRUE.equals(profile.getSupportsStream())
                && Boolean.TRUE.equals(profile.getSupportsTools());
    }

    private static boolean isProviderActive(LlmProviderEntity provider) {
        return provider != null
                && provider.getDeletedAt() == null
                && Boolean.TRUE.equals(provider.getEnabled());
    }

    static ValidatedProfileFields mergeAndValidatePatch(
            LlmModelProfileVersionEntity row,
            ModelProfileUpdatePatch patch,
            LlmProviderDriver driver) {
        LlmProtocol resolvedProtocol = patch.has("protocol")
                ? LlmModels.parseProtocolStrict(patch.protocol())
                : row.getProtocol();
        if (driver != null && !driver.supportedProtocols().contains(resolvedProtocol)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_protocol_invalid");
        }
        ProfileFieldValues merged = new ProfileFieldValues(
                pick(patch.has("name"), patch.name(), row.getName()),
                resolvedProtocol,
                pick(patch.has("model"), patch.model(), row.getModel()),
                pick(
                        patch.has("context_window_tokens"),
                        patch.contextWindowTokens(),
                        row.getContextWindowTokens()),
                pick(
                        patch.has("tokenizer_encoding"),
                        patch.tokenizerEncoding(),
                        row.getTokenizerEncoding()),
                pick(patch.has("supports_stream"), patch.supportsStream(), row.getSupportsStream()),
                pick(patch.has("supports_tools"), patch.supportsTools(), row.getSupportsTools()),
                pick(
                        patch.has("supports_parallel_tool_calls"),
                        patch.supportsParallelToolCalls(),
                        row.getSupportsParallelToolCalls()),
                pick(
                        patch.has("max_output_tokens"),
                        patch.maxOutputTokens(),
                        row.getMaxOutputTokens()),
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
                pick(
                        patch.has("visible_to_users"),
                        patch.visibleToUsers(),
                        row.getVisibleToUsers()),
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
        row.setProtocol(fields.protocol());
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

    static RuntimeModelProfile unwrapRuntime(
            SecretCipher secretCipher,
            LlmModelProfileVersionEntity row,
            LlmProviderEntity provider) {
        if (!isProfileActive(row) || !isProviderActive(provider) || secretCipher == null) {
            return null;
        }
        String apiKey = LlmProviderService.openProviderApiKey(secretCipher, provider);
        if (apiKey == null) {
            return null;
        }
        return new RuntimeModelProfile(
                row.getId(),
                provider.getId(),
                provider.getDriverKey(),
                row.getProtocol(),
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
                currentVersion(row));
    }

    private static <T> T pick(boolean hasValue, T patchValue, T existingValue) {
        return hasValue ? patchValue : existingValue;
    }

    private record ReferenceGuard(
            boolean checkDefault, boolean checkCompression, boolean checkSubagents) {

        static ReferenceGuard forDisable() {
            return new ReferenceGuard(true, true, false);
        }

        static ReferenceGuard forDelete() {
            return new ReferenceGuard(true, true, true);
        }

        static ReferenceGuard forPatch(ValidatedProfileFields merged) {
            boolean breaksDefault = !merged.enabled()
                    || !merged.supportsStream()
                    || !merged.supportsTools();
            return new ReferenceGuard(breaksDefault, !merged.enabled(), false);
        }
    }

    private record ActiveProfileWithProvider(
            LlmModelProfileVersionEntity profile, LlmProviderEntity provider) {
    }
}