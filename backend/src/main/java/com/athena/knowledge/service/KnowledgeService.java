package com.athena.knowledge.service;

import com.athena.access.model.AccessModels.ResolvedVisibilityConfig;
import com.athena.access.model.AccessModels.ReadableResourceCriteria;
import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.model.AccessModels.VisibilityGrant;
import com.athena.access.model.AccessModels.VisibilityGrantInput;
import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.access.service.AccessPolicyService;
import com.athena.access.service.ScopedResourceSupport;
import com.athena.common.CommonUtils;
import com.athena.common.Hashes;
import com.athena.common.Ids;
import com.athena.knowledge.entity.KnowledgeBaseEntity;
import com.athena.knowledge.entity.KnowledgeJobEntity;
import com.athena.knowledge.enums.KnowledgeJobKind;
import com.athena.knowledge.enums.KnowledgeJobState;
import com.athena.knowledge.mapper.KnowledgeBaseMapper;
import com.athena.knowledge.mapper.KnowledgeDocumentMapper;
import com.athena.knowledge.mapper.KnowledgeDocumentMapper.BaseDocumentCount;
import com.athena.knowledge.mapper.KnowledgeJobMapper;
import com.athena.knowledge.mapper.ProjectKnowledgeBaseMapper;
import com.athena.knowledge.model.KnowledgeModels;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseListResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBasePatchRequest;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseRequest;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseResponse;
import com.athena.knowledge.model.KnowledgeModels.VisibilityGrantRequest;
import com.athena.project.service.ProjectService;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 知识库目录 CRUD、三层权限校验与项目知识库绑定服务（文档管理与检索职责已分别拆分至 {@link KnowledgeDocumentService}
 * 与 {@link KnowledgeSearchService}）。
 */
@Service
public class KnowledgeService {

    private final KnowledgeBaseMapper baseMapper;
    private final KnowledgeDocumentMapper documentMapper;
    private final KnowledgeJobMapper jobMapper;
    private final ProjectKnowledgeBaseMapper projectKnowledgeMapper;
    private final AccessPolicyService accessPolicyService;
    private final ProjectService projectService;
    private final Clock clock;

    @Autowired
    public KnowledgeService(
            KnowledgeBaseMapper baseMapper,
            KnowledgeDocumentMapper documentMapper,
            KnowledgeJobMapper jobMapper,
            ProjectKnowledgeBaseMapper projectKnowledgeMapper,
            AccessPolicyService accessPolicyService,
            ProjectService projectService,
            Clock clock) {
        this.baseMapper = baseMapper;
        this.documentMapper = documentMapper;
        this.jobMapper = jobMapper;
        this.projectKnowledgeMapper = projectKnowledgeMapper;
        this.accessPolicyService = accessPolicyService;
        this.projectService = projectService;
        this.clock = clock;
    }

    public KnowledgeService(
            KnowledgeBaseMapper baseMapper,
            KnowledgeJobMapper jobMapper,
            ProjectKnowledgeBaseMapper projectKnowledgeMapper,
            AccessPolicyService accessPolicyService,
            ProjectService projectService,
            Clock clock) {
        this(baseMapper, null, jobMapper, projectKnowledgeMapper, accessPolicyService, projectService, clock);
    }

    // =========================================================================
    // 1. 知识库目录 CRUD（三层权限隔离）
    // =========================================================================

    /**
     * 创建知识库并按统一权限引擎校验可见层级、归属部门与默认授权。
     */
    @SuppressWarnings("null")
    @Transactional(rollbackFor = Exception.class)
    public KnowledgeBaseResponse createBase(String ownerId, KnowledgeBaseRequest req) {
        String owner = requireText(ownerId, "owner_id_required");
        String name = cleanText(req.name(), 120, "knowledge_base_name_invalid");
        String description = req.description() != null
                ? cleanText(req.description(), 500, "knowledge_base_description_invalid")
                : null;

        List<VisibilityGrantInput> grantInputs = req.visibilityGrants() == null
                ? null
                : req.visibilityGrants().stream().map(VisibilityGrantRequest::toInput).toList();
        ResolvedVisibilityConfig resolved = accessPolicyService.resolveAndValidateVisibility(
                owner,
                ResourceType.KNOWLEDGE_BASE,
                req.resolvedScope(),
                req.ownerDepartmentId(),
                grantInputs,
                true,
                null,
                false);

        Instant now = clock.instant();
        KnowledgeBaseEntity entity = new KnowledgeBaseEntity();
        entity.setId(Ids.newId("kb"));
        entity.setOwnerId(owner);
        entity.setName(name);
        entity.setDescription(description);
        entity.setVisibilityScope(resolved.visibilityScope());
        entity.setOwnerDepartmentId(resolved.ownerDepartmentId());
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        entity.setDeletedAt(null);
        baseMapper.insert(entity);

        List<VisibilityGrant> savedGrants = List.of();
        if (resolved.grants() != null) {
            savedGrants = accessPolicyService.replaceResourceGrants(
                    ResourceType.KNOWLEDGE_BASE, entity.getId(), resolved.grants());
        }
        return KnowledgeBaseResponse.fromEntity(entity, savedGrants);
    }

