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
import com.athena.common.enums.ToolSideEffectLevel;
import com.athena.config.properties.McpProperties;
import com.athena.mcp.client.McpTransportClient;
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
import com.athena.mcp.model.McpModels.McpServerCreateRequest;
import com.athena.mcp.model.McpModels.McpServerListResponse;
import com.athena.mcp.model.McpModels.McpServerPatchRequest;
import com.athena.mcp.model.McpModels.McpServerResponse;
import com.athena.mcp.model.McpModels.McpServerToolListResponse;
import com.athena.mcp.model.McpModels.McpServerToolResponse;
import com.athena.mcp.model.McpModels.McpServerUpdateRequest;
import com.athena.mcp.model.McpModels.McpStdioConfigResponse;
import com.athena.mcp.model.McpModels.StdioConfig;
import com.athena.mcp.model.McpModels.StreamableHttpConfig;
import com.athena.security.crypto.SecretCipher;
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
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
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
                        SuperAdminSessionVerifier sessionVerifier,
                        TransactionTemplate transactionTemplate,
                        McpProperties mcpProperties,
                        Clock clock) {
                this(
                                serverMapper,
                                toolMapper,
                                accessPolicyService,
                                transportClient,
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
                        SuperAdminSessionVerifier sessionVerifier,
                        TransactionTemplate transactionTemplate,
                        SecretCipher secretCipher,
                        Function<String, String> idFactory,
                        Clock clock) {
                this.serverMapper = serverMapper;
                this.toolMapper = toolMapper;
                this.accessPolicyService = accessPolicyService;
                this.transportClient = transportClient;
                this.transactionTemplate = transactionTemplate;
                this.sessionVerifier = sessionVerifier;
                this.secretCipher = secretCipher;
                this.idFactory = idFactory;
                this.clock = clock;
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
                Map<String, String> secrets = McpModels.validateAndNormalizeSecrets(config, request.secrets());
                ResolvedVisibilityConfig visibility = accessPolicyService.resolveAndValidateVisibility(
                                actor.user().id(),
                                ResourceType.MCP_SERVER,
                                request.parsedVisibilityScope(),
                                request.ownerDepartmentId(),
                                toDomainGrants(request.visibilityGrants()),
                                true,
                                null,
                                false);

                String serverId = idFactory.apply("mcp");
                // 事务外执行远端工具发现，避免长耗时 I/O 持有数据库连接与行锁
                List<PreparedTool> preparedTools =
                        prepareTools(transportClient.discover(serverId, config, secrets));

                return executeAdminTx(
                                actor,
                                true,
                                () -> persistRegisteredServer(
                                                actor,
                                                serverId,
                                                normalizedName,
                                                config,
                                                secrets,
                                                visibility,
                                                preparedTools));
        }

        private McpServerResponse persistRegisteredServer(
                        AuthContext actor,
                        String serverId,
                        String normalizedName,
                        McpServerConfig config,
                        Map<String, String> secrets,
                        ResolvedVisibilityConfig visibility,
                        List<PreparedTool> preparedTools) {
                Instant now = clock.instant();
                McpServerEntity entity = new McpServerEntity();
                entity.setId(serverId);
                entity.setName(normalizedName);
                entity.setTransport(config.transport());
                entity.setConfig(config);
                applySealedSecrets(entity, serverId, config.secretPurpose(), secrets);
                entity.setConfigVersion(1);
                entity.setEnabled(true);
                entity.setVisibilityScope(visibility.visibilityScope());
                entity.setOwnerDepartmentId(visibility.ownerDepartmentId());
                entity.setCreatedBy(actor.user().id());
                entity.setCreatedAt(now);
                entity.setUpdatedAt(now);
                entity.setToolsDiscoveredAt(now);
                serverMapper.insert(entity);

                insertTools(serverId, preparedTools, now);
                List<VisibilityGrant> grants = accessPolicyService.replaceResourceGrants(
                                ResourceType.MCP_SERVER, serverId, visibility.grants());
                return toServerResponse(entity, secrets.keySet(), grants);
        }

        /**
         * 管理员：分页列出未软删除 MCP Server 安全投影（不含明文秘密）。
         */
        @SuppressWarnings("null")
        public McpServerListResponse listMcpServers(AuthContext actor, int page, int pageSize) {
                requireSuperAdmin(actor);
                validatePage(page, pageSize);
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
                List<VisibilityGrant> grants = accessPolicyService.listGrants(ResourceType.MCP_SERVER, serverId);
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
                ensureConfigVersion(existing, request.expectedConfigVersion());

                String normalizedName = McpModels.validateServerName(request.name());
                McpServerConfig config = request.toDomainConfig();
                Map<String, String> secrets = McpModels.validateAndNormalizeSecrets(config, request.secrets());
                ResolvedVisibilityConfig visibility = accessPolicyService.resolveAndValidateVisibility(
                                actor.user().id(),
                                ResourceType.MCP_SERVER,
                                request.parsedVisibilityScope(),
                                request.ownerDepartmentId(),
                                toDomainGrants(request.visibilityGrants()),
                                false,
                                existing.toAccessTarget(),
                                false);

                List<PreparedTool> preparedTools =
                        prepareTools(transportClient.discover(serverId, config, secrets));

                return executeAdminTx(
                                actor,
                                true,
                                () -> persistUpdatedServer(
                                                serverId,
                                                request.expectedConfigVersion(),
                                                normalizedName,
                                                config,
                                                secrets,
                                                visibility,
                                                preparedTools));
        }

        private McpServerResponse persistUpdatedServer(
                        String serverId,
                        int expectedVersion,
                        String normalizedName,
                        McpServerConfig config,
                        Map<String, String> secrets,
                        ResolvedVisibilityConfig visibility,
                        List<PreparedTool> preparedTools) {
                McpServerEntity locked = lockActiveServer(serverId, expectedVersion);
                Instant now = clock.instant();
                locked.setName(normalizedName);
                locked.setTransport(config.transport());
                locked.setConfig(config);
                applySealedSecrets(locked, serverId, config.secretPurpose(), secrets);
                locked.setVisibilityScope(visibility.visibilityScope());
                locked.setOwnerDepartmentId(visibility.ownerDepartmentId());
                locked.setToolsDiscoveredAt(now);
                locked.setUpdatedAt(now);
                locked.setConfigVersion(locked.getConfigVersion() + 1);
                serverMapper.updateById(locked);

                alignServerToolsInTx(serverId, preparedTools, now);
                List<VisibilityGrant> grants = accessPolicyService.replaceResourceGrants(
                                ResourceType.MCP_SERVER, serverId, visibility.grants());
                evictServerSessionsAfterCommit(serverId);
                return toServerResponse(locked, secrets.keySet(), grants);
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
                ensureConfigVersion(existing, patch.expectedConfigVersion());

                PatchPlan plan = buildPatchPlan(actor, existing, patch);
                return executeAdminTx(
                                actor,
                                true,
                                () -> persistPatchedServer(serverId, patch.expectedConfigVersion(), plan));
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
                Map<String, String> currentSecrets = decryptSecrets(existing);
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
                ResolvedVisibilityConfig visibility = resolvePatchVisibility(
                                accessPolicyService, actor, existing, patch);
                List<PreparedTool> preparedTools = null;
                if (patch.rediscover()) {
                        List<DiscoveredMcpTool> discovered =
                                transportClient.discover(existing.getId(), finalConfig, validatedSecrets);
                        preparedTools = prepareTools(discovered);
                }
                boolean finalEnabled = patch.enabled() != null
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
                        alignServerToolsInTx(serverId, plan.preparedTools(), now);
                        locked.setToolsDiscoveredAt(now);
                }
                locked.setUpdatedAt(now);
                locked.setConfigVersion(locked.getConfigVersion() + 1);
                serverMapper.updateById(locked);

                List<VisibilityGrant> grants = plan.visibility() != null && plan.visibility().grants() != null
                                ? accessPolicyService.replaceResourceGrants(
                                                ResourceType.MCP_SERVER, serverId, plan.visibility().grants())
                                : accessPolicyService.listGrants(ResourceType.MCP_SERVER, serverId);
                evictServerSessionsAfterCommit(serverId);
                return toServerResponse(
                                locked, plan.validatedSecrets().keySet(), grants);
        }

        /**
         * 管理员：原子切换 MCP Server 启停状态并递增配置版本号。
         */
        public McpServerResponse setMcpEnabled(
                        AuthContext actor, String serverId, Boolean enabled, Integer expectedConfigVersion) {
                requireSuperAdmin(actor);
                if (enabled == null || (expectedConfigVersion != null && expectedConfigVersion < 1)) {
                        throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_config_invalid");
                }
                return executeAdminTx(
                                actor,
                                false,
                                () -> {
                                        McpServerEntity locked = lockActiveServer(serverId,
                                                        expectedConfigVersion);
                                        Instant now = clock.instant();
                                        locked.setEnabled(enabled);
                                        locked.setUpdatedAt(now);
                                        locked.setConfigVersion(locked.getConfigVersion() + 1);
                                        serverMapper.updateById(locked);

                                        if (!enabled) {
                                                evictServerSessionsAfterCommit(serverId);
                                        }
                                        Map<String, String> decrypted = decryptSecrets(locked);
                                        List<VisibilityGrant> grants = accessPolicyService
                                                        .listGrants(ResourceType.MCP_SERVER, serverId);
                                        return toServerResponse(
                                                        locked, decrypted.keySet(), grants);
                                });
        }

        /**
         * 管理员：使用已存加密凭据独立重发现远端工具，并在事务内按 remote_name 增量对齐。
         */
        public McpServerResponse rediscoverMcp(AuthContext actor, String serverId) {
                requireSuperAdmin(actor);
                McpServerEntity existing = loadActiveServer(serverId);
                int readVersion = existing.getConfigVersion();
                McpServerConfig config = existing.requireConfig();
                Map<String, String> secrets = decryptSecrets(existing);

                // 事务外远端发现，避免占用 DB 连接与行锁
                List<PreparedTool> preparedTools =
                        prepareTools(transportClient.discover(serverId, config, secrets));

                return executeAdminTx(
                                actor,
                                true,
                                () -> {
                                        McpServerEntity locked = lockActiveServer(serverId,
                                                        readVersion);
                                        Instant now = clock.instant();
                                        alignServerToolsInTx(serverId, preparedTools, now);
                                        locked.setToolsDiscoveredAt(now);
                                        locked.setUpdatedAt(now);
                                        locked.setConfigVersion(locked.getConfigVersion() + 1);
                                        serverMapper.updateById(locked);

                                        List<VisibilityGrant> grants = accessPolicyService
                                                        .listGrants(ResourceType.MCP_SERVER, serverId);
                                        return toServerResponse(
                                                        locked, secrets.keySet(), grants);
                                });
        }

        /**
         * 管理员：软删除 MCP Server、清空密文三元组、删除名下全部工具并清理可见性授权（支持后续同名复用）。
         */
        @SuppressWarnings("null")
        public void unregisterMcp(AuthContext actor, String serverId) {
                requireSuperAdmin(actor);
                executeAdminTx(
                                actor,
                                false,
                                () -> {
                                        McpServerEntity locked = lockActiveServer(serverId, null);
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
                                        evictServerSessionsAfterCommit(serverId);
                                        return null;
                                });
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
                } else {
                        transportClient.evictServerSessions(serverId);
                }
        }

        /**
         * 管理员：分页读取指定未软删 Server 名下的工具来源投影。
         */
        @SuppressWarnings("null")
        public McpServerToolListResponse listServerTools(
                        AuthContext actor, String serverId, int page, int pageSize) {
                requireSuperAdmin(actor);
                validatePage(page, pageSize);
                loadActiveServer(serverId);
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
                return decryptSecrets(row);
        }

        private <T> T executeAdminTx(AuthContext actor, boolean mapIntegrity, Supplier<T> action) {
                try {
                        return transactionTemplate.execute(
                                        status -> {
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

        private record PreparedTool(
                        String toolId,
                        String functionName,
                        String remoteName,
                        String description,
                        Map<String, Object> inputSchema,
                        Map<String, Object> outputSchema,
                        ToolSideEffectLevel sideEffectLevel) {
        }

        private List<PreparedTool> prepareTools(List<DiscoveredMcpTool> discovered) {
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
                                                        tool.outputSchema(),
                                                        McpModels.normalizeSideEffectLevel(tool.sideEffectLevel())));
                }
                return prepared;
        }

        private static final int TOOL_WRITE_BATCH_SIZE = 200;

        private void insertTools(String serverId, List<PreparedTool> preparedTools, Instant createdAt) {
                if (preparedTools == null || preparedTools.isEmpty()) {
                        return;
                }
                List<McpToolEntity> entities = new ArrayList<>(preparedTools.size());
                for (PreparedTool tool : preparedTools) {
                        entities.add(newToolEntity(serverId, tool, createdAt));
                }
                insertToolEntitiesBatch(entities);
        }

        private void insertToolEntitiesBatch(List<McpToolEntity> entities) {
                for (int start = 0; start < entities.size(); start += TOOL_WRITE_BATCH_SIZE) {
                        int end = Math.min(start + TOOL_WRITE_BATCH_SIZE, entities.size());
                        toolMapper.insertBatch(entities.subList(start, end));
                }
        }

        /**
         * 按 remote_name 增量对齐工具快照：无损保留既有工具 ID、function_name、审批开关及业务展示元信息。
         */
        @SuppressWarnings("null")
        private void alignServerToolsInTx(String serverId, List<PreparedTool> desiredTools, Instant now) {
                List<McpToolEntity> existingRows = toolMapper.selectList(
                                new LambdaQueryWrapper<McpToolEntity>()
                                                .eq(McpToolEntity::getServerId, serverId));
                Map<String, McpToolEntity> existingByRemote = new HashMap<>(existingRows.size());
                Set<String> desiredRemoteNames = new HashSet<>(desiredTools.size());
                for (PreparedTool pt : desiredTools) {
                        desiredRemoteNames.add(pt.remoteName());
                }
                List<String> obsoleteToolIds = new ArrayList<>();
                for (McpToolEntity old : existingRows) {
                        if (!desiredRemoteNames.contains(old.getRemoteName())) {
                                obsoleteToolIds.add(old.getId());
                        } else {
                                existingByRemote.put(old.getRemoteName(), old);
                        }
                }
                if (!obsoleteToolIds.isEmpty()) {
                        for (int start = 0; start < obsoleteToolIds.size(); start += TOOL_WRITE_BATCH_SIZE) {
                                int end = Math.min(start + TOOL_WRITE_BATCH_SIZE, obsoleteToolIds.size());
                                toolMapper.delete(
                                                new LambdaQueryWrapper<McpToolEntity>()
                                                                .in(McpToolEntity::getId, obsoleteToolIds.subList(start, end)));
                        }
                }
                List<McpToolEntity> toolsToInsert = new ArrayList<>();
                List<McpToolEntity> toolsToUpdate = new ArrayList<>();
                for (PreparedTool tool : desiredTools) {
                        McpToolEntity existing = existingByRemote.get(tool.remoteName());
                        if (existing == null) {
                                toolsToInsert.add(newToolEntity(serverId, tool, now));
                        } else {
                                // 仅更新描述、输入/输出 Schema 以及缺失时的默认副作用等级，
                                // 避免整行写回覆盖管理员并发保存的审批开关与中文审批展示元信息
                                existing.setDescription(tool.description());
                                existing.setInputSchema(tool.inputSchema());
                                existing.setOutputSchema(tool.outputSchema());
                                toolsToUpdate.add(existing);
                        }
                }
                for (int start = 0; start < toolsToUpdate.size(); start += TOOL_WRITE_BATCH_SIZE) {
                        int end = Math.min(start + TOOL_WRITE_BATCH_SIZE, toolsToUpdate.size());
                        toolMapper.updateDiscoveredFieldsBatch(toolsToUpdate.subList(start, end));
                }
                if (!toolsToInsert.isEmpty()) {
                        insertToolEntitiesBatch(toolsToInsert);
                }
        }

        private static McpToolEntity newToolEntity(String serverId, PreparedTool tool, Instant createdAt) {
                McpToolEntity entity = new McpToolEntity();
                entity.setId(tool.toolId());
                entity.setServerId(serverId);
                entity.setRemoteName(tool.remoteName());
                entity.setFunctionName(tool.functionName());
                entity.setDescription(tool.description());
                entity.setInputSchema(tool.inputSchema());
                entity.setOutputSchema(tool.outputSchema());
                entity.setRequiresApproval(false);
                entity.setBoundToMainAgent(false);
                entity.setSideEffectLevel(McpModels.normalizeSideEffectLevel(tool.sideEffectLevel()));
                entity.setDisplayName(null);
                entity.setApprovalSummaryTemplate(null);
                entity.setParameterLabels(Map.of());
                entity.setResultLabels(Map.of());
                entity.setCreatedAt(createdAt);
                return entity;
        }

        private void applySealedSecrets(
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

        private Map<String, String> decryptSecrets(McpServerEntity row) {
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
        private McpServerEntity loadActiveServer(String serverId) {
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
        private static List<VisibilityGrantInput> toDomainGrants(
                        List<McpModels.VisibilityGrantRequest> requests) {
                if (requests == null) {
                        return null;
                }
                return requests.stream().map(McpModels.VisibilityGrantRequest::toDomain).toList();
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
