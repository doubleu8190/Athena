package com.athena.skill.service;

import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.access.model.AccessModels.ReadableResourceCriteria;
import com.athena.access.model.AccessModels.ResolvedVisibilityConfig;
import com.athena.access.model.AccessModels.ResourceAccessTarget;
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
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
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

@Service
public class SkillService {

    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();
    private static final int MAX_ADMIN_PAGE_SIZE = 200;
    private static final int MAX_VERSION_PAGE_SIZE = 100;
    private static final int VERSION_QUERY_BATCH_SIZE = 200;
    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 128;
    private static final int GENERATED_SLUG_SUFFIX_LENGTH = 8;
    private static final int GENERATED_SLUG_BASE_MAX_LENGTH = 54;
    private static final int INITIAL_REVISION = 1;
    private static final int INITIAL_ORDINAL = 1;
    private static final String SKILL_ID_PREFIX = "skill";
    private static final String SKILL_VERSION_ID_PREFIX = "skillver";
    private static final String INITIAL_VERSION_LABEL = "v1";
    private static final String DEFAULT_GENERATED_SLUG_BASE = "skill";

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

    public SkillListResponse userDirectory(AuthContext actor) {
        List<SkillEntity> visible = listEnabledSkillsForUser(actor.user().id());
        return new SkillListResponse(buildSummaries(visible));
    }

    public List<SkillEntity> listEnabledSkillsForUser(String userId) {
        ReadableResourceCriteria criteria = accessPolicyService.readableResourceCriteria(userId);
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

    public SkillListResponse listAdmin(AuthContext actor, int page, int pageSize) {
        ScopedResourceSupport.requireAdminOrDeptAdmin(actor);
        ReadableResourceCriteria criteria = accessPolicyService.readableResourceCriteria(actor.user().id());
        if (criteria == null) {
            return new SkillListResponse(List.of());
        }
        PageWindow window = PageWindow.clamp(page, pageSize, MAX_ADMIN_PAGE_SIZE);
        long total = skillMapper.countManageableAdmin(criteria);
        if (window.isOutOfRange(total)) {
            return new SkillListResponse(List.of());
        }
        return new SkillListResponse(
                buildSummaries(skillMapper.selectManageableAdminPage(criteria, window.pageSize(), window.offset())));
    }

    public SkillMarkdownParseResponse parseAdminMarkdown(
            AuthContext actor, String filename, byte[] rawBytes) {
        ScopedResourceSupport.requireAdminOrDeptAdmin(actor);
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
            AuthContext actor, AdminSkillMarkdownCreateRequest request, String idempotencyKey) {
        String userId = actor.user().id();
        ScopedResourceSupport.requireAdminOrDeptAdmin(actor);
        String normalizedKey = requireIdempotencyKey(idempotencyKey);

        SkillDraft draft = markdownParser.validateContent(
                request.name(), request.description(), request.guide());
        String optionalSlug = markdownParser.validateOptionalAdminSlug(request.slug());
        String starterPrompt = markdownParser.validateStarterPrompt(request.starterPrompt());
        VisibilityScope targetScope = request.visibilityScope() != null
                ? request.visibilityScope()
                : VisibilityScope.COMPANY;

        ResolvedVisibilityConfig resolvedVisibility = accessPolicyService.resolveAndValidateVisibility(
                userId,
                ResourceType.SKILL,
                targetScope,
                request.ownerDepartmentId(),
                ScopedResourceSupport.toDomainGrants(request.visibilityGrants()),
                true,
                null,
                false);

        String fingerprint = adminMarkdownCreateFingerprint(draft, resolvedVisibility, optionalSlug);
        SkillVersionEntity existingVersion = findIdempotentVersion(
                userId, SkillRequestOperation.IMPORT, normalizedKey, fingerprint);
        if (existingVersion != null) {
            return buildAdminDetails(requireManageableAdminSkill(userId, existingVersion.getSkillId()));
        }

        Instant now = Instant.now();
        String skillId = Ids.newId(SKILL_ID_PREFIX);
        String slug = optionalSlug != null ? optionalSlug : buildGeneratedSlug(draft.name(), skillId);
        ensureActiveSlugAvailable(
                resolvedVisibility.visibilityScope(), resolvedVisibility.ownerDepartmentId(), slug);

        String versionId = Ids.newId(SKILL_VERSION_ID_PREFIX);
        MarkdownPayload payload = prepareMarkdownPayload(slug, draft);

        SkillEntity skill = newAdminSkillEntity(
                skillId,
                slug,
                resolvedVisibility,
                request.enabled() == null || request.enabled(),
                SkillFormat.MARKDOWN,
                Boolean.TRUE.equals(request.featured()),
                starterPrompt,
                userId,
                now);
        skillMapper.insert(skill);

        SkillVersionEntity version = insertMarkdownVersion(
                new VersionIdentity(versionId, skillId, INITIAL_ORDINAL, INITIAL_VERSION_LABEL),
                draft,
                payload.manifest(),
                payload.guideSha256(),
                new IdempotencyAudit(userId, SkillRequestOperation.IMPORT, normalizedKey, fingerprint, null, now));
        skill.setCurrentVersionId(version.getId());
        skillMapper.updateById(skill);
        ScopedResourceSupport.syncResourceGrants(accessPolicyService, ResourceType.SKILL, skillId, resolvedVisibility);
        return buildAdminDetails(skill);
    }

    public SkillAdminDetailsResponse getAdminDetails(AuthContext actor, String skillId) {
        ScopedResourceSupport.requireAdminOrDeptAdmin(actor);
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
            AdminSkillMarkdownVersionRequest request,
            String idempotencyKey) {
        String userId = actor.user().id();
        ScopedResourceSupport.requireAdminOrDeptAdmin(actor);
        String normalizedKey = requireIdempotencyKey(idempotencyKey);

        SkillDraft draft = markdownParser.validateContent(
                request.name(), request.description(), request.guide());
        boolean activate = request.activate() == null || request.activate();
        String fingerprint = addMarkdownVersionFingerprint(skillId, draft, activate);
        SkillVersionEntity existingVersion = findIdempotentVersion(
                userId, SkillRequestOperation.ADD_VERSION, normalizedKey, fingerprint);
        if (existingVersion != null) {
            return buildAdminDetails(requireManageableAdminSkill(userId, existingVersion.getSkillId()));
        }

        // 加锁后复查幂等键，避免并发重复请求在等待行锁期间产生重复版本。
        SkillEntity skill = lockAndRequireManageableAdminSkill(userId, skillId);
        SkillVersionEntity replay = findIdempotentVersion(
                userId, SkillRequestOperation.ADD_VERSION, normalizedKey, fingerprint);
        if (replay != null) {
            return buildAdminDetails(requireManageableAdminSkill(userId, replay.getSkillId()));
        }
        if (skill.getFormat() != SkillFormat.MARKDOWN) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "skill_format_mismatch");
        }
        requireMatchingRevision(skill, request.expectedVersion());

