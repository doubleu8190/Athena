package com.athena.tool.service;

import com.athena.access.enums.ResourceType;
import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.service.AccessPolicyService;
import com.athena.auth.service.SuperAdminSessionVerifier;
import com.athena.common.CommonUtils;
import com.athena.common.enums.ToolSideEffectLevel;
import com.athena.mcp.entity.McpServerEntity;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.mapper.McpServerMapper;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.security.model.AuthContext;
import com.athena.tool.model.ToolModels;
import com.athena.tool.model.ToolModels.AdminToolListResponse;
import com.athena.tool.model.ToolModels.AdminToolResponse;
import com.athena.tool.model.ToolModels.PublicToolListResponse;
import com.athena.tool.model.ToolModels.PublicToolResponse;
import com.athena.tool.model.ToolModels.ToolBatchApprovalRequest;
import com.athena.tool.model.ToolModels.ToolMetadataPatch;
import com.athena.tool.model.ToolModels.ToolSummaryTemplateGenerateResponse;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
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

/**
 * 工具目录查询与管理员审批治理服务。
 */
@Service
public class ToolGovernanceService {

    private final McpServerMapper serverMapper;
    private final McpToolMapper toolMapper;
    private final AccessPolicyService accessPolicyService;
    private final SuperAdminSessionVerifier sessionVerifier;
    private final TransactionTemplate transactionTemplate;
    private final ApprovalSummaryTemplateGenerator approvalSummaryTemplateGenerator;

    @Autowired
    public ToolGovernanceService(
            McpServerMapper serverMapper,
            McpToolMapper toolMapper,
            AccessPolicyService accessPolicyService,
            SuperAdminSessionVerifier sessionVerifier,
            TransactionTemplate transactionTemplate,
            ApprovalSummaryTemplateGenerator approvalSummaryTemplateGenerator) {
        this.serverMapper = serverMapper;
        this.toolMapper = toolMapper;
        this.accessPolicyService = accessPolicyService;
        this.sessionVerifier = sessionVerifier;
        this.transactionTemplate = transactionTemplate;
        this.approvalSummaryTemplateGenerator = approvalSummaryTemplateGenerator;
    }

    /**
     * 普通用户：按 AccessPolicyService 实时权限与启用状态过滤读取可用工具目录（收口内部标识与 Schema）。
     */
    @SuppressWarnings("null")
    public PublicToolListResponse listPublicTools(AuthContext actor, int page, int pageSize) {
        requireActiveUser(actor);
        validatePage(page, pageSize);

        List<McpServerEntity> enabledServers = serverMapper.selectList(
                new LambdaQueryWrapper<McpServerEntity>()
                        .eq(McpServerEntity::getEnabled, true)
                        .isNull(McpServerEntity::getDeletedAt));
        if (enabledServers.isEmpty()) {
            return new PublicToolListResponse(List.of(), 0L, page, pageSize);
        }

        List<ResourceAccessTarget> candidates = enabledServers.stream().map(McpServerEntity::toAccessTarget).toList();
        List<ResourceAccessTarget> readable = accessPolicyService.filterReadableTargets(
                actor.user().id(), ResourceType.MCP_SERVER, candidates);
        if (readable.isEmpty()) {
            return new PublicToolListResponse(List.of(), 0L, page, pageSize);
        }

        List<String> readableServerIds = readable.stream().map(ResourceAccessTarget::resourceId).toList();
        ToolPage toolPage = loadToolsPage(readableServerIds, page, pageSize);
        List<PublicToolResponse> items = toolPage.rows().stream().map(ToolModels::toPublicResponse).toList();
        return new PublicToolListResponse(items, toolPage.total(), page, pageSize);
    }

