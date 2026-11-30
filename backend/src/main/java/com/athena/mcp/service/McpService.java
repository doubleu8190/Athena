package com.athena.mcp.service;

import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.model.AccessModels.ResolvedVisibilityConfig;
import com.athena.access.model.AccessModels.VisibilityGrant;
import com.athena.access.model.AccessModels.VisibilityGrantInput;
import com.athena.access.service.AccessPolicyService;
import com.athena.access.model.ResourceType;
import com.athena.access.model.VisibilityScope;
import com.athena.auth.entity.AuthSessionEntity;
import com.athena.auth.mapper.AuthSessionMapper;
import com.athena.common.Ids;
import com.athena.common.SecretCipherException;
import com.athena.common.SecretPurpose;
import com.athena.config.AthenaProperties;
import com.athena.mcp.model.McpModels.DiscoveredMcpTool;
import com.athena.mcp.model.McpModels.McpHttpConfigResponse;
import com.athena.mcp.model.McpModels.McpSecretMetadataResponse;
import com.athena.mcp.model.McpModels.McpServerConfig;
import com.athena.mcp.model.McpModels.McpServerCreateRequest;
import com.athena.mcp.model.McpModels.McpServerListResponse;
import com.athena.mcp.model.McpModels.McpServerPatchRequest;
import com.athena.mcp.model.McpModels.McpServerResponse;
import com.athena.mcp.model.McpModels.McpServerUpdateRequest;
import com.athena.mcp.model.McpModels.McpStdioConfigResponse;
import com.athena.mcp.model.McpModels.McpTransport;
import com.athena.mcp.model.McpModels.StdioConfig;
import com.athena.mcp.model.McpModels.StreamableHttpConfig;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.security.model.AuthContext;
import com.athena.security.crypto.SecretCipher;
import com.athena.security.model.UserRole;
import com.athena.tool.model.ToolModels;
import com.athena.tool.model.ToolModels.AdminToolListResponse;
import com.athena.tool.model.ToolModels.AdminToolResponse;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import com.athena.mcp.client.McpTransportClient;
import com.athena.mcp.entity.McpServerEntity;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.mapper.McpServerMapper;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.mcp.model.McpModels;

/**
 * MCP Server 运维、凭据加密、可见性治理与增量重发现应用服务。
 */
@Service
public class McpService {

    private final McpServerMapper serverMapper;
    private final McpToolMapper toolMapper;
    private final AccessPolicyService accessPolicyService;
    private final McpTransportClient transportClient;
    private final AuthSessionMapper authSessionMapper;
    private final UserMapper userMapper;
    private final TransactionTemplate transactionTemplate;
    private final SecretCipher secretCipher;
    private final Function<String, String> idFactory;
    private final Clock clock;

    @Autowired
    public McpService(
            McpServerMapper serverMapper,
            McpToolMapper toolMapper,
            AccessPolicyService accessPolicyService,
            McpTransportClient transportClient,
            AuthSessionMapper authSessionMapper,
            UserMapper userMapper,
            TransactionTemplate transactionTemplate,
            AthenaProperties properties,
            Clock clock) {
        this(
                serverMapper,
                toolMapper,
                accessPolicyService,
                transportClient,
                authSessionMapper,
                userMapper,
                transactionTemplate,
                initCipher(properties),
                Ids::newId,
                clock);
    }

