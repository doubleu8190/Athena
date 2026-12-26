package com.athena.skill.service;

import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.access.model.AccessModels.ResolvedVisibilityConfig;
import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.model.AccessModels.ReadableResourceCriteria;
import com.athena.access.model.AccessModels.VisibilityGrant;
import com.athena.access.model.AccessModels.VisibilityGrantInput;
import com.athena.access.model.AccessModels.VisibilityGrantRequestDto;
import com.athena.access.service.AccessPolicyService;
import com.athena.access.service.ScopedResourceSupport;
import com.athena.common.Ids;
import com.athena.config.JacksonConfig;
import com.athena.security.model.AuthContext;
import com.athena.skill.entity.SkillEntity;
import com.athena.skill.entity.SkillVersionEntity;
import com.athena.skill.enums.SkillFormat;
import com.athena.skill.enums.SkillRequestOperation;
import com.athena.skill.mapper.SkillExecutionMapper;
import com.athena.skill.mapper.SkillMapper;
import com.athena.skill.mapper.SkillVersionMapper;
import com.athena.skill.model.SkillModels.AdminSkillMarkdownCreateRequest;
import com.athena.skill.model.SkillModels.AdminSkillMarkdownVersionRequest;
import com.athena.skill.model.SkillModels.SkillAdminDetailsResponse;
import com.athena.skill.model.SkillModels.SkillConfigurationRequest;
import com.athena.skill.model.SkillModels.SkillDependencyCheckResponse;
import com.athena.skill.model.SkillModels.SkillDraft;
import com.athena.skill.model.SkillModels.SkillExecutionResponse;
import com.athena.skill.model.SkillModels.SkillListResponse;
import com.athena.skill.model.SkillModels.SkillManifest;
import com.athena.skill.model.SkillModels.SkillMarkdownParseResponse;
import com.athena.skill.model.SkillModels.SkillSummaryResponse;
import com.athena.skill.model.SkillModels.SkillVersionListResponse;
import com.athena.skill.model.SkillModels.SkillVersionResponse;
import com.athena.skill.model.SkillModels.ValidatedSkillPackage;
import com.athena.skill.runtime.MarkdownSkillParser;
import com.athena.skill.runtime.SkillPackageService;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Skill 全生命周期应用服务：用户可见目录、个人 Markdown 技能、企业技能包与执行排查。
 */
@Service
public class SkillService {

    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();
    private static final int MAX_VERSION_PAGE_SIZE = 100;
    private static final int VERSION_QUERY_BATCH_SIZE = 200;

    private final SkillMapper skillMapper;
    private final SkillVersionMapper versionMapper;
    private final MarkdownSkillParser markdownParser;
    private final AccessPolicyService accessPolicyService;
    private final SkillPackageImportService packageImportService;
    private final SkillExecutionLogService executionLogService;

    @Autowired
    public SkillService(
            SkillMapper skillMapper,
            SkillVersionMapper versionMapper,
            MarkdownSkillParser markdownParser,
            AccessPolicyService accessPolicyService,
            SkillPackageImportService packageImportService,
            SkillExecutionLogService executionLogService) {
        this.skillMapper = skillMapper;
        this.versionMapper = versionMapper;
        this.markdownParser = markdownParser;
        this.accessPolicyService = accessPolicyService;
        this.packageImportService = packageImportService;
        this.executionLogService = executionLogService;
    }

    // 兼容既有测试直接构造器
    public SkillService(
            SkillMapper skillMapper,
            SkillVersionMapper versionMapper,
            SkillExecutionMapper executionMapper,
            MarkdownSkillParser markdownParser,
            SkillPackageService packageService,
            AccessPolicyService accessPolicyService,
            ObjectStorageService objectStorageService,
            TransactionTemplate transactionTemplate) {
        this(
                skillMapper,
                versionMapper,
                markdownParser,
                accessPolicyService,
                new SkillPackageImportService(
                        skillMapper,
                        versionMapper,
                        markdownParser,
                        packageService,
                        accessPolicyService,
                        transactionTemplate),
                new SkillExecutionLogService(executionMapper, objectStorageService));
    }

