package com.athena.mcp.service;

import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.access.model.AccessModels.ResolvedVisibilityConfig;
import com.athena.access.model.AccessModels.VisibilityGrant;
import com.athena.access.model.AccessModels.VisibilityGrantInput;
import com.athena.access.service.AccessPolicyService;
import com.athena.auth.entity.AuthSessionEntity;
import com.athena.auth.mapper.AuthSessionMapper;
import com.athena.common.SecretCipherException;
import com.athena.common.enums.SecretPurpose;
import com.athena.common.enums.ToolSideEffectLevel;
import com.athena.config.properties.McpProperties;
import com.athena.mcp.entity.McpServerEntity;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.enums.McpTransport;
import com.athena.mcp.mapper.McpServerMapper;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.mcp.model.McpModels;
import com.athena.mcp.model.McpModels.DiscoveredMcpTool;
import com.athena.mcp.model.McpModels.McpHttpConfigResponse;
import com.athena.mcp.model.McpModels.McpSecretMetadataResponse;
import com.athena.mcp.model.McpModels.McpServerConfig;
import com.athena.mcp.model.McpModels.McpServerPatchRequest;
import com.athena.mcp.model.McpModels.McpServerResponse;
import com.athena.mcp.model.McpModels.McpStdioConfigResponse;
import com.athena.mcp.model.McpModels.StdioConfig;
import com.athena.mcp.model.McpModels.StreamableHttpConfig;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.security.crypto.SecretCipher;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;

/**
 * MCP 工具快照增量对齐、凭据加解密、权限复核与响应投影的包级协作者。
 */
final class McpServerToolSyncSupport {

    private final McpServerMapper serverMapper;
    private final McpToolMapper toolMapper;
    private final AuthSessionMapper authSessionMapper;
    private final UserMapper userMapper;
    private final SecretCipher secretCipher;
    private final Function<String, String> idFactory;
    private final Clock clock;

    McpServerToolSyncSupport(
            McpServerMapper serverMapper,
            McpToolMapper toolMapper,
            AuthSessionMapper authSessionMapper,
            UserMapper userMapper,
            SecretCipher secretCipher,
            Function<String, String> idFactory,
            Clock clock) {
        this.serverMapper = serverMapper;
        this.toolMapper = toolMapper;
        this.authSessionMapper = authSessionMapper;
        this.userMapper = userMapper;
        this.secretCipher = secretCipher;
        this.idFactory = idFactory;
        this.clock = clock;
    }

    record PreparedTool(
            String toolId,
            String functionName,
            String remoteName,
            String description,
            Map<String, Object> inputSchema,
            ToolSideEffectLevel sideEffectLevel) {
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

    List<PreparedTool> prepareTools(List<DiscoveredMcpTool> discovered) {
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
            String functionName = McpModels.FUNCTION_NAME_PREFIX + uuidHex;
            prepared.add(
                    new PreparedTool(
                            toolId,
                            functionName,
                            tool.remoteName(),
                            tool.description(),
                            tool.inputSchema(),
                            McpModels.normalizeSideEffectLevel(tool.sideEffectLevel())));
        }
        return prepared;
    }

    void insertTools(String serverId, List<PreparedTool> preparedTools, Instant createdAt) {
        for (PreparedTool tool : preparedTools) {
            toolMapper.insert(newToolEntity(serverId, tool, createdAt));
        }
    }

