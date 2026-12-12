package com.athena.subagent.service;

import com.athena.access.model.AccessModels.ResolvedVisibilityConfig;
import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.model.AccessModels.UserAccessSnapshot;
import com.athena.access.model.AccessModels.VisibilityGrant;
import com.athena.access.model.AccessModels.VisibilityGrantInput;
import com.athena.access.service.AccessPolicyEvaluator;
import com.athena.access.service.AccessPolicyService;
import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.common.Ids;
import com.athena.sandbox.SandboxModels;
import com.athena.llm.entity.LlmModelProfileVersionEntity;
import com.athena.llm.mapper.LlmModelProfileVersionMapper;
import com.athena.mcp.entity.McpServerEntity;
import com.athena.mcp.mapper.McpServerMapper;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.security.model.AuthContext;
import com.athena.security.enums.UserRole;
import com.athena.skill.model.SkillModels;
import com.athena.skill.model.SkillModels.VisibilityGrantRequestDto;
import com.athena.subagent.enums.AvailableToolSourceType;
import com.athena.subagent.model.SubagentModels.AvailableToolGroupResponse;
import com.athena.subagent.model.SubagentModels.AvailableToolItemResponse;
import com.athena.subagent.model.SubagentModels.SubagentAvailableToolsResponse;
import com.athena.subagent.model.SubagentModels.SubagentCreateRequest;
import com.athena.subagent.model.SubagentModels.SubagentEnabledRequest;
import com.athena.subagent.model.SubagentModels.SubagentListResponse;
import com.athena.subagent.model.SubagentModels.SubagentResponse;
import com.athena.subagent.model.SubagentModels.SubagentUpdateRequest;
import com.athena.tool.runtime.BuiltinToolExecutor;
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
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.mapper.SubagentMapper;
import com.athena.subagent.model.SubagentModels;

/**
 * 自定义 Subagent 配置管理与权限过滤应用服务。
 */
@Service
public class SubagentService {

    private static final List<AvailableToolItemResponse> BUILTIN_AVAILABLE_TOOLS =
            List.of(
                    new AvailableToolItemResponse(
                            BuiltinToolExecutor.KNOWLEDGE_SEARCH_TOOL_ID,
                            "knowledge_search",
                            "检索已授权的企业知识库文档片段",
                            AvailableToolSourceType.BUILTIN,
                            false,
                            null,
                            null),
                    new AvailableToolItemResponse(
                            BuiltinToolExecutor.SESSION_FILE_LIST_TOOL_ID,
                            "list_session_files",
                            "列出当前会话上传的文件清单",
                            AvailableToolSourceType.BUILTIN,
                            false,
                            null,
                            null),
                    new AvailableToolItemResponse(
                            BuiltinToolExecutor.SESSION_FILE_READ_TOOL_ID,
                            "read_session_file",
                            "读取当前会话中指定文本文件内容",
                            AvailableToolSourceType.BUILTIN,
                            false,
                            null,
                            null),
                    new AvailableToolItemResponse(
                            BuiltinToolExecutor.MEMORY_SEARCH_TOOL_ID,
                            "memory_search",
                            "检索用户的个人全局记忆与当前项目记忆",
                            AvailableToolSourceType.BUILTIN,
                            false,
                            null,
                            null),
                    new AvailableToolItemResponse(
                            BuiltinToolExecutor.MEMORY_SAVE_TOOL_ID,
                            "memory_save",
                            "保存用户的长期偏好、事实、决策或工作经历",
                            AvailableToolSourceType.BUILTIN,
                            false,
                            null,
                            null),
                    new AvailableToolItemResponse(
                            BuiltinToolExecutor.SESSION_HISTORY_SEARCH_TOOL_ID,
                            "search_session_history",
                            "检索当前会话早期对话与工具调用记录",
                            AvailableToolSourceType.BUILTIN,
                            false,
                            null,
                            null),
                    new AvailableToolItemResponse(
                            BuiltinToolExecutor.TOOL_CALL_RESULT_GET_TOOL_ID,
                            "get_tool_call_result",
                            "按 tool_call_id 读取当前会话历史工具调用的原始入参与返回结果",
                            AvailableToolSourceType.BUILTIN,
                            false,
                            null,
                            null),
                    new AvailableToolItemResponse(
                            SkillModels.SKILL_LOAD_TOOL_ID,
                            "skill_load",
                            "加载已启用技能的完整操作指南",
                            AvailableToolSourceType.BUILTIN,
                            false,
                            null,
                            null),
                    new AvailableToolItemResponse(
                            SkillModels.SKILL_READ_RESOURCE_TOOL_ID,
                            "skill_read_resource",
                            "读取技能包内的模板或参考文件",
                            AvailableToolSourceType.BUILTIN,
                            false,
                            null,
                            null),
                    new AvailableToolItemResponse(
                            SkillModels.SKILL_EXECUTE_TOOL_ID,
                            "skill_execute",
                            "执行已启用技能包中声明的脚本（支持 Python / Bash / Node.js）",
                            AvailableToolSourceType.BUILTIN,
                            false,
                            null,
                            null),
                    new AvailableToolItemResponse(
                            SandboxModels.SANDBOX_EXECUTE_TOOL_ID,
                            SandboxModels.SANDBOX_EXECUTE_FUNCTION_NAME,
                            "在隔离沙盒容器中执行临时编写的 Python / Bash / Node.js 脚本",
                            AvailableToolSourceType.BUILTIN,
                            true,
                            null,
                            null));