    McpService(
            McpServerMapper serverMapper,
            McpToolMapper toolMapper,
            AccessPolicyService accessPolicyService,
            McpTransportClient transportClient,
            AuthSessionMapper authSessionMapper,
            UserMapper userMapper,
            TransactionTemplate transactionTemplate,
            SecretCipher secretCipher,
            Function<String, String> idFactory,
            Clock clock) {
        this.serverMapper = serverMapper;
        this.toolMapper = toolMapper;
        this.accessPolicyService = accessPolicyService;
        this.transportClient = transportClient;
        this.authSessionMapper = authSessionMapper;
        this.userMapper = userMapper;
        this.transactionTemplate = transactionTemplate;
        this.secretCipher = secretCipher;
        this.idFactory = idFactory;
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
     * 管理员：注册 MCP Server（事务外完成远端工具发现，再在单事务内加密落库与写入授权）。
     */
    public McpServerResponse registerMcp(AuthContext actor, McpServerCreateRequest request) {
        requireSuperAdmin(actor);
        if (request == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
        }
        String normalizedName = McpModels.validateServerName(request.name());
        McpServerConfig config = request.toDomainConfig();
        Map<String, String> secrets =
                McpModels.validateAndNormalizeSecrets(config, request.secrets());
        VisibilityScope requestedScope = request.parsedVisibilityScope();
        List<VisibilityGrantInput> grantInputs = toDomainGrants(request.visibilityGrants());

        ResolvedVisibilityConfig visibility =
                accessPolicyService.resolveAndValidateVisibility(
                        actor.user().id(),
                        ResourceType.MCP_SERVER,
                        requestedScope,
                        request.ownerDepartmentId(),
                        grantInputs,
                        true,
                        null,
                        false);

        String serverId = idFactory.apply("mcp");
        // 事务外执行远端工具发现，避免长耗时 I/O 持有数据库连接与行锁
        List<DiscoveredMcpTool> discovered = transportClient.discover(config, secrets);
        List<PreparedTool> preparedTools = prepareTools(serverId, discovered);

        try {
            return transactionTemplate.execute(
                    status -> {
                        requireAdminInTransaction(actor);
                        Instant now = clock.instant();
                        McpServerEntity entity = new McpServerEntity();
                        entity.setId(serverId);
                        entity.setName(normalizedName);
                        entity.setTransport(config.transport().value());
                        entity.setConfigJson(McpModels.toConfigJson(config));
                        applySealedSecrets(entity, serverId, config.secretPurpose(), secrets);
                        entity.setConfigVersion(1);
                        entity.setEnabled(true);
                        entity.setVisibilityScope(visibility.visibilityScope().value());
                        entity.setOwnerDepartmentId(visibility.ownerDepartmentId());
                        entity.setCreatedBy(actor.user().id());
                        entity.setCreatedAt(now);
                        entity.setUpdatedAt(now);
                        entity.setToolsDiscoveredAt(now);
                        serverMapper.insert(entity);

                        for (PreparedTool tool : preparedTools) {
                            toolMapper.insert(newToolEntity(serverId, tool, now));
                        }

                        List<VisibilityGrant> grants =
                                accessPolicyService.replaceResourceGrants(
                                        ResourceType.MCP_SERVER, serverId, visibility.grants());
                        return toServerResponse(entity, secrets.keySet(), grants);
                    });
        } catch (DataIntegrityViolationException ex) {
            throw mapIntegrityException(ex);
        }
    }

    /**
     * 管理员：分页列出未软删除 MCP Server 安全投影（不含明文秘密）。
     */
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

    /**
     * 管理员：读取单个未软删除 MCP Server 安全投影。
     */
    public McpServerResponse getMcpServer(AuthContext actor, String serverId) {
        requireSuperAdmin(actor);
        McpServerEntity row = loadActiveServer(serverId);
        Map<String, String> decrypted = decryptSecrets(row);
        List<VisibilityGrant> grants =
                accessPolicyService.listGrants(ResourceType.MCP_SERVER, serverId);
        return toServerResponse(row, decrypted.keySet(), grants);
    }

    /**
     * 管理员：全量替换 MCP Server 配置、凭据、可见性与远端工具列表（带 config_version CAS）。
     */
    public McpServerResponse updateMcp(
            AuthContext actor, String serverId, McpServerUpdateRequest request) {
        requireSuperAdmin(actor);
        if (request == null
                || request.expectedConfigVersion() == null
                || request.expectedConfigVersion() < 1) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
        }
        McpServerEntity existing = loadActiveServer(serverId);
        if (!existing.getConfigVersion().equals(request.expectedConfigVersion())) {
            throw new DomainException(HttpStatus.CONFLICT, "mcp_config_version_conflict");
        }

        String normalizedName = McpModels.validateServerName(request.name());
        McpServerConfig config = request.toDomainConfig();
        Map<String, String> secrets =
                McpModels.validateAndNormalizeSecrets(config, request.secrets());
        VisibilityScope requestedScope = request.parsedVisibilityScope();
        List<VisibilityGrantInput> grantInputs = toDomainGrants(request.visibilityGrants());

        ResolvedVisibilityConfig visibility =
                accessPolicyService.resolveAndValidateVisibility(
                        actor.user().id(),
                        ResourceType.MCP_SERVER,
                        requestedScope,
                        request.ownerDepartmentId(),
                        grantInputs,
                        false,
                        toAccessTarget(existing),
                        false);

        List<DiscoveredMcpTool> discovered = transportClient.discover(config, secrets);
        List<PreparedTool> preparedTools = prepareTools(serverId, discovered);

        try {
            return transactionTemplate.execute(
                    status -> {
                        requireAdminInTransaction(actor);
                        McpServerEntity locked = serverMapper.selectActiveByIdForUpdate(serverId);
                        if (locked == null) {
                            throw new DomainException(
                                    HttpStatus.NOT_FOUND, "mcp_server_not_found");
                        }
                        if (!locked.getConfigVersion().equals(request.expectedConfigVersion())) {
                            throw new DomainException(
                                    HttpStatus.CONFLICT, "mcp_config_version_conflict");
                        }
                        Instant now = clock.instant();
                        locked.setName(normalizedName);
                        locked.setTransport(config.transport().value());
                        locked.setConfigJson(McpModels.toConfigJson(config));
                        applySealedSecrets(locked, serverId, config.secretPurpose(), secrets);
                        locked.setVisibilityScope(visibility.visibilityScope().value());
                        locked.setOwnerDepartmentId(visibility.ownerDepartmentId());
                        locked.setToolsDiscoveredAt(now);
                        locked.setUpdatedAt(now);
                        locked.setConfigVersion(locked.getConfigVersion() + 1);
                        serverMapper.updateById(locked);

                        alignServerToolsInTx(serverId, preparedTools, now);
                        List<VisibilityGrant> grants =
                                accessPolicyService.replaceResourceGrants(
                                        ResourceType.MCP_SERVER, serverId, visibility.grants());
                        return toServerResponse(locked, secrets.keySet(), grants);
                    });
        } catch (DataIntegrityViolationException ex) {
            throw mapIntegrityException(ex);
        }
    }