    /**
     * 按 remote_name 增量对齐工具快照：无损保留既有工具 ID、function_name、审批开关及业务展示元信息。
     */
    @SuppressWarnings("null")
    void alignServerToolsInTx(String serverId, List<PreparedTool> desiredTools, Instant now) {
        List<McpToolEntity> existingRows = toolMapper.selectList(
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
                // 仅更新描述与输入 Schema，完整保留 id、function_name、requires_approval、side_effect_level
                // 与中文审批元信息
                existing.setDescription(tool.description());
                existing.setInputSchema(tool.inputSchema());
                if (existing.getSideEffectLevel() == null) {
                    existing.setSideEffectLevel(ToolSideEffectLevel.UNKNOWN);
                }
                toolMapper.updateById(existing);
            }
        }
    }

    static McpToolEntity newToolEntity(String serverId, PreparedTool tool, Instant createdAt) {
        McpToolEntity entity = new McpToolEntity();
        entity.setId(tool.toolId());
        entity.setServerId(serverId);
        entity.setRemoteName(tool.remoteName());
        entity.setFunctionName(tool.functionName());
        entity.setDescription(tool.description());
        entity.setInputSchema(tool.inputSchema());
        entity.setRequiresApproval(false);
        entity.setSideEffectLevel(McpModels.normalizeSideEffectLevel(tool.sideEffectLevel()));
        entity.setDisplayName(null);
        entity.setApprovalSummaryTemplate(null);
        entity.setParameterLabels(Map.of());
        entity.setResultLabels(Map.of());
        entity.setCreatedAt(createdAt);
        return entity;
    }

    void applySealedSecrets(
            McpServerEntity entity,
            String serverId,
            SecretPurpose purpose,
            Map<String, String> secrets) {
        if (secrets == null || secrets.isEmpty()) {
            entity.setSecretsCiphertext(null);
            entity.setSecretsNonce(null);
            entity.setSecretsKeyVersion(null);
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
        } catch (SecretCipherException e) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, e.getCode());
        }
    }

    Map<String, String> decryptSecrets(McpServerEntity row) {
        if (row.getSecretsCiphertext() == null || row.getSecretsNonce() == null) {
            return Collections.emptyMap();
        }
        if (secretCipher == null) {
            throw new DomainException(HttpStatus.INTERNAL_SERVER_ERROR, "mcp_secret_key_missing");
        }
        SecretPurpose purpose = row.getTransport() == McpTransport.STREAMABLE_HTTP
                ? SecretPurpose.HTTP_HEADERS
                : SecretPurpose.STDIO_ENVIRONMENT;
        try {
            return secretCipher.open(
                    row.getId(),
                    purpose,
                    row.getSecretsCiphertext(),
                    row.getSecretsNonce(),
                    row.getSecretsKeyVersion());
        } catch (SecretCipherException e) {
            throw new DomainException(HttpStatus.INTERNAL_SERVER_ERROR, e.getCode());
        }
    }

    @SuppressWarnings("null")
    McpServerEntity loadActiveServer(String serverId) {
        if (serverId == null || serverId.isBlank()) {
            throw new DomainException(HttpStatus.NOT_FOUND, "mcp_server_not_found");
        }
        McpServerEntity row = serverMapper.selectOne(
                new LambdaQueryWrapper<McpServerEntity>()
                        .eq(McpServerEntity::getId, serverId)
                        .isNull(McpServerEntity::getDeletedAt));
        if (row == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "mcp_server_not_found");
        }
        return row;
    }

    McpServerEntity lockActiveServer(String serverId, Integer expectedConfigVersion) {
        McpServerEntity locked = serverMapper.selectActiveByIdForUpdate(serverId);
        if (locked == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "mcp_server_not_found");
        }
        if (expectedConfigVersion != null) {
            ensureConfigVersion(locked, expectedConfigVersion);
        }
        return locked;
    }

    static void ensureConfigVersion(McpServerEntity entity, int expectedVersion) {
        if (!entity.getConfigVersion().equals(expectedVersion)) {
            throw new DomainException(HttpStatus.CONFLICT, "mcp_config_version_conflict");
        }
    }

    void requireSuperAdmin(AuthContext actor) {
        if (actor == null || actor.user() == null || actor.user().role() != UserRole.SUPER_ADMIN) {
            throw new DomainException(HttpStatus.FORBIDDEN, "mcp_admin_required");
        }
        verifySessionAndSuperAdmin(actor, HttpStatus.FORBIDDEN, "mcp_admin_required");
    }

    void requireAdminInTransaction(AuthContext actor) {
        verifySessionAndSuperAdmin(actor, HttpStatus.FORBIDDEN, "mcp_authorization_changed");
    }

    @SuppressWarnings("null")
    private void verifySessionAndSuperAdmin(
            AuthContext actor, HttpStatus forbiddenStatus, String forbiddenCode) {
        if (actor == null || actor.user() == null || actor.sessionId() == null) {
            throw new DomainException(HttpStatus.UNAUTHORIZED, "mcp_session_invalid");
        }
        Instant now = clock.instant();
        AuthSessionEntity session = authSessionMapper.selectOne(
                new LambdaQueryWrapper<AuthSessionEntity>()
                        .eq(AuthSessionEntity::getId, actor.sessionId())
                        .eq(AuthSessionEntity::getUserId, actor.user().id())
                        .isNull(AuthSessionEntity::getRevokedAt)
                        .gt(AuthSessionEntity::getExpiresAt, now));
        if (session == null) {
            throw new DomainException(HttpStatus.UNAUTHORIZED, "mcp_session_invalid");
        }
        UserEntity user = userMapper.selectOne(
                new LambdaQueryWrapper<UserEntity>()
                        .eq(UserEntity::getId, actor.user().id())
                        .eq(UserEntity::getStatus, UserStatus.ACTIVE)
                        .isNull(UserEntity::getDeletedAt));
        if (user == null || user.getRole() != UserRole.SUPER_ADMIN) {
            throw new DomainException(forbiddenStatus, forbiddenCode);
        }
    }

    static ResolvedVisibilityConfig resolvePatchVisibility(
            AccessPolicyService accessPolicyService,
            AuthContext actor,
            McpServerEntity existing,
            McpServerPatchRequest patch) {
        boolean hasVisibilityChange = patch.visibilityScope() != null
                || patch.ownerDepartmentIdSet()
                || patch.visibilityGrantsSet();
        if (!hasVisibilityChange) {
            return null;
        }
        VisibilityScope targetScope = patch.visibilityScope() != null
                ? patch.visibilityScope()
                : existing.getVisibilityScope();
        String targetDept = patch.ownerDepartmentIdSet()
                ? patch.ownerDepartmentId()
                : (targetScope == VisibilityScope.DEPARTMENT
                        ? existing.getOwnerDepartmentId()
                        : null);
        List<VisibilityGrantInput> targetGrants = patch.visibilityGrantsSet() ? patch.visibilityGrants() : null;
        return accessPolicyService.resolveAndValidateVisibility(
                actor.user().id(),
                ResourceType.MCP_SERVER,
                targetScope,
                targetDept,
                targetGrants,
                false,
                existing.toAccessTarget(),
                !patch.visibilityGrantsSet());
    }

    static McpServerResponse toServerResponse(
            McpServerEntity row, Set<String> secretNames, List<VisibilityGrant> grants) {
        McpServerConfig config = row.requireConfig();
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

    @SuppressWarnings("null")
    static List<VisibilityGrantInput> toDomainGrants(
            List<McpModels.VisibilityGrantRequest> requests) {
        if (requests == null) {
            return null;
        }
        return requests.stream().map(McpModels.VisibilityGrantRequest::toDomain).toList();
    }

    static void validatePage(int page, int pageSize) {
        if (page < 1 || pageSize < 1 || pageSize > 100) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_page_invalid");
        }
    }

    static DomainException mapIntegrityException(DataIntegrityViolationException ex) {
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