    private static final Set<String> BUILTIN_TOOL_IDS;

    static {
        Set<String> ids = new LinkedHashSet<>();
        for (AvailableToolItemResponse item : BUILTIN_AVAILABLE_TOOLS) {
            ids.add(item.toolId());
        }
        BUILTIN_TOOL_IDS = Set.copyOf(ids);
    }

    private final SubagentMapper subagentMapper;
    private final McpServerMapper mcpServerMapper;
    private final McpToolMapper mcpToolMapper;
    private final LlmModelProfileVersionMapper modelProfileMapper;
    private final AccessPolicyService accessPolicyService;

    public SubagentService(
            SubagentMapper subagentMapper,
            McpServerMapper mcpServerMapper,
            McpToolMapper mcpToolMapper,
            LlmModelProfileVersionMapper modelProfileMapper,
            AccessPolicyService accessPolicyService) {
        this.subagentMapper = subagentMapper;
        this.mcpServerMapper = mcpServerMapper;
        this.mcpToolMapper = mcpToolMapper;
        this.modelProfileMapper = modelProfileMapper;
        this.accessPolicyService = accessPolicyService;
    }

    /**
     * 分页列出当前管理员可管理的 Subagent 配置。
     */
    public SubagentListResponse listSubagents(
            AuthContext actor, int offset, int limit, Boolean enabled) {
        requireAdminOrDeptAdmin(actor);
        int safeOffset = Math.max(0, offset);
        int safeLimit = Math.min(100, Math.max(1, limit));

        LambdaQueryWrapper<SubagentEntity> qw =
                new LambdaQueryWrapper<SubagentEntity>()
                        .isNull(SubagentEntity::getDeletedAt)
                        .orderByAsc(SubagentEntity::getCreatedAt)
                        .orderByAsc(SubagentEntity::getId);
        if (enabled != null) {
            qw.eq(SubagentEntity::getEnabled, enabled);
        }
        List<SubagentEntity> all = subagentMapper.selectList(qw);
        UserAccessSnapshot snapshot = accessPolicyService.getUserSnapshot(actor.user().id());
        List<SubagentEntity> manageable = new ArrayList<>();
        for (SubagentEntity s : all) {
            if (AccessPolicyEvaluator.evaluateCanManage(
                    snapshot,
                    ResourceType.SUBAGENT,
                    s.getVisibilityScope(),
                    null,
                    s.getOwnerDepartmentId())) {
                manageable.add(s);
            }
        }

        int from = Math.min(safeOffset, manageable.size());
        int to = Math.min(from + safeLimit, manageable.size());
        List<SubagentEntity> page = manageable.subList(from, to);
        List<String> pageIds = page.stream().map(SubagentEntity::getId).toList();
        Map<String, List<VisibilityGrant>> grantsMap =
                pageIds.isEmpty()
                        ? Map.of()
                        : accessPolicyService.listGrantsForResources(ResourceType.SUBAGENT, pageIds);

        List<SubagentResponse> items =
                page.stream()
                        .map(
                                s ->
                                        SubagentResponse.fromEntity(
                                                s, grantsMap.getOrDefault(s.getId(), List.of())))
                        .toList();
        return new SubagentListResponse(items, manageable.size(), safeOffset, safeLimit);
    }

