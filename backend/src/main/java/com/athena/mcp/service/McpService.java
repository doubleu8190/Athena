package com.athena.mcp.service;

import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.access.model.AccessModels.ResolvedVisibilityConfig;
import com.athena.access.model.AccessModels.VisibilityGrant;
import com.athena.access.model.AccessModels.VisibilityGrantInput;
import com.athena.access.service.AccessPolicyService;
import com.athena.access.service.ScopedResourceSupport;
import com.athena.auth.service.SuperAdminSessionVerifier;
import com.athena.common.Ids;
import com.athena.common.SecretCipherException;
import com.athena.common.enums.SecretPurpose;
import com.athena.config.properties.McpProperties;
import com.athena.mcp.client.McpTransportClient;
import com.athena.mcp.entity.McpServerEntity;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.enums.McpTransport;
import com.athena.mcp.mapper.McpServerMapper;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.mcp.model.McpModels;
import com.athena.mcp.model.McpModels.McpHttpConfigResponse;
import com.athena.mcp.model.McpModels.McpSecretMetadataResponse;
import com.athena.mcp.model.McpModels.McpServerConfig;
import com.athena.mcp.model.McpModels.McpServerCreateRequest;
import com.athena.mcp.model.McpModels.McpServerListResponse;
import com.athena.mcp.model.McpModels.McpServerPatchRequest;
import com.athena.mcp.model.McpModels.McpServerResponse;
import com.athena.mcp.model.McpModels.McpServerToolListResponse;
import com.athena.mcp.model.McpModels.McpServerUpdateRequest;
import com.athena.mcp.model.McpModels.StreamableHttpConfig;
import com.athena.security.crypto.SecretCipher;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

@Service
public class McpService {

    private static final String SERVER_ID_PREFIX = "mcp";
    private static final int INITIAL_CONFIG_VERSION = 1;
    private static final int MAX_PAGE_SIZE = 100;
    private static final String UNIQUE_SERVER_NAME_CONSTRAINT = "uq_mcp_servers_name";
    private static final String UNIQUE_TOOL_CONSTRAINT = "uq_mcp_tools";

    // 收敛注册与全量更新共享的写参数，避免持久化方法传递 7 个位置参数
    private record ServerWriteSpec(
            String serverId,
            String normalizedName,
            McpServerConfig config,
            Map<String, String> secrets,
            ResolvedVisibilityConfig visibility,
            List<McpToolDiscoveryService.PreparedTool> preparedTools) {}

    private record PatchPlan(
            String finalName,
            McpServerConfig finalConfig,
            Map<String, String> validatedSecrets,
            boolean finalEnabled,
            ResolvedVisibilityConfig visibility,
            List<McpToolDiscoveryService.PreparedTool> preparedTools) {}

    private final McpServerMapper serverMapper;
    private final McpToolMapper toolMapper;
    private final AccessPolicyService accessPolicyService;
    private final McpTransportClient transportClient;
    private final McpToolDiscoveryService toolDiscoveryService;
    private final TransactionTemplate transactionTemplate;
    private final SuperAdminSessionVerifier sessionVerifier;
    private final SecretCipher secretCipher;
    private final Function<String, String> idFactory;
    private final Clock clock;

    @Autowired
    public McpService(
            McpServerMapper serverMapper,
            McpToolMapper toolMapper,
            AccessPolicyService accessPolicyService,
            McpTransportClient transportClient,
            McpToolDiscoveryService toolDiscoveryService,
            SuperAdminSessionVerifier sessionVerifier,
            TransactionTemplate transactionTemplate,
            McpProperties mcpProperties,
            Clock clock) {
        this(
                serverMapper,
                toolMapper,
                accessPolicyService,
                transportClient,
                toolDiscoveryService,
                sessionVerifier,
                transactionTemplate,
                SecretCipher.initCipher(mcpProperties),
                Ids::newId,
                clock);
    }

