package com.athena.subagent.service;

import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.access.model.AccessModels.ResolvedVisibilityConfig;
import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.model.AccessModels.VisibilityGrant;
import com.athena.access.service.AccessPolicyService;
import com.athena.access.service.ScopedResourceSupport;
import com.athena.common.CommonUtils;
import com.athena.common.Ids;
import com.athena.graph.declarative.GraphVersionResolver;
import com.athena.llm.entity.LlmModelProfileVersionEntity;
import com.athena.llm.mapper.LlmModelProfileVersionMapper;
import com.athena.security.model.AuthContext;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.enums.SubagentExecutionMode;
import com.athena.subagent.mapper.SubagentMapper;
import com.athena.subagent.model.SubagentModels;
import com.athena.subagent.model.SubagentModels.BuiltInDeclarativeSubagentSpec;
import com.athena.subagent.model.SubagentModels.SubagentAvailableToolsResponse;
import com.athena.subagent.model.SubagentModels.SubagentCreateRequest;
import com.athena.subagent.model.SubagentModels.SubagentEnabledRequest;
import com.athena.subagent.model.SubagentModels.SubagentListResponse;
import com.athena.subagent.model.SubagentModels.SubagentResponse;
import com.athena.subagent.model.SubagentModels.SubagentUpdateRequest;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 自定义 Subagent 配置管理与权限过滤应用服务。
 */
@Service
public class SubagentService {

    private final SubagentMapper subagentMapper;
    private final LlmModelProfileVersionMapper modelProfileMapper;
    private final AccessPolicyService accessPolicyService;
    private final SubagentAvailableToolsSupport availableToolsSupport;
    private final SubagentDeclarativeGraphSupport declarativeGraphSupport;

    @Autowired
    public SubagentService(
            SubagentMapper subagentMapper,
            LlmModelProfileVersionMapper modelProfileMapper,
            AccessPolicyService accessPolicyService,
            GraphVersionResolver graphVersionResolver) {
        this.subagentMapper = subagentMapper;
        this.modelProfileMapper = modelProfileMapper;
        this.accessPolicyService = accessPolicyService;
        this.availableToolsSupport =
                new SubagentAvailableToolsSupport(subagentMapper, accessPolicyService);
        this.declarativeGraphSupport =
                new SubagentDeclarativeGraphSupport(
                        Objects.requireNonNull(graphVersionResolver, "graphVersionResolver"));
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
     * 返回当前管理员可选的受控外部工具分组目录（平台内置工具默认对子智能体开放，绝不包含 dispatch_subagents）。
     */
    public SubagentAvailableToolsResponse listAvailableTools(AuthContext actor) {
        ScopedResourceSupport.requireAdminOrDeptAdmin(actor);
        return availableToolsSupport.listAvailableTools(actor.user().id());
    }

    /**
     * 创建新的 Subagent 配置。
     */
    @Transactional
    public SubagentResponse createSubagent(AuthContext actor, SubagentCreateRequest req) {
        String userId = actor.user().id();
        ScopedResourceSupport.requireAdminOrDeptAdmin(actor);

        SubagentExecutionMode executionMode =
                req.executionMode() != null ? req.executionMode() : SubagentExecutionMode.REACT;
        String graphSlug =
                executionMode == SubagentExecutionMode.DECLARATIVE_GRAPH
                        ? CommonUtils.trimToNull(req.graphSlug())
                        : null;
        String graphVersionId =
                executionMode == SubagentExecutionMode.DECLARATIVE_GRAPH
                        ? CommonUtils.trimToNull(req.graphVersionId())
                        : null;
        declarativeGraphSupport.validateDeclarativeGraphBinding(
                executionMode, graphSlug, graphVersionId);

        String slug = validateSlug(req.slug());
        String name = validateName(req.name());
        String description = validateDescription(req.description());
        String systemPrompt =
                SubagentDeclarativeGraphSupport.resolveCreateSystemPrompt(
                        executionMode, req.systemPrompt());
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
        entity.setExecutionMode(executionMode);
        entity.setGraphSlug(graphSlug);
        entity.setGraphVersionId(graphVersionId);
        entity.setIsBuiltin(false);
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
        if (Boolean.TRUE.equals(entity.getIsBuiltin())) {
            throw new DomainException(HttpStatus.CONFLICT, "subagent_builtin_delete_forbidden");
        }
        Instant now = Instant.now();
        entity.setEnabled(false);
        entity.setDeletedAt(now);
        entity.setVersion(entity.getVersion() + 1);
        entity.setUpdatedAt(now);
        subagentMapper.updateById(entity);
        accessPolicyService.deleteResourceGrants(ResourceType.SUBAGENT, subagentId);
    }

    /**
     * 启动期幂等注册内置声明式子智能体；若同 Slug 活跃记录已存在则跳过。
     */
    @SuppressWarnings("null")
    @Transactional
    public void ensureBuiltInDeclarativeSubagent(BuiltInDeclarativeSubagentSpec spec) {
        SubagentEntity existing =
                subagentMapper.selectOne(
                        new LambdaQueryWrapper<SubagentEntity>()
                                .eq(SubagentEntity::getSlug, spec.slug())
                                .isNull(SubagentEntity::getDeletedAt)
                                .last("LIMIT 1"));
        if (existing != null) {
            return;
        }
        Instant now = Instant.now();
        SubagentEntity subagent = new SubagentEntity();
        subagent.setId(spec.id());
        subagent.setSlug(spec.slug());
        subagent.setName(spec.name());
        subagent.setDescription(spec.description());
        subagent.setSystemPrompt("");
        subagent.setAllowedToolIds(List.of());
        subagent.setEnabled(true);
        subagent.setVisibilityScope(VisibilityScope.COMPANY);
        subagent.setExecutionMode(SubagentExecutionMode.DECLARATIVE_GRAPH);
        subagent.setGraphSlug(spec.graphSlug());
        subagent.setGraphVersionId(null);
        subagent.setIsBuiltin(true);
        subagent.setMaxLlmRequests(spec.maxLlmRequests());
        subagent.setTimeoutSeconds(spec.timeoutSeconds());
        subagent.setVersion(1);
        subagent.setCreatedAt(now);
        subagent.setUpdatedAt(now);
        subagentMapper.insert(subagent);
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
        return SubagentAvailableToolsSupport.normalizeAndValidateAllowedTools(raw);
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

    private void applyTextAndExecutionUpdates(
            SubagentEntity entity, String subagentId, SubagentUpdateRequest req) {
        if (req.slug() != null) {
            String nextSlug = validateSlug(req.slug());
            if (!nextSlug.equals(entity.getSlug())) {
                if (Boolean.TRUE.equals(entity.getIsBuiltin())) {
                    throw new DomainException(
                            HttpStatus.CONFLICT, "subagent_builtin_slug_immutable");
                }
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
        SubagentExecutionMode effectiveMode =
                declarativeGraphSupport.applyExecutionModeAndGraphUpdates(entity, req);
        if (req.systemPrompt() != null) {
            entity.setSystemPrompt(
                    effectiveMode == SubagentExecutionMode.DECLARATIVE_GRAPH
                            ? SubagentDeclarativeGraphSupport.validateDeclarativeSystemPrompt(
                                    req.systemPrompt())
                            : validateSystemPrompt(req.systemPrompt()));
        } else if (effectiveMode == SubagentExecutionMode.REACT) {
            entity.setSystemPrompt(validateSystemPrompt(entity.getSystemPrompt()));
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
        return availableToolsSupport.validateAndVerifyAllowedTools(raw);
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