    /**
     * 管理员：局部更新 MCP Server；支持 secrets_upsert/secrets_remove 保留未提及的原密文，并可选触发重发现。
     */
    public McpServerResponse patchMcp(
            AuthContext actor, String serverId, McpServerPatchRequest patch) {
        requireSuperAdmin(actor);
        if (patch == null || !patch.hasMutation()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
        }
        McpServerEntity existing = loadActiveServer(serverId);
        if (!existing.getConfigVersion().equals(patch.expectedConfigVersion())) {
            throw new DomainException(HttpStatus.CONFLICT, "mcp_config_version_conflict");
        }

        McpServerConfig currentConfig =
                McpModels.parseStoredConfig(existing.getTransport(), existing.getConfigJson());
        Map<String, String> currentSecrets = decryptSecrets(existing);

        String finalName =
                patch.nameSet()
                        ? McpModels.validateServerName(patch.name())
                        : existing.getName();
        McpServerConfig finalConfig =
                patch.configSet()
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

        boolean hasVisibilityChange =
                patch.visibilityScopeSet()
                        || patch.ownerDepartmentIdSet()
                        || patch.visibilityGrantsSet();
        ResolvedVisibilityConfig visibility = null;
        if (hasVisibilityChange) {
            VisibilityScope targetScope =
                    patch.visibilityScopeSet()
                            ? patch.visibilityScope()
                            : VisibilityScope.fromValue(existing.getVisibilityScope());
            String targetDept;
            if (patch.ownerDepartmentIdSet()) {
                targetDept = patch.ownerDepartmentId();
            } else if (targetScope == VisibilityScope.DEPARTMENT) {
                targetDept = existing.getOwnerDepartmentId();
            } else {
                targetDept = null;
            }
            List<VisibilityGrantInput> targetGrants =
                    patch.visibilityGrantsSet() ? patch.visibilityGrants() : null;
            visibility =
                    accessPolicyService.resolveAndValidateVisibility(
                            actor.user().id(),
                            ResourceType.MCP_SERVER,
                            targetScope,
                            targetDept,
                            targetGrants,
                            false,
                            toAccessTarget(existing),
                            !patch.visibilityGrantsSet());
        }

        List<PreparedTool> preparedTools = null;
        if (patch.rediscover()) {
            List<DiscoveredMcpTool> discovered =
                    transportClient.discover(finalConfig, validatedSecrets);
            preparedTools = prepareTools(serverId, discovered);
        }

        final ResolvedVisibilityConfig finalVisibility = visibility;
        final List<PreparedTool> finalTools = preparedTools;
        final boolean finalEnabled =
                patch.enabledSet() ? Boolean.TRUE.equals(patch.enabled()) : Boolean.TRUE.equals(existing.getEnabled());

        try {
            return transactionTemplate.execute(
                    status -> {
                        requireAdminInTransaction(actor);
                        McpServerEntity locked = serverMapper.selectActiveByIdForUpdate(serverId);
                        if (locked == null) {
                            throw new DomainException(
                                    HttpStatus.NOT_FOUND, "mcp_server_not_found");
                        }
                        if (!locked.getConfigVersion().equals(patch.expectedConfigVersion())) {
                            throw new DomainException(
                                    HttpStatus.CONFLICT, "mcp_config_version_conflict");
                        }
                        Instant now = clock.instant();
                        locked.setName(finalName);
                        locked.setConfigJson(McpModels.toConfigJson(finalConfig));
                        applySealedSecrets(
                                locked, serverId, finalConfig.secretPurpose(), validatedSecrets);
                        locked.setEnabled(finalEnabled);
                        if (finalVisibility != null) {
                            locked.setVisibilityScope(finalVisibility.visibilityScope().value());
                            locked.setOwnerDepartmentId(finalVisibility.ownerDepartmentId());
                        }
                        if (finalTools != null) {
                            alignServerToolsInTx(serverId, finalTools, now);
                            locked.setToolsDiscoveredAt(now);
                        }
                        locked.setUpdatedAt(now);
                        locked.setConfigVersion(locked.getConfigVersion() + 1);
                        serverMapper.updateById(locked);

                        List<VisibilityGrant> grants;
                        if (finalVisibility != null && finalVisibility.grants() != null) {
                            grants =
                                    accessPolicyService.replaceResourceGrants(
                                            ResourceType.MCP_SERVER,
                                            serverId,
                                            finalVisibility.grants());
                        } else {
                            grants =
                                    accessPolicyService.listGrants(
                                            ResourceType.MCP_SERVER, serverId);
                        }
                        return toServerResponse(locked, validatedSecrets.keySet(), grants);
                    });
        } catch (DataIntegrityViolationException ex) {
            throw mapIntegrityException(ex);
        }
    }