    McpService(
            McpServerMapper serverMapper,
            McpToolMapper toolMapper,
            AccessPolicyService accessPolicyService,
            McpTransportClient transportClient,
            McpToolDiscoveryService toolDiscoveryService,
            SuperAdminSessionVerifier sessionVerifier,
            TransactionTemplate transactionTemplate,
            SecretCipher secretCipher,
            Function<String, String> idFactory,
            Clock clock) {
        this.serverMapper = serverMapper;
        this.toolMapper = toolMapper;
        this.accessPolicyService = accessPolicyService;
        this.transportClient = transportClient;
        this.toolDiscoveryService = toolDiscoveryService;
        this.transactionTemplate = transactionTemplate;
        this.sessionVerifier = sessionVerifier;
        this.secretCipher = secretCipher;
        this.idFactory = idFactory;
        this.clock = clock;
    }

    public McpServerResponse registerMcp(AuthContext actor, McpServerCreateRequest request) {
        requireSuperAdmin(actor);
        if (request == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
        }
        String normalizedName = McpModels.validateServerName(request.name());
        McpServerConfig config = request.toDomainConfig();
        Map<String, String> secrets =
                McpModels.validateAndNormalizeSecrets(config, request.secrets());
        ResolvedVisibilityConfig visibility =
                accessPolicyService.resolveAndValidateVisibility(
                        actor.user().id(),
                        ResourceType.MCP_SERVER,
                        request.parsedVisibilityScope(),
                        request.ownerDepartmentId(),
                        toDomainGrants(request.visibilityGrants()),
                        true,
                        null,
                        false);

        String serverId = idFactory.apply(SERVER_ID_PREFIX);
        // 事务外执行远端工具发现，避免长耗时 I/O 持有数据库连接与行锁
        List<McpToolDiscoveryService.PreparedTool> preparedTools =
                toolDiscoveryService.discoverAndPrepare(serverId, config, secrets, idFactory);

        ServerWriteSpec spec =
                new ServerWriteSpec(
                        serverId, normalizedName, config, secrets, visibility, preparedTools);
        return executeAdminTx(actor, true, () -> persistRegisteredServer(actor, spec));
    }

    private McpServerResponse persistRegisteredServer(AuthContext actor, ServerWriteSpec spec) {
        Instant now = clock.instant();
        McpServerEntity entity = new McpServerEntity();
        entity.setId(spec.serverId());
        entity.setName(spec.normalizedName());
        entity.setTransport(spec.config().transport());
        entity.setConfig(spec.config());
        applySealedSecrets(entity, spec.serverId(), spec.config().secretPurpose(), spec.secrets());
        entity.setConfigVersion(INITIAL_CONFIG_VERSION);
        entity.setEnabled(true);
        entity.setVisibilityScope(spec.visibility().visibilityScope());
        entity.setOwnerDepartmentId(spec.visibility().ownerDepartmentId());
        entity.setCreatedBy(actor.user().id());
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        entity.setToolsDiscoveredAt(now);
        serverMapper.insert(entity);

        toolDiscoveryService.insertTools(spec.serverId(), spec.preparedTools(), now);
        List<VisibilityGrant> grants =
                accessPolicyService.replaceResourceGrants(
                        ResourceType.MCP_SERVER, spec.serverId(), spec.visibility().grants());
        return toServerResponse(entity, spec.secrets().keySet(), grants);
    }

