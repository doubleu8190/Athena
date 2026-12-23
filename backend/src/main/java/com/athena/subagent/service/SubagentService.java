package com.athena.subagent.service;

import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.access.model.AccessModels.ResolvedVisibilityConfig;
import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.model.AccessModels.VisibilityGrant;
import com.athena.access.service.AccessPolicyService;
import com.athena.access.service.ScopedResourceSupport;
import com.athena.common.BuiltinToolIds;
import com.athena.common.CommonUtils;
import com.athena.common.Ids;
import com.athena.llm.entity.LlmModelProfileVersionEntity;
import com.athena.llm.mapper.LlmModelProfileVersionMapper;
import com.athena.sandbox.SandboxModels;
import com.athena.security.model.AuthContext;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.enums.AvailableToolSourceType;
import com.athena.subagent.mapper.SubagentMapper;
import com.athena.subagent.mapper.SubagentMapper.EnabledMcpServerRow;
import com.athena.subagent.mapper.SubagentMapper.McpToolRow;
import com.athena.subagent.model.SubagentModels;
import com.athena.subagent.model.SubagentModels.AvailableToolGroupResponse;
import com.athena.subagent.model.SubagentModels.AvailableToolItemResponse;
import com.athena.subagent.model.SubagentModels.SubagentAvailableToolsResponse;
import com.athena.subagent.model.SubagentModels.SubagentCreateRequest;
import com.athena.subagent.model.SubagentModels.SubagentEnabledRequest;
import com.athena.subagent.model.SubagentModels.SubagentListResponse;
import com.athena.subagent.model.SubagentModels.SubagentResponse;
import com.athena.subagent.model.SubagentModels.SubagentUpdateRequest;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 自定义 Subagent 配置管理与权限过滤应用服务。
 */
@Service
public class SubagentService {

    static final List<AvailableToolItemResponse> BUILTIN_AVAILABLE_TOOLS = List.of(
            builtinTool(BuiltinToolIds.KNOWLEDGE_SEARCH_TOOL_ID, "knowledge_search", "检索已授权的企业知识库文档片段"),
            builtinTool(BuiltinToolIds.SESSION_FILE_LIST_TOOL_ID, "list_session_files", "列出当前会话上传的文件清单"),
            builtinTool(BuiltinToolIds.SESSION_FILE_READ_TOOL_ID, "read_session_file", "读取当前会话中指定文本文件内容"),
            builtinTool(BuiltinToolIds.MEMORY_SEARCH_TOOL_ID, "memory_search", "检索用户的个人全局记忆与当前项目记忆"),
            builtinTool(BuiltinToolIds.MEMORY_SAVE_TOOL_ID, "memory_save", "保存用户的长期偏好、事实、决策或工作经历"),
            builtinTool(BuiltinToolIds.SESSION_HISTORY_SEARCH_TOOL_ID, "search_session_history", "检索当前会话早期对话与工具调用记录"),
            builtinTool(
                    BuiltinToolIds.TOOL_CALL_RESULT_GET_TOOL_ID,
                    "get_tool_call_result",
                    "按 tool_call_id 读取当前会话历史工具调用的原始入参与返回结果"),
            builtinTool(BuiltinToolIds.SKILL_LOAD_TOOL_ID, "skill_load", "加载已启用技能的完整操作指南"),
            builtinTool(BuiltinToolIds.SKILL_READ_RESOURCE_TOOL_ID, "skill_read_resource", "读取技能包内的模板或参考文件"),
            builtinTool(
                    BuiltinToolIds.SKILL_EXECUTE_TOOL_ID,
                    "skill_execute",
                    "执行已启用技能包中声明的脚本（支持 Python / Bash / Node.js）"),
            builtinTool(
                    SandboxModels.SANDBOX_EXECUTE_TOOL_ID,
                    SandboxModels.SANDBOX_EXECUTE_FUNCTION_NAME,
                    "在隔离沙盒容器中执行临时编写的 Python / Bash / Node.js 脚本",
                    true));

    static final Set<String> BUILTIN_TOOL_IDS = buildBuiltinToolIds();

    private final SubagentMapper subagentMapper;
    private final LlmModelProfileVersionMapper modelProfileMapper;
    private final AccessPolicyService accessPolicyService;

