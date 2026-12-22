package com.athena.llm.service;

import com.athena.auth.service.SuperAdminSessionVerifier;
import com.athena.common.Ids;
import com.athena.common.SecretCipherException;
import com.athena.common.enums.SecretPurpose;
import com.athena.config.properties.McpProperties;
import com.athena.llm.entity.LlmModelProfileVersionEntity;
import com.athena.llm.entity.LlmProviderEntity;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.enums.LlmProviderSyncStatus;
import com.athena.llm.enums.LlmSyncSource;
import com.athena.llm.enums.LlmSyncStatus;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.mapper.LlmModelProfileVersionMapper;
import com.athena.llm.mapper.LlmProviderMapper;
import com.athena.llm.model.LlmModels;
import com.athena.llm.model.LlmModels.LlmProviderCreateRequest;
import com.athena.llm.model.LlmModels.LlmProviderCreateResponse;
import com.athena.llm.model.LlmModels.LlmProviderDriverListResponse;
import com.athena.llm.model.LlmModels.LlmProviderDriverResponse;
import com.athena.llm.model.LlmModels.LlmProviderListResponse;
import com.athena.llm.model.LlmModels.LlmProviderResponse;
import com.athena.llm.model.LlmModels.LlmProviderSyncSummary;
import com.athena.llm.model.LlmModels.LlmProviderUpdatePatch;
import com.athena.llm.model.LlmModels.RemoteModelCatalogItem;
import com.athena.llm.model.LlmModels.RemoteModelCatalogResponse;
import com.athena.llm.provider.LlmProviderDriver;
import com.athena.llm.provider.LlmProviderDriverRegistry;
import com.athena.security.crypto.SecretCipher;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * LLM 供应商实例管理、密钥加密与远端模型目录增量同步服务。
 */
@Service
public class LlmProviderService {

    private static final int DEFAULT_SYNC_CONTEXT_WINDOW = 128_000;
    private static final int DEFAULT_SYNC_MAX_OUTPUT = 8_192;
    private static final int DEFAULT_SYNC_REQUEST_TIMEOUT_SEC = 120;
    private static final int DEFAULT_SYNC_EXECUTION_TIMEOUT_SEC = 300;
    private static final int DEFAULT_SYNC_MAX_CONCURRENCY = 4;
    private static final int MAX_SYNC_ERROR_LENGTH = 255;

    private final LlmProviderMapper providerMapper;
    private final LlmModelProfileVersionMapper profileMapper;
    private final LlmProviderDriverRegistry driverRegistry;
    private final SuperAdminSessionVerifier sessionVerifier;
    private final SecretCipher secretCipher;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    @Autowired
    public LlmProviderService(
            LlmProviderMapper providerMapper,
            LlmModelProfileVersionMapper profileMapper,
            LlmProviderDriverRegistry driverRegistry,
            SuperAdminSessionVerifier sessionVerifier,
            McpProperties mcpProperties,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this(
                providerMapper,
                profileMapper,
                driverRegistry,
                sessionVerifier,
                SecretCipher.initCipher(mcpProperties),
                transactionManager != null ? new TransactionTemplate(transactionManager) : null,
                clock);
    }

    LlmProviderService(
            LlmProviderMapper providerMapper,
            LlmModelProfileVersionMapper profileMapper,
            LlmProviderDriverRegistry driverRegistry,
            SuperAdminSessionVerifier sessionVerifier,
            SecretCipher secretCipher,
            TransactionTemplate transactionTemplate,
            Clock clock) {
        this.providerMapper = providerMapper;
        this.profileMapper = profileMapper;
        this.driverRegistry = driverRegistry;
        this.sessionVerifier = sessionVerifier;
        this.secretCipher = secretCipher;
        this.transactionTemplate = transactionTemplate;
        this.clock = clock;
    }

    public LlmProviderDriverListResponse listDrivers(AuthContext actor) {
        requireSuperAdmin(actor);
        List<LlmProviderDriverResponse> items = driverRegistry.listAll().stream()
                .map(LlmProviderService::toDriverResponse)
                .toList();
        return new LlmProviderDriverListResponse(items);
    }