    /**
     * 返回当前管理员可选的受控工具分组目录（绝不包含 dispatch_subagents）。
     */
    public SubagentAvailableToolsResponse listAvailableTools(AuthContext actor) {
        requireAdminOrDeptAdmin(actor);
        List<AvailableToolGroupResponse> groups = new ArrayList<>();
        groups.add(new AvailableToolGroupResponse("builtin", "平台内置工具", BUILTIN_AVAILABLE_TOOLS));

        List<McpServerEntity> servers =
                mcpServerMapper.selectList(
                        new LambdaQueryWrapper<McpServerEntity>()
                                .eq(McpServerEntity::getEnabled, true)
                                .isNull(McpServerEntity::getDeletedAt)
                                .orderByAsc(McpServerEntity::getName));
        if (!servers.isEmpty()) {
            List<ResourceAccessTarget> candidates =
                    servers.stream()
                            .map(
                                    s ->
                                            new ResourceAccessTarget(
                                                    ResourceType.MCP_SERVER,
                                                    s.getId(),
                                                    s.getVisibilityScope(),
                                                    null,
                                                    s.getOwnerDepartmentId()))
                            .toList();
            List<ResourceAccessTarget> readable =
                    accessPolicyService.filterReadableTargets(
                            actor.user().id(), ResourceType.MCP_SERVER, candidates);
            if (!readable.isEmpty()) {
                Map<String, McpServerEntity> serverMap = new LinkedHashMap<>();
                for (McpServerEntity s : servers) {
                    serverMap.put(s.getId(), s);
                }
                List<String> serverIds =
                        readable.stream().map(ResourceAccessTarget::resourceId).toList();
                List<McpToolEntity> tools =
                        mcpToolMapper.selectList(
                                new LambdaQueryWrapper<McpToolEntity>()
                                        .in(McpToolEntity::getServerId, serverIds)
                                        .orderByAsc(McpToolEntity::getFunctionName));
                List<AvailableToolItemResponse> mcpItems = new ArrayList<>();
                for (McpToolEntity t : tools) {
                    McpServerEntity srv = serverMap.get(t.getServerId());
                    mcpItems.add(
                            new AvailableToolItemResponse(
                                    t.getId(),
                                    t.getFunctionName(),
                                    t.getDescription() != null ? t.getDescription() : "",
                                    AvailableToolSourceType.MCP,
                                    Boolean.TRUE.equals(t.getRequiresApproval()),
                                    t.getServerId(),
                                    srv != null ? srv.getName() : null));
                }
                if (!mcpItems.isEmpty()) {
                    groups.add(new AvailableToolGroupResponse("mcp", "MCP 外部工具", mcpItems));
                }
            }
        }
        return new SubagentAvailableToolsResponse(groups);
    }

