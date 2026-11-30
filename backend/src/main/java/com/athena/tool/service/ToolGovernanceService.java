package com.athena.tool.service;

import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.service.AccessPolicyService;
import com.athena.access.model.ResourceType;
import com.athena.access.model.VisibilityScope;
import com.athena.auth.entity.AuthSessionEntity;
import com.athena.auth.mapper.AuthSessionMapper;
import com.athena.mcp.entity.McpServerEntity;
import com.athena.mcp.mapper.McpServerMapper;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.security.model.AuthContext;
import com.athena.security.model.UserRole;
import com.athena.tool.model.ToolModels.AdminToolListResponse;
import com.athena.tool.model.ToolModels.AdminToolResponse;
import com.athena.tool.model.ToolModels.PublicToolListResponse;
import com.athena.tool.model.ToolModels.PublicToolResponse;
import com.athena.tool.model.ToolModels.ToolBatchApprovalRequest;
import com.athena.tool.model.ToolModels.ToolMetadataPatch;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import com.athena.tool.model.ToolModels;

/**
 * 工具目录查询与管理员审批治理服务（对齐 Athena_v2 app/tool/manager.py 工具治理部分）。
 */
@Service
public class ToolGovernanceService {

    private final McpServerMapper serverMapper;
    private final McpToolMapper toolMapper;
    private final AccessPolicyService accessPolicyService;
    private final AuthSessionMapper authSessionMapper;
    private final UserMapper userMapper;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    @Autowired
    public ToolGovernanceService(
            McpServerMapper serverMapper,
            McpToolMapper toolMapper,
            AccessPolicyService accessPolicyService,
            AuthSessionMapper authSessionMapper,
            UserMapper userMapper,
            TransactionTemplate transactionTemplate) {
        this(
                serverMapper,
                toolMapper,
                accessPolicyService,
                authSessionMapper,
                userMapper,
                transactionTemplate,
                Clock.systemUTC());
    }

    ToolGovernanceService(
            McpServerMapper serverMapper,
            McpToolMapper toolMapper,
            AccessPolicyService accessPolicyService,
            AuthSessionMapper authSessionMapper,
            UserMapper userMapper,
            TransactionTemplate transactionTemplate,
            Clock clock) {
        this.serverMapper = serverMapper;
        this.toolMapper = toolMapper;
        this.accessPolicyService = accessPolicyService;
        this.authSessionMapper = authSessionMapper;
        this.userMapper = userMapper;
        this.transactionTemplate = transactionTemplate;
        this.clock = clock;
    }

    /**
     * 普通用户：按 AccessPolicyService 实时权限与启用状态过滤读取可用工具目录（收口内部标识与 Schema）。
     */
    public PublicToolListResponse listPublicTools(AuthContext actor, int page, int pageSize) {
        requireActiveUser(actor);
        validatePage(page, pageSize);

        List<McpServerEntity> enabledServers =
                serverMapper.selectList(
                        new LambdaQueryWrapper<McpServerEntity>()
                                .eq(McpServerEntity::getEnabled, true)
                                .isNull(McpServerEntity::getDeletedAt));
        if (enabledServers.isEmpty()) {
            return new PublicToolListResponse(List.of(), 0L, page, pageSize);
        }

        List<ResourceAccessTarget> candidates =
                enabledServers.stream().map(ToolGovernanceService::toAccessTarget).toList();
        List<ResourceAccessTarget> readable =
                accessPolicyService.filterReadableTargets(
                        actor.user().id(), ResourceType.MCP_SERVER, candidates);
        if (readable.isEmpty()) {
            return new PublicToolListResponse(List.of(), 0L, page, pageSize);
        }

        List<String> readableServerIds =
                readable.stream().map(ResourceAccessTarget::resourceId).toList();
        long offset = (long) (page - 1) * pageSize;

        Long total =
                toolMapper.selectCount(
                        new LambdaQueryWrapper<McpToolEntity>()
                                .in(McpToolEntity::getServerId, readableServerIds));
        long totalCount = total != null ? total : 0L;
        if (totalCount == 0L || offset >= totalCount) {
            return new PublicToolListResponse(List.of(), totalCount, page, pageSize);
        }

        List<McpToolEntity> rows =
                toolMapper.selectList(
                        new LambdaQueryWrapper<McpToolEntity>()
                                .in(McpToolEntity::getServerId, readableServerIds)
                                .orderByAsc(McpToolEntity::getCreatedAt)
                                .orderByAsc(McpToolEntity::getId)
                                .last("LIMIT " + pageSize + " OFFSET " + offset));
        List<PublicToolResponse> items = rows.stream().map(ToolModels::toPublicResponse).toList();
        return new PublicToolListResponse(items, totalCount, page, pageSize);
    }