    public McpServerListResponse listMcpServers(AuthContext actor, int page, int pageSize) {
        requireSuperAdmin(actor);
        validatePage(page, pageSize);
        long offset = (long) (page - 1) * pageSize;

        Long total =
                serverMapper.selectCount(
                        new LambdaQueryWrapper<McpServerEntity>()
                                .isNull(McpServerEntity::getDeletedAt));
        long totalCount = total != null ? total : 0L;
        if (totalCount == 0L || offset >= totalCount) {
            return new McpServerListResponse(List.of(), totalCount, page, pageSize);
        }

        List<McpServerEntity> rows =
                serverMapper.selectList(
                        new LambdaQueryWrapper<McpServerEntity>()
                                .isNull(McpServerEntity::getDeletedAt)
                                .orderByDesc(McpServerEntity::getUpdatedAt)
                                .orderByDesc(McpServerEntity::getId)
                                .last("LIMIT " + pageSize + " OFFSET " + offset));

        List<String> serverIds = rows.stream().map(McpServerEntity::getId).toList();
        Map<String, List<VisibilityGrant>> grantsMap =
                accessPolicyService.listGrantsForResources(ResourceType.MCP_SERVER, serverIds);

        List<McpServerResponse> items = new ArrayList<>(rows.size());
        for (McpServerEntity row : rows) {
            Map<String, String> decrypted = decryptSecrets(row);
            List<VisibilityGrant> grants = grantsMap.getOrDefault(row.getId(), List.of());
            items.add(toServerResponse(row, decrypted.keySet(), grants));
        }
        return new McpServerListResponse(items, totalCount, page, pageSize);
    }

    public McpServerResponse getMcpServer(AuthContext actor, String serverId) {
        requireSuperAdmin(actor);
        McpServerEntity row = loadActiveServer(serverId);
        Map<String, String> decrypted = decryptSecrets(row);
        List<VisibilityGrant> grants =
                accessPolicyService.listGrants(ResourceType.MCP_SERVER, serverId);
        return toServerResponse(row, decrypted.keySet(), grants);
    }

    public McpServerResponse updateMcp(
            AuthContext actor, String serverId, McpServerUpdateRequest request) {
        requireSuperAdmin(actor);
        if (request == null
                || request.expectedConfigVersion() == null
                || request.expectedConfigVersion() < INITIAL_CONFIG_VERSION) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
        }
        McpServerEntity existing = loadActiveServer(serverId);
        ensureConfigVersion(existing, request.expectedConfigVersion());

        String normalizedName = McpModels.validateServerName(request.name());
        McpServerConfig config = request.toDomainConfig();
        Map<String, String> secrets =
                McpModels.validateAndNormalizeSecrets(config, request.secrets());
        ResolvedVisibilityConfig visibility =
                accessPolicyService.resolveAndValidateVisibility(
                        actor.user().id(),
                        ResourceType.MCP_SERVER,
                        request.parsedVisibilityScope(),
                        request.ownerDepartmentId(),
                        toDomainGrants(request.visibilityGrants()),
                        false,
                        existing.toAccessTarget(),
                        false);

        List<McpToolDiscoveryService.PreparedTool> preparedTools =
                toolDiscoveryService.discoverAndPrepare(serverId, config, secrets, idFactory);