    /**
     * 创建新的 Subagent 配置。
     */
    @Transactional
    public SubagentResponse createSubagent(AuthContext actor, SubagentCreateRequest req) {
        String userId = actor.user().id();
        requireAdminOrDeptAdmin(actor);

        String slug = validateSlug(req.slug());
        String name = validateName(req.name());
        String description = validateDescription(req.description());
        String systemPrompt = validateSystemPrompt(req.systemPrompt());
        String modelProfileId = validateAndVerifyModelProfile(req.modelProfileId());
        List<String> allowedTools = validateAndVerifyAllowedTools(req.allowedToolIds());
        Integer maxLlm = validateMaxLlmRequests(req.maxLlmRequests());
        Integer timeoutSec = validateTimeoutSeconds(req.timeoutSeconds());

        VisibilityScope scope =
                req.visibilityScope() != null
                        ? req.visibilityScope()
                        : VisibilityScope.COMPANY;
        ResolvedVisibilityConfig resolvedVis =
                accessPolicyService.resolveAndValidateVisibility(
                        userId,
                        ResourceType.SUBAGENT,
                        scope,
                        req.ownerDepartmentId(),
                        toDomainGrants(req.visibilityGrants()),
                        true,
                        null,
                        false);

        if (!accessPolicyService.canCreateResource(
                userId,
                ResourceType.SUBAGENT,
                resolvedVis.visibilityScope(),
                resolvedVis.ownerDepartmentId())) {
            throw new DomainException(HttpStatus.FORBIDDEN, "permission_denied");
        }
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

        List<VisibilityGrant> grants = List.of();
        if (resolvedVis.visibilityScope() == VisibilityScope.DEPARTMENT
                && resolvedVis.grants() != null) {
            grants =
                    accessPolicyService.replaceResourceGrants(
                            ResourceType.SUBAGENT, id, resolvedVis.grants());
        }
        return SubagentResponse.fromEntity(entity, grants);
    }

    public SubagentResponse getSubagent(AuthContext actor, String subagentId) {
        requireAdminOrDeptAdmin(actor);
        SubagentEntity entity = requireManageableSubagent(actor.user().id(), subagentId);
        List<VisibilityGrant> grants =
                accessPolicyService.listGrants(ResourceType.SUBAGENT, subagentId);
        return SubagentResponse.fromEntity(entity, grants);
    }