    public KnowledgeBaseListResponse listBases(
            String ownerId,
            int page,
            int pageSize,
            String visibilityScope,
            String ownerDepartmentId,
            boolean includeManageable) {
        return listBases(ownerId, page, pageSize, visibilityScope, ownerDepartmentId, includeManageable, null);
    }

    public KnowledgeBaseListResponse listBases(
            String ownerId,
            int page,
            int pageSize,
            String visibilityScope,
            String ownerDepartmentId,
            boolean includeManageable,
            String query) {
        String owner = requireText(ownerId, "owner_id_required");
        if (page < 1 || pageSize < 1 || pageSize > KnowledgeModels.MAX_PAGE_SIZE) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_pagination");
        }
        String scopeFilter = null;
        if (visibilityScope != null && !visibilityScope.isBlank()) {
            scopeFilter = VisibilityScope.fromValue(visibilityScope).value();
        }
        String departmentFilter = ownerDepartmentId != null && !ownerDepartmentId.isBlank()
                ? ownerDepartmentId.trim()
                : null;
        String queryPattern = buildLikePattern(query);

        ReadableResourceCriteria criteria = accessPolicyService.readableResourceCriteria(owner);
        if (criteria == null) {
            return new KnowledgeBaseListResponse(List.of(), page, pageSize, 0L);
        }
        long total = baseMapper.countReadable(
                criteria, scopeFilter, departmentFilter, includeManageable, queryPattern);
        long offset = (long) (page - 1) * pageSize;
        List<KnowledgeBaseEntity> paged = total == 0L
                ? List.of()
                : baseMapper.selectReadablePage(
                        criteria, scopeFilter, departmentFilter, includeManageable, queryPattern, pageSize, offset);
        List<String> ids = paged.stream().map(KnowledgeBaseEntity::getId).toList();
        Map<String, List<VisibilityGrant>> grantsMap = ids.isEmpty()
                ? Map.of()
                : accessPolicyService.listGrantsForResources(ResourceType.KNOWLEDGE_BASE, ids);
        Map<String, Long> docCounts = countVisibleDocuments(owner, ids);