    public SkillListResponse userDirectory(AuthContext actor) {
        List<SkillEntity> visible = listEnabledSkillsForUser(actor.user().id());
        return new SkillListResponse(buildSummaries(visible));
    }

    @SuppressWarnings("null")
    public List<SkillEntity> listEnabledSkillsForUser(String userId) {
        var criteria = accessPolicyService.readableResourceCriteria(userId);
        if (criteria == null) {
            return List.of();
        }
        return skillMapper.selectEnabledReadable(criteria);
    }

    public SkillVersionEntity getVersionEntity(String versionId) {
        if (versionId == null || versionId.isBlank()) {
            return null;
        }
        return versionMapper.selectById(versionId);
    }

    @SuppressWarnings("null")
    public Map<String, SkillVersionEntity> getVersionEntitiesByIds(Collection<String> versionIds) {
        if (versionIds == null || versionIds.isEmpty()) {
            return Map.of();
        }
        Set<String> validIds = new LinkedHashSet<>();
        for (String id : versionIds) {
            if (id != null && !id.isBlank()) {
                validIds.add(id);
            }
        }
        if (validIds.isEmpty()) {
            return Map.of();
        }
        List<String> uniqueIds = new ArrayList<>(validIds);
        Map<String, SkillVersionEntity> result = new LinkedHashMap<>(uniqueIds.size());
        for (int start = 0; start < uniqueIds.size(); start += VERSION_QUERY_BATCH_SIZE) {
            int end = Math.min(start + VERSION_QUERY_BATCH_SIZE, uniqueIds.size());
            List<SkillVersionEntity> rows = versionMapper.selectList(
                    new LambdaQueryWrapper<SkillVersionEntity>()
                            .in(SkillVersionEntity::getId, uniqueIds.subList(start, end)));
            for (SkillVersionEntity row : rows) {
                if (row != null && row.getId() != null) {
                    result.put(row.getId(), row);
                }
            }
        }
        return result;
    }

    @SuppressWarnings("null")
    public SkillListResponse listAdmin(AuthContext actor, int page, int pageSize) {
        requireAdminOrDeptAdmin(actor);
        ReadableResourceCriteria criteria = accessPolicyService.readableResourceCriteria(actor.user().id());
        if (criteria == null) {
            return new SkillListResponse(List.of());
        }
        int safePage = Math.max(1, page);
        int safeSize = Math.min(200, Math.max(1, pageSize));
        long offset = (long) (safePage - 1) * safeSize;
        long total = skillMapper.countManageableAdmin(criteria);
        if (total == 0L || offset >= total) {
            return new SkillListResponse(List.of());
        }
        return new SkillListResponse(
                buildSummaries(skillMapper.selectManageableAdminPage(criteria, safeSize, offset)));
    }

    public SkillMarkdownParseResponse parseAdminMarkdown(
            AuthContext actor, String filename, byte[] rawBytes) {
        requireAdminOrDeptAdmin(actor);
        return parseMarkdownDocument(filename, rawBytes);
    }

    SkillMarkdownParseResponse parseMarkdownDocument(String filename, byte[] rawBytes) {
        SkillDraft draft = markdownParser.parseUploadedMarkdown(filename, rawBytes);
        return new SkillMarkdownParseResponse(draft.name(), draft.description(), draft.guide());
    }

    public SkillAdminDetailsResponse importPackage(
            AuthContext actor,
            byte[] zipBytes,
            String idempotencyKey,
            String label,
            String scope,
            String ownerDepartmentId,
            List<VisibilityGrantRequestDto> grantsDto) {
        return packageImportService.importPackage(
                this, actor, zipBytes, idempotencyKey, label, scope, ownerDepartmentId, grantsDto);
    }