    /**
     * 普通用户：读取单个可读且所属 Server 已启用的工具投影；不可读或已停用返回 404。
     */
    @SuppressWarnings("null")
    public PublicToolResponse getPublicTool(AuthContext actor, String toolId) {
        requireActiveUser(actor);
        if (toolId == null || toolId.isBlank()) {
            throw new DomainException(HttpStatus.NOT_FOUND, "mcp_tool_not_found");
        }
        McpToolEntity tool = toolMapper.selectById(toolId);
        if (tool == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "mcp_tool_not_found");
        }
        McpServerEntity server = serverMapper.selectOne(
                new LambdaQueryWrapper<McpServerEntity>()
                        .eq(McpServerEntity::getId, tool.getServerId())
                        .eq(McpServerEntity::getEnabled, true)
                        .isNull(McpServerEntity::getDeletedAt));
        if (server == null
                || !accessPolicyService.canReadTarget(
                        actor.user().id(), server.toAccessTarget())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "mcp_tool_not_found");
        }
        return ToolModels.toPublicResponse(tool);
    }

    /**
     * 管理员：分页读取全部未软删 Server 名下的工具来源与审批配置投影。
     */
    @SuppressWarnings("null")
    public AdminToolListResponse listAdminTools(AuthContext actor, int page, int pageSize) {
        requireSuperAdmin(actor);
        validatePage(page, pageSize);

        List<McpServerEntity> activeServers = serverMapper.selectList(
                new LambdaQueryWrapper<McpServerEntity>()
                        .isNull(McpServerEntity::getDeletedAt));
        if (activeServers.isEmpty()) {
            return new AdminToolListResponse(List.of(), 0L, page, pageSize);
        }
        List<String> activeServerIds = activeServers.stream().map(McpServerEntity::getId).toList();
        ToolPage toolPage = loadToolsPage(activeServerIds, page, pageSize);
        List<AdminToolResponse> items = toolPage.rows().stream().map(ToolModels::toAdminResponse).toList();
        return new AdminToolListResponse(items, toolPage.total(), page, pageSize);
    }

    @SuppressWarnings("null")
    private ToolPage loadToolsPage(List<String> serverIds, int page, int pageSize) {
        long offset = (long) (page - 1) * pageSize;
        Long total = toolMapper.selectCount(
                new LambdaQueryWrapper<McpToolEntity>().in(McpToolEntity::getServerId, serverIds));
        long totalCount = total != null ? total : 0L;
        if (totalCount == 0L || offset >= totalCount) {
            return new ToolPage(List.of(), totalCount);
        }
        List<McpToolEntity> rows = toolMapper.selectList(
                new LambdaQueryWrapper<McpToolEntity>()
                        .in(McpToolEntity::getServerId, serverIds)
                        .orderByAsc(McpToolEntity::getCreatedAt)
                        .orderByAsc(McpToolEntity::getId)
                        .last("LIMIT " + pageSize + " OFFSET " + offset));
        return new ToolPage(rows, totalCount);
    }

    private record ToolPage(List<McpToolEntity> rows, long total) {
    }

    /**
     * 管理员：读取单个未软删 Server 名下的工具详情。
     */
    @SuppressWarnings("null")
    public AdminToolResponse getAdminTool(AuthContext actor, String toolId) {
        requireSuperAdmin(actor);
        if (toolId == null || toolId.isBlank()) {
            throw new DomainException(HttpStatus.NOT_FOUND, "mcp_tool_not_found");
        }
        McpToolEntity tool = toolMapper.selectById(toolId);
        if (tool == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "mcp_tool_not_found");
        }
        McpServerEntity server = serverMapper.selectOne(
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
        validateMetadataUpdateRequest(toolId, patch);
        NormalizedMetadataPatch normalized = normalizeMetadataPatch(patch);

        return transactionTemplate.execute(
                status -> {
                    requireAdminInTransaction(actor);
                    McpToolEntity locked = toolMapper.selectActiveByIdForUpdate(toolId);
                    if (locked == null) {
                        throw new DomainException(HttpStatus.NOT_FOUND, "mcp_tool_not_found");
                    }
                    applyMetadataPatch(locked, patch, normalized);
                    toolMapper.updateById(locked);
                    return ToolModels.toAdminResponse(locked);
                });
    }

    /**
     * 管理员：生成审批摘要模板草稿，不修改数据库。
     */
    @SuppressWarnings("null")
    public ToolSummaryTemplateGenerateResponse generateApprovalSummaryTemplate(
            AuthContext actor, String toolId) {
        requireSuperAdmin(actor);
        if (toolId == null || toolId.isBlank() || toolId.length() > 64) {
            throw new DomainException(HttpStatus.NOT_FOUND, "mcp_tool_not_found");
        }
        McpToolEntity tool = toolMapper.selectById(toolId);
        if (tool == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "mcp_tool_not_found");
        }
        McpServerEntity server = serverMapper.selectOne(
                new LambdaQueryWrapper<McpServerEntity>()
                        .eq(McpServerEntity::getId, tool.getServerId())
                        .isNull(McpServerEntity::getDeletedAt));
        if (server == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "mcp_tool_not_found");
        }

        ApprovalSummaryTemplateGenerator.SummaryTemplateContext context = new ApprovalSummaryTemplateGenerator.SummaryTemplateContext(
                toolId, tool.getDescription(), tool.getInputSchema());
        return new ToolSummaryTemplateGenerateResponse(
                approvalSummaryTemplateGenerator.generate(context));
    }

    /**
     * 管理员：生成结果摘要模板草稿，不修改数据库。
     */
    @SuppressWarnings("null")
    public ToolSummaryTemplateGenerateResponse generateResultSummaryTemplate(
            AuthContext actor, String toolId) {
        requireSuperAdmin(actor);
        if (toolId == null || toolId.isBlank() || toolId.length() > 64) {
            throw new DomainException(HttpStatus.NOT_FOUND, "mcp_tool_not_found");
        }
        McpToolEntity tool = toolMapper.selectById(toolId);
        if (tool == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "mcp_tool_not_found");
        }
        McpServerEntity server = serverMapper.selectOne(
                new LambdaQueryWrapper<McpServerEntity>()
                        .eq(McpServerEntity::getId, tool.getServerId())
                        .isNull(McpServerEntity::getDeletedAt));
        if (server == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "mcp_tool_not_found");
        }

        ApprovalSummaryTemplateGenerator.ResultSummaryTemplateContext context = new ApprovalSummaryTemplateGenerator.ResultSummaryTemplateContext(
                toolId, tool.getDescription(), tool.getOutputSchema());
        return new ToolSummaryTemplateGenerateResponse(
                approvalSummaryTemplateGenerator.generateResult(context));
    }

    private record NormalizedMetadataPatch(
            ToolSideEffectLevel sideEffectLevel,
            String displayName,
            String approvalSummaryTemplate,
            String resultSummaryTemplate,
            Map<String, String> parameterLabels,
            Map<String, String> resultLabels) {
    }

    private static void validateMetadataUpdateRequest(String toolId, ToolMetadataPatch patch) {
        if (toolId == null
                || toolId.isEmpty()
                || toolId.length() > 64
                || patch == null
                || !patch.hasUpdates()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_tool_policy_invalid");
        }
        if (patch.requiresApprovalSet() && patch.requiresApproval() == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_tool_policy_invalid");
        }
    }

    private static NormalizedMetadataPatch normalizeMetadataPatch(ToolMetadataPatch patch) {
        ToolSideEffectLevel sideEffectLevel = patch.sideEffectLevelSet()
                ? ToolModels.validateSideEffectLevel(patch.sideEffectLevel())
                : null;
        String displayName = patch.displayNameSet()
                ? ToolModels.validateDisplayName(patch.displayName())
                : null;
        String template = patch.approvalSummaryTemplateSet()
                ? ToolModels.validateApprovalSummaryTemplate(
                        patch.approvalSummaryTemplate())
                : null;
        if (template != null) {
            validateApprovalTemplateSyntax(template);
        }
        String resultTemplate = patch.resultSummaryTemplateSet()
                ? ToolModels.validateResultSummaryTemplate(
                        patch.resultSummaryTemplate())
                : null;
        if (resultTemplate != null) {
            validateResultTemplateSyntax(resultTemplate);
        }
        Map<String, String> paramLabels = patch.parameterLabelsSet()
                ? ToolModels.validateLabelsMapping(patch.parameterLabels())
                : null;
        Map<String, String> resultLabels = patch.resultLabelsSet()
                ? ToolModels.validateLabelsMapping(patch.resultLabels())
                : null;
        return new NormalizedMetadataPatch(
                sideEffectLevel, displayName, template, resultTemplate, paramLabels, resultLabels);
    }

    private static void validateApprovalTemplateSyntax(String template) {
        try {
            ApprovalTemplateValidator.validate(template);
        } catch (ApprovalTemplateSyntaxException exception) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "mcp_tool_approval_template_invalid");
        }
    }

    private static void validateResultTemplateSyntax(String template) {
        try {
            ApprovalTemplateValidator.validate(template, "result");
        } catch (ApprovalTemplateSyntaxException exception) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "mcp_tool_result_template_invalid");
        }
    }

    private static void applyMetadataPatch(
            McpToolEntity locked, ToolMetadataPatch patch, NormalizedMetadataPatch normalized) {
        if (patch.requiresApprovalSet()) {
            locked.setRequiresApproval(patch.requiresApproval());
        }
        if (patch.sideEffectLevelSet()) {
            locked.setSideEffectLevel(normalized.sideEffectLevel());
        }
        if (patch.displayNameSet()) {
            locked.setDisplayName(normalized.displayName());
        }
        if (patch.approvalSummaryTemplateSet()) {
            locked.setApprovalSummaryTemplate(normalized.approvalSummaryTemplate());
        }
        if (patch.resultSummaryTemplateSet()) {
            locked.setResultSummaryTemplate(normalized.resultSummaryTemplate());
        }
        if (patch.parameterLabelsSet()) {
            locked.setParameterLabels(normalized.parameterLabels());
        }
        if (patch.resultLabelsSet()) {
            locked.setResultLabels(normalized.resultLabels());
        }
    }

    /**
     * 管理员：单事务原子批量切换 1..100 个工具的审批开关，事务内复核超管会话并按 ID 排序加行锁；任一工具缺失则整批回滚。
     */
    public List<AdminToolResponse> batchUpdateToolApproval(
            AuthContext actor, ToolBatchApprovalRequest request) {
        requireSuperAdmin(actor);
        List<String> orderedIds = validateBatchApprovalRequest(request);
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

    private static List<String> validateBatchApprovalRequest(ToolBatchApprovalRequest request) {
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
            if (id == null || id.isEmpty() || id.length() > 64 || !seen.add(id)
                    || CommonUtils.containsControlChar(id)) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "mcp_tool_policy_invalid");
            }
        }
        return orderedIds;
    }

    // ---------------- 内部权限复核 ----------------

    private void requireActiveUser(AuthContext actor) {
        sessionVerifier.requireActiveUser(actor, "mcp_session_invalid");
    }

    private void requireSuperAdmin(AuthContext actor) {
        sessionVerifier.requireSuperAdmin(actor, true, "mcp_session_invalid", "mcp_admin_required", true);
    }

    private void requireAdminInTransaction(AuthContext actor) {
        sessionVerifier.requireSuperAdmin(
                actor, false, "mcp_session_invalid", "mcp_authorization_changed", true);
    }

    private static void validatePage(int page, int pageSize) {
        if (page < 1 || pageSize < 1 || pageSize > 100) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "mcp_page_invalid");
        }
    }
}