        List<KnowledgeBaseResponse> items = paged.stream()
                .map(
                        e -> KnowledgeBaseResponse.fromEntity(
                                e,
                                grantsMap.getOrDefault(e.getId(), List.of()),
                                docCounts.getOrDefault(e.getId(), 0L)))
                .toList();
        return new KnowledgeBaseListResponse(items, page, pageSize, total);
    }

    /**
     * 读取单个可读知识库详情（不可读一律抛 404 防探测）。
     */
    public KnowledgeBaseResponse getBase(String ownerId, String baseId) {
        KnowledgeBaseEntity base = requireViewableBase(ownerId, baseId);
        List<VisibilityGrant> grants = accessPolicyService.listGrants(ResourceType.KNOWLEDGE_BASE, base.getId());
        long docCount = countVisibleDocuments(ownerId, List.of(base.getId())).getOrDefault(base.getId(), 0L);
        return KnowledgeBaseResponse.fromEntity(base, grants, docCount);
    }

    /**
     * 更新知识库名称、说明或可见性配置（不可读 404，可读无管理权 403）。
     */
    @Transactional(rollbackFor = Exception.class)
    public KnowledgeBaseResponse updateBase(
            String ownerId, String baseId, KnowledgeBasePatchRequest req) {
        String owner = requireText(ownerId, "owner_id_required");
        boolean hasVisibilityPatch = hasVisibilityPatch(req);
        validateBasePatchRequest(req, hasVisibilityPatch);

        // 先鉴权再加行锁，保持与既有控制面一致的 404/403 边界
        requireManageableBase(owner, baseId);
        KnowledgeBaseEntity current = baseMapper.lockActiveById(baseId);
        if (current == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "knowledge_base_not_found");
        }

        if (req.getName() != null) {
            current.setName(cleanText(req.getName(), 120, "knowledge_base_name_invalid"));
        }
        if (req.getDescription() != null) {
            current.setDescription(
                    cleanText(req.getDescription(), 500, "knowledge_base_description_invalid"));
        }
        current.setUpdatedAt(clock.instant());

        if (!hasVisibilityPatch) {
            baseMapper.updateById(current);
            List<VisibilityGrant> grants = accessPolicyService.listGrants(ResourceType.KNOWLEDGE_BASE, baseId);
            long docCount = countVisibleDocuments(owner, List.of(baseId)).getOrDefault(baseId, 0L);
            return KnowledgeBaseResponse.fromEntity(current, grants, docCount);
        }
        return applyVisibilityPatch(owner, baseId, current, req);
    }

    private static boolean hasVisibilityPatch(KnowledgeBasePatchRequest req) {
        return req.isVisibilityScopeSet()
                || req.isOwnerDepartmentIdSet()
                || req.isVisibilityGrantsSet();
    }

    private static void validateBasePatchRequest(
            KnowledgeBasePatchRequest req, boolean hasVisibilityPatch) {
        if (req.getName() == null && req.getDescription() == null && !hasVisibilityPatch) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_base_patch_empty");
        }
        if (req.isVisibilityScopeSet() && req.getVisibilityScope() == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "visibility_scope_invalid");
        }
    }

    @SuppressWarnings("null")
    private KnowledgeBaseResponse applyVisibilityPatch(
            String owner, String baseId, KnowledgeBaseEntity current, KnowledgeBasePatchRequest req) {
        VisibilityScope targetScope = req.isVisibilityScopeSet() ? req.getVisibilityScope()
                : current.getVisibilityScope();
        String targetDept = resolveTargetDepartment(req, targetScope, current);
        List<VisibilityGrantInput> explicitGrants = !req.isVisibilityGrantsSet() || req.getVisibilityGrants() == null
                ? null
                : req.getVisibilityGrants().stream()
                        .map(VisibilityGrantRequest::toInput)
                        .toList();

        ResolvedVisibilityConfig resolved = ScopedResourceSupport.resolveUpdatedVisibility(
                accessPolicyService,
                owner,
                ResourceType.KNOWLEDGE_BASE,
                toAccessTarget(current),
                targetScope,
                targetDept,
                req.isVisibilityGrantsSet(),
                explicitGrants);

        current.setVisibilityScope(resolved.visibilityScope());
        current.setOwnerDepartmentId(resolved.ownerDepartmentId());
        baseMapper.updateById(current);

        List<VisibilityGrant> grants = ScopedResourceSupport.syncResourceGrants(
                accessPolicyService, ResourceType.KNOWLEDGE_BASE, baseId, resolved);
        long docCount = countVisibleDocuments(owner, List.of(baseId)).getOrDefault(baseId, 0L);
        return KnowledgeBaseResponse.fromEntity(current, grants, docCount);
    }

    private Map<String, Long> countVisibleDocuments(String ownerId, List<String> baseIds) {
        if (documentMapper == null || baseIds == null || baseIds.isEmpty()) {
            return Map.of();
        }
        List<BaseDocumentCount> rows = documentMapper.countVisibleDocumentsByBaseIds(ownerId, baseIds);
        if (rows == null || rows.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> counts = new java.util.HashMap<>();
        for (BaseDocumentCount row : rows) {
            if (row != null && row.knowledgeBaseId() != null) {
                counts.put(row.knowledgeBaseId(), row.documentCount());
            }
        }
        return counts;
    }

    static String buildLikePattern(String rawQuery) {
        if (rawQuery == null) {
            return null;
        }
        String trimmed = rawQuery.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        String escaped = trimmed
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
        return "%" + escaped + "%";
    }

    private static String resolveTargetDepartment(
            KnowledgeBasePatchRequest req, VisibilityScope targetScope, KnowledgeBaseEntity current) {
        if (req.isOwnerDepartmentIdSet()) {
            return req.getOwnerDepartmentId();
        }
        return targetScope == VisibilityScope.DEPARTMENT ? current.getOwnerDepartmentId() : null;
    }

    /**
     * 软删除知识库并登记异步物理清理任务。
     */
    @Transactional(rollbackFor = Exception.class)
    public void deleteBase(String ownerId, String baseId) {
        String owner = requireText(ownerId, "owner_id_required");
        requireManageableBase(owner, baseId);
        KnowledgeBaseEntity locked = baseMapper.lockActiveById(baseId);
        if (locked == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "knowledge_base_not_found");
        }
        Instant now = clock.instant();
        locked.setDeletedAt(now);
        locked.setUpdatedAt(now);
        baseMapper.updateById(locked);
        // 清理原有授权记录并投递后台 cleanup 任务回收 MinIO 原件
        accessPolicyService.replaceResourceGrants(ResourceType.KNOWLEDGE_BASE, baseId, List.of());
        enqueueCleanupJob(owner, baseId, now);
    }

    // =========================================================================
    // 2. 项目知识库绑定
    // =========================================================================

    /**
     * 列出当前用户项目关联且仍具实时可读权限的知识库列表。
     */
    @SuppressWarnings("null")
    public List<KnowledgeBaseResponse> listProjectBases(String ownerId, String projectId) {
        String owner = requireText(ownerId, "owner_id_required");
        projectService.get(owner, projectId);
        List<KnowledgeBaseEntity> bound = projectKnowledgeMapper.listProjectBases(owner, projectId);
        if (bound.isEmpty()) {
            return List.of();
        }
        List<KnowledgeBaseEntity> readable = filterReadableBases(owner, bound);
        List<String> ids = readable.stream().map(KnowledgeBaseEntity::getId).toList();
        Map<String, List<VisibilityGrant>> grantsMap = ids.isEmpty()
                ? Map.of()
                : accessPolicyService.listGrantsForResources(ResourceType.KNOWLEDGE_BASE, ids);
        return readable.stream()
                .map(
                        b -> KnowledgeBaseResponse.fromEntity(
                                b, grantsMap.getOrDefault(b.getId(), List.of())))
                .toList();
    }

    /**
     * 幂等绑定个人项目与当前用户可读的任意层级知识库（上限 20）。
     */
    @Transactional(rollbackFor = Exception.class)
    public void bindProjectBase(String ownerId, String projectId, String baseId) {
        String owner = requireText(ownerId, "owner_id_required");
        projectService.get(owner, projectId);
        requireReadableBase(owner, baseId);

        if (projectKnowledgeMapper.existsBinding(projectId, baseId) > 0) {
            return;
        }
        long count = projectKnowledgeMapper.countProjectBases(owner, projectId);
        if (count >= KnowledgeModels.MAX_PROJECT_KNOWLEDGE_BASES) {
            throw new DomainException(HttpStatus.CONFLICT, "project_knowledge_limit_reached");
        }
        projectKnowledgeMapper.insertBinding(projectId, baseId, owner, clock.instant());
    }

    /**
     * 幂等解除项目与知识库关联。
     */
    @Transactional(rollbackFor = Exception.class)
    public void unbindProjectBase(String ownerId, String projectId, String baseId) {
        String owner = requireText(ownerId, "owner_id_required");
        projectService.get(owner, projectId);
        projectKnowledgeMapper.deleteBinding(owner, projectId, baseId);
    }

    // =========================================================================
    // 3. 共享权限校验与基础辅助方法（供同包 KnowledgeDocumentService / KnowledgeSearchService 复用）
    // =========================================================================

    @SuppressWarnings("null")
    KnowledgeBaseEntity requireReadableBase(String ownerId, String baseId) {
        String owner = requireText(ownerId, "owner_id_required");
        KnowledgeBaseEntity base = baseMapper.selectOne(
                new LambdaQueryWrapper<KnowledgeBaseEntity>()
                        .eq(KnowledgeBaseEntity::getId, baseId)
                        .isNull(KnowledgeBaseEntity::getDeletedAt));
        accessPolicyService.requireReadableOrNotFound(
                owner, base != null ? toAccessTarget(base) : null, "knowledge_base_not_found");
        return base;
    }

    /**
     * 管理/详情视图校验：允许拥有管理权限的管理员查看 restricted 资产，但运行时检索仍严格走 requireReadableBase。
     */
    @SuppressWarnings("null")
    KnowledgeBaseEntity requireViewableBase(String ownerId, String baseId) {
        String owner = requireText(ownerId, "owner_id_required");
        KnowledgeBaseEntity base = baseMapper.selectOne(
                new LambdaQueryWrapper<KnowledgeBaseEntity>()
                        .eq(KnowledgeBaseEntity::getId, baseId)
                        .isNull(KnowledgeBaseEntity::getDeletedAt));
        ResourceAccessTarget target = base != null ? toAccessTarget(base) : null;
        if (target == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "knowledge_base_not_found");
        }
        if (accessPolicyService.canReadTarget(owner, target)
                || accessPolicyService.canManageResource(owner, target)) {
            return base;
        }
        throw new DomainException(HttpStatus.NOT_FOUND, "knowledge_base_not_found");
    }

    @SuppressWarnings("null")
    void requireManageableBase(String ownerId, String baseId) {
        String owner = requireText(ownerId, "owner_id_required");
        KnowledgeBaseEntity base = baseMapper.selectOne(
                new LambdaQueryWrapper<KnowledgeBaseEntity>()
                        .eq(KnowledgeBaseEntity::getId, baseId)
                        .isNull(KnowledgeBaseEntity::getDeletedAt));
        accessPolicyService.requireManageable(
                owner, base != null ? toAccessTarget(base) : null, "knowledge_base_not_found");
    }

    @SuppressWarnings("null")
    List<KnowledgeBaseEntity> filterReadableBases(
            String ownerId, List<KnowledgeBaseEntity> candidates) {
        return com.athena.access.service.ScopedResourceSupport.filterReadable(
                accessPolicyService,
                ownerId,
                ResourceType.KNOWLEDGE_BASE,
                candidates,
                KnowledgeService::toAccessTarget,
                KnowledgeBaseEntity::getId);
    }

    @SuppressWarnings("null")
    Set<String> filterReadableBaseIds(String ownerId, List<String> baseIds) {
        if (baseIds == null || baseIds.isEmpty()) {
            return Set.of();
        }
        List<KnowledgeBaseEntity> bases = baseMapper.selectList(
                new LambdaQueryWrapper<KnowledgeBaseEntity>()
                        .in(KnowledgeBaseEntity::getId, baseIds)
                        .isNull(KnowledgeBaseEntity::getDeletedAt));
        List<KnowledgeBaseEntity> readable = filterReadableBases(ownerId, bases);
        Set<String> ids = new LinkedHashSet<>();
        for (KnowledgeBaseEntity b : readable) {
            ids.add(b.getId());
        }
        return ids;
    }

    void enqueueCleanupJob(String ownerId, String targetId, Instant now) {
        enqueueIndexJob(ownerId, KnowledgeJobKind.CLEANUP, targetId, now);
    }

    public void enqueueIndexJob(String ownerId, KnowledgeJobKind kind, String targetId, Instant now) {
        KnowledgeJobEntity job = new KnowledgeJobEntity();
        job.setId(Ids.newId("kjob"));
        job.setOwnerId(ownerId);
        job.setKind(kind);
        job.setTargetId(targetId);
        job.setStatus(KnowledgeJobState.QUEUED);
        job.setAttemptCount(0);
        job.setExecutionEpoch(0);
        job.setNextAttemptAt(now);
        job.setCreatedAt(now);
        job.setUpdatedAt(now);
        if (kind == KnowledgeJobKind.REINDEX) {
            jobMapper.enqueueReindex(job);
        } else {
            jobMapper.insert(job);
        }
    }

    private static ResourceAccessTarget toAccessTarget(KnowledgeBaseEntity entity) {
        return new ResourceAccessTarget(
                ResourceType.KNOWLEDGE_BASE,
                entity.getId(),
                entity.getVisibilityScope(),
                entity.getOwnerId(),
                entity.getOwnerDepartmentId());
    }

    static String requireText(String value, String code) {
        if (value == null || value.trim().isEmpty()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, code);
        }
        return Normalizer.normalize(value.trim(), Normalizer.Form.NFC);
    }

    static String cleanText(String value, int maxLen, String code) {
        if (value == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, code);
        }
        String normalized = value.trim();
        if (normalized.isEmpty() || normalized.length() > maxLen || CommonUtils.containsControlChar(normalized)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, code);
        }
        return normalized;
    }

    static String sha256Hex(byte[] bytes) {
        return Hashes.sha256Hex(bytes);
    }
}