    /**
     * 普通用户：读取单个可读且所属 Server 已启用的工具投影；不可读或已停用返回 404。
     */
    public PublicToolResponse getPublicTool(AuthContext actor, String toolId) {
        requireActiveUser(actor);
        if (toolId == null || toolId.isBlank()) {
            throw new DomainException(HttpStatus.NOT_FOUND, "mcp_tool_not_found");
        }
        McpToolEntity tool = toolMapper.selectById(toolId);
        if (tool == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "mcp_tool_not_found");
        }
        McpServerEntity server =
                serverMapper.selectOne(
                        new LambdaQueryWrapper<McpServerEntity>()
                                .eq(McpServerEntity::getId, tool.getServerId())
                                .eq(McpServerEntity::getEnabled, true)
                                .isNull(McpServerEntity::getDeletedAt));
        if (server == null
                || !accessPolicyService.canReadTarget(
                        actor.user().id(), toAccessTarget(server))) {
            throw new DomainException(HttpStatus.NOT_FOUND, "mcp_tool_not_found");
        }
        return ToolModels.toPublicResponse(tool);
    }

    /**
     * 管理员：分页读取全部未软删 Server 名下的工具来源与审批配置投影。
     */
    public AdminToolListResponse listAdminTools(AuthContext actor, int page, int pageSize) {
        requireSuperAdmin(actor);
        validatePage(page, pageSize);

        List<McpServerEntity> activeServers =
                serverMapper.selectList(
                        new LambdaQueryWrapper<McpServerEntity>()
                                .isNull(McpServerEntity::getDeletedAt));
        if (activeServers.isEmpty()) {
            return new AdminToolListResponse(List.of(), 0L, page, pageSize);
        }
        List<String> activeServerIds = activeServers.stream().map(McpServerEntity::getId).toList();
        long offset = (long) (page - 1) * pageSize;

        Long total =
                toolMapper.selectCount(
                        new LambdaQueryWrapper<McpToolEntity>()
                                .in(McpToolEntity::getServerId, activeServerIds));
        long totalCount = total != null ? total : 0L;
        if (totalCount == 0L || offset >= totalCount) {
            return new AdminToolListResponse(List.of(), totalCount, page, pageSize);
        }

        List<McpToolEntity> rows =
                toolMapper.selectList(
                        new LambdaQueryWrapper<McpToolEntity>()
                                .in(McpToolEntity::getServerId, activeServerIds)
                                .orderByAsc(McpToolEntity::getCreatedAt)
                                .orderByAsc(McpToolEntity::getId)
                                .last("LIMIT " + pageSize + " OFFSET " + offset));
        List<AdminToolResponse> items = rows.stream().map(ToolModels::toAdminResponse).toList();
        return new AdminToolListResponse(items, totalCount, page, pageSize);
    }

    /**
     * 管理员：读取单个未软删 Server 名下的工具详情。
     */
    public AdminToolResponse getAdminTool(AuthContext actor, String toolId) {
        requireSuperAdmin(actor);
        if (toolId == null || toolId.isBlank()) {
            throw new DomainException(HttpStatus.NOT_FOUND, "mcp_tool_not_found");
        }
        McpToolEntity tool = toolMapper.selectById(toolId);
        if (tool == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "mcp_tool_not_found");
        }
        McpServerEntity server =
                serverMapper.selectOne(
                        new LambdaQueryWrapper<McpServerEntity>()
                                .eq(McpServerEntity::getId, tool.getServerId())
                                .isNull(McpServerEntity::getDeletedAt));
        if (server == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "mcp_tool_not_found");
        }
        return ToolModels.toAdminResponse(tool);
    }

    /**
     * 管理员：局部更新单个工具的审批开关及业务展示元信息（事务内复核超管会话并加行锁）。
     */
    public AdminToolResponse updateToolMetadata(
            AuthContext actor, String toolId, ToolMetadataPatch patch) {
        requireSuperAdmin(actor);
        if (toolId == null || toolId.isEmpty() || toolId.length() > 64 || patch == null || !patch.hasUpdates()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_tool_policy_invalid");
        }
        if (patch.requiresApprovalSet() && patch.requiresApproval() == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_tool_policy_invalid");
        }

        String normalizedDisplayName =
                patch.displayNameSet()
                        ? ToolModels.validateDisplayName(patch.displayName())
                        : null;
        String normalizedTemplate =
                patch.approvalSummaryTemplateSet()
                        ? ToolModels.validateApprovalSummaryTemplate(
                                patch.approvalSummaryTemplate())
                        : null;
        Map<String, String> normalizedParamLabels =
                patch.parameterLabelsSet()
                        ? ToolModels.validateLabelsMapping(patch.parameterLabels())
                        : null;
        Map<String, String> normalizedResultLabels =
                patch.resultLabelsSet()
                        ? ToolModels.validateLabelsMapping(patch.resultLabels())
                        : null;

        return transactionTemplate.execute(
                status -> {
                    requireAdminInTransaction(actor);
                    McpToolEntity locked = toolMapper.selectActiveByIdForUpdate(toolId);
                    if (locked == null) {
                        throw new DomainException(HttpStatus.NOT_FOUND, "mcp_tool_not_found");
                    }
                    if (patch.requiresApprovalSet()) {
                        locked.setRequiresApproval(patch.requiresApproval());
                    }
                    if (patch.displayNameSet()) {
                        locked.setDisplayName(normalizedDisplayName);
                    }
                    if (patch.approvalSummaryTemplateSet()) {
                        locked.setApprovalSummaryTemplate(normalizedTemplate);
                    }
                    if (patch.parameterLabelsSet()) {
                        locked.setParameterLabelsJson(
                                ToolModels.toObjectMap(normalizedParamLabels));
                    }
                    if (patch.resultLabelsSet()) {
                        locked.setResultLabelsJson(
                                ToolModels.toObjectMap(normalizedResultLabels));
                    }
                    toolMapper.updateById(locked);
                    return ToolModels.toAdminResponse(locked);
                });
    }

    /**
     * 管理员：单事务原子批量切换 1..100 个工具的审批开关，事务内复核超管会话并按 ID 排序加行锁；任一工具缺失则整批回滚。
     */
    public List<AdminToolResponse> batchUpdateToolApproval(
            AuthContext actor, ToolBatchApprovalRequest request) {
        requireSuperAdmin(actor);
        if (request == null
                || request.toolIds() == null
                || request.requiresApproval() == null
                || request.toolIds().isEmpty()
                || request.toolIds().size() > 100) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_tool_policy_invalid");
        }
        List<String> orderedIds = request.toolIds();
        Set<String> seen = new HashSet<>(orderedIds.size());
        for (String id : orderedIds) {
            if (id == null || id.isEmpty() || id.length() > 64 || !seen.add(id)) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "mcp_tool_policy_invalid");
            }
            for (int i = 0; i < id.length(); i++) {
                if (Character.getType(id.charAt(i)) == Character.CONTROL) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "mcp_tool_policy_invalid");
                }
            }
        }
        boolean requiresApproval = request.requiresApproval();

        return transactionTemplate.execute(
                status -> {
                    requireAdminInTransaction(actor);
                    List<McpToolEntity> lockedRows = toolMapper.selectActiveByIdsForUpdate(orderedIds);
                    if (lockedRows == null || lockedRows.size() != orderedIds.size()) {
                        throw new DomainException(HttpStatus.NOT_FOUND, "mcp_tool_not_found");
                    }
                    Map<String, McpToolEntity> byId = new HashMap<>(lockedRows.size());
                    for (McpToolEntity row : lockedRows) {
                        row.setRequiresApproval(requiresApproval);
                        toolMapper.updateById(row);
                        byId.put(row.getId(), row);
                    }
                    List<AdminToolResponse> result = new ArrayList<>(orderedIds.size());
                    for (String id : orderedIds) {
                        result.add(ToolModels.toAdminResponse(byId.get(id)));
                    }
                    return result;
                });
    }

    // ---------------- 内部权限复核 ----------------

    private void requireActiveUser(AuthContext actor) {
        verifySessionAndRole(actor, false, HttpStatus.UNAUTHORIZED, "mcp_session_invalid");
    }

    private void requireSuperAdmin(AuthContext actor) {
        if (actor == null || actor.user() == null || actor.user().role() != UserRole.SUPER_ADMIN) {
            throw new DomainException(HttpStatus.FORBIDDEN, "mcp_admin_required");
        }
        verifySessionAndRole(actor, true, HttpStatus.FORBIDDEN, "mcp_admin_required");
    }

    private void requireAdminInTransaction(AuthContext actor) {
        verifySessionAndRole(actor, true, HttpStatus.FORBIDDEN, "mcp_authorization_changed");
    }

    private void verifySessionAndRole(
            AuthContext actor,
            boolean requireSuperAdmin,
            HttpStatus forbiddenStatus,
            String forbiddenCode) {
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
        if (user == null) {
            throw new DomainException(HttpStatus.UNAUTHORIZED, "mcp_session_invalid");
        }
        if (requireSuperAdmin && !UserRole.SUPER_ADMIN.value().equals(user.getRole())) {
            throw new DomainException(forbiddenStatus, forbiddenCode);
        }
    }

    private static ResourceAccessTarget toAccessTarget(McpServerEntity row) {
        return new ResourceAccessTarget(
                ResourceType.MCP_SERVER,
                row.getId(),
                VisibilityScope.fromValue(row.getVisibilityScope()),
                null,
                row.getOwnerDepartmentId());
    }

    private static void validatePage(int page, int pageSize) {
        if (page < 1 || pageSize < 1 || pageSize > 100) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_page_invalid");
        }
    }
}