    public SubagentService(
            SubagentMapper subagentMapper,
            LlmModelProfileVersionMapper modelProfileMapper,
            AccessPolicyService accessPolicyService) {
        this.subagentMapper = subagentMapper;
        this.modelProfileMapper = modelProfileMapper;
        this.accessPolicyService = accessPolicyService;
    }

    /**
     * 分页列出当前管理员可管理的 Subagent 配置。
     */
    @SuppressWarnings("null")
    public SubagentListResponse listSubagents(
            AuthContext actor, int offset, int limit, Boolean enabled) {
        ScopedResourceSupport.requireAdminOrDeptAdmin(actor);
        int safeOffset = Math.max(0, offset);
        int safeLimit = Math.min(100, Math.max(1, limit));

        LambdaQueryWrapper<SubagentEntity> qw = new LambdaQueryWrapper<SubagentEntity>()
                .isNull(SubagentEntity::getDeletedAt)
                .orderByAsc(SubagentEntity::getCreatedAt)
                .orderByAsc(SubagentEntity::getId);
        if (enabled != null) {
            qw.eq(SubagentEntity::getEnabled, enabled);
        }
        List<SubagentEntity> all = subagentMapper.selectList(qw);
        List<SubagentEntity> manageable = ScopedResourceSupport.filterManageable(
                accessPolicyService, actor.user().id(), all, this::toAccessTarget);

        int from = Math.min(safeOffset, manageable.size());
        int to = Math.min(from + safeLimit, manageable.size());
        List<SubagentEntity> page = manageable.subList(from, to);
        List<String> pageIds = page.stream().map(SubagentEntity::getId).toList();
        Map<String, List<VisibilityGrant>> grantsMap = pageIds.isEmpty()
                ? Map.of()
                : accessPolicyService.listGrantsForResources(
                        ResourceType.SUBAGENT, pageIds);

        List<SubagentResponse> items = page.stream()
                .map(
                        s -> SubagentResponse.fromEntity(
                                s, grantsMap.getOrDefault(s.getId(), List.of())))
                .toList();
        return new SubagentListResponse(items, manageable.size(), safeOffset, safeLimit);
    }

    /**
     * 返回当前管理员可选的受控工具分组目录（绝不包含 dispatch_subagents）。
     */
    public SubagentAvailableToolsResponse listAvailableTools(AuthContext actor) {
        ScopedResourceSupport.requireAdminOrDeptAdmin(actor);
        List<AvailableToolGroupResponse> groups = new ArrayList<>();
        groups.add(
                new AvailableToolGroupResponse(
                        "builtin", "平台内置工具", BUILTIN_AVAILABLE_TOOLS));

        List<AvailableToolItemResponse> mcpItems = loadReadableMcpTools(actor.user().id());
        if (!mcpItems.isEmpty()) {
            groups.add(new AvailableToolGroupResponse("mcp", "MCP 外部工具", mcpItems));
        }
        return new SubagentAvailableToolsResponse(groups);
    }

    /**
     * 创建新的 Subagent 配置。
     */
    @Transactional
    public SubagentResponse createSubagent(AuthContext actor, SubagentCreateRequest req) {
        String userId = actor.user().id();
        ScopedResourceSupport.requireAdminOrDeptAdmin(actor);

        String slug = validateSlug(req.slug());
        String name = validateName(req.name());
        String description = validateDescription(req.description());
        String systemPrompt = validateSystemPrompt(req.systemPrompt());
        String modelProfileId = validateAndVerifyModelProfile(req.modelProfileId());
        List<String> allowedTools = validateAndVerifyAllowedTools(req.allowedToolIds());
        Integer maxLlm = validateMaxLlmRequests(req.maxLlmRequests());
        Integer timeoutSec = validateTimeoutSeconds(req.timeoutSeconds());

        VisibilityScope scope = req.visibilityScope() != null ? req.visibilityScope() : VisibilityScope.COMPANY;
        ResolvedVisibilityConfig resolvedVis = accessPolicyService.resolveAndValidateVisibility(
                userId,
                ResourceType.SUBAGENT,
                scope,
                req.ownerDepartmentId(),
                ScopedResourceSupport.toDomainGrants(req.visibilityGrants()),
                true,
                null,
                false);
        ensureActiveSlugAvailable(slug, null);

        Instant now = Instant.now();
        String id = Ids.newId("subagent");
        SubagentEntity entity = new SubagentEntity();
        entity.setId(id);
        entity.setSlug(slug);
        entity.setName(name);
        entity.setDescription(description);
        entity.setSystemPrompt(systemPrompt);
        entity.setModelProfileId(modelProfileId);
        entity.setAllowedToolIds(allowedTools);
        entity.setEnabled(req.enabled() == null || req.enabled());
        entity.setVisibilityScope(resolvedVis.visibilityScope());
        entity.setOwnerDepartmentId(resolvedVis.ownerDepartmentId());
        entity.setMaxLlmRequests(maxLlm);
        entity.setTimeoutSeconds(timeoutSec);
        entity.setVersion(1);
        entity.setCreatedBy(userId);
        entity.setDeletedAt(null);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);

