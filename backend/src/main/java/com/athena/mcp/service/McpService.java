package com.athena.mcp.service;

import com.athena.access.enums.ResourceType;
import com.athena.access.model.AccessModels.ResolvedVisibilityConfig;
import com.athena.access.model.AccessModels.VisibilityGrant;
import com.athena.access.service.AccessPolicyService;
import com.athena.auth.mapper.AuthSessionMapper;
import com.athena.common.Ids;
import com.athena.config.AthenaProperties;
import com.athena.config.properties.McpProperties;
import com.athena.mcp.client.McpTransportClient;
import com.athena.mcp.entity.McpServerEntity;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.mapper.McpServerMapper;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.mcp.model.McpModels;
import com.athena.mcp.model.McpModels.DiscoveredMcpTool;
import com.athena.mcp.model.McpModels.McpServerConfig;
import com.athena.mcp.model.McpModels.McpServerCreateRequest;
import com.athena.mcp.model.McpModels.McpServerListResponse;
import com.athena.mcp.model.McpModels.McpServerPatchRequest;
import com.athena.mcp.model.McpModels.McpServerResponse;
import com.athena.mcp.model.McpModels.McpServerToolListResponse;
import com.athena.mcp.model.McpModels.McpServerToolResponse;
import com.athena.mcp.model.McpModels.McpServerUpdateRequest;
import com.athena.mcp.service.McpServerToolSyncSupport.PreparedTool;
import com.athena.org.mapper.UserMapper;
import com.athena.security.crypto.SecretCipher;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * MCP Server 运维、凭据加密、可见性治理与增量重发现应用服务。
 */
@Service
public class McpService {