    /**
     * 管理员：原子切换 MCP Server 启停状态并递增配置版本号。
     */
    public McpServerResponse setMcpEnabled(
            AuthContext actor, String serverId, Boolean enabled, Integer expectedConfigVersion) {
        requireSuperAdmin(actor);
        if (enabled == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
        }
        if (expectedConfigVersion != null && expectedConfigVersion < 1) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
        }
        return transactionTemplate.execute(
                status -> {
                    requireAdminInTransaction(actor);
                    McpServerEntity locked = serverMapper.selectActiveByIdForUpdate(serverId);
                    if (locked == null) {
                        throw new DomainException(HttpStatus.NOT_FOUND, "mcp_server_not_found");
                    }
                    if (expectedConfigVersion != null
                            && !locked.getConfigVersion().equals(expectedConfigVersion)) {
                        throw new DomainException(
                                HttpStatus.CONFLICT, "mcp_config_version_conflict");
                    }
                    Instant now = clock.instant();
                    locked.setEnabled(enabled);
                    locked.setUpdatedAt(now);
                    locked.setConfigVersion(locked.getConfigVersion() + 1);
                    serverMapper.updateById(locked);

                    Map<String, String> decrypted = decryptSecrets(locked);
                    List<VisibilityGrant> grants =
                            accessPolicyService.listGrants(ResourceType.MCP_SERVER, serverId);
                    return toServerResponse(locked, decrypted.keySet(), grants);
                });
    }

    /**
     * 管理员：使用已存加密凭据独立重发现远端工具，并在事务内按 remote_name 增量对齐。
     */
    public McpServerResponse rediscoverMcp(AuthContext actor, String serverId) {
        requireSuperAdmin(actor);
        McpServerEntity existing = loadActiveServer(serverId);
        int readVersion = existing.getConfigVersion();
        McpServerConfig config =
                McpModels.parseStoredConfig(existing.getTransport(), existing.getConfigJson());
        Map<String, String> secrets = decryptSecrets(existing);

        // 事务外远端发现，避免占用 DB 连接与行锁
        List<DiscoveredMcpTool> discovered = transportClient.discover(config, secrets);
        List<PreparedTool> preparedTools = prepareTools(serverId, discovered);

        try {
            return transactionTemplate.execute(
                    status -> {
                        requireAdminInTransaction(actor);
                        McpServerEntity locked = serverMapper.selectActiveByIdForUpdate(serverId);
                        if (locked == null) {
                            throw new DomainException(
                                    HttpStatus.NOT_FOUND, "mcp_server_not_found");
                        }
                        if (!locked.getConfigVersion().equals(readVersion)) {
                            throw new DomainException(
                                    HttpStatus.CONFLICT, "mcp_config_version_conflict");
                        }
                        Instant now = clock.instant();
                        alignServerToolsInTx(serverId, preparedTools, now);
                        locked.setToolsDiscoveredAt(now);
                        locked.setUpdatedAt(now);
                        locked.setConfigVersion(locked.getConfigVersion() + 1);
                        serverMapper.updateById(locked);

                        List<VisibilityGrant> grants =
                                accessPolicyService.listGrants(ResourceType.MCP_SERVER, serverId);
                        return toServerResponse(locked, secrets.keySet(), grants);
                    });
        } catch (DataIntegrityViolationException ex) {
            throw mapIntegrityException(ex);
        }
    }

    /**
     * 管理员：软删除 MCP Server、清空密文三元组、删除名下全部工具并清理可见性授权（支持后续同名复用）。
     */
    public void unregisterMcp(AuthContext actor, String serverId) {
        requireSuperAdmin(actor);
        transactionTemplate.executeWithoutResult(
                status -> {
                    requireAdminInTransaction(actor);
                    McpServerEntity locked = serverMapper.selectActiveByIdForUpdate(serverId);
                    if (locked == null) {
                        throw new DomainException(HttpStatus.NOT_FOUND, "mcp_server_not_found");
                    }
                    accessPolicyService.deleteResourceGrants(ResourceType.MCP_SERVER, serverId);
                    toolMapper.delete(
                            new LambdaQueryWrapper<McpToolEntity>()
                                    .eq(McpToolEntity::getServerId, serverId));

                    Instant now = clock.instant();
                    locked.setDeletedAt(now);
                    locked.setEnabled(false);
                    locked.setUpdatedAt(now);
                    locked.setConfigVersion(locked.getConfigVersion() + 1);
                    locked.setSecretsCiphertext(null);
                    locked.setSecretsNonce(null);
                    locked.setKeyVersion(null);
                    serverMapper.updateById(locked);
                });
    }

    /**
     * 管理员：分页读取指定未软删 Server 名下的工具来源投影。
     */
    public AdminToolListResponse listServerTools(
            AuthContext actor, String serverId, int page, int pageSize) {
        requireSuperAdmin(actor);
        validatePage(page, pageSize);
        loadActiveServer(serverId);
        long offset = (long) (page - 1) * pageSize;

        Long total =
                toolMapper.selectCount(
                        new LambdaQueryWrapper<McpToolEntity>()
                                .eq(McpToolEntity::getServerId, serverId));
        long totalCount = total != null ? total : 0L;
        if (totalCount == 0L || offset >= totalCount) {
            return new AdminToolListResponse(List.of(), totalCount, page, pageSize);
        }
        List<McpToolEntity> rows =
                toolMapper.selectList(
                        new LambdaQueryWrapper<McpToolEntity>()
                                .eq(McpToolEntity::getServerId, serverId)
                                .orderByAsc(McpToolEntity::getCreatedAt)
                                .orderByAsc(McpToolEntity::getId)
                                .last("LIMIT " + pageSize + " OFFSET " + offset));
        List<AdminToolResponse> items = rows.stream().map(ToolModels::toAdminResponse).toList();
        return new AdminToolListResponse(items, totalCount, page, pageSize);
    }

    // ---------------- 内部辅助方法 ----------------

    /**
     * 按 remote_name 增量对齐工具快照：无损保留既有工具 ID、model_name、审批开关及业务展示元信息。
     */
    private void alignServerToolsInTx(
            String serverId, List<PreparedTool> desiredTools, Instant now) {
        List<McpToolEntity> existingRows =
                toolMapper.selectList(
                        new LambdaQueryWrapper<McpToolEntity>()
                                .eq(McpToolEntity::getServerId, serverId));
        Map<String, McpToolEntity> existingByRemote = new HashMap<>(existingRows.size());
        Set<String> desiredRemoteNames = new HashSet<>(desiredTools.size());
        for (PreparedTool pt : desiredTools) {
            desiredRemoteNames.add(pt.remoteName());
        }
        for (McpToolEntity old : existingRows) {
            if (!desiredRemoteNames.contains(old.getRemoteName())) {
                toolMapper.deleteById(old.getId());
            } else {
                existingByRemote.put(old.getRemoteName(), old);
            }
        }
        for (PreparedTool tool : desiredTools) {
            McpToolEntity existing = existingByRemote.get(tool.remoteName());
            if (existing == null) {
                toolMapper.insert(newToolEntity(serverId, tool, now));
            } else {
                // 仅更新描述与输入 Schema，完整保留 id、model_name、requires_approval 与中文审批元信息
                existing.setDescription(tool.description());
                existing.setInputSchemaJson(tool.inputSchema());
                toolMapper.updateById(existing);
            }
        }
    }

    private record PreparedTool(
            String toolId,
            String modelName,
            String remoteName,
            String description,
            Map<String, Object> inputSchema) {}

    private List<PreparedTool> prepareTools(
            String serverId, List<DiscoveredMcpTool> discovered) {
        Set<String> seenRemoteNames = new HashSet<>();
        List<PreparedTool> prepared = new ArrayList<>(discovered.size());
        for (DiscoveredMcpTool tool : discovered) {
            if (!seenRemoteNames.add(tool.remoteName())) {
                throw new DomainException(HttpStatus.CONFLICT, "mcp_tool_conflict");
            }
            String toolId = idFactory.apply("tool");
            if (!toolId.startsWith("tool_")) {
                throw new DomainException(
                        HttpStatus.INTERNAL_SERVER_ERROR, "mcp_tool_id_factory_invalid");
            }
            String uuidHex = toolId.substring("tool_".length());
            String modelName = "mcp__" + uuidHex;
            prepared.add(
                    new PreparedTool(
                            toolId,
                            modelName,
                            tool.remoteName(),
                            tool.description(),
                            tool.inputSchema()));
        }
        return prepared;
    }

    private static McpToolEntity newToolEntity(
            String serverId, PreparedTool tool, Instant createdAt) {
        McpToolEntity entity = new McpToolEntity();
        entity.setId(tool.toolId());
        entity.setServerId(serverId);
        entity.setRemoteName(tool.remoteName());
        entity.setModelName(tool.modelName());
        entity.setDescription(tool.description());
        entity.setInputSchemaJson(tool.inputSchema());
        entity.setRequiresApproval(false);
        entity.setDisplayName(null);
        entity.setApprovalSummaryTemplate(null);
        entity.setParameterLabelsJson(Map.of());
        entity.setResultLabelsJson(Map.of());
        entity.setCreatedAt(createdAt);
        return entity;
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

    private void applySealedSecrets(
            McpServerEntity entity,
            String serverId,
            SecretPurpose purpose,
            Map<String, String> secrets) {
        if (secrets == null || secrets.isEmpty()) {
            entity.setSecretsCiphertext(null);
            entity.setSecretsNonce(null);
            entity.setKeyVersion(null);
            return;
        }
        if (secretCipher == null) {
            throw new DomainException(
                    HttpStatus.INTERNAL_SERVER_ERROR, "mcp_secret_key_missing");
        }
        try {
            SecretCipher.SealedSecrets sealed = secretCipher.seal(serverId, purpose, secrets);
            entity.setSecretsCiphertext(sealed.ciphertext());
            entity.setSecretsNonce(sealed.nonce());
            entity.setKeyVersion(sealed.keyVersion());
        } catch (SecretCipherException e) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, e.getCode());
        }
    }

    public Map<String, String> decryptServerSecrets(McpServerEntity row) {
        return decryptSecrets(row);
    }

    private Map<String, String> decryptSecrets(McpServerEntity row) {
        if (row.getSecretsCiphertext() == null || row.getSecretsNonce() == null) {
            return Collections.emptyMap();
        }
        if (secretCipher == null) {
            throw new DomainException(
                    HttpStatus.INTERNAL_SERVER_ERROR, "mcp_secret_key_missing");
        }
        McpTransport transport = McpTransport.fromValue(row.getTransport());
        SecretPurpose purpose =
                transport == McpTransport.STREAMABLE_HTTP
                        ? SecretPurpose.HTTP_HEADERS
                        : SecretPurpose.STDIO_ENVIRONMENT;
        try {
            return secretCipher.open(
                    row.getId(),
                    purpose,
                    row.getSecretsCiphertext(),
                    row.getSecretsNonce(),
                    row.getKeyVersion());
        } catch (SecretCipherException e) {
            throw new DomainException(HttpStatus.INTERNAL_SERVER_ERROR, e.getCode());
        }
    }

    private McpServerResponse toServerResponse(
            McpServerEntity row, Set<String> secretNames, List<VisibilityGrant> grants) {
        McpServerConfig config =
                McpModels.parseStoredConfig(row.getTransport(), row.getConfigJson());
        Object configDto;
        if (config instanceof StreamableHttpConfig http) {
            configDto = new McpHttpConfigResponse(http.url());
        } else {
            StdioConfig stdio = (StdioConfig) config;
            configDto = new McpStdioConfigResponse(stdio.command(), stdio.args(), stdio.cwd());
        }

        List<McpSecretMetadataResponse> secretMetadata = new ArrayList<>();
        if (secretNames != null && !secretNames.isEmpty()) {
            for (String name : new TreeSet<>(secretNames)) {
                secretMetadata.add(new McpSecretMetadataResponse(name, true));
            }
        }

        return new McpServerResponse(
                row.getId(),
                row.getName(),
                row.getTransport(),
                configDto,
                secretMetadata,
                row.getConfigVersion() != null ? row.getConfigVersion() : 1,
                Boolean.TRUE.equals(row.getEnabled()),
                row.getVisibilityScope(),
                row.getOwnerDepartmentId(),
                grants != null ? grants : List.of(),
                row.getCreatedBy(),
                row.getCreatedAt(),
                row.getUpdatedAt(),
                row.getToolsDiscoveredAt());
    }

    private static ResourceAccessTarget toAccessTarget(McpServerEntity row) {
        return new ResourceAccessTarget(
                ResourceType.MCP_SERVER,
                row.getId(),
                VisibilityScope.fromValue(row.getVisibilityScope()),
                null,
                row.getOwnerDepartmentId());
    }

    private static List<VisibilityGrantInput> toDomainGrants(
            List<McpModels.VisibilityGrantRequest> requests) {
        if (requests == null) {
            return null;
        }
        return requests.stream().map(McpModels.VisibilityGrantRequest::toDomain).toList();
    }

    private void requireSuperAdmin(AuthContext actor) {
        if (actor == null || actor.user() == null || actor.user().role() != UserRole.SUPER_ADMIN) {
            throw new DomainException(HttpStatus.FORBIDDEN, "mcp_admin_required");
        }
        verifySessionAndSuperAdmin(actor, HttpStatus.FORBIDDEN, "mcp_admin_required");
    }

    private void requireAdminInTransaction(AuthContext actor) {
        verifySessionAndSuperAdmin(actor, HttpStatus.FORBIDDEN, "mcp_authorization_changed");
    }

    private void verifySessionAndSuperAdmin(
            AuthContext actor, HttpStatus forbiddenStatus, String forbiddenCode) {
        if (actor == null || actor.user() == null || actor.sessionId() == null) {
            throw new DomainException(HttpStatus.UNAUTHORIZED, "mcp_session_invalid");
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
            throw new DomainException(HttpStatus.UNAUTHORIZED, "mcp_session_invalid");
        }
        UserEntity user =
                userMapper.selectOne(
                        new LambdaQueryWrapper<UserEntity>()
                                .eq(UserEntity::getId, actor.user().id())
                                .eq(UserEntity::getStatus, "active")
                                .isNull(UserEntity::getDeletedTime));
        if (user == null || !UserRole.SUPER_ADMIN.value().equals(user.getRole())) {
            throw new DomainException(forbiddenStatus, forbiddenCode);
        }
    }

    private static void validatePage(int page, int pageSize) {
        if (page < 1 || pageSize < 1 || pageSize > 100) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_page_invalid");
        }
    }

    private static DomainException mapIntegrityException(DataIntegrityViolationException ex) {
        String msg = ex.getMostSpecificCause() != null
                ? ex.getMostSpecificCause().getMessage()
                : ex.getMessage();
        String lower = msg != null ? msg.toLowerCase() : "";
        if (lower.contains("uq_mcp_servers_name")) {
            return new DomainException(HttpStatus.CONFLICT, "mcp_server_name_conflict");
        }
        if (lower.contains("uq_mcp_tools")) {
            return new DomainException(HttpStatus.CONFLICT, "mcp_tool_conflict");
        }
        return new DomainException(
                HttpStatus.INTERNAL_SERVER_ERROR, "mcp_catalog_persistence_failed");
    }
}