        ServerWriteSpec spec =
                new ServerWriteSpec(
                        serverId, normalizedName, config, secrets, visibility, preparedTools);
        return executeAdminTx(
                actor, true, () -> persistUpdatedServer(spec, request.expectedConfigVersion()));
    }

    private McpServerResponse persistUpdatedServer(ServerWriteSpec spec, int expectedVersion) {
        McpServerEntity locked = lockActiveServer(spec.serverId(), expectedVersion);
        Instant now = clock.instant();
        locked.setName(spec.normalizedName());
        locked.setTransport(spec.config().transport());
        locked.setConfig(spec.config());
        applySealedSecrets(locked, spec.serverId(), spec.config().secretPurpose(), spec.secrets());
        locked.setVisibilityScope(spec.visibility().visibilityScope());
        locked.setOwnerDepartmentId(spec.visibility().ownerDepartmentId());
        locked.setToolsDiscoveredAt(now);
        locked.setUpdatedAt(now);
        locked.setConfigVersion(locked.getConfigVersion() + 1);
        serverMapper.updateById(locked);

        toolDiscoveryService.alignServerToolsInTx(spec.serverId(), spec.preparedTools(), now);
        List<VisibilityGrant> grants =
                accessPolicyService.replaceResourceGrants(
                        ResourceType.MCP_SERVER, spec.serverId(), spec.visibility().grants());
        evictServerSessionsAfterCommit(spec.serverId());
        return toServerResponse(locked, spec.secrets().keySet(), grants);
    }

    public McpServerResponse patchMcp(
            AuthContext actor, String serverId, McpServerPatchRequest patch) {
        requireSuperAdmin(actor);
        if (patch == null || !patch.hasMutation()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
        }
        McpServerEntity existing = loadActiveServer(serverId);
        ensureConfigVersion(existing, patch.expectedConfigVersion());

        PatchPlan plan = buildPatchPlan(actor, existing, patch);
        return executeAdminTx(
                actor,
                true,
                () -> persistPatchedServer(serverId, patch.expectedConfigVersion(), plan));
    }

    private PatchPlan buildPatchPlan(
            AuthContext actor, McpServerEntity existing, McpServerPatchRequest patch) {
        McpServerConfig currentConfig = existing.requireConfig();
        Map<String, String> currentSecrets = decryptSecrets(existing);
        String finalName =
                patch.name() != null
                        ? McpModels.validateServerName(patch.name())
                        : existing.getName();
        McpServerConfig finalConfig =
                patch.config() != null
                        ? McpModels.mergeServerConfig(currentConfig, patch.config())
                        : currentConfig;
        Map<String, String> mergedSecrets =
                McpModels.mergeSecrets(
                        currentSecrets,
                        finalConfig.transport(),
                        patch.secretsUpsert(),
                        patch.secretsRemove());
        Map<String, String> validatedSecrets =
                McpModels.validateAndNormalizeSecrets(finalConfig, mergedSecrets);
        ResolvedVisibilityConfig visibility =
                resolvePatchVisibility(accessPolicyService, actor, existing, patch);
        List<McpToolDiscoveryService.PreparedTool> preparedTools = null;
        if (patch.rediscover()) {
            preparedTools =
                    toolDiscoveryService.discoverAndPrepare(
                            existing.getId(), finalConfig, validatedSecrets, idFactory);
        }
        boolean finalEnabled =
                patch.enabled() != null
                        ? Boolean.TRUE.equals(patch.enabled())
                        : Boolean.TRUE.equals(existing.getEnabled());
        return new PatchPlan(
                finalName, finalConfig, validatedSecrets, finalEnabled, visibility, preparedTools);
    }

    private McpServerResponse persistPatchedServer(
            String serverId, int expectedVersion, PatchPlan plan) {
        McpServerEntity locked = lockActiveServer(serverId, expectedVersion);
        Instant now = clock.instant();
        locked.setName(plan.finalName());
        locked.setConfig(plan.finalConfig());
        applySealedSecrets(
                locked, serverId, plan.finalConfig().secretPurpose(), plan.validatedSecrets());
        locked.setEnabled(plan.finalEnabled());
        if (plan.visibility() != null) {
            locked.setVisibilityScope(plan.visibility().visibilityScope());
            locked.setOwnerDepartmentId(plan.visibility().ownerDepartmentId());
        }
        if (plan.preparedTools() != null) {
            toolDiscoveryService.alignServerToolsInTx(serverId, plan.preparedTools(), now);
            locked.setToolsDiscoveredAt(now);
        }
        locked.setUpdatedAt(now);
        locked.setConfigVersion(locked.getConfigVersion() + 1);
        serverMapper.updateById(locked);

        List<VisibilityGrant> grants =
                plan.visibility() != null && plan.visibility().grants() != null
                        ? accessPolicyService.replaceResourceGrants(
                                ResourceType.MCP_SERVER, serverId, plan.visibility().grants())
                        : accessPolicyService.listGrants(ResourceType.MCP_SERVER, serverId);
        evictServerSessionsAfterCommit(serverId);
        return toServerResponse(locked, plan.validatedSecrets().keySet(), grants);
    }

    public McpServerResponse setMcpEnabled(
            AuthContext actor, String serverId, Boolean enabled, Integer expectedConfigVersion) {
        requireSuperAdmin(actor);
        if (enabled == null
                || (expectedConfigVersion != null
                        && expectedConfigVersion < INITIAL_CONFIG_VERSION)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
        }
        return executeAdminTx(
                actor, false, () -> persistEnabledState(serverId, enabled, expectedConfigVersion));
    }

    private McpServerResponse persistEnabledState(
            String serverId, boolean enabled, Integer expectedConfigVersion) {
        McpServerEntity locked = lockActiveServer(serverId, expectedConfigVersion);
        locked.setEnabled(enabled);
        locked.setUpdatedAt(clock.instant());
        locked.setConfigVersion(locked.getConfigVersion() + 1);
        serverMapper.updateById(locked);

        if (!enabled) {
            evictServerSessionsAfterCommit(serverId);
        }
        Map<String, String> decrypted = decryptSecrets(locked);
        List<VisibilityGrant> grants =
                accessPolicyService.listGrants(ResourceType.MCP_SERVER, serverId);
        return toServerResponse(locked, decrypted.keySet(), grants);
    }

    public McpServerResponse rediscoverMcp(AuthContext actor, String serverId) {
        requireSuperAdmin(actor);
        McpServerEntity existing = loadActiveServer(serverId);
        int readVersion = existing.getConfigVersion();
        McpServerConfig config = existing.requireConfig();
        Map<String, String> secrets = decryptSecrets(existing);

        // 事务外远端发现，避免占用 DB 连接与行锁
        List<McpToolDiscoveryService.PreparedTool> preparedTools =
                toolDiscoveryService.discoverAndPrepare(serverId, config, secrets, idFactory);

        return executeAdminTx(
                actor,
                true,
                () ->
                        persistRediscoveredTools(
                                serverId, readVersion, secrets.keySet(), preparedTools));
    }

    private McpServerResponse persistRediscoveredTools(
            String serverId,
            int expectedVersion,
            Set<String> secretNames,
            List<McpToolDiscoveryService.PreparedTool> preparedTools) {
        McpServerEntity locked = lockActiveServer(serverId, expectedVersion);
        Instant now = clock.instant();
        toolDiscoveryService.alignServerToolsInTx(serverId, preparedTools, now);
        locked.setToolsDiscoveredAt(now);
        locked.setUpdatedAt(now);
        locked.setConfigVersion(locked.getConfigVersion() + 1);
        serverMapper.updateById(locked);

        List<VisibilityGrant> grants =
                accessPolicyService.listGrants(ResourceType.MCP_SERVER, serverId);
        return toServerResponse(locked, secretNames, grants);
    }

    public void unregisterMcp(AuthContext actor, String serverId) {
        requireSuperAdmin(actor);
        executeAdminTx(
                actor,
                false,
                () -> {
                    softDeleteServer(serverId);
                    return null;
                });
    }

    private void softDeleteServer(String serverId) {
        McpServerEntity locked = lockActiveServer(serverId, null);
        accessPolicyService.deleteResourceGrants(ResourceType.MCP_SERVER, serverId);
        toolMapper.delete(
                new LambdaQueryWrapper<McpToolEntity>().eq(McpToolEntity::getServerId, serverId));

        locked.setDeletedAt(clock.instant());
        locked.setEnabled(false);
        locked.setUpdatedAt(locked.getDeletedAt());
        locked.setConfigVersion(locked.getConfigVersion() + 1);
        clearSealedSecrets(locked);
        serverMapper.updateById(locked);
        evictServerSessionsAfterCommit(serverId);
    }

    private void evictServerSessionsAfterCommit(String serverId) {
        if (serverId == null || serverId.isBlank()) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            transportClient.evictServerSessions(serverId);
                        }
                    });
            return;
        }
        transportClient.evictServerSessions(serverId);
    }

    public McpServerToolListResponse listServerTools(
            AuthContext actor, String serverId, int page, int pageSize) {
        requireSuperAdmin(actor);
        validatePage(page, pageSize);
        loadActiveServer(serverId);
        return toolDiscoveryService.listServerTools(serverId, page, pageSize);
    }

    public Map<String, String> decryptServerSecrets(McpServerEntity row) {
        return decryptSecrets(row);
    }

    private <T> T executeAdminTx(AuthContext actor, boolean mapIntegrity, Supplier<T> action) {
        try {
            return transactionTemplate.execute(status -> {
                requireAdminInTransaction(actor);
                return action.get();
            });
        } catch (DataIntegrityViolationException ex) {
            if (mapIntegrity) {
                throw mapIntegrityException(ex);
            }
            throw ex;
        }
    }

    private void applySealedSecrets(
            McpServerEntity entity,
            String serverId,
            SecretPurpose purpose,
            Map<String, String> secrets) {
        if (secrets == null || secrets.isEmpty()) {
            clearSealedSecrets(entity);
            return;
        }
        if (secretCipher == null) {
            throw new DomainException(HttpStatus.INTERNAL_SERVER_ERROR, "mcp_secret_key_missing");
        }
        try {
            SecretCipher.SealedSecrets sealed = secretCipher.seal(serverId, purpose, secrets);
            entity.setSecretsCiphertext(sealed.ciphertext());
            entity.setSecretsNonce(sealed.nonce());
            entity.setSecretsKeyVersion(sealed.keyVersion());
        } catch (SecretCipherException ex) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, ex.getCode());
        }
    }

    private static void clearSealedSecrets(McpServerEntity entity) {
        entity.setSecretsCiphertext(null);
        entity.setSecretsNonce(null);
        entity.setSecretsKeyVersion(null);
    }

    private Map<String, String> decryptSecrets(McpServerEntity row) {
        if (row.getSecretsCiphertext() == null || row.getSecretsNonce() == null) {
            return Map.of();
        }
        if (secretCipher == null) {
            throw new DomainException(HttpStatus.INTERNAL_SERVER_ERROR, "mcp_secret_key_missing");
        }
        if (row.getTransport() != McpTransport.STREAMABLE_HTTP) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_transport_unsupported");
        }
        SecretPurpose purpose = SecretPurpose.HTTP_HEADERS;
        try {
            return secretCipher.open(
                    row.getId(),
                    purpose,
                    row.getSecretsCiphertext(),
                    row.getSecretsNonce(),
                    row.getSecretsKeyVersion());
        } catch (SecretCipherException ex) {
            throw new DomainException(HttpStatus.INTERNAL_SERVER_ERROR, ex.getCode());
        }
    }

    private McpServerEntity loadActiveServer(String serverId) {
        if (serverId == null || serverId.isBlank()) {
            throw new DomainException(HttpStatus.NOT_FOUND, "mcp_server_not_found");
        }
        McpServerEntity row =
                serverMapper.selectOne(
                        new LambdaQueryWrapper<McpServerEntity>()
                                .eq(McpServerEntity::getId, serverId)
                                .isNull(McpServerEntity::getDeletedAt));
        if (row == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "mcp_server_not_found");
        }
        return row;
    }

    private McpServerEntity lockActiveServer(String serverId, Integer expectedConfigVersion) {
        McpServerEntity locked = serverMapper.selectActiveByIdForUpdate(serverId);
        if (locked == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "mcp_server_not_found");
        }
        if (expectedConfigVersion != null) {
            ensureConfigVersion(locked, expectedConfigVersion);
        }
        return locked;
    }

    private static void ensureConfigVersion(McpServerEntity entity, int expectedVersion) {
        if (!entity.getConfigVersion().equals(expectedVersion)) {
            throw new DomainException(HttpStatus.CONFLICT, "mcp_config_version_conflict");
        }
    }

    private void requireSuperAdmin(AuthContext actor) {
        sessionVerifier.requireSuperAdmin(
                actor, true, "mcp_session_invalid", "mcp_admin_required", false);
    }

    private void requireAdminInTransaction(AuthContext actor) {
        sessionVerifier.requireSuperAdmin(
                actor, false, "mcp_session_invalid", "mcp_authorization_changed", false);
    }

    private static ResolvedVisibilityConfig resolvePatchVisibility(
            AccessPolicyService accessPolicyService,
            AuthContext actor,
            McpServerEntity existing,
            McpServerPatchRequest patch) {
        boolean hasVisibilityChange =
                patch.visibilityScope() != null
                        || patch.ownerDepartmentIdSet()
                        || patch.visibilityGrantsSet();
        if (!hasVisibilityChange) {
            return null;
        }
        VisibilityScope targetScope =
                patch.visibilityScope() != null
                        ? patch.visibilityScope()
                        : existing.getVisibilityScope();
        String targetDept =
                patch.ownerDepartmentIdSet()
                        ? patch.ownerDepartmentId()
                        : (targetScope == VisibilityScope.DEPARTMENT
                                ? existing.getOwnerDepartmentId()
                                : null);
        List<VisibilityGrantInput> targetGrants =
                patch.visibilityGrantsSet() ? patch.visibilityGrants() : null;
        return ScopedResourceSupport.resolveUpdatedVisibility(
                accessPolicyService,
                actor.user().id(),
                ResourceType.MCP_SERVER,
                existing.toAccessTarget(),
                targetScope,
                targetDept,
                patch.visibilityGrantsSet(),
                targetGrants);
    }

    private static McpServerResponse toServerResponse(
            McpServerEntity row, Set<String> secretNames, List<VisibilityGrant> grants) {
        McpServerConfig config = row.requireConfig();
        Object configDto;
        if (config instanceof StreamableHttpConfig http) {
            configDto = new McpHttpConfigResponse(http.url());
        } else {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_transport_unsupported");
        }

        List<McpSecretMetadataResponse> secretMetadata =
                secretNames == null || secretNames.isEmpty()
                        ? List.of()
                        : secretNames.stream()
                                .sorted()
                                .map(name -> new McpSecretMetadataResponse(name, true))
                                .toList();

        return new McpServerResponse(
                row.getId(),
                row.getName(),
                row.getTransport(),
                configDto,
                secretMetadata,
                row.getConfigVersion() != null ? row.getConfigVersion() : INITIAL_CONFIG_VERSION,
                Boolean.TRUE.equals(row.getEnabled()),
                row.getVisibilityScope(),
                row.getOwnerDepartmentId(),
                grants != null ? grants : List.of(),
                row.getCreatedBy(),
                row.getCreatedAt(),
                row.getUpdatedAt(),
                row.getToolsDiscoveredAt());
    }

    // 返回 null 表示调用方未显式传入授权列表，与传空列表（清空授权）语义区分
    private static List<VisibilityGrantInput> toDomainGrants(
            List<McpModels.VisibilityGrantRequest> requests) {
        if (requests == null) {
            return null;
        }
        return requests.stream().map(McpModels.VisibilityGrantRequest::toDomain).toList();
    }

    private static void validatePage(int page, int pageSize) {
        if (page < 1 || pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_page_invalid");
        }
    }

    private static DomainException mapIntegrityException(DataIntegrityViolationException ex) {
        String message =
                ex.getMostSpecificCause() != null
                        ? ex.getMostSpecificCause().getMessage()
                        : ex.getMessage();
        String lower = message != null ? message.toLowerCase(Locale.ROOT) : "";
        if (lower.contains(UNIQUE_SERVER_NAME_CONSTRAINT)) {
            return new DomainException(HttpStatus.CONFLICT, "mcp_server_name_conflict");
        }
        if (lower.contains(UNIQUE_TOOL_CONSTRAINT)) {
            return new DomainException(HttpStatus.CONFLICT, "mcp_tool_conflict");
        }
        return new DomainException(
                HttpStatus.INTERNAL_SERVER_ERROR, "mcp_catalog_persistence_failed");
    }
}