    @SuppressWarnings("null")
    public LlmProviderListResponse listProviders(AuthContext actor) {
        requireSuperAdmin(actor);
        List<LlmProviderEntity> rows = providerMapper.selectList(
                new LambdaQueryWrapper<LlmProviderEntity>()
                        .isNull(LlmProviderEntity::getDeletedAt)
                        .orderByAsc(LlmProviderEntity::getCreatedAt, LlmProviderEntity::getId));
        List<LlmProviderResponse> items = rows.stream()
                .map(this::toProviderResponse)
                .toList();
        return new LlmProviderListResponse(items);
    }

    /**
     * 注册供应商：短事务写库 -> 事务外拉取远端目录（可选） -> 独立短事务 FOR UPDATE 增量入库。
     */
    public LlmProviderCreateResponse createProvider(
            AuthContext actor, LlmProviderCreateRequest req) {
        requireSuperAdmin(actor);
        if (req == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_provider_invalid");
        }
        String name = LlmModels.validateAndNormalizeProviderName(req.name());
        LlmProviderDriver driver = driverRegistry.requireByKey(req.driverKey());
        String baseUrl = normalizeOptionalUrl(req.baseUrl());
        String catalogBaseUrl = normalizeOptionalUrl(req.catalogBaseUrl());
        driver.validateProviderUrls(baseUrl, catalogBaseUrl);

        String providerId = Ids.newId("llmprov");
        SecretCipher.SealedSecrets sealed = sealProviderApiKey(secretCipher, providerId, req.apiKey());

        LlmProviderEntity created = inTransaction(() -> {
            ensureProviderNameAvailable(name, null);
            Instant now = clock.instant();
            LlmProviderEntity entity = new LlmProviderEntity();
            entity.setId(providerId);
            entity.setName(name);
            entity.setDriverKey(driver.key());
            entity.setBaseUrl(baseUrl);
            entity.setCatalogBaseUrl(catalogBaseUrl);
            entity.setApiKeyCiphertext(sealed.ciphertext());
            entity.setApiKeyNonce(sealed.nonce());
            entity.setApiKeyEncryptionKeyVersion(sealed.keyVersion());
            entity.setEnabled(true);
            entity.setVersion(1);
            entity.setCreatedAt(now);
            entity.setUpdatedAt(now);
            insertProviderOrThrowConflict(entity);
            return entity;
        });

        LlmProviderSyncSummary syncSummary = null;
        if (req.shouldAutoSyncModels()) {
            syncSummary = syncProviderOutsideTransaction(created, driver, req.apiKey(), false);
        }
        LlmProviderEntity latest = providerMapper.selectActiveById(providerId);
        return new LlmProviderCreateResponse(
                toProviderResponse(latest != null ? latest : created), syncSummary);
    }

    /**
     * 局部更新供应商（支持乐观锁、留空保留原密钥、修改 base_url 级联更新下属模型端点）。
     */
    public LlmProviderResponse updateProvider(
            AuthContext actor, String providerId, LlmProviderUpdatePatch patch) {
        requireSuperAdmin(actor);
        validateProviderId(providerId);
        if (patch == null || !patch.hasUpdates()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_provider_invalid");
        }
        return inTransaction(() -> {
            LlmProviderEntity row = requireActiveProviderForUpdate(providerId);
            int currentVersion = row.getVersion() != null ? row.getVersion() : 1;
            if (patch.expectedVersion() != null && currentVersion != patch.expectedVersion()) {
                throw new DomainException(HttpStatus.CONFLICT, "llm_provider_version_conflict");
            }
            LlmProviderDriver driver = driverRegistry.requireByKey(row.getDriverKey());
            String newName = patch.has("name")
                    ? LlmModels.validateAndNormalizeProviderName(patch.name())
                    : row.getName();
            String oldBaseUrl = row.getBaseUrl();
            String newBaseUrl = patch.has("base_url")
                    ? normalizeOptionalUrl(patch.baseUrl())
                    : oldBaseUrl;
            String newCatalogBaseUrl = patch.has("catalog_base_url")
                    ? normalizeOptionalUrl(patch.catalogBaseUrl())
                    : row.getCatalogBaseUrl();
            driver.validateProviderUrls(newBaseUrl, newCatalogBaseUrl);

            if (!Objects.equals(row.getName(), newName)) {
                ensureProviderNameAvailable(newName, providerId);
            }
            if (patch.has("api_key") && patch.apiKey() != null && !patch.apiKey().isBlank()) {
                SecretCipher.SealedSecrets sealed =
                        sealProviderApiKey(secretCipher, providerId, patch.apiKey());
                row.setApiKeyCiphertext(sealed.ciphertext());
                row.setApiKeyNonce(sealed.nonce());
                row.setApiKeyEncryptionKeyVersion(sealed.keyVersion());
            }

            Instant now = clock.instant();
            row.setName(newName);
            row.setBaseUrl(newBaseUrl);
            row.setCatalogBaseUrl(newCatalogBaseUrl);
            row.setVersion(currentVersion + 1);
            row.setUpdatedAt(now);
            updateProviderOrThrowConflict(row);

            if (!Objects.equals(oldBaseUrl, newBaseUrl)) {
                cascadeUpdateModelBaseUrls(row, driver, now);
            }
            return toProviderResponse(row);
        });
    }