        try {
            subagentMapper.insert(entity);
        } catch (DataIntegrityViolationException e) {
            throw new DomainException(HttpStatus.CONFLICT, "subagent_slug_conflict");
        }

        List<VisibilityGrant> grants = ScopedResourceSupport.syncResourceGrants(
                accessPolicyService, ResourceType.SUBAGENT, id, resolvedVis);
        return SubagentResponse.fromEntity(entity, grants);
    }

    public SubagentResponse getSubagent(AuthContext actor, String subagentId) {
        ScopedResourceSupport.requireAdminOrDeptAdmin(actor);
        SubagentEntity entity = loadManageableSubagent(actor.user().id(), subagentId, false);
        List<VisibilityGrant> grants = accessPolicyService.listGrants(ResourceType.SUBAGENT, subagentId);
        return SubagentResponse.fromEntity(entity, grants);
    }

    /**
     * 按乐观锁版本号部分更新 Subagent 配置。
     */
    @Transactional
    public SubagentResponse updateSubagent(
            AuthContext actor, String subagentId, SubagentUpdateRequest req) {
        String userId = actor.user().id();
        ScopedResourceSupport.requireAdminOrDeptAdmin(actor);
        if (req.version() == null || req.version() < 1) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "subagent_version_invalid");
        }

        SubagentEntity entity = loadManageableSubagent(userId, subagentId, true);
        if (!Objects.equals(entity.getVersion(), req.version())) {
            throw new DomainException(HttpStatus.CONFLICT, "subagent_version_conflict");
        }

        applyTextAndExecutionUpdates(entity, subagentId, req);
        ResolvedVisibilityConfig resolvedVis = resolveUpdatedVisibility(userId, entity, req);

        entity.setVisibilityScope(resolvedVis.visibilityScope());
        entity.setOwnerDepartmentId(resolvedVis.ownerDepartmentId());
        entity.setVersion(entity.getVersion() + 1);
        entity.setUpdatedAt(Instant.now());

        try {
            subagentMapper.updateById(entity);
        } catch (DataIntegrityViolationException e) {
            throw new DomainException(HttpStatus.CONFLICT, "subagent_slug_conflict");
        }

        ScopedResourceSupport.syncResourceGrants(
                accessPolicyService, ResourceType.SUBAGENT, subagentId, resolvedVis);
        List<VisibilityGrant> grants = accessPolicyService.listGrants(ResourceType.SUBAGENT, subagentId);
        return SubagentResponse.fromEntity(entity, grants);
    }

    @Transactional
    public SubagentResponse setSubagentEnabled(
            AuthContext actor, String subagentId, SubagentEnabledRequest req) {
        String userId = actor.user().id();
        ScopedResourceSupport.requireAdminOrDeptAdmin(actor);
        SubagentEntity entity = loadManageableSubagent(userId, subagentId, true);
        entity.setEnabled(Boolean.TRUE.equals(req.enabled()));
        entity.setVersion(entity.getVersion() + 1);
        entity.setUpdatedAt(Instant.now());
        subagentMapper.updateById(entity);
        List<VisibilityGrant> grants = accessPolicyService.listGrants(ResourceType.SUBAGENT, subagentId);
        return SubagentResponse.fromEntity(entity, grants);
    }

    @Transactional
    public void deleteSubagent(AuthContext actor, String subagentId) {
        String userId = actor.user().id();
        ScopedResourceSupport.requireAdminOrDeptAdmin(actor);
        SubagentEntity entity = subagentMapper.selectByIdForUpdate(subagentId);
        if (entity == null || entity.getDeletedAt() != null) {
            return;
        }
        accessPolicyService.requireManageable(
                userId, toAccessTarget(entity), "subagent_not_found");
        Instant now = Instant.now();
        entity.setEnabled(false);
        entity.setDeletedAt(now);
        entity.setVersion(entity.getVersion() + 1);
        entity.setUpdatedAt(now);
        subagentMapper.updateById(entity);
        accessPolicyService.deleteResourceGrants(ResourceType.SUBAGENT, subagentId);
    }

    /**
     * 供 Run 工具桥实时查询当前用户可见且已启用的 Subagent 列表。
     */
    @SuppressWarnings("null")
    public List<SubagentEntity> listEnabledSubagentsForUser(String userId) {
        List<SubagentEntity> enabled = subagentMapper.selectList(
                new LambdaQueryWrapper<SubagentEntity>()
                        .eq(SubagentEntity::getEnabled, true)
                        .isNull(SubagentEntity::getDeletedAt)
                        .orderByAsc(SubagentEntity::getSlug));
        return ScopedResourceSupport.filterReadable(
                accessPolicyService,
                userId,
                ResourceType.SUBAGENT,
                enabled,
                this::toAccessTarget,
                SubagentEntity::getId);
    }

    static String validateSlug(String raw) {
        if (raw == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "subagent_slug_invalid");
        }
        String slug = raw.trim();
        if (!SubagentModels.SUBAGENT_SLUG_PATTERN.matcher(slug).matches()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "subagent_slug_invalid");
        }
        if (SubagentModels.RESERVED_SUBAGENT_SLUGS.contains(slug)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "subagent_slug_reserved");
        }
        return slug;
    }

    static String validateName(String raw) {
        return validateRequiredText(
                raw, SubagentModels.MAX_SUBAGENT_NAME_LENGTH, false, "subagent_name_invalid");
    }

    static String validateDescription(String raw) {
        return validateRequiredText(
                raw,
                SubagentModels.MAX_SUBAGENT_DESCRIPTION_LENGTH,
                true,
                "subagent_description_invalid");
    }

    static String validateSystemPrompt(String raw) {
        return validateRequiredText(
                raw,
                SubagentModels.MAX_SUBAGENT_SYSTEM_PROMPT_LENGTH,
                true,
                "subagent_system_prompt_invalid");
    }

    static Integer validateMaxLlmRequests(Integer raw) {
        return validateOptionalRange(
                raw,
                SubagentModels.MIN_SUBAGENT_MAX_LLM_REQUESTS,
                SubagentModels.MAX_SUBAGENT_MAX_LLM_REQUESTS,
                "subagent_max_llm_requests_invalid");
    }

    static Integer validateTimeoutSeconds(Integer raw) {
        return validateOptionalRange(
                raw,
                SubagentModels.MIN_SUBAGENT_TIMEOUT_SECONDS,
                SubagentModels.MAX_SUBAGENT_TIMEOUT_SECONDS,
                "subagent_timeout_seconds_invalid");
    }

    static List<String> normalizeAndValidateAllowedTools(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        Set<String> deduped = new LinkedHashSet<>();
        for (String item : raw) {
            deduped.add(validateSingleToolId(item));
        }
        if (deduped.size() > SubagentModels.MAX_SUBAGENT_ALLOWED_TOOLS) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "subagent_allowed_tools_invalid");
        }
        return List.copyOf(deduped);
    }

    private static AvailableToolItemResponse builtinTool(String id, String fn, String desc) {
        return builtinTool(id, fn, desc, false);
    }

    private static AvailableToolItemResponse builtinTool(
            String id, String fn, String desc, boolean requiresApproval) {
        return new AvailableToolItemResponse(
                id, fn, desc, AvailableToolSourceType.BUILTIN, requiresApproval, null, null);
    }

    private static Set<String> buildBuiltinToolIds() {
        Set<String> ids = new LinkedHashSet<>();
        for (AvailableToolItemResponse item : BUILTIN_AVAILABLE_TOOLS) {
            ids.add(item.toolId());
        }
        return Set.copyOf(ids);
    }

    private static String validateRequiredText(
            String raw, int maxLen, boolean allowWhitespace, String errorCode) {
        String normalized = CommonUtils.trimToNull(raw);
        if (normalized == null
                || normalized.length() > maxLen
                || CommonUtils.containsControlChar(normalized, allowWhitespace)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, errorCode);
        }
        return normalized;
    }

    private static Integer validateOptionalRange(Integer raw, int min, int max, String errorCode) {
        if (raw == null) {
            return null;
        }
        if (raw < min || raw > max) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, errorCode);
        }
        return raw;
    }

    private static String validateModelProfileIdSyntax(String raw) {
        String id = CommonUtils.trimToNull(raw);
        if (id == null) {
            return null;
        }
        if (id.length() > SubagentModels.MAX_SUBAGENT_MODEL_PROFILE_ID_LENGTH
                || CommonUtils.containsControlChar(id, false)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "subagent_model_profile_id_invalid");
        }
        return id;
    }

    private static List<String> extractNonBuiltinToolIds(List<String> toolIds) {
        List<String> nonBuiltin = new ArrayList<>();
        for (String id : toolIds) {
            if (!BUILTIN_TOOL_IDS.contains(id)) {
                nonBuiltin.add(id);
            }
        }
        return nonBuiltin;
    }

    private static String validateSingleToolId(String raw) {
        String toolId = validateRequiredText(
                raw,
                SubagentModels.MAX_SUBAGENT_TOOL_ID_LENGTH,
                false,
                "subagent_allowed_tools_invalid");
        if (SubagentModels.FORBIDDEN_TOOL_IDS.contains(toolId)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "subagent_tool_forbidden");
        }
        return toolId;
    }

    @SuppressWarnings("null")
    private List<AvailableToolItemResponse> loadReadableMcpTools(String userId) {
        List<EnabledMcpServerRow> servers = subagentMapper.selectEnabledMcpServers();
        if (servers.isEmpty()) {
            return List.of();
        }
        List<ResourceAccessTarget> candidates = servers.stream()
                .map(
                        s -> new ResourceAccessTarget(
                                ResourceType.MCP_SERVER,
                                s.id(),
                                s.visibilityScope(),
                                null,
                                s.ownerDepartmentId()))
                .toList();
        List<ResourceAccessTarget> readable = accessPolicyService.filterReadableTargets(
                userId, ResourceType.MCP_SERVER, candidates);
        if (readable.isEmpty()) {
            return List.of();
        }

        Map<String, EnabledMcpServerRow> serverMap = new LinkedHashMap<>();
        for (EnabledMcpServerRow s : servers) {
            serverMap.put(s.id(), s);
        }
        List<String> serverIds = readable.stream().map(ResourceAccessTarget::resourceId).toList();
        List<McpToolRow> tools = subagentMapper.selectMcpToolsByServerIds(serverIds);
        return tools.stream().map(t -> toMcpToolItem(t, serverMap.get(t.serverId()))).toList();
    }

    private static AvailableToolItemResponse toMcpToolItem(
            McpToolRow tool, EnabledMcpServerRow server) {
        return new AvailableToolItemResponse(
                tool.id(),
                tool.functionName(),
                tool.description() != null ? tool.description() : "",
                AvailableToolSourceType.MCP,
                Boolean.TRUE.equals(tool.requiresApproval()),
                tool.serverId(),
                server != null ? server.name() : null);
    }

    private void applyTextAndExecutionUpdates(
            SubagentEntity entity, String subagentId, SubagentUpdateRequest req) {
        if (req.slug() != null) {
            String nextSlug = validateSlug(req.slug());
            if (!nextSlug.equals(entity.getSlug())) {
                ensureActiveSlugAvailable(nextSlug, subagentId);
                entity.setSlug(nextSlug);
            }
        }
        if (req.name() != null) {
            entity.setName(validateName(req.name()));
        }
        if (req.description() != null) {
            entity.setDescription(validateDescription(req.description()));
        }
        if (req.systemPrompt() != null) {
            entity.setSystemPrompt(validateSystemPrompt(req.systemPrompt()));
        }
        if (req.modelProfileId() != null) {
            entity.setModelProfileId(
                    req.modelProfileId().isBlank()
                            ? null
                            : validateAndVerifyModelProfile(req.modelProfileId()));
        }
        if (req.allowedToolIds() != null) {
            entity.setAllowedToolIds(validateAndVerifyAllowedTools(req.allowedToolIds()));
        }
        if (req.maxLlmRequests() != null) {
            entity.setMaxLlmRequests(validateMaxLlmRequests(req.maxLlmRequests()));
        }
        if (req.timeoutSeconds() != null) {
            entity.setTimeoutSeconds(validateTimeoutSeconds(req.timeoutSeconds()));
        }
    }

    private ResolvedVisibilityConfig resolveUpdatedVisibility(
            String userId, SubagentEntity entity, SubagentUpdateRequest req) {
        VisibilityScope targetScope = req.visibilityScope() != null ? req.visibilityScope()
                : entity.getVisibilityScope();
        String targetDeptId = req.ownerDepartmentId() != null
                ? req.ownerDepartmentId()
                : (targetScope == VisibilityScope.DEPARTMENT ? entity.getOwnerDepartmentId() : null);
        return ScopedResourceSupport.resolveUpdatedVisibility(
                accessPolicyService,
                userId,
                ResourceType.SUBAGENT,
                toAccessTarget(entity),
                targetScope,
                targetDeptId,
                req.visibilityGrants() != null,
                ScopedResourceSupport.toDomainGrants(req.visibilityGrants()));
    }

    private String validateAndVerifyModelProfile(String raw) {
        String id = validateModelProfileIdSyntax(raw);
        if (id == null) {
            return null;
        }
        LlmModelProfileVersionEntity profile = modelProfileMapper.selectById(id);
        if (profile == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "model_profile_not_found");
        }
        return id;
    }

    private List<String> validateAndVerifyAllowedTools(List<String> raw) {
        List<String> normalized = normalizeAndValidateAllowedTools(raw);
        List<String> nonBuiltin = extractNonBuiltinToolIds(normalized);
        if (!nonBuiltin.isEmpty()) {
            List<String> foundIds = subagentMapper.selectExistingMcpToolIds(nonBuiltin);
            if (foundIds.size() != nonBuiltin.size()) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "subagent_allowed_tools_invalid");
            }
            List<String> templatedIds = subagentMapper.selectTemplatedMcpToolIds(nonBuiltin);
            if (templatedIds.size() != nonBuiltin.size()) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "subagent_mcp_tool_templates_required");
            }
        }
        return normalized;
    }

    @SuppressWarnings("null")
    private void ensureActiveSlugAvailable(String slug, String excludeId) {
        LambdaQueryWrapper<SubagentEntity> qw = new LambdaQueryWrapper<SubagentEntity>()
                .eq(SubagentEntity::getSlug, slug)
                .isNull(SubagentEntity::getDeletedAt);
        if (excludeId != null) {
            qw.ne(SubagentEntity::getId, excludeId);
        }
        if (subagentMapper.selectCount(qw) > 0) {
            throw new DomainException(HttpStatus.CONFLICT, "subagent_slug_conflict");
        }
    }

    private SubagentEntity loadManageableSubagent(String userId, String subagentId, boolean lock) {
        SubagentEntity entity = lock ? subagentMapper.selectByIdForUpdate(subagentId) : null;
        if (entity == null) {
            entity = subagentMapper.selectById(subagentId);
        }
        if (entity == null || entity.getDeletedAt() != null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "subagent_not_found");
        }
        accessPolicyService.requireManageable(
                userId, toAccessTarget(entity), "subagent_not_found");
        return entity;
    }

    private ResourceAccessTarget toAccessTarget(SubagentEntity e) {
        return new ResourceAccessTarget(
                ResourceType.SUBAGENT,
                e.getId(),
                e.getVisibilityScope(),
                null,
                e.getOwnerDepartmentId());
    }
}