        int nextOrdinal = versionMapper.selectMaxOrdinal(skillId) + 1;
        String versionLabel = markdownParser.resolveVersionLabel(request.label(), nextOrdinal);
        String versionId = Ids.newId(SKILL_VERSION_ID_PREFIX);
        MarkdownPayload payload = prepareMarkdownPayload(skill.getSlug(), draft);
        Instant now = Instant.now();

        insertMarkdownVersion(
                new VersionIdentity(versionId, skillId, nextOrdinal, versionLabel),
                draft,
                payload.manifest(),
                payload.guideSha256(),
                new IdempotencyAudit(
                        userId, SkillRequestOperation.ADD_VERSION, normalizedKey, fingerprint, skillId, now));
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
        ScopedResourceSupport.requireAdminOrDeptAdmin(actor);
        requireManageableAdminSkill(actor.user().id(), skillId);
        return listSkillVersions(skillId, page, pageSize);
    }

    public SkillVersionResponse getVersion(
            AuthContext actor, String skillId, String versionId) {
        ScopedResourceSupport.requireAdminOrDeptAdmin(actor);
        requireManageableAdminSkill(actor.user().id(), skillId);
        return getSkillVersion(skillId, versionId);
    }

    @Transactional
    public SkillAdminDetailsResponse configureSkill(
            AuthContext actor, String skillId, SkillConfigurationRequest request) {
        String userId = actor.user().id();
        ScopedResourceSupport.requireAdminOrDeptAdmin(actor);

        SkillEntity skill = lockAndRequireManageableAdminSkill(userId, skillId);
        requireMatchingRevision(skill, request.expectedVersion());
        SkillVersionEntity targetVersion = versionMapper.selectById(request.currentVersionId());
        if (targetVersion == null || !skillId.equals(targetVersion.getSkillId())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "skill_version_not_found");
        }

        List<VisibilityGrantInput> grantInputs = ScopedResourceSupport.toDomainGrants(request.visibilityGrants());
        ResolvedVisibilityConfig resolvedVisibility = ScopedResourceSupport.resolveUpdatedVisibility(
                accessPolicyService,
                userId,
                ResourceType.SKILL,
                toAccessTarget(skill),
                skill.getVisibilityScope(),
                skill.getOwnerDepartmentId(),
                grantInputs != null,
                grantInputs);

        String starterPrompt = request.starterPromptPresent()
                ? markdownParser.validateStarterPrompt(request.starterPrompt())
                : skill.getStarterPrompt();
        boolean featured = request.featured() != null
                ? request.featured()
                : Boolean.TRUE.equals(skill.getFeatured());

        Instant now = Instant.now();
        skill.setCurrentVersionId(targetVersion.getId());
        skill.setEnabled(Boolean.TRUE.equals(request.enabled()));
        skill.setScriptRequiresApproval(Boolean.TRUE.equals(request.scriptRequiresApproval()));
        skill.setFeatured(featured);
        skill.setStarterPrompt(starterPrompt);
        skill.setVersion(skill.getVersion() + 1);
        skill.setUpdatedAt(now);
        skillMapper.updateById(skill);
        ScopedResourceSupport.syncResourceGrants(accessPolicyService, ResourceType.SKILL, skillId, resolvedVisibility);
        return buildAdminDetails(skill);
    }

    @Transactional
    public void deleteAdminSkill(AuthContext actor, String skillId, int expectedVersion) {
        if (expectedVersion < INITIAL_REVISION) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "skill_revision_invalid");
        }
        String userId = actor.user().id();
        ScopedResourceSupport.requireAdminOrDeptAdmin(actor);
        SkillEntity skill = lockAndRequireManageableAdminSkill(userId, skillId);
        if (skill.getVisibilityScope() == VisibilityScope.COMPANY) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "company_skill_delete_unsupported");
        }
        requireMatchingRevision(skill, expectedVersion);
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

    void ensureActiveSlugAvailable(VisibilityScope scope, String ownerDeptId, String slug) {
        LambdaQueryWrapper<SkillEntity> query = new LambdaQueryWrapper<SkillEntity>()
                .eq(SkillEntity::getVisibilityScope, scope)
                .eq(SkillEntity::getSlug, slug)
                .isNull(SkillEntity::getDeletedAt);
        if (scope == VisibilityScope.DEPARTMENT) {
            query.eq(SkillEntity::getOwnerDepartmentId, ownerDeptId);
        }
        if (skillMapper.selectCount(query) > 0) {
            throw new DomainException(HttpStatus.CONFLICT, "skill_slug_conflict");
        }
    }

    private static void requireMatchingRevision(SkillEntity skill, Integer expectedVersion) {
        if (!Objects.equals(skill.getVersion(), expectedVersion)) {
            throw new DomainException(HttpStatus.CONFLICT, "skill_revision_conflict");
        }
    }

    private MarkdownPayload prepareMarkdownPayload(String slug, SkillDraft draft) {
        String guideSha256 = MarkdownSkillParser.sha256Hex(draft.guide().getBytes(StandardCharsets.UTF_8));
        SkillManifest manifest = markdownParser.buildMarkdownManifest(slug, draft, guideSha256);
        return new MarkdownPayload(guideSha256, manifest);
    }

    private ResourceAccessTarget toAccessTarget(SkillEntity skill) {
        return new ResourceAccessTarget(
                ResourceType.SKILL,
                skill.getId(),
                skill.getVisibilityScope(),
                skill.getOwnerId(),
                skill.getOwnerDepartmentId());
    }

    private SkillVersionListResponse listSkillVersions(String skillId, int page, int pageSize) {
        PageWindow window = PageWindow.clamp(page, pageSize, MAX_VERSION_PAGE_SIZE);
        long total = versionMapper.countBySkillId(skillId);
        List<SkillVersionEntity> rows = window.isOutOfRange(total)
                ? List.of()
                : versionMapper.selectPageBySkillId(skillId, window.pageSize(), window.offset());
        List<SkillVersionResponse> items = rows.stream().map(SkillVersionResponse::fromEntity).toList();
        return new SkillVersionListResponse(items, total, window.page(), window.pageSize());
    }

    private SkillVersionResponse getSkillVersion(String skillId, String versionId) {
        SkillVersionEntity version = versionMapper.selectById(versionId);
        if (version == null || !skillId.equals(version.getSkillId())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "skill_version_not_found");
        }
        return SkillVersionResponse.fromEntity(version);
    }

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
            SkillVersionEntity currentVersion = skill.getCurrentVersionId() != null
                    ? versionsById.get(skill.getCurrentVersionId())
                    : null;
            List<VisibilityGrant> grants = grantsMap.getOrDefault(skill.getId(), List.of());
            result.add(SkillSummaryResponse.from(skill, currentVersion, grants));
        }
        return result;
    }

    SkillAdminDetailsResponse buildAdminDetails(SkillEntity skill) {
        List<SkillVersionEntity> versions = versionMapper.selectList(
                new LambdaQueryWrapper<SkillVersionEntity>()
                        .eq(SkillVersionEntity::getSkillId, skill.getId())
                        .orderByDesc(SkillVersionEntity::getOrdinal));
        SkillVersionEntity current = versions.stream()
                .filter(version -> Objects.equals(version.getId(), skill.getCurrentVersionId()))
                .findFirst()
                .orElse(versions.isEmpty() ? null : versions.getFirst());
        List<VisibilityGrant> grants = accessPolicyService.listGrants(ResourceType.SKILL, skill.getId());
        return SkillAdminDetailsResponse.from(skill, current, grants, versions);
    }

    SkillVersionEntity insertMarkdownVersion(
            VersionIdentity identity,
            SkillDraft draft,
            SkillManifest manifest,
            String sha256,
            IdempotencyAudit audit) {
        return insertVersion(new VersionInsertSpec(
                identity.versionId(),
                identity.skillId(),
                identity.ordinal(),
                identity.label(),
                draft.guide(),
                manifest,
                null,
                sha256,
                List.of(),
                audit.createdBy(),
                audit.requestOperation(),
                audit.idempotencyKey(),
                audit.fingerprint(),
                audit.targetSkillId(),
                audit.now()));
    }

    SkillVersionEntity insertPackageVersion(
            VersionIdentity identity,
            ValidatedSkillPackage skillPackage,
            String objectKey,
            IdempotencyAudit audit) {
        return insertVersion(new VersionInsertSpec(
                identity.versionId(),
                identity.skillId(),
                identity.ordinal(),
                identity.label(),
                skillPackage.guide(),
                skillPackage.manifest(),
                objectKey,
                skillPackage.packageSha256(),
                skillPackage.dependencies(),
                audit.createdBy(),
                audit.requestOperation(),
                audit.idempotencyKey(),
                audit.fingerprint(),
                audit.targetSkillId(),
                audit.now()));
    }

    private SkillVersionEntity insertVersion(VersionInsertSpec spec) {
        SkillVersionEntity version = new SkillVersionEntity();
        version.setId(spec.versionId());
        version.setSkillId(spec.skillId());
        version.setOrdinal(spec.ordinal());
        version.setLabel(spec.label());
        version.setGuide(spec.guide());
        version.setManifest(spec.manifest());
        version.setObjectKey(spec.objectKey());
        version.setPackageSha256(spec.sha256());
        version.setDependencyRequirements(spec.dependencies());
        version.setDependencyCheck(SkillDependencyCheckResponse.defaultSatisfied(spec.now()));
        version.setCreatedBy(spec.createdBy());
        version.setRequestOperation(spec.requestOperation());
        version.setIdempotencyKey(spec.idempotencyKey());
        version.setRequestFingerprint(spec.fingerprint());
        version.setRequestTargetSkillId(spec.targetSkillId());
        version.setCreatedAt(spec.now());
        versionMapper.insert(version);
        return version;
    }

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
            ResolvedVisibilityConfig resolvedVisibility,
            boolean enabled,
            SkillFormat format,
            boolean featured,
            String starterPrompt,
            String createdBy,
            Instant now) {
        SkillEntity skill = new SkillEntity();
        skill.setId(skillId);
        skill.setSlug(slug);
        skill.setVisibilityScope(resolvedVisibility.visibilityScope());
        skill.setOwnerId(null);
        skill.setOwnerDepartmentId(resolvedVisibility.ownerDepartmentId());
        skill.setDeletedAt(null);
        skill.setCurrentVersionId(null);
        skill.setEnabled(enabled);
        skill.setScriptRequiresApproval(false);
        skill.setFormat(format);
        skill.setFeatured(featured);
        skill.setStarterPrompt(starterPrompt);
        skill.setVersion(INITIAL_REVISION);
        skill.setCreatedBy(createdBy);
        skill.setCreatedAt(now);
        skill.setUpdatedAt(now);
        return skill;
    }

    static String requireIdempotencyKey(String key) {
        if (key == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "idempotency_key_invalid");
        }
        String trimmed = key.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "idempotency_key_invalid");
        }
        return trimmed;
    }

    static String buildGeneratedSlug(String name, String skillId) {
        String ascii = name.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-+|-+$", "");
        String suffix = skillId.length() > GENERATED_SLUG_SUFFIX_LENGTH
                ? skillId.substring(skillId.length() - GENERATED_SLUG_SUFFIX_LENGTH)
                : skillId;
        String base = ascii.isEmpty() ? DEFAULT_GENERATED_SLUG_BASE : ascii;
        if (base.length() > GENERATED_SLUG_BASE_MAX_LENGTH) {
            base = base.substring(0, GENERATED_SLUG_BASE_MAX_LENGTH).replaceAll("-+$", "");
        }
        return base + "-" + suffix;
    }

    private static String adminMarkdownCreateFingerprint(
            SkillDraft draft, ResolvedVisibilityConfig visibility, String optionalSlug) {
        return computeFingerprint(
                "op", "admin_markdown_create",
                "name", draft.name(),
                "description", draft.description(),
                "guide", draft.guide(),
                "scope", visibility.visibilityScope().value(),
                "owner_department_id", visibility.ownerDepartmentId(),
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

    static String computeFingerprint(String... keyValuePairs) {
        Map<String, String> sorted = new TreeMap<>();
        for (int i = 0; i + 1 < keyValuePairs.length; i += 2) {
            sorted.put(keyValuePairs[i], keyValuePairs[i + 1] != null ? keyValuePairs[i + 1] : "");
        }
        try {
            return MarkdownSkillParser.sha256Hex(JSON_MAPPER.writeValueAsBytes(sorted));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("fingerprint_error", e);
        }
    }

    private record PageWindow(int page, int pageSize, long offset) {
        static PageWindow clamp(int page, int pageSize, int maxPageSize) {
            int safePage = Math.max(1, page);
            int safeSize = Math.min(maxPageSize, Math.max(1, pageSize));
            long offset = (long) (safePage - 1) * safeSize;
            return new PageWindow(safePage, safeSize, offset);
        }

        boolean isOutOfRange(long total) {
            return total == 0L || offset >= total;
        }
    }

    record VersionIdentity(String versionId, String skillId, int ordinal, String label) {}

    record IdempotencyAudit(
            String createdBy,
            SkillRequestOperation requestOperation,
            String idempotencyKey,
            String fingerprint,
            String targetSkillId,
            Instant now) {}

    private record MarkdownPayload(String guideSha256, SkillManifest manifest) {}

    // 封装版本写入字段，避免 insertVersion 出现长位置参数列表。
    private record VersionInsertSpec(
            String versionId,
            String skillId,
            int ordinal,
            String label,
            String guide,
            SkillManifest manifest,
            String objectKey,
            String sha256,
            List<String> dependencies,
            String createdBy,
            SkillRequestOperation requestOperation,
            String idempotencyKey,
            String fingerprint,
            String targetSkillId,
            Instant now) {}
}