    public LlmProviderResponse setProviderEnabled(
            AuthContext actor, String providerId, Boolean enabled) {
        requireSuperAdmin(actor);
        validateProviderId(providerId);
        if (enabled == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_provider_invalid");
        }
        return inTransaction(() -> {
            LlmProviderEntity row = requireActiveProviderForUpdate(providerId);
            if (!enabled) {
                guardProviderDisableOrDelete(providerId, false);
            }
            row.setEnabled(enabled);
            row.setVersion((row.getVersion() != null ? row.getVersion() : 1) + 1);
            row.setUpdatedAt(clock.instant());
            providerMapper.updateById(row);
            return toProviderResponse(row);
        });
    }

    public void deleteProvider(AuthContext actor, String providerId) {
        requireSuperAdmin(actor);
        validateProviderId(providerId);
        inTransaction(() -> {
            LlmProviderEntity row = requireActiveProviderForUpdate(providerId);
            guardProviderDisableOrDelete(providerId, true);
            Instant now = clock.instant();
            profileMapper.softDeleteActiveByProviderId(providerId, now);
            row.setDeletedAt(now);
            row.setEnabled(false);
            row.setVersion((row.getVersion() != null ? row.getVersion() : 1) + 1);
            row.setUpdatedAt(now);
            providerMapper.updateById(row);
            return null;
        });
    }