        private final McpServerMapper serverMapper;
        private final McpToolMapper toolMapper;
        private final AccessPolicyService accessPolicyService;
        private final McpTransportClient transportClient;
        private final TransactionTemplate transactionTemplate;
        private final McpServerToolSyncSupport syncSupport;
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
                        McpProperties mcpProperties,
                        Clock clock) {
                this(
                                serverMapper,
                                toolMapper,
                                accessPolicyService,
                                transportClient,
                                authSessionMapper,
                                userMapper,
                                transactionTemplate,
                                McpServerToolSyncSupport.initCipher(mcpProperties),
                                Ids::newId,
                                clock);
        }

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
                                properties != null ? properties.getMcp() : null,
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
                this.transactionTemplate = transactionTemplate;
                this.syncSupport = new McpServerToolSyncSupport(
                                serverMapper,
                                toolMapper,
                                authSessionMapper,
                                userMapper,
                                secretCipher,
                                idFactory,
                                clock);
                this.idFactory = idFactory;
                this.clock = clock;
        }

        /**
         * 管理员：注册 MCP Server（事务外完成远端工具发现，再在单事务内加密落库与写入授权）。
         */
        public McpServerResponse registerMcp(AuthContext actor, McpServerCreateRequest request) {
                syncSupport.requireSuperAdmin(actor);
                if (request == null) {
                        throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
                }
                String normalizedName = McpModels.validateServerName(request.name());
                McpServerConfig config = request.toDomainConfig();
                Map<String, String> secrets = McpModels.validateAndNormalizeSecrets(config, request.secrets());
                ResolvedVisibilityConfig visibility = accessPolicyService.resolveAndValidateVisibility(
                                actor.user().id(),
                                ResourceType.MCP_SERVER,
                                request.parsedVisibilityScope(),
                                request.ownerDepartmentId(),
                                McpServerToolSyncSupport.toDomainGrants(request.visibilityGrants()),
                                true,
                                null,
                                false);

                String serverId = idFactory.apply("mcp");
                // 事务外执行远端工具发现，避免长耗时 I/O 持有数据库连接与行锁
                List<PreparedTool> preparedTools = syncSupport.prepareTools(transportClient.discover(config, secrets));

                try {
                        return transactionTemplate.execute(
                                        status -> persistRegisteredServer(
                                                        actor,
                                                        serverId,
                                                        normalizedName,
                                                        config,
                                                        secrets,
                                                        visibility,
                                                        preparedTools));
                } catch (DataIntegrityViolationException ex) {
                        throw McpServerToolSyncSupport.mapIntegrityException(ex);
                }
        }

        private McpServerResponse persistRegisteredServer(
                        AuthContext actor,
                        String serverId,
                        String normalizedName,
                        McpServerConfig config,
                        Map<String, String> secrets,
                        ResolvedVisibilityConfig visibility,
                        List<PreparedTool> preparedTools) {
                syncSupport.requireAdminInTransaction(actor);
                Instant now = clock.instant();
                McpServerEntity entity = new McpServerEntity();
                entity.setId(serverId);
                entity.setName(normalizedName);
                entity.setTransport(config.transport());
                entity.setConfig(config);
                syncSupport.applySealedSecrets(entity, serverId, config.secretPurpose(), secrets);
                entity.setConfigVersion(1);
                entity.setEnabled(true);
                entity.setVisibilityScope(visibility.visibilityScope());
                entity.setOwnerDepartmentId(visibility.ownerDepartmentId());
                entity.setCreatedBy(actor.user().id());
                entity.setCreatedAt(now);
                entity.setUpdatedAt(now);
                entity.setToolsDiscoveredAt(now);
                serverMapper.insert(entity);

                syncSupport.insertTools(serverId, preparedTools, now);
                List<VisibilityGrant> grants = accessPolicyService.replaceResourceGrants(
                                ResourceType.MCP_SERVER, serverId, visibility.grants());
                return McpServerToolSyncSupport.toServerResponse(entity, secrets.keySet(), grants);
        }

        /**
         * 管理员：分页列出未软删除 MCP Server 安全投影（不含明文秘密）。
         */
        @SuppressWarnings("null")
        public McpServerListResponse listMcpServers(AuthContext actor, int page, int pageSize) {
                syncSupport.requireSuperAdmin(actor);
                McpServerToolSyncSupport.validatePage(page, pageSize);
                long offset = (long) (page - 1) * pageSize;

                Long total = serverMapper.selectCount(
                                new LambdaQueryWrapper<McpServerEntity>()
                                                .isNull(McpServerEntity::getDeletedAt));
                long totalCount = total != null ? total : 0L;
                if (totalCount == 0L || offset >= totalCount) {
                        return new McpServerListResponse(List.of(), totalCount, page, pageSize);
                }

                List<McpServerEntity> rows = serverMapper.selectList(
                                new LambdaQueryWrapper<McpServerEntity>()
                                                .isNull(McpServerEntity::getDeletedAt)
                                                .orderByDesc(McpServerEntity::getUpdatedAt)
                                                .orderByDesc(McpServerEntity::getId)
                                                .last("LIMIT " + pageSize + " OFFSET " + offset));

                List<String> serverIds = rows.stream().map(McpServerEntity::getId).toList();
                Map<String, List<VisibilityGrant>> grantsMap = accessPolicyService
                                .listGrantsForResources(ResourceType.MCP_SERVER, serverIds);

                List<McpServerResponse> items = new ArrayList<>(rows.size());
                for (McpServerEntity row : rows) {
                        Map<String, String> decrypted = syncSupport.decryptSecrets(row);
                        List<VisibilityGrant> grants = grantsMap.getOrDefault(row.getId(), List.of());
                        items.add(McpServerToolSyncSupport.toServerResponse(row, decrypted.keySet(), grants));
                }
                return new McpServerListResponse(items, totalCount, page, pageSize);
        }

        /**
         * 管理员：读取单个未软删除 MCP Server 安全投影。
         */
        public McpServerResponse getMcpServer(AuthContext actor, String serverId) {
                syncSupport.requireSuperAdmin(actor);
                McpServerEntity row = syncSupport.loadActiveServer(serverId);
                Map<String, String> decrypted = syncSupport.decryptSecrets(row);
                List<VisibilityGrant> grants = accessPolicyService.listGrants(ResourceType.MCP_SERVER, serverId);
                return McpServerToolSyncSupport.toServerResponse(row, decrypted.keySet(), grants);
        }

        /**
         * 管理员：全量替换 MCP Server 配置、凭据、可见性与远端工具列表（带 config_version CAS）。
         */
        public McpServerResponse updateMcp(
                        AuthContext actor, String serverId, McpServerUpdateRequest request) {
                syncSupport.requireSuperAdmin(actor);
                if (request == null
                                || request.expectedConfigVersion() == null
                                || request.expectedConfigVersion() < 1) {
                        throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_request_invalid");
                }
                McpServerEntity existing = syncSupport.loadActiveServer(serverId);
                McpServerToolSyncSupport.ensureConfigVersion(existing, request.expectedConfigVersion());

                String normalizedName = McpModels.validateServerName(request.name());
                McpServerConfig config = request.toDomainConfig();
                Map<String, String> secrets = McpModels.validateAndNormalizeSecrets(config, request.secrets());
                ResolvedVisibilityConfig visibility = accessPolicyService.resolveAndValidateVisibility(
                                actor.user().id(),
                                ResourceType.MCP_SERVER,
                                request.parsedVisibilityScope(),
                                request.ownerDepartmentId(),
                                McpServerToolSyncSupport.toDomainGrants(request.visibilityGrants()),
                                false,
                                existing.toAccessTarget(),
                                false);

                List<PreparedTool> preparedTools = syncSupport.prepareTools(transportClient.discover(config, secrets));

                try {
                        return transactionTemplate.execute(
                                        status -> persistUpdatedServer(
                                                        actor,
                                                        serverId,
                                                        request.expectedConfigVersion(),
                                                        normalizedName,
                                                        config,
                                                        secrets,
                                                        visibility,
                                                        preparedTools));
                } catch (DataIntegrityViolationException ex) {
                        throw McpServerToolSyncSupport.mapIntegrityException(ex);
                }
        }

        private McpServerResponse persistUpdatedServer(
                        AuthContext actor,
                        String serverId,
                        int expectedVersion,
                        String normalizedName,
                        McpServerConfig config,
                        Map<String, String> secrets,
                        ResolvedVisibilityConfig visibility,
                        List<PreparedTool> preparedTools) {
                syncSupport.requireAdminInTransaction(actor);
                McpServerEntity locked = syncSupport.lockActiveServer(serverId, expectedVersion);
                Instant now = clock.instant();
                locked.setName(normalizedName);
                locked.setTransport(config.transport());
                locked.setConfig(config);
                syncSupport.applySealedSecrets(locked, serverId, config.secretPurpose(), secrets);
                locked.setVisibilityScope(visibility.visibilityScope());
                locked.setOwnerDepartmentId(visibility.ownerDepartmentId());
                locked.setToolsDiscoveredAt(now);
                locked.setUpdatedAt(now);
                locked.setConfigVersion(locked.getConfigVersion() + 1);
                serverMapper.updateById(locked);

                syncSupport.alignServerToolsInTx(serverId, preparedTools, now);
                List<VisibilityGrant> grants = accessPolicyService.replaceResourceGrants(
                                ResourceType.MCP_SERVER, serverId, visibility.grants());
                return McpServerToolSyncSupport.toServerResponse(locked, secrets.keySet(), grants);
        }

        /**
         * 管理员：局部更新 MCP Server；支持 secrets_upsert/secrets_remove 保留未提及的原密文，并可选触发重发现。
         */
        public McpServerResponse patchMcp(
                        AuthContext actor, String serverId, McpServerPatchRequest patch) {
                syncSupport.requireSuperAdmin(actor);
                if (patch == null || !patch.hasMutation()) {
                        throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
                }
                McpServerEntity existing = syncSupport.loadActiveServer(serverId);
                McpServerToolSyncSupport.ensureConfigVersion(existing, patch.expectedConfigVersion());

                PatchPlan plan = buildPatchPlan(actor, existing, patch);
                try {
                        return transactionTemplate.execute(
                                        status -> persistPatchedServer(
                                                        actor, serverId, patch.expectedConfigVersion(), plan));
                } catch (DataIntegrityViolationException ex) {
                        throw McpServerToolSyncSupport.mapIntegrityException(ex);
                }
        }

        private record PatchPlan(
                        String finalName,
                        McpServerConfig finalConfig,
                        Map<String, String> validatedSecrets,
                        boolean finalEnabled,
                        ResolvedVisibilityConfig visibility,
                        List<PreparedTool> preparedTools) {
        }

        private PatchPlan buildPatchPlan(
                        AuthContext actor, McpServerEntity existing, McpServerPatchRequest patch) {
                McpServerConfig currentConfig = existing.requireConfig();
                Map<String, String> currentSecrets = syncSupport.decryptSecrets(existing);
                String finalName = patch.name() != null
                                ? McpModels.validateServerName(patch.name())
                                : existing.getName();
                McpServerConfig finalConfig = patch.config() != null
                                ? McpModels.mergeServerConfig(currentConfig, patch.config())
                                : currentConfig;
                Map<String, String> mergedSecrets = McpModels.mergeSecrets(
                                currentSecrets,
                                finalConfig.transport(),
                                patch.secretsUpsert(),
                                patch.secretsRemove());
                Map<String, String> validatedSecrets = McpModels.validateAndNormalizeSecrets(finalConfig,
                                mergedSecrets);
                ResolvedVisibilityConfig visibility = McpServerToolSyncSupport.resolvePatchVisibility(
                                accessPolicyService, actor, existing, patch);
                List<PreparedTool> preparedTools = null;
                if (patch.rediscover()) {
                        List<DiscoveredMcpTool> discovered = transportClient.discover(finalConfig, validatedSecrets);
                        preparedTools = syncSupport.prepareTools(discovered);
                }
                boolean finalEnabled = patch.enabled() != null
                                ? Boolean.TRUE.equals(patch.enabled())
                                : Boolean.TRUE.equals(existing.getEnabled());
                return new PatchPlan(
                                finalName, finalConfig, validatedSecrets, finalEnabled, visibility, preparedTools);
        }

        private McpServerResponse persistPatchedServer(
                        AuthContext actor, String serverId, int expectedVersion, PatchPlan plan) {
                syncSupport.requireAdminInTransaction(actor);
                McpServerEntity locked = syncSupport.lockActiveServer(serverId, expectedVersion);
                Instant now = clock.instant();
                locked.setName(plan.finalName());
                locked.setConfig(plan.finalConfig());
                syncSupport.applySealedSecrets(
                                locked, serverId, plan.finalConfig().secretPurpose(), plan.validatedSecrets());
                locked.setEnabled(plan.finalEnabled());
                if (plan.visibility() != null) {
                        locked.setVisibilityScope(plan.visibility().visibilityScope());
                        locked.setOwnerDepartmentId(plan.visibility().ownerDepartmentId());
                }
                if (plan.preparedTools() != null) {
                        syncSupport.alignServerToolsInTx(serverId, plan.preparedTools(), now);
                        locked.setToolsDiscoveredAt(now);
                }
                locked.setUpdatedAt(now);
                locked.setConfigVersion(locked.getConfigVersion() + 1);
                serverMapper.updateById(locked);

                List<VisibilityGrant> grants = plan.visibility() != null && plan.visibility().grants() != null
                                ? accessPolicyService.replaceResourceGrants(
                                                ResourceType.MCP_SERVER, serverId, plan.visibility().grants())
                                : accessPolicyService.listGrants(ResourceType.MCP_SERVER, serverId);
                return McpServerToolSyncSupport.toServerResponse(
                                locked, plan.validatedSecrets().keySet(), grants);
        }

        /**
         * 管理员：原子切换 MCP Server 启停状态并递增配置版本号。
         */
        public McpServerResponse setMcpEnabled(
                        AuthContext actor, String serverId, Boolean enabled, Integer expectedConfigVersion) {
                syncSupport.requireSuperAdmin(actor);
                if (enabled == null || (expectedConfigVersion != null && expectedConfigVersion < 1)) {
                        throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
                }
                return transactionTemplate.execute(
                                status -> {
                                        syncSupport.requireAdminInTransaction(actor);
                                        McpServerEntity locked = syncSupport.lockActiveServer(serverId,
                                                        expectedConfigVersion);
                                        Instant now = clock.instant();
                                        locked.setEnabled(enabled);
                                        locked.setUpdatedAt(now);
                                        locked.setConfigVersion(locked.getConfigVersion() + 1);
                                        serverMapper.updateById(locked);

                                        Map<String, String> decrypted = syncSupport.decryptSecrets(locked);
                                        List<VisibilityGrant> grants = accessPolicyService
                                                        .listGrants(ResourceType.MCP_SERVER, serverId);
                                        return McpServerToolSyncSupport.toServerResponse(
                                                        locked, decrypted.keySet(), grants);
                                });
        }

        /**
         * 管理员：使用已存加密凭据独立重发现远端工具，并在事务内按 remote_name 增量对齐。
         */
        public McpServerResponse rediscoverMcp(AuthContext actor, String serverId) {
                syncSupport.requireSuperAdmin(actor);
                McpServerEntity existing = syncSupport.loadActiveServer(serverId);
                int readVersion = existing.getConfigVersion();
                McpServerConfig config = existing.requireConfig();
                Map<String, String> secrets = syncSupport.decryptSecrets(existing);

                // 事务外远端发现，避免占用 DB 连接与行锁
                List<PreparedTool> preparedTools = syncSupport.prepareTools(transportClient.discover(config, secrets));

                try {
                        return transactionTemplate.execute(
                                        status -> {
                                                syncSupport.requireAdminInTransaction(actor);
                                                McpServerEntity locked = syncSupport.lockActiveServer(serverId,
                                                                readVersion);
                                                Instant now = clock.instant();
                                                syncSupport.alignServerToolsInTx(serverId, preparedTools, now);
                                                locked.setToolsDiscoveredAt(now);
                                                locked.setUpdatedAt(now);
                                                locked.setConfigVersion(locked.getConfigVersion() + 1);
                                                serverMapper.updateById(locked);

                                                List<VisibilityGrant> grants = accessPolicyService
                                                                .listGrants(ResourceType.MCP_SERVER, serverId);
                                                return McpServerToolSyncSupport.toServerResponse(
                                                                locked, secrets.keySet(), grants);
                                        });
                } catch (DataIntegrityViolationException ex) {
                        throw McpServerToolSyncSupport.mapIntegrityException(ex);
                }
        }

        /**
         * 管理员：软删除 MCP Server、清空密文三元组、删除名下全部工具并清理可见性授权（支持后续同名复用）。
         */
        @SuppressWarnings("null")
        public void unregisterMcp(AuthContext actor, String serverId) {
                syncSupport.requireSuperAdmin(actor);
                transactionTemplate.executeWithoutResult(
                                status -> {
                                        syncSupport.requireAdminInTransaction(actor);
                                        McpServerEntity locked = syncSupport.lockActiveServer(serverId, null);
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
                                        locked.setSecretsKeyVersion(null);
                                        serverMapper.updateById(locked);
                                });
        }

        /**
         * 管理员：分页读取指定未软删 Server 名下的工具来源投影。
         */
        @SuppressWarnings("null")
        public McpServerToolListResponse listServerTools(
                        AuthContext actor, String serverId, int page, int pageSize) {
                syncSupport.requireSuperAdmin(actor);
                McpServerToolSyncSupport.validatePage(page, pageSize);
                syncSupport.loadActiveServer(serverId);
                long offset = (long) (page - 1) * pageSize;

                Long total = toolMapper.selectCount(
                                new LambdaQueryWrapper<McpToolEntity>()
                                                .eq(McpToolEntity::getServerId, serverId));
                long totalCount = total != null ? total : 0L;
                if (totalCount == 0L || offset >= totalCount) {
                        return new McpServerToolListResponse(List.of(), totalCount, page, pageSize);
                }
                List<McpToolEntity> rows = toolMapper.selectList(
                                new LambdaQueryWrapper<McpToolEntity>()
                                                .eq(McpToolEntity::getServerId, serverId)
                                                .orderByAsc(McpToolEntity::getCreatedAt)
                                                .orderByAsc(McpToolEntity::getId)
                                                .last("LIMIT " + pageSize + " OFFSET " + offset));
                List<McpServerToolResponse> items = rows.stream().map(McpModels::toServerToolResponse).toList();
                return new McpServerToolListResponse(items, totalCount, page, pageSize);
        }

        public Map<String, String> decryptServerSecrets(McpServerEntity row) {
                return syncSupport.decryptSecrets(row);
        }
}