    @Transactional
    public SkillAdminDetailsResponse createAdminMarkdown(
            AuthContext actor, AdminSkillMarkdownCreateRequest req, String idempotencyKey) {
        String userId = actor.user().id();
        requireAdminOrDeptAdmin(actor);
        String normKey = requireIdempotencyKey(idempotencyKey);

        SkillDraft draft = markdownParser.validateContent(req.name(), req.description(), req.guide());
        String optionalSlug = markdownParser.validateOptionalAdminSlug(req.slug());
        String starterPrompt = markdownParser.validateStarterPrompt(req.starterPrompt());
        VisibilityScope targetScope = req.visibilityScope() != null ? req.visibilityScope() : VisibilityScope.COMPANY;

        ResolvedVisibilityConfig resolvedVis = accessPolicyService.resolveAndValidateVisibility(
                userId,
                ResourceType.SKILL,
                targetScope,
                req.ownerDepartmentId(),
                ScopedResourceSupport.toDomainGrants(req.visibilityGrants()),
                true,
                null,
                false);

        String fingerprint = adminMarkdownCreateFingerprint(draft, resolvedVis, optionalSlug);
        SkillVersionEntity existingOp = findIdempotentVersion(
                userId, SkillRequestOperation.IMPORT, normKey, fingerprint);
        if (existingOp != null) {
            return buildAdminDetails(requireManageableAdminSkill(userId, existingOp.getSkillId()));
        }
        Instant now = Instant.now();
        String skillId = Ids.newId("skill");
        String slug = optionalSlug != null ? optionalSlug : buildGeneratedSlug(draft.name(), skillId);
        ensureActiveSlugAvailable(
                resolvedVis.visibilityScope(), resolvedVis.ownerDepartmentId(), slug);

        String versionId = Ids.newId("skillver");
        String guideSha256 = MarkdownSkillParser.sha256Hex(draft.guide().getBytes(StandardCharsets.UTF_8));
        SkillManifest manifest = markdownParser.buildMarkdownManifest(slug, draft, guideSha256);

        SkillEntity skill = newAdminSkillEntity(
                skillId,
                slug,
                resolvedVis,
                req.enabled() == null || req.enabled(),
                SkillFormat.MARKDOWN,
                Boolean.TRUE.equals(req.featured()),
                starterPrompt,
                userId,
                now);
        skillMapper.insert(skill);

        SkillVersionEntity version = insertMarkdownVersion(
                versionId, skillId, 1, "v1", draft, manifest, guideSha256, userId,
                SkillRequestOperation.IMPORT, normKey, fingerprint, null, now);
        skill.setCurrentVersionId(version.getId());
        skillMapper.updateById(skill);
        ScopedResourceSupport.syncResourceGrants(accessPolicyService, ResourceType.SKILL, skillId, resolvedVis);
        return buildAdminDetails(skill);
    }

    public SkillAdminDetailsResponse getAdminDetails(AuthContext actor, String skillId) {
        requireAdminOrDeptAdmin(actor);
        return buildAdminDetails(requireManageableAdminSkill(actor.user().id(), skillId));
    }

    public SkillAdminDetailsResponse addAdminVersion(
            AuthContext actor,
            String skillId,
            byte[] zipBytes,
            String idempotencyKey,
            String label,
            boolean activate) {
        return packageImportService.addAdminVersion(
                this, actor, skillId, zipBytes, idempotencyKey, label, activate);
    }