    /**
     * 按乐观锁版本号部分更新 Subagent 配置。
     */
    @Transactional
    public SubagentResponse updateSubagent(
            AuthContext actor, String subagentId, SubagentUpdateRequest req) {
        String userId = actor.user().id();
        requireAdminOrDeptAdmin(actor);
        if (req.version() == null || req.version() < 1) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "subagent_version_invalid");
        }

        SubagentEntity entity = lockAndRequireManageableSubagent(userId, subagentId);
        if (!Objects.equals(entity.getVersion(), req.version())) {
            throw new DomainException(HttpStatus.CONFLICT, "subagent_version_conflict");
        }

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

        VisibilityScope targetScope =
                req.visibilityScope() != null
                        ? req.visibilityScope()
                        : entity.getVisibilityScope();
        String targetDeptId =
                req.ownerDepartmentId() != null
                        ? req.ownerDepartmentId()
                        : entity.getOwnerDepartmentId();
        ResolvedVisibilityConfig resolvedVis =
                accessPolicyService.resolveAndValidateVisibility(
                        userId,
                        ResourceType.SUBAGENT,
                        targetScope,
                        targetDeptId,
                        toDomainGrants(req.visibilityGrants()),
                        false,
                        toAccessTarget(entity),
                        true);

        Instant now = Instant.now();
        entity.setVisibilityScope(resolvedVis.visibilityScope());
        entity.setOwnerDepartmentId(resolvedVis.ownerDepartmentId());
        entity.setVersion(entity.getVersion() + 1);
        entity.setUpdatedAt(now);

        try {
            subagentMapper.updateById(entity);
        } catch (DataIntegrityViolationException e) {
            throw new DomainException(HttpStatus.CONFLICT, "subagent_slug_conflict");
        }

        if (resolvedVis.visibilityScope() == VisibilityScope.COMPANY) {
            accessPolicyService.deleteResourceGrants(ResourceType.SUBAGENT, subagentId);
        } else if (resolvedVis.grants() != null) {
            accessPolicyService.replaceResourceGrants(
                    ResourceType.SUBAGENT, subagentId, resolvedVis.grants());
        }

        List<VisibilityGrant> grants =
                accessPolicyService.listGrants(ResourceType.SUBAGENT, subagentId);
        return SubagentResponse.fromEntity(entity, grants);
    }

    @Transactional
    public SubagentResponse setSubagentEnabled(
            AuthContext actor, String subagentId, SubagentEnabledRequest req) {
        String userId = actor.user().id();
        requireAdminOrDeptAdmin(actor);
        SubagentEntity entity = lockAndRequireManageableSubagent(userId, subagentId);
        entity.setEnabled(Boolean.TRUE.equals(req.enabled()));
        entity.setVersion(entity.getVersion() + 1);
        entity.setUpdatedAt(Instant.now());
        subagentMapper.updateById(entity);
        List<VisibilityGrant> grants =
                accessPolicyService.listGrants(ResourceType.SUBAGENT, subagentId);
        return SubagentResponse.fromEntity(entity, grants);
    }

    @Transactional
    public void deleteSubagent(AuthContext actor, String subagentId) {
        String userId = actor.user().id();
        requireAdminOrDeptAdmin(actor);
        SubagentEntity entity = subagentMapper.selectByIdForUpdate(subagentId);
        if (entity == null || entity.getDeletedAt() != null) {
            // 幂等软删除：已不存在时静默成功，但仍校验越权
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
    public List<SubagentEntity> listEnabledSubagentsForUser(String userId) {
        List<SubagentEntity> enabled =
                subagentMapper.selectList(
                        new LambdaQueryWrapper<SubagentEntity>()
                                .eq(SubagentEntity::getEnabled, true)
                                .isNull(SubagentEntity::getDeletedAt)
                                .orderByAsc(SubagentEntity::getSlug));
        return com.athena.access.service.ScopedResourceSupport.filterReadable(
                accessPolicyService,
                userId,
                ResourceType.SUBAGENT,
                enabled,
                this::toAccessTarget,
                SubagentEntity::getId);
    }

    // =========================================================================
    // 字段校验与权限核验
    // =========================================================================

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
        if (raw == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "subagent_name_invalid");
        }
        String name = raw.trim();
        if (name.isEmpty()
                || name.length() > SubagentModels.MAX_SUBAGENT_NAME_LENGTH
                || hasDisallowedControlChars(name, false)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "subagent_name_invalid");
        }
        return name;
    }

    static String validateDescription(String raw) {
        if (raw == null) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "subagent_description_invalid");
        }
        String desc = raw.trim();
        if (desc.isEmpty()
                || desc.length() > SubagentModels.MAX_SUBAGENT_DESCRIPTION_LENGTH
                || hasDisallowedControlChars(desc, true)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "subagent_description_invalid");
        }
        return desc;
    }

    static String validateSystemPrompt(String raw) {
        if (raw == null) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "subagent_system_prompt_invalid");
        }
        String prompt = raw.trim();
        if (prompt.isEmpty()
                || prompt.length() > SubagentModels.MAX_SUBAGENT_SYSTEM_PROMPT_LENGTH
                || hasDisallowedControlChars(prompt, true)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "subagent_system_prompt_invalid");
        }
        return prompt;
    }

    static Integer validateMaxLlmRequests(Integer raw) {
        if (raw == null) {
            return null;
        }
        if (raw < SubagentModels.MIN_SUBAGENT_MAX_LLM_REQUESTS
                || raw > SubagentModels.MAX_SUBAGENT_MAX_LLM_REQUESTS) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "subagent_max_llm_requests_invalid");
        }
        return raw;
    }

    static Integer validateTimeoutSeconds(Integer raw) {
        if (raw == null) {
            return null;
        }
        if (raw < SubagentModels.MIN_SUBAGENT_TIMEOUT_SECONDS
                || raw > SubagentModels.MAX_SUBAGENT_TIMEOUT_SECONDS) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "subagent_timeout_seconds_invalid");
        }
        return raw;
    }

    private String validateAndVerifyModelProfile(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String id = raw.trim();
        if (id.length() > SubagentModels.MAX_SUBAGENT_MODEL_PROFILE_ID_LENGTH
                || hasDisallowedControlChars(id, false)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "subagent_model_profile_id_invalid");
        }
        LlmModelProfileVersionEntity profile = modelProfileMapper.selectById(id);
        if (profile == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "model_profile_not_found");
        }
        return id;
    }

    private List<String> validateAndVerifyAllowedTools(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        Set<String> deduped = new LinkedHashSet<>();
        for (String item : raw) {
            if (item == null || item.isBlank()
                    || item.trim().length() > SubagentModels.MAX_SUBAGENT_TOOL_ID_LENGTH
                    || hasDisallowedControlChars(item.trim(), false)) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "subagent_allowed_tools_invalid");
            }
            String toolId = item.trim();
            if (SubagentModels.FORBIDDEN_TOOL_IDS.contains(toolId)) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "subagent_tool_forbidden");
            }
            deduped.add(toolId);
        }
        if (deduped.size() > SubagentModels.MAX_SUBAGENT_ALLOWED_TOOLS) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "subagent_allowed_tools_invalid");
        }

        // 验证非内置工具必须存在于 mcp_tools 表中
        List<String> nonBuiltin = new ArrayList<>();
        for (String id : deduped) {
            if (!BUILTIN_TOOL_IDS.contains(id)) {
                nonBuiltin.add(id);
            }
        }
        if (!nonBuiltin.isEmpty()) {
            List<McpToolEntity> found =
                    mcpToolMapper.selectList(
                            new LambdaQueryWrapper<McpToolEntity>()
                                    .in(McpToolEntity::getId, nonBuiltin));
            if (found.size() != nonBuiltin.size()) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "subagent_allowed_tools_invalid");
            }
        }
        return List.copyOf(deduped);
    }

    private void ensureActiveSlugAvailable(String slug, String excludeId) {
        LambdaQueryWrapper<SubagentEntity> qw =
                new LambdaQueryWrapper<SubagentEntity>()
                        .eq(SubagentEntity::getSlug, slug)
                        .isNull(SubagentEntity::getDeletedAt);
        if (excludeId != null) {
            qw.ne(SubagentEntity::getId, excludeId);
        }
        if (subagentMapper.selectCount(qw) > 0) {
            throw new DomainException(HttpStatus.CONFLICT, "subagent_slug_conflict");
        }
    }

    private SubagentEntity requireManageableSubagent(String userId, String subagentId) {
        SubagentEntity entity = subagentMapper.selectById(subagentId);
        if (entity == null || entity.getDeletedAt() != null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "subagent_not_found");
        }
        accessPolicyService.requireManageable(
                userId, toAccessTarget(entity), "subagent_not_found");
        return entity;
    }

    private SubagentEntity lockAndRequireManageableSubagent(String userId, String subagentId) {
        SubagentEntity locked = subagentMapper.selectByIdForUpdate(subagentId);
        SubagentEntity entity = locked != null ? locked : subagentMapper.selectById(subagentId);
        if (entity == null || entity.getDeletedAt() != null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "subagent_not_found");
        }
        accessPolicyService.requireManageable(
                userId, toAccessTarget(entity), "subagent_not_found");
        return entity;
    }

    private ResourceAccessTarget toAccessTarget(SubagentEntity e) {
        return com.athena.access.service.ScopedResourceSupport.accessTarget(
                ResourceType.SUBAGENT, e.getId(), e.getVisibilityScope(), null, e.getOwnerDepartmentId());
    }

    private void requireAdminOrDeptAdmin(AuthContext actor) {
        com.athena.access.service.ScopedResourceSupport.requireAdminOrDeptAdmin(actor);
    }

    private static List<VisibilityGrantInput> toDomainGrants(List<VisibilityGrantRequestDto> dtos) {
        if (dtos == null) {
            return null;
        }
        return dtos.stream().map(VisibilityGrantRequestDto::toDomain).toList();
    }

    private static boolean hasDisallowedControlChars(String s, boolean allowWhitespace) {
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == 127 || (ch < 32 && (!allowWhitespace || (ch != '\n' && ch != '\r' && ch != '\t')))) {
                return true;
            }
        }
        return false;
    }
}