    /**
     * 手动触发远端模型同步（事务外 HTTP 拉取 + FOR UPDATE 短事务增量 Upsert）。
     */
    public LlmProviderSyncSummary syncProviderModels(AuthContext actor, String providerId) {
        requireSuperAdmin(actor);
        validateProviderId(providerId);
        LlmProviderEntity provider = providerMapper.selectActiveById(providerId);
        if (provider == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "llm_provider_not_found");
        }
        LlmProviderDriver driver = driverRegistry.requireByKey(provider.getDriverKey());
        String apiKey = openProviderApiKey(secretCipher, provider);
        if (apiKey == null) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_credential_invalid");
        }
        return syncProviderOutsideTransaction(provider, driver, apiKey, true);
    }

    private LlmProviderSyncSummary syncProviderOutsideTransaction(
            LlmProviderEntity providerSnapshot,
            LlmProviderDriver driver,
            String apiKey,
            boolean rethrowOnFetchError) {
        RemoteModelCatalogResponse catalog;
        try {
            catalog = driver.discoverModels(providerSnapshot, apiKey);
        } catch (DomainException ex) {
            String errorCode = truncateText(ex.getCode(), MAX_SYNC_ERROR_LENGTH);
            recordSyncFailure(providerSnapshot.getId(), errorCode);
            if (rethrowOnFetchError) {
                throw ex;
            }
            return new LlmProviderSyncSummary(
                    0, 0, 0, 0, LlmProviderSyncStatus.FAILED, errorCode);
        } catch (RuntimeException ex) {
            String errorCode = "llm_provider_catalog_unavailable";
            recordSyncFailure(providerSnapshot.getId(), errorCode);
            if (rethrowOnFetchError) {
                throw new DomainException(HttpStatus.BAD_GATEWAY, errorCode);
            }
            return new LlmProviderSyncSummary(
                    0, 0, 0, 0, LlmProviderSyncStatus.FAILED, errorCode);
        }

        List<RemoteModelCatalogItem> items = catalog != null ? catalog.items() : List.of();
        return inTransaction(() -> applySyncUpsert(providerSnapshot.getId(), driver, items));
    }

    private LlmProviderSyncSummary applySyncUpsert(
            String providerId,
            LlmProviderDriver driver,
            List<RemoteModelCatalogItem> remoteItems) {
        LlmProviderEntity lockedProvider = requireActiveProviderForUpdate(providerId);
        List<LlmModelProfileVersionEntity> existingModels =
                profileMapper.selectActiveByProviderIdForUpdate(providerId);
        Map<String, LlmModelProfileVersionEntity> existingByModel = new HashMap<>();
        for (LlmModelProfileVersionEntity model : existingModels) {
            existingByModel.put(model.getModel(), model);
        }

        Instant now = clock.instant();
        int added = 0;
        int updated = 0;
        Set<String> seenRemoteIds = new LinkedHashSet<>();

        for (RemoteModelCatalogItem item : remoteItems) {
            if (item == null || item.id() == null || item.id().isBlank()) {
                continue;
            }
            String modelId = item.id().strip();
            if (modelId.length() > 200 || !seenRemoteIds.add(modelId)) {
                continue;
            }
            LlmModelProfileVersionEntity existing = existingByModel.get(modelId);
            if (existing != null) {
                existing.setSyncStatus(LlmSyncStatus.ACTIVE);
                existing.setLastSyncedAt(now);
                existing.setUpdatedAt(now);
                profileMapper.updateById(existing);
                updated++;
            } else {
                LlmModelProfileVersionEntity created =
                        buildSyncedModelEntity(lockedProvider, driver, item, modelId, now);
                profileMapper.insert(created);
                added++;
            }
        }

        int missing = markMissingModels(existingModels, seenRemoteIds, now);
        lockedProvider.setLastSyncedAt(now);
        lockedProvider.setLastSyncStatus(LlmProviderSyncStatus.SUCCESS);
        lockedProvider.setLastSyncError(null);
        lockedProvider.setUpdatedAt(now);
        providerMapper.updateById(lockedProvider);

        return new LlmProviderSyncSummary(
                seenRemoteIds.size(),
                added,
                updated,
                missing,
                LlmProviderSyncStatus.SUCCESS,
                null);
    }

    private LlmModelProfileVersionEntity buildSyncedModelEntity(
            LlmProviderEntity provider,
            LlmProviderDriver driver,
            RemoteModelCatalogItem item,
            String modelId,
            Instant now) {
        LlmProtocol protocol = item.recommendedProtocol() != null
                && driver.supportedProtocols().contains(item.recommendedProtocol())
                ? item.recommendedProtocol()
                : driver.defaultProtocol();
        String baseUrl = driver.resolveBaseUrl(provider, protocol);
        int contextWindow = clampContextWindow(item.contextWindowTokens());
        int maxOutput = clampMaxOutput(item.maxOutputTokens(), contextWindow);
        String rawName = item.displayName() != null && !item.displayName().isBlank()
                ? item.displayName().strip()
                : modelId;

        LlmModelProfileVersionEntity entity = new LlmModelProfileVersionEntity();
        entity.setId(Ids.newId("llmprof"));
        entity.setProviderId(provider.getId());
        entity.setName(truncateText(rawName, LlmModels.MAX_PROVIDER_NAME_LENGTH));
        entity.setProtocol(protocol);
        entity.setBaseUrl(baseUrl);
        entity.setModel(modelId);
        entity.setContextWindowTokens(contextWindow);
        entity.setTokenizerEncoding(TokenizerEncoding.O200K_BASE);
        entity.setSupportsStream(true);
        entity.setSupportsTools(item.supportsTools() != null ? item.supportsTools() : true);
        entity.setSupportsParallelToolCalls(false);
        entity.setMaxOutputTokens(maxOutput);
        entity.setRequestTimeoutSeconds(DEFAULT_SYNC_REQUEST_TIMEOUT_SEC);
        entity.setExecutionTimeoutSeconds(DEFAULT_SYNC_EXECUTION_TIMEOUT_SEC);
        entity.setMaxConcurrency(DEFAULT_SYNC_MAX_CONCURRENCY);
        entity.setMaxRpm(null);
        entity.setTemperature(null);
        entity.setEnabled(false);
        entity.setVisibleToUsers(false);
        entity.setScenarioLabel(null);
        entity.setScenarioDescription(null);
        entity.setSupportsVision(Boolean.TRUE.equals(item.supportsVision()));
        entity.setSyncSource(LlmSyncSource.SYNCED);
        entity.setSyncStatus(LlmSyncStatus.ACTIVE);
        entity.setLastSyncedAt(now);
        entity.setDeletedAt(null);
        entity.setVersion(1);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        return entity;
    }

    private int markMissingModels(
            List<LlmModelProfileVersionEntity> existingModels,
            Set<String> seenRemoteIds,
            Instant now) {
        int missing = 0;
        for (LlmModelProfileVersionEntity existing : existingModels) {
            if (existing.getSyncSource() == LlmSyncSource.SYNCED
                    && !seenRemoteIds.contains(existing.getModel())) {
                if (existing.getSyncStatus() != LlmSyncStatus.MISSING_UPSTREAM) {
                    existing.setSyncStatus(LlmSyncStatus.MISSING_UPSTREAM);
                    existing.setUpdatedAt(now);
                    profileMapper.updateById(existing);
                }
                missing++;
            }
        }
        return missing;
    }

    private void recordSyncFailure(String providerId, String errorCode) {
        inTransaction(() -> {
            LlmProviderEntity locked = providerMapper.selectActiveByIdForUpdate(providerId);
            if (locked == null) {
                return null;
            }
            Instant now = clock.instant();
            locked.setLastSyncedAt(now);
            locked.setLastSyncStatus(LlmProviderSyncStatus.FAILED);
            locked.setLastSyncError(errorCode);
            locked.setUpdatedAt(now);
            providerMapper.updateById(locked);
            return null;
        });
    }

    private void cascadeUpdateModelBaseUrls(
            LlmProviderEntity provider, LlmProviderDriver driver, Instant now) {
        List<LlmModelProfileVersionEntity> models =
                profileMapper.selectActiveByProviderIdForUpdate(provider.getId());
        for (LlmModelProfileVersionEntity model : models) {
            model.setBaseUrl(driver.resolveBaseUrl(provider, model.getProtocol()));
            model.setUpdatedAt(now);
            profileMapper.updateById(model);
        }
    }

    private void guardProviderDisableOrDelete(String providerId, boolean checkSubagents) {
        if (providerMapper.isDefaultModelInProvider(providerId)) {
            throw new DomainException(HttpStatus.CONFLICT, "llm_provider_in_use_by_default_model");
        }
        if (providerMapper.isCompressionModelInProvider(providerId)) {
            throw new DomainException(
                    HttpStatus.CONFLICT, "llm_provider_in_use_by_compression_policy");
        }
        if (checkSubagents && providerMapper.countActiveSubagentsByProviderId(providerId) > 0) {
            throw new DomainException(HttpStatus.CONFLICT, "llm_provider_in_use_by_subagent");
        }
    }

    @SuppressWarnings("null")
    private void ensureProviderNameAvailable(String name, String excludeProviderId) {
        LambdaQueryWrapper<LlmProviderEntity> query = new LambdaQueryWrapper<LlmProviderEntity>()
                .isNull(LlmProviderEntity::getDeletedAt)
                .eq(LlmProviderEntity::getName, name);
        if (excludeProviderId != null) {
            query.ne(LlmProviderEntity::getId, excludeProviderId);
        }
        Long count = providerMapper.selectCount(query);
        if (count != null && count > 0) {
            throw new DomainException(HttpStatus.CONFLICT, "llm_provider_name_conflict");
        }
    }

    private void insertProviderOrThrowConflict(LlmProviderEntity entity) {
        try {
            providerMapper.insert(entity);
        } catch (DataIntegrityViolationException ex) {
            throw new DomainException(HttpStatus.CONFLICT, "llm_provider_name_conflict");
        }
    }

    private void updateProviderOrThrowConflict(LlmProviderEntity entity) {
        try {
            providerMapper.updateById(entity);
        } catch (DataIntegrityViolationException ex) {
            throw new DomainException(HttpStatus.CONFLICT, "llm_provider_name_conflict");
        }
    }

    private LlmProviderEntity requireActiveProviderForUpdate(String providerId) {
        LlmProviderEntity row = providerMapper.selectActiveByIdForUpdate(providerId);
        if (row == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "llm_provider_not_found");
        }
        return row;
    }

    private LlmProviderResponse toProviderResponse(LlmProviderEntity row) {
        String displayName = driverRegistry
                .findByKey(row.getDriverKey())
                .map(LlmProviderDriver::displayName)
                .orElse(row.getDriverKey());
        long total = providerMapper.countActiveModelsByProviderId(row.getId());
        long enabled = providerMapper.countEnabledModelsByProviderId(row.getId());
        return LlmProviderResponse.fromEntity(row, displayName, total, enabled);
    }

    private <T> T inTransaction(Supplier<T> action) {
        if (transactionTemplate == null) {
            return action.get();
        }
        return transactionTemplate.execute(status -> action.get());
    }

    private void requireSuperAdmin(AuthContext actor) {
        sessionVerifier.requireSuperAdmin(actor, "llm_model_profile_forbidden");
    }

    private static LlmProviderDriverResponse toDriverResponse(LlmProviderDriver driver) {
        Map<String, String> defaultUrls = new LinkedHashMap<>();
        if (driver.defaultBaseUrls() != null) {
            driver.defaultBaseUrls().forEach((protocol, url) -> {
                if (protocol != null && url != null) {
                    defaultUrls.put(protocol.value(), url);
                }
            });
        }
        return new LlmProviderDriverResponse(
                driver.key(),
                driver.displayName(),
                driver.supportedProtocols(),
                driver.defaultProtocol(),
                Map.copyOf(defaultUrls),
                driver.defaultCatalogBaseUrl(),
                driver.requiresBaseUrl(),
                driver.authHint());
    }

    static SecretCipher.SealedSecrets sealProviderApiKey(
            SecretCipher secretCipher, String providerId, String apiKey) {
        LlmModels.validateApiKey(apiKey);
        if (secretCipher == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_secret_key_missing");
        }
        try {
            return secretCipher.seal(
                    providerId, SecretPurpose.LLM_PROVIDER_API_KEY, Map.of("api_key", apiKey));
        } catch (SecretCipherException e) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "llm_model_credential_invalid");
        }
    }

    static String openProviderApiKey(SecretCipher secretCipher, LlmProviderEntity provider) {
        if (secretCipher == null || provider == null) {
            return null;
        }
        try {
            int keyVer = provider.getApiKeyEncryptionKeyVersion() != null
                    ? provider.getApiKeyEncryptionKeyVersion()
                    : 1;
            Map<String, String> secrets = secretCipher.open(
                    provider.getId(),
                    SecretPurpose.LLM_PROVIDER_API_KEY,
                    provider.getApiKeyCiphertext(),
                    provider.getApiKeyNonce(),
                    keyVer);
            String apiKey = secrets.get("api_key");
            return apiKey != null && !apiKey.isBlank() ? apiKey : null;
        } catch (SecretCipherException e) {
            return null;
        }
    }

    private static void validateProviderId(String providerId) {
        if (providerId == null || providerId.isBlank() || providerId.length() > 64) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "llm_provider_invalid");
        }
    }

    private static String normalizeOptionalUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return raw.strip();
    }

    private static int clampContextWindow(Integer raw) {
        if (raw == null || raw <= 0) {
            return DEFAULT_SYNC_CONTEXT_WINDOW;
        }
        return Math.min(raw, LlmModels.MAX_CONTEXT_WINDOW_TOKENS);
    }

    private static int clampMaxOutput(Integer raw, int contextWindow) {
        int candidate = raw != null && raw > 0 ? raw : DEFAULT_SYNC_MAX_OUTPUT;
        int upper = Math.max(1, Math.min(contextWindow - 1, LlmModels.MAX_OUTPUT_TOKENS));
        return Math.min(candidate, upper);
    }

    private static String truncateText(String value, int maxLen) {
        if (value == null) {
            return null;
        }
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }
}