    @Transactional
    public SkillAdminDetailsResponse addAdminMarkdownVersion(
            AuthContext actor,
            String skillId,
            AdminSkillMarkdownVersionRequest req,
            String idempotencyKey) {
        String userId = actor.user().id();
        requireAdminOrDeptAdmin(actor);
        String normKey = requireIdempotencyKey(idempotencyKey);

        SkillDraft draft = markdownParser.validateContent(req.name(), req.description(), req.guide());
        boolean activate = req.activate() == null || req.activate();
        String fingerprint = addMarkdownVersionFingerprint(skillId, draft, activate);
        SkillVersionEntity existingOp = findIdempotentVersion(
                userId, SkillRequestOperation.ADD_VERSION, normKey, fingerprint);
        if (existingOp != null) {
            return buildAdminDetails(requireManageableAdminSkill(userId, existingOp.getSkillId()));
        }

        SkillEntity skill = lockAndRequireManageableAdminSkill(userId, skillId);
        SkillVersionEntity replay = findIdempotentVersion(
                userId, SkillRequestOperation.ADD_VERSION, normKey, fingerprint);
        if (replay != null) {
            return buildAdminDetails(requireManageableAdminSkill(userId, replay.getSkillId()));
        }
        if (skill.getFormat() != SkillFormat.MARKDOWN) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "skill_format_mismatch");
        }
        if (!Objects.equals(skill.getVersion(), req.expectedVersion())) {
            throw new DomainException(HttpStatus.CONFLICT, "skill_revision_conflict");
        }

        int nextOrdinal = versionMapper.selectMaxOrdinal(skillId) + 1;
        String versionLabel = markdownParser.resolveVersionLabel(req.label(), nextOrdinal);
        String versionId = Ids.newId("skillver");
        String guideSha256 = MarkdownSkillParser.sha256Hex(draft.guide().getBytes(StandardCharsets.UTF_8));
        SkillManifest manifest = markdownParser.buildMarkdownManifest(skill.getSlug(), draft, guideSha256);
        Instant now = Instant.now();

        insertMarkdownVersion(
                versionId, skillId, nextOrdinal, versionLabel, draft, manifest, guideSha256, userId,
                SkillRequestOperation.ADD_VERSION, normKey, fingerprint, skillId, now);
        if (activate) {
            skill.setCurrentVersionId(versionId);
        }
        skill.setVersion(skill.getVersion() + 1);
        skill.setUpdatedAt(now);
        skillMapper.updateById(skill);
        return buildAdminDetails(skill);
    }

    public SkillVersionListResponse listVersions(
            AuthContext actor, String skillId, int page, int pageSize) {
        requireAdminOrDeptAdmin(actor);
        requireManageableAdminSkill(actor.user().id(), skillId);
        return listSkillVersions(skillId, page, pageSize);
    }

    public SkillVersionResponse getVersion(
            AuthContext actor, String skillId, String versionId) {
        requireAdminOrDeptAdmin(actor);
        requireManageableAdminSkill(actor.user().id(), skillId);
        return getSkillVersion(skillId, versionId);
    }

    @Transactional
    public SkillAdminDetailsResponse configureSkill(
            AuthContext actor, String skillId, SkillConfigurationRequest req) {
        String userId = actor.user().id();
        requireAdminOrDeptAdmin(actor);

        SkillEntity skill = lockAndRequireManageableAdminSkill(userId, skillId);
        if (!Objects.equals(skill.getVersion(), req.expectedVersion())) {
            throw new DomainException(HttpStatus.CONFLICT, "skill_revision_conflict");
        }
        SkillVersionEntity targetVersion = versionMapper.selectById(req.currentVersionId());
        if (targetVersion == null || !skillId.equals(targetVersion.getSkillId())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "skill_version_not_found");
        }

        VisibilityScope currentScope = skill.getVisibilityScope();
        List<VisibilityGrantInput> grantInputs = ScopedResourceSupport.toDomainGrants(req.visibilityGrants());
        ResolvedVisibilityConfig resolvedVis = ScopedResourceSupport.resolveUpdatedVisibility(
                accessPolicyService,
                userId,
                ResourceType.SKILL,
                toAccessTarget(skill),
                currentScope,
                skill.getOwnerDepartmentId(),
                grantInputs != null,
                grantInputs);

        String starterPrompt = req.starterPromptPresent()
                ? markdownParser.validateStarterPrompt(req.starterPrompt())
                : skill.getStarterPrompt();
        boolean featured = req.featured() != null ? req.featured() : Boolean.TRUE.equals(skill.getFeatured());

        Instant now = Instant.now();
        skill.setCurrentVersionId(targetVersion.getId());
        skill.setEnabled(Boolean.TRUE.equals(req.enabled()));
        skill.setScriptRequiresApproval(Boolean.TRUE.equals(req.scriptRequiresApproval()));
        skill.setFeatured(featured);
        skill.setStarterPrompt(starterPrompt);
        skill.setVersion(skill.getVersion() + 1);
        skill.setUpdatedAt(now);
        skillMapper.updateById(skill);
        ScopedResourceSupport.syncResourceGrants(accessPolicyService, ResourceType.SKILL, skillId, resolvedVis);
        return buildAdminDetails(skill);
    }

    @Transactional
    public void deleteAdminSkill(AuthContext actor, String skillId, int expectedVersion) {
        if (expectedVersion < 1) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "skill_revision_invalid");
        }
        String userId = actor.user().id();
        requireAdminOrDeptAdmin(actor);
        SkillEntity skill = lockAndRequireManageableAdminSkill(userId, skillId);
        if (skill.getVisibilityScope() == VisibilityScope.COMPANY) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "company_skill_delete_unsupported");
        }
        if (!Objects.equals(skill.getVersion(), expectedVersion)) {
            throw new DomainException(HttpStatus.CONFLICT, "skill_revision_conflict");
        }
        Instant now = Instant.now();
        skill.setEnabled(false);
        skill.setDeletedAt(now);
        skill.setVersion(skill.getVersion() + 1);
        skill.setUpdatedAt(now);
        skillMapper.updateById(skill);
    }

    public SkillExecutionResponse getExecution(AuthContext actor, String callId) {
        return executionLogService.getExecution(actor, callId, this::requireManageableAdminSkill);
    }

    public InputStream openExecutionLog(AuthContext actor, String callId) {
        return executionLogService.openExecutionLog(actor, callId, this::requireManageableAdminSkill);
    }

    private void requireAdminOrDeptAdmin(AuthContext actor) {
        ScopedResourceSupport.requireAdminOrDeptAdmin(actor);
    }

    SkillEntity requirePersonalSkill(String userId, String skillId) {
        SkillEntity skill = skillMapper.selectById(skillId);
        if (skill == null
                || skill.getDeletedAt() != null
                || skill.getVisibilityScope() != VisibilityScope.PERSONAL
                || !userId.equals(skill.getOwnerId())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "skill_not_found");
        }
        return skill;
    }

    SkillEntity requireManageableAdminSkill(String userId, String skillId) {
        return loadManageableAdminSkill(userId, skillId, false);
    }

    private SkillEntity lockAndRequireManageableAdminSkill(String userId, String skillId) {
        return loadManageableAdminSkill(userId, skillId, true);
    }

    private SkillEntity loadManageableAdminSkill(String userId, String skillId, boolean lock) {
        SkillEntity skill = lock ? lockSkillForUpdate(skillId) : skillMapper.selectById(skillId);
        return validateManageableAdminSkill(userId, skill);
    }

    SkillEntity validateManageableAdminSkill(String userId, SkillEntity skill) {
        if (skill == null
                || skill.getDeletedAt() != null
                || skill.getVisibilityScope() == VisibilityScope.PERSONAL) {
            throw new DomainException(HttpStatus.NOT_FOUND, "skill_not_found");
        }
        accessPolicyService.requireManageable(userId, toAccessTarget(skill), "skill_not_found");
        return skill;
    }

    SkillEntity lockSkillForUpdate(String skillId) {
        SkillEntity locked = skillMapper.selectByIdForUpdate(skillId);
        return locked != null ? locked : skillMapper.selectById(skillId);
    }

    @SuppressWarnings("null")
    void ensureActiveSlugAvailable(VisibilityScope scope, String ownerDeptId, String slug) {
        LambdaQueryWrapper<SkillEntity> qw = new LambdaQueryWrapper<SkillEntity>()
                .eq(SkillEntity::getVisibilityScope, scope)
                .eq(SkillEntity::getSlug, slug)
                .isNull(SkillEntity::getDeletedAt);
        if (scope == VisibilityScope.DEPARTMENT) {
            qw.eq(SkillEntity::getOwnerDepartmentId, ownerDeptId);
        }
        if (skillMapper.selectCount(qw) > 0) {
            throw new DomainException(HttpStatus.CONFLICT, "skill_slug_conflict");
        }
    }

    private ResourceAccessTarget toAccessTarget(SkillEntity skill) {
        return new ResourceAccessTarget(
                ResourceType.SKILL,
                skill.getId(),
                skill.getVisibilityScope(),
                skill.getOwnerId(),
                skill.getOwnerDepartmentId());
    }

    @SuppressWarnings("null")
    private SkillVersionListResponse listSkillVersions(String skillId, int page, int pageSize) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(MAX_VERSION_PAGE_SIZE, Math.max(1, pageSize));
        long total = versionMapper.countBySkillId(skillId);
        long offset = (long) (safePage - 1) * safeSize;
        List<SkillVersionEntity> rows = total == 0 || offset >= total
                ? List.of()
                : versionMapper.selectPageBySkillId(skillId, safeSize, offset);
        List<SkillVersionResponse> items = rows.stream().map(SkillVersionResponse::fromEntity).toList();
        return new SkillVersionListResponse(items, total, safePage, safeSize);
    }

    private SkillVersionResponse getSkillVersion(String skillId, String versionId) {
        SkillVersionEntity version = versionMapper.selectById(versionId);
        if (version == null || !skillId.equals(version.getSkillId())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "skill_version_not_found");
        }
        return SkillVersionResponse.fromEntity(version);
    }

    @SuppressWarnings("null")
    List<SkillSummaryResponse> buildSummaries(List<SkillEntity> skills) {
        if (skills.isEmpty()) {
            return List.of();
        }
        List<String> skillIds = skills.stream().map(SkillEntity::getId).toList();
        Map<String, List<VisibilityGrant>> grantsMap = accessPolicyService.listGrantsForResources(
                ResourceType.SKILL, skillIds);
        List<String> versionIds = skills.stream()
                .map(SkillEntity::getCurrentVersionId)
                .filter(id -> id != null && !id.isBlank())
                .toList();
        Map<String, SkillVersionEntity> versionsById = getVersionEntitiesByIds(versionIds);
        List<SkillSummaryResponse> result = new ArrayList<>(skills.size());
        for (SkillEntity skill : skills) {
            SkillVersionEntity ver = skill.getCurrentVersionId() != null
                    ? versionsById.get(skill.getCurrentVersionId())
                    : null;
            List<VisibilityGrant> grants = grantsMap.getOrDefault(skill.getId(), List.of());
            result.add(SkillSummaryResponse.from(skill, ver, grants));
        }
        return result;
    }

    @SuppressWarnings("null")
    SkillAdminDetailsResponse buildAdminDetails(SkillEntity skill) {
        List<SkillVersionEntity> versions = versionMapper.selectList(
                new LambdaQueryWrapper<SkillVersionEntity>()
                        .eq(SkillVersionEntity::getSkillId, skill.getId())
                        .orderByDesc(SkillVersionEntity::getOrdinal));
        SkillVersionEntity current = versions.stream()
                .filter(v -> Objects.equals(v.getId(), skill.getCurrentVersionId()))
                .findFirst()
                .orElse(versions.isEmpty() ? null : versions.get(0));
        List<VisibilityGrant> grants = accessPolicyService.listGrants(ResourceType.SKILL, skill.getId());
        return SkillAdminDetailsResponse.from(skill, current, grants, versions);
    }

    SkillVersionEntity insertMarkdownVersion(
            String versionId, String skillId, int ordinal, String label,
            SkillDraft draft, SkillManifest manifest, String sha256,
            String createdBy, SkillRequestOperation requestOperation,
            String idempotencyKey, String fingerprint, String targetSkillId, Instant now) {
        return insertVersion(
                versionId, skillId, ordinal, label, draft.guide(), manifest, null, sha256,
                List.of(), createdBy, requestOperation, idempotencyKey, fingerprint, targetSkillId, now);
    }

    SkillVersionEntity insertPackageVersion(
            String versionId, String skillId, int ordinal, String label,
            ValidatedSkillPackage pkg, String objectKey,
            String createdBy, SkillRequestOperation requestOperation,
            String idempotencyKey, String fingerprint, String targetSkillId, Instant now) {
        return insertVersion(
                versionId, skillId, ordinal, label, pkg.guide(), pkg.manifest(), objectKey,
                pkg.packageSha256(), pkg.dependencies(), createdBy, requestOperation,
                idempotencyKey, fingerprint, targetSkillId, now);
    }

    private SkillVersionEntity insertVersion(
            String versionId, String skillId, int ordinal, String label,
            String guide, SkillManifest manifest, String objectKey, String sha256,
            List<String> dependencies,
            String createdBy, SkillRequestOperation requestOperation,
            String idempotencyKey, String fingerprint, String targetSkillId, Instant now) {
        SkillVersionEntity version = new SkillVersionEntity();
        version.setId(versionId);
        version.setSkillId(skillId);
        version.setOrdinal(ordinal);
        version.setLabel(label);
        version.setGuide(guide);
        version.setManifest(manifest);
        version.setObjectKey(objectKey);
        version.setPackageSha256(sha256);
        version.setDependencyRequirements(dependencies);
        version.setDependencyCheck(SkillDependencyCheckResponse.defaultSatisfied(now));
        version.setCreatedBy(createdBy);
        version.setRequestOperation(requestOperation);
        version.setIdempotencyKey(idempotencyKey);
        version.setRequestFingerprint(fingerprint);
        version.setRequestTargetSkillId(targetSkillId);
        version.setCreatedAt(now);
        versionMapper.insert(version);
        return version;
    }

    @SuppressWarnings("null")
    SkillVersionEntity findIdempotentVersion(
            String userId, SkillRequestOperation operation, String key, String fingerprint) {
        SkillVersionEntity existing = versionMapper.selectOne(
                new LambdaQueryWrapper<SkillVersionEntity>()
                        .eq(SkillVersionEntity::getCreatedBy, userId)
                        .eq(SkillVersionEntity::getRequestOperation, operation)
                        .eq(SkillVersionEntity::getIdempotencyKey, key));
        if (existing == null) {
            return null;
        }
        if (!Objects.equals(existing.getRequestFingerprint(), fingerprint)) {
            throw new DomainException(HttpStatus.CONFLICT, "idempotency_key_conflict");
        }
        return existing;
    }

    static SkillEntity newAdminSkillEntity(
            String skillId,
            String slug,
            ResolvedVisibilityConfig resolvedVis,
            boolean enabled,
            SkillFormat format,
            boolean featured,
            String starterPrompt,
            String createdBy,
            Instant now) {
        SkillEntity skill = new SkillEntity();
        skill.setId(skillId);
        skill.setSlug(slug);
        skill.setVisibilityScope(resolvedVis.visibilityScope());
        skill.setOwnerId(null);
        skill.setOwnerDepartmentId(resolvedVis.ownerDepartmentId());
        skill.setDeletedAt(null);
        skill.setCurrentVersionId(null);
        skill.setEnabled(enabled);
        skill.setScriptRequiresApproval(false);
        skill.setFormat(format);
        skill.setFeatured(featured);
        skill.setStarterPrompt(starterPrompt);
        skill.setVersion(1);
        skill.setCreatedBy(createdBy);
        skill.setCreatedAt(now);
        skill.setUpdatedAt(now);
        return skill;
    }

    static String requireIdempotencyKey(String key) {
        if (key == null || key.isBlank() || key.trim().length() > 128) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "idempotency_key_invalid");
        }
        return key.trim();
    }

    static String buildGeneratedSlug(String name, String skillId) {
        String ascii = name.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-+|-+$", "");
        String suffix = skillId.length() > 8 ? skillId.substring(skillId.length() - 8) : skillId;
        String base = ascii.isEmpty() ? "skill" : ascii;
        if (base.length() > 54) {
            base = base.substring(0, 54).replaceAll("-+$", "");
        }
        return base + "-" + suffix;
    }

    private static String adminMarkdownCreateFingerprint(
            SkillDraft draft, ResolvedVisibilityConfig vis, String optionalSlug) {
        return computeFingerprint(
                "op", "admin_markdown_create",
                "name", draft.name(),
                "description", draft.description(),
                "guide", draft.guide(),
                "scope", vis.visibilityScope().value(),
                "owner_department_id", vis.ownerDepartmentId(),
                "slug", optionalSlug);
    }

    private static String addMarkdownVersionFingerprint(
            String skillId, SkillDraft draft, boolean activate) {
        return computeFingerprint(
                "op", "add_markdown_version",
                "skill_id", skillId,
                "name", draft.name(),
                "description", draft.description(),
                "guide", draft.guide(),
                "activate", String.valueOf(activate));
    }

    static String computeFingerprint(String... kvPairs) {
        Map<String, String> sorted = new TreeMap<>();
        for (int i = 0; i + 1 < kvPairs.length; i += 2) {
            sorted.put(kvPairs[i], kvPairs[i + 1] != null ? kvPairs[i + 1] : "");
        }
        try {
            return MarkdownSkillParser.sha256Hex(JSON_MAPPER.writeValueAsBytes(sorted));
        } catch (Exception e) {
            throw new IllegalStateException("fingerprint_error", e);
        }
    }
}
