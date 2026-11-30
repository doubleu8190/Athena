package com.athena.skill.service;

import com.athena.access.model.AccessModels.ResolvedVisibilityConfig;
import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.model.AccessModels.UserAccessSnapshot;
import com.athena.access.model.AccessModels.VisibilityGrant;
import com.athena.access.model.AccessModels.VisibilityGrantInput;
import com.athena.access.service.AccessPolicyEvaluator;
import com.athena.access.service.AccessPolicyService;
import com.athena.access.model.ResourceType;
import com.athena.access.model.VisibilityScope;
import com.athena.common.Ids;
import com.athena.security.model.AuthContext;
import com.athena.security.model.UserRole;
import com.athena.skill.model.SkillModels.AdminSkillMarkdownCreateRequest;
import com.athena.skill.model.SkillModels.AdminSkillMarkdownVersionRequest;
import com.athena.skill.model.SkillModels.SkillAdminDetailsResponse;
import com.athena.skill.model.SkillModels.SkillConfigurationRequest;
import com.athena.skill.model.SkillModels.SkillDraft;
import com.athena.skill.model.SkillModels.SkillExecutionResponse;
import com.athena.skill.model.SkillModels.SkillListResponse;
import com.athena.skill.model.SkillModels.SkillMarkdownParseResponse;
import com.athena.skill.model.SkillModels.SkillPersonalCreateRequest;
import com.athena.skill.model.SkillModels.SkillPersonalToggleRequest;
import com.athena.skill.model.SkillModels.SkillPersonalVersionRequest;
import com.athena.skill.model.SkillModels.SkillSummaryResponse;
import com.athena.skill.model.SkillModels.SkillVersionListResponse;
import com.athena.skill.model.SkillModels.SkillVersionResponse;
import com.athena.skill.model.SkillModels.ValidatedSkillPackage;
import com.athena.skill.model.SkillModels.VisibilityGrantRequestDto;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.athena.skill.entity.SkillEntity;
import com.athena.skill.entity.SkillExecutionEntity;
import com.athena.skill.entity.SkillVersionEntity;
import com.athena.skill.mapper.SkillExecutionMapper;
import com.athena.skill.mapper.SkillMapper;
import com.athena.skill.mapper.SkillVersionMapper;
import com.athena.skill.model.SkillModels;
import com.athena.skill.runtime.MarkdownSkillParser;
import com.athena.skill.runtime.SkillPackageService;

/**
 * Skill 全生命周期应用服务：用户可见目录、个人 Markdown 技能、企业技能包与执行排查。
 */
@Service
public class SkillService {

    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();
    private static final int MAX_VERSION_PAGE_SIZE = 100;

    private final SkillMapper skillMapper;
    private final SkillVersionMapper versionMapper;
    private final SkillExecutionMapper executionMapper;
    private final MarkdownSkillParser markdownParser;
    private final SkillPackageService packageService;
    private final AccessPolicyService accessPolicyService;
    private final ObjectStorageService objectStorageService;

    public SkillService(
            SkillMapper skillMapper,
            SkillVersionMapper versionMapper,
            SkillExecutionMapper executionMapper,
            MarkdownSkillParser markdownParser,
            SkillPackageService packageService,
            AccessPolicyService accessPolicyService,
            ObjectStorageService objectStorageService) {
        this.skillMapper = skillMapper;
        this.versionMapper = versionMapper;
        this.executionMapper = executionMapper;
        this.markdownParser = markdownParser;
        this.packageService = packageService;
        this.accessPolicyService = accessPolicyService;
        this.objectStorageService = objectStorageService;
    }

    // =========================================================================
    // 1. 登录用户可见技能目录（/api/v1/skills）
    // =========================================================================

    /**
     * 返回当前登录用户可见且已启用的技能目录（经 AccessPolicyService 实时过滤）。
     */
    public SkillListResponse userDirectory(AuthContext actor) {
        List<SkillEntity> candidates =
                skillMapper.selectList(
                        new LambdaQueryWrapper<SkillEntity>()
                                .eq(SkillEntity::getEnabled, true)
                                .isNull(SkillEntity::getDeletedAt)
                                .orderByAsc(SkillEntity::getSlug)
                                .orderByAsc(SkillEntity::getId));
        List<SkillEntity> visible = filterReadableSkills(actor.user().id(), candidates);
        return new SkillListResponse(buildSummaries(visible));
    }

    /**
     * 供 Run 工具桥实时查询当前用户可见且启用的技能实体。
     */
    public List<SkillEntity> listEnabledSkillsForUser(String userId) {
        List<SkillEntity> candidates =
                skillMapper.selectList(
                        new LambdaQueryWrapper<SkillEntity>()
                                .eq(SkillEntity::getEnabled, true)
                                .isNull(SkillEntity::getDeletedAt)
                                .orderByAsc(SkillEntity::getSlug)
                                .orderByAsc(SkillEntity::getId));
        return filterReadableSkills(userId, candidates);
    }

    public SkillVersionEntity getVersionEntity(String versionId) {
        if (versionId == null || versionId.isBlank()) {
            return null;
        }
        return versionMapper.selectById(versionId);
    }

    // =========================================================================
    // 2. 个人 Markdown Skills（/api/v1/me/skills）
    // =========================================================================

    public SkillListResponse listPersonal(AuthContext actor) {
        List<SkillEntity> rows =
                skillMapper.selectList(
                        new LambdaQueryWrapper<SkillEntity>()
                                .eq(SkillEntity::getScope, SkillModels.SCOPE_PERSONAL)
                                .eq(SkillEntity::getOwnerId, actor.user().id())
                                .isNull(SkillEntity::getDeletedAt)
                                .orderByDesc(SkillEntity::getUpdatedAt)
                                .orderByAsc(SkillEntity::getId));
        return new SkillListResponse(buildSummaries(rows));
    }

    public SkillMarkdownParseResponse parsePersonalDocument(String filename, byte[] rawBytes) {
        SkillDraft draft = markdownParser.parseUploadedMarkdown(filename, rawBytes);
        return new SkillMarkdownParseResponse(draft.name(), draft.description(), draft.guide());
    }

    @Transactional
    public SkillAdminDetailsResponse createPersonal(
            AuthContext actor, SkillPersonalCreateRequest req, String idempotencyKey) {
        String userId = actor.user().id();
        String normKey = requireIdempotencyKey(idempotencyKey);
        SkillDraft draft = markdownParser.validateContent(req.name(), req.description(), req.guide());
        String fingerprint =
                computeFingerprint(
                        Map.of(
                                "op",
                                "personal_create",
                                "name",
                                draft.name(),
                                "description",
                                draft.description(),
                                "guide",
                                draft.guide()));

        // 幂等重放检查
        SkillVersionEntity existingOp =
                findIdempotentVersion(userId, "personal_create", normKey, fingerprint);
        if (existingOp != null) {
            return buildAdminDetails(requirePersonalSkill(userId, existingOp.getSkillId()));
        }

        Instant now = Instant.now();
        String skillId = Ids.newId("skill");
        String slug = buildGeneratedSlug(draft.name(), skillId);
        String versionId = Ids.newId("skillver");
        String guideSha256 =
                MarkdownSkillParser.sha256Hex(draft.guide().getBytes(StandardCharsets.UTF_8));
        Map<String, Object> manifest =
                markdownParser.buildMarkdownManifest(slug, draft, guideSha256);

        SkillEntity skill = new SkillEntity();
        skill.setId(skillId);
        skill.setSlug(slug);
        skill.setScope(SkillModels.SCOPE_PERSONAL);
        skill.setOwnerId(userId);
        skill.setOwnerDepartmentId(null);
        skill.setDeletedAt(null);
        skill.setCurrentVersionId(null);
        skill.setEnabled(true);
        skill.setScriptRequiresApproval(false);
        skill.setFormat(SkillModels.FORMAT_MARKDOWN);
        skill.setFeatured(false);
        skill.setStarterPrompt(null);
        skill.setRevision(1);
        skill.setCreatedBy(userId);
        skill.setCreatedAt(now);
        skill.setUpdatedAt(now);
        skillMapper.insert(skill);

        SkillVersionEntity version =
                insertMarkdownVersion(
                        versionId,
                        skillId,
                        1,
                        "v1",
                        draft,
                        manifest,
                        guideSha256,
                        userId,
                        "personal_create",
                        normKey,
                        fingerprint,
                        null,
                        now);

        skill.setCurrentVersionId(version.getId());
        skillMapper.updateById(skill);
        return SkillAdminDetailsResponse.from(skill, version, List.of(), List.of(version));
    }

    public SkillAdminDetailsResponse getPersonal(AuthContext actor, String skillId) {
        SkillEntity skill = requirePersonalSkill(actor.user().id(), skillId);
        return buildAdminDetails(skill);
    }

    @Transactional
    public SkillAdminDetailsResponse publishPersonalVersion(
            AuthContext actor,
            String skillId,
            SkillPersonalVersionRequest req,
            String idempotencyKey) {
        String userId = actor.user().id();
        String normKey = requireIdempotencyKey(idempotencyKey);
        SkillDraft draft = markdownParser.validateContent(req.name(), req.description(), req.guide());
        String fingerprint =
                computeFingerprint(
                        Map.of(
                                "op",
                                "personal_publish",
                                "skill_id",
                                skillId,
                                "name",
                                draft.name(),
                                "description",
                                draft.description(),
                                "guide",
                                draft.guide()));

        SkillVersionEntity existingOp =
                findIdempotentVersion(userId, "personal_publish", normKey, fingerprint);
        if (existingOp != null) {
            return buildAdminDetails(requirePersonalSkill(userId, existingOp.getSkillId()));
        }

        // 加行锁并核对个人归属与乐观锁版本号
        SkillEntity skill = lockSkillForUpdate(skillId);
        if (skill == null
                || skill.getDeletedAt() != null
                || !SkillModels.SCOPE_PERSONAL.equals(skill.getScope())
                || !userId.equals(skill.getOwnerId())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "skill_not_found");
        }
        if (!Objects.equals(skill.getRevision(), req.expectedRevision())) {
            throw new DomainException(HttpStatus.CONFLICT, "skill_revision_conflict");
        }

        int nextOrdinal = versionMapper.selectMaxOrdinal(skillId) + 1;
        Instant now = Instant.now();
        String versionId = Ids.newId("skillver");
        String guideSha256 =
                MarkdownSkillParser.sha256Hex(draft.guide().getBytes(StandardCharsets.UTF_8));
        Map<String, Object> manifest =
                markdownParser.buildMarkdownManifest(skill.getSlug(), draft, guideSha256);

        insertMarkdownVersion(
                versionId,
                skillId,
                nextOrdinal,
                "v" + nextOrdinal,
                draft,
                manifest,
                guideSha256,
                userId,
                "personal_publish",
                normKey,
                fingerprint,
                skillId,
                now);

        skill.setCurrentVersionId(versionId);
        skill.setRevision(skill.getRevision() + 1);
        skill.setUpdatedAt(now);
        skillMapper.updateById(skill);
        return buildAdminDetails(skill);
    }

    @Transactional
    public SkillAdminDetailsResponse togglePersonal(
            AuthContext actor, String skillId, SkillPersonalToggleRequest req) {
        String userId = actor.user().id();
        SkillEntity skill = lockSkillForUpdate(skillId);
        if (skill == null
                || skill.getDeletedAt() != null
                || !SkillModels.SCOPE_PERSONAL.equals(skill.getScope())
                || !userId.equals(skill.getOwnerId())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "skill_not_found");
        }
        if (!Objects.equals(skill.getRevision(), req.expectedRevision())) {
            throw new DomainException(HttpStatus.CONFLICT, "skill_revision_conflict");
        }
        skill.setEnabled(Boolean.TRUE.equals(req.enabled()));
        skill.setRevision(skill.getRevision() + 1);
        skill.setUpdatedAt(Instant.now());
        skillMapper.updateById(skill);
        return buildAdminDetails(skill);
    }

    @Transactional
    public void deletePersonal(AuthContext actor, String skillId, int expectedRevision) {
        if (expectedRevision < 1) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "skill_revision_invalid");
        }
        String userId = actor.user().id();
        SkillEntity skill = lockSkillForUpdate(skillId);
        if (skill == null
                || skill.getDeletedAt() != null
                || !SkillModels.SCOPE_PERSONAL.equals(skill.getScope())
                || !userId.equals(skill.getOwnerId())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "skill_not_found");
        }
        if (!Objects.equals(skill.getRevision(), expectedRevision)) {
            throw new DomainException(HttpStatus.CONFLICT, "skill_revision_conflict");
        }
        Instant now = Instant.now();
        skill.setEnabled(false);
        skill.setDeletedAt(now);
        skill.setRevision(skill.getRevision() + 1);
        skill.setUpdatedAt(now);
        skillMapper.updateById(skill);
    }

    // =========================================================================
    // 3. 管理端 Skills（/api/v1/admin/skills）
    // =========================================================================

    public SkillListResponse listAdmin(AuthContext actor) {
        requireAdminOrDeptAdmin(actor);
        List<SkillEntity> allAdminSkills =
                skillMapper.selectList(
                        new LambdaQueryWrapper<SkillEntity>()
                                .in(
                                        SkillEntity::getScope,
                                        List.of(
                                                SkillModels.SCOPE_COMPANY,
                                                SkillModels.SCOPE_DEPARTMENT))
                                .isNull(SkillEntity::getDeletedAt)
                                .orderByAsc(SkillEntity::getSlug)
                                .orderByAsc(SkillEntity::getId));

        UserAccessSnapshot snapshot = accessPolicyService.getUserSnapshot(actor.user().id());
        List<SkillEntity> visible = new ArrayList<>();
        for (SkillEntity s : allAdminSkills) {
            if (AccessPolicyEvaluator.evaluateCanManage(
                    snapshot,
                    ResourceType.SKILL,
                    VisibilityScope.fromValue(s.getScope()),
                    s.getOwnerId(),
                    s.getOwnerDepartmentId())) {
                visible.add(s);
            }
        }
        return new SkillListResponse(buildSummaries(visible));
    }

    public SkillMarkdownParseResponse parseAdminMarkdown(
            AuthContext actor, String filename, byte[] rawBytes) {
        requireAdminOrDeptAdmin(actor);
        return parsePersonalDocument(filename, rawBytes);
    }

    @Transactional
    public SkillAdminDetailsResponse importPackage(
            AuthContext actor,
            byte[] zipBytes,
            String idempotencyKey,
            String label,
            String scope,
            String ownerDepartmentId,
            List<VisibilityGrantRequestDto> grantsDto) {
        String userId = actor.user().id();
        requireAdminOrDeptAdmin(actor);
        String normKey = requireIdempotencyKey(idempotencyKey);

        ValidatedSkillPackage pkg = packageService.validateZipBytes(zipBytes);
        VisibilityScope targetScope =
                VisibilityScope.fromValue(
                        scope != null && !scope.isBlank() ? scope : SkillModels.SCOPE_COMPANY);
        List<VisibilityGrantInput> grantInputs = toDomainGrants(grantsDto);

        ResolvedVisibilityConfig resolvedVis =
                accessPolicyService.resolveAndValidateVisibility(
                        userId,
                        ResourceType.SKILL,
                        targetScope,
                        ownerDepartmentId,
                        grantInputs,
                        true,
                        null,
                        false);

        String fingerprint =
                computeFingerprint(
                        Map.of(
                                "op",
                                "import",
                                "package_sha256",
                                pkg.packageSha256(),
                                "slug",
                                pkg.slug(),
                                "scope",
                                resolvedVis.visibilityScope().value(),
                                "owner_department_id",
                                resolvedVis.ownerDepartmentId() != null
                                        ? resolvedVis.ownerDepartmentId()
                                        : ""));

        SkillVersionEntity existingOp =
                findIdempotentVersion(userId, "import", normKey, fingerprint);
        if (existingOp != null) {
            return buildAdminDetails(requireManageableAdminSkill(userId, existingOp.getSkillId()));
        }

        // 事务内再次核对管理权限，防止权限在校验后被撤销
        verifyCanCreateInScope(userId, resolvedVis);
        ensureActiveSlugAvailable(
                resolvedVis.visibilityScope().value(),
                resolvedVis.ownerDepartmentId(),
                pkg.slug());

        Instant now = Instant.now();
        String skillId = Ids.newId("skill");
        String versionId = Ids.newId("skillver");
        String versionLabel = markdownParser.resolveVersionLabel(label, 1);
        String objectKey = "skills/" + skillId + "/" + versionId + ".zip";

        // 上传 ZIP 至对象存储，若后续数据库写入失败则在 catch 中补偿删除
        packageService.uploadPackage(objectKey, zipBytes);
        try {
            SkillEntity skill = new SkillEntity();
            skill.setId(skillId);
            skill.setSlug(pkg.slug());
            skill.setScope(resolvedVis.visibilityScope().value());
            skill.setOwnerId(null);
            skill.setOwnerDepartmentId(resolvedVis.ownerDepartmentId());
            skill.setDeletedAt(null);
            skill.setCurrentVersionId(null);
            skill.setEnabled(false);
            skill.setScriptRequiresApproval(false);
            skill.setFormat(SkillModels.FORMAT_PACKAGE);
            skill.setFeatured(false);
            skill.setStarterPrompt(null);
            skill.setRevision(1);
            skill.setCreatedBy(userId);
            skill.setCreatedAt(now);
            skill.setUpdatedAt(now);
            skillMapper.insert(skill);

            SkillVersionEntity version =
                    insertPackageVersion(
                            versionId,
                            skillId,
                            1,
                            versionLabel,
                            pkg,
                            objectKey,
                            userId,
                            "import",
                            normKey,
                            fingerprint,
                            null,
                            now);

            skill.setCurrentVersionId(version.getId());
            skillMapper.updateById(skill);

            if (resolvedVis.visibilityScope() == VisibilityScope.DEPARTMENT
                    && resolvedVis.grants() != null) {
                accessPolicyService.replaceResourceGrants(
                        ResourceType.SKILL, skillId, resolvedVis.grants());
            }
            return buildAdminDetails(skill);
        } catch (RuntimeException e) {
            packageService.deletePackageQuietly(objectKey);
            if (e instanceof DataIntegrityViolationException) {
                throw new DomainException(HttpStatus.CONFLICT, "skill_slug_conflict");
            }
            throw e;
        }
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

        VisibilityScope targetScope =
                VisibilityScope.fromValue(
                        req.scope() != null && !req.scope().isBlank()
                                ? req.scope()
                                : SkillModels.SCOPE_COMPANY);
        List<VisibilityGrantInput> grantInputs = toDomainGrants(req.visibilityGrants());

        ResolvedVisibilityConfig resolvedVis =
                accessPolicyService.resolveAndValidateVisibility(
                        userId,
                        ResourceType.SKILL,
                        targetScope,
                        req.ownerDepartmentId(),
                        grantInputs,
                        true,
                        null,
                        false);

        String fingerprint =
                computeFingerprint(
                        Map.of(
                                "op",
                                "admin_markdown_create",
                                "name",
                                draft.name(),
                                "description",
                                draft.description(),
                                "guide",
                                draft.guide(),
                                "scope",
                                resolvedVis.visibilityScope().value(),
                                "owner_department_id",
                                resolvedVis.ownerDepartmentId() != null
                                        ? resolvedVis.ownerDepartmentId()
                                        : "",
                                "slug",
                                optionalSlug != null ? optionalSlug : ""));

        SkillVersionEntity existingOp =
                findIdempotentVersion(userId, "import", normKey, fingerprint);
        if (existingOp != null) {
            return buildAdminDetails(requireManageableAdminSkill(userId, existingOp.getSkillId()));
        }

        verifyCanCreateInScope(userId, resolvedVis);

        Instant now = Instant.now();
        String skillId = Ids.newId("skill");
        String slug = optionalSlug != null ? optionalSlug : buildGeneratedSlug(draft.name(), skillId);
        ensureActiveSlugAvailable(
                resolvedVis.visibilityScope().value(),
                resolvedVis.ownerDepartmentId(),
                slug);

        String versionId = Ids.newId("skillver");
        String guideSha256 =
                MarkdownSkillParser.sha256Hex(draft.guide().getBytes(StandardCharsets.UTF_8));
        Map<String, Object> manifest =
                markdownParser.buildMarkdownManifest(slug, draft, guideSha256);

        SkillEntity skill = new SkillEntity();
        skill.setId(skillId);
        skill.setSlug(slug);
        skill.setScope(resolvedVis.visibilityScope().value());
        skill.setOwnerId(null);
        skill.setOwnerDepartmentId(resolvedVis.ownerDepartmentId());
        skill.setDeletedAt(null);
        skill.setCurrentVersionId(null);
        skill.setEnabled(req.enabled() == null || req.enabled());
        skill.setScriptRequiresApproval(false);
        skill.setFormat(SkillModels.FORMAT_MARKDOWN);
        skill.setFeatured(Boolean.TRUE.equals(req.featured()));
        skill.setStarterPrompt(starterPrompt);
        skill.setRevision(1);
        skill.setCreatedBy(userId);
        skill.setCreatedAt(now);
        skill.setUpdatedAt(now);
        skillMapper.insert(skill);

        SkillVersionEntity version =
                insertMarkdownVersion(
                        versionId,
                        skillId,
                        1,
                        "v1",
                        draft,
                        manifest,
                        guideSha256,
                        userId,
                        "import",
                        normKey,
                        fingerprint,
                        null,
                        now);

        skill.setCurrentVersionId(version.getId());
        skillMapper.updateById(skill);

        if (resolvedVis.visibilityScope() == VisibilityScope.DEPARTMENT
                && resolvedVis.grants() != null) {
            accessPolicyService.replaceResourceGrants(
                    ResourceType.SKILL, skillId, resolvedVis.grants());
        }
        return buildAdminDetails(skill);
    }

    public SkillAdminDetailsResponse getAdminDetails(AuthContext actor, String skillId) {
        requireAdminOrDeptAdmin(actor);
        SkillEntity skill = requireManageableAdminSkill(actor.user().id(), skillId);
        return buildAdminDetails(skill);
    }

    @Transactional
    public SkillAdminDetailsResponse addAdminVersion(
            AuthContext actor,
            String skillId,
            byte[] zipBytes,
            String idempotencyKey,
            String label,
            boolean activate) {
        String userId = actor.user().id();
        requireAdminOrDeptAdmin(actor);
        String normKey = requireIdempotencyKey(idempotencyKey);

        ValidatedSkillPackage pkg = packageService.validateZipBytes(zipBytes);
        String fingerprint =
                computeFingerprint(
                        Map.of(
                                "op",
                                "add_version",
                                "skill_id",
                                skillId,
                                "package_sha256",
                                pkg.packageSha256(),
                                "activate",
                                String.valueOf(activate)));

        SkillVersionEntity existingOp =
                findIdempotentVersion(userId, "add_version", normKey, fingerprint);
        if (existingOp != null) {
            return buildAdminDetails(requireManageableAdminSkill(userId, existingOp.getSkillId()));
        }

        SkillEntity skill = lockAndRequireManageableAdminSkill(userId, skillId);
        if (!SkillModels.FORMAT_PACKAGE.equals(skill.getFormat())) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "skill_format_mismatch");
        }
        if (!skill.getSlug().equals(pkg.slug())) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "skill_slug_mismatch");
        }

        int nextOrdinal = versionMapper.selectMaxOrdinal(skillId) + 1;
        String versionLabel = markdownParser.resolveVersionLabel(label, nextOrdinal);
        String versionId = Ids.newId("skillver");
        String objectKey = "skills/" + skillId + "/" + versionId + ".zip";
        Instant now = Instant.now();

        packageService.uploadPackage(objectKey, zipBytes);
        try {
            insertPackageVersion(
                    versionId,
                    skillId,
                    nextOrdinal,
                    versionLabel,
                    pkg,
                    objectKey,
                    userId,
                    "add_version",
                    normKey,
                    fingerprint,
                    skillId,
                    now);
            if (activate) {
                skill.setCurrentVersionId(versionId);
                skill.setRevision(skill.getRevision() + 1);
                skill.setUpdatedAt(now);
                skillMapper.updateById(skill);
            }
            return buildAdminDetails(skill);
        } catch (RuntimeException e) {
            packageService.deletePackageQuietly(objectKey);
            throw e;
        }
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
        String fingerprint =
                computeFingerprint(
                        Map.of(
                                "op",
                                "add_markdown_version",
                                "skill_id",
                                skillId,
                                "name",
                                draft.name(),
                                "description",
                                draft.description(),
                                "guide",
                                draft.guide(),
                                "activate",
                                String.valueOf(activate)));

        SkillVersionEntity existingOp =
                findIdempotentVersion(userId, "add_version", normKey, fingerprint);
        if (existingOp != null) {
            return buildAdminDetails(requireManageableAdminSkill(userId, existingOp.getSkillId()));
        }

        SkillEntity skill = lockAndRequireManageableAdminSkill(userId, skillId);
        if (!SkillModels.FORMAT_MARKDOWN.equals(skill.getFormat())) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "skill_format_mismatch");
        }
        if (!Objects.equals(skill.getRevision(), req.expectedRevision())) {
            throw new DomainException(HttpStatus.CONFLICT, "skill_revision_conflict");
        }

        int nextOrdinal = versionMapper.selectMaxOrdinal(skillId) + 1;
        String versionLabel = markdownParser.resolveVersionLabel(req.label(), nextOrdinal);
        String versionId = Ids.newId("skillver");
        String guideSha256 =
                MarkdownSkillParser.sha256Hex(draft.guide().getBytes(StandardCharsets.UTF_8));
        Map<String, Object> manifest =
                markdownParser.buildMarkdownManifest(skill.getSlug(), draft, guideSha256);
        Instant now = Instant.now();

        insertMarkdownVersion(
                versionId,
                skillId,
                nextOrdinal,
                versionLabel,
                draft,
                manifest,
                guideSha256,
                userId,
                "add_version",
                normKey,
                fingerprint,
                skillId,
                now);

        if (activate) {
            skill.setCurrentVersionId(versionId);
        }
        skill.setRevision(skill.getRevision() + 1);
        skill.setUpdatedAt(now);
        skillMapper.updateById(skill);
        return buildAdminDetails(skill);
    }

    public SkillVersionListResponse listVersions(
            AuthContext actor, String skillId, int page, int pageSize) {
        requireAdminOrDeptAdmin(actor);
        requireManageableAdminSkill(actor.user().id(), skillId);
        int safePage = Math.max(1, page);
        int safeSize = Math.min(MAX_VERSION_PAGE_SIZE, Math.max(1, pageSize));

        List<SkillVersionEntity> all =
                versionMapper.selectList(
                        new LambdaQueryWrapper<SkillVersionEntity>()
                                .eq(SkillVersionEntity::getSkillId, skillId)
                                .orderByDesc(SkillVersionEntity::getOrdinal));
        int from = Math.min((safePage - 1) * safeSize, all.size());
        int to = Math.min(from + safeSize, all.size());
        List<SkillVersionResponse> items =
                all.subList(from, to).stream().map(SkillVersionResponse::fromEntity).toList();
        return new SkillVersionListResponse(items, all.size(), safePage, safeSize);
    }

    public SkillVersionResponse getVersion(
            AuthContext actor, String skillId, String versionId) {
        requireAdminOrDeptAdmin(actor);
        requireManageableAdminSkill(actor.user().id(), skillId);
        SkillVersionEntity version = versionMapper.selectById(versionId);
        if (version == null || !skillId.equals(version.getSkillId())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "skill_version_not_found");
        }
        return SkillVersionResponse.fromEntity(version);
    }

    @Transactional
    public SkillAdminDetailsResponse configureSkill(
            AuthContext actor, String skillId, SkillConfigurationRequest req) {
        String userId = actor.user().id();
        requireAdminOrDeptAdmin(actor);

        // 事务内锁定技能行并复核管理员权限
        SkillEntity skill = lockAndRequireManageableAdminSkill(userId, skillId);
        if (!Objects.equals(skill.getRevision(), req.expectedRevision())) {
            throw new DomainException(HttpStatus.CONFLICT, "skill_revision_conflict");
        }

        SkillVersionEntity targetVersion = versionMapper.selectById(req.currentVersionId());
        if (targetVersion == null || !skillId.equals(targetVersion.getSkillId())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "skill_version_not_found");
        }

        VisibilityScope currentScope = VisibilityScope.fromValue(skill.getScope());
        List<VisibilityGrantInput> grantInputs = toDomainGrants(req.visibilityGrants());
        ResolvedVisibilityConfig resolvedVis =
                accessPolicyService.resolveAndValidateVisibility(
                        userId,
                        ResourceType.SKILL,
                        currentScope,
                        skill.getOwnerDepartmentId(),
                        grantInputs,
                        false,
                        toAccessTarget(skill),
                        true);

        String starterPrompt =
                req.starterPrompt() != null
                        ? markdownParser.validateStarterPrompt(req.starterPrompt())
                        : skill.getStarterPrompt();
        boolean featured =
                req.featured() != null ? req.featured() : Boolean.TRUE.equals(skill.getFeatured());

        Instant now = Instant.now();
        skill.setCurrentVersionId(targetVersion.getId());
        skill.setEnabled(Boolean.TRUE.equals(req.enabled()));
        skill.setScriptRequiresApproval(Boolean.TRUE.equals(req.scriptRequiresApproval()));
        skill.setFeatured(featured);
        skill.setStarterPrompt(starterPrompt);
        skill.setRevision(skill.getRevision() + 1);
        skill.setUpdatedAt(now);
        skillMapper.updateById(skill);

        if (currentScope == VisibilityScope.DEPARTMENT && resolvedVis.grants() != null) {
            accessPolicyService.replaceResourceGrants(
                    ResourceType.SKILL, skillId, resolvedVis.grants());
        }
        return buildAdminDetails(skill);
    }

    @Transactional
    public void deleteAdminSkill(AuthContext actor, String skillId, int expectedRevision) {
        if (expectedRevision < 1) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "skill_revision_invalid");
        }
        String userId = actor.user().id();
        requireAdminOrDeptAdmin(actor);
        SkillEntity skill = lockAndRequireManageableAdminSkill(userId, skillId);
        if (SkillModels.SCOPE_COMPANY.equals(skill.getScope())) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "company_skill_delete_unsupported");
        }
        if (!Objects.equals(skill.getRevision(), expectedRevision)) {
            throw new DomainException(HttpStatus.CONFLICT, "skill_revision_conflict");
        }
        Instant now = Instant.now();
        skill.setEnabled(false);
        skill.setDeletedAt(now);
        skill.setRevision(skill.getRevision() + 1);
        skill.setUpdatedAt(now);
        skillMapper.updateById(skill);
    }

    // =========================================================================
    // 4. 脚本执行记录排查（/api/v1/admin/skill-executions）
    // =========================================================================

    public SkillExecutionResponse getExecution(AuthContext actor, String callId) {
        requireAdminOrDeptAdmin(actor);
        SkillExecutionEntity entity = findExecutionByCallId(actor.user().id(), callId);
        return SkillExecutionResponse.fromEntity(entity);
    }

    public InputStream openExecutionLog(AuthContext actor, String callId) {
        requireAdminOrDeptAdmin(actor);
        SkillExecutionEntity entity = findExecutionByCallId(actor.user().id(), callId);
        if (entity.getLogObjectKey() == null || entity.getLogObjectKey().isBlank()) {
            throw new DomainException(HttpStatus.NOT_FOUND, "skill_execution_log_not_found");
        }
        return objectStorageService.getStream(entity.getLogObjectKey());
    }

    // =========================================================================
    // 内部辅助与权限核验
    // =========================================================================

    private SkillExecutionEntity findExecutionByCallId(String userId, String callId) {
        SkillExecutionEntity execution =
                executionMapper.selectOne(
                        new LambdaQueryWrapper<SkillExecutionEntity>()
                                .eq(SkillExecutionEntity::getToolCallRecordId, callId));
        if (execution == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "skill_execution_not_found");
        }
        // 复用关联 Skill 的管理员可见性边界，防止部门管理员跨部门查看执行日志
        requireManageableAdminSkill(userId, execution.getSkillId());
        return execution;
    }

    private void requireAdminOrDeptAdmin(AuthContext actor) {
        UserRole role = actor.user().role();
        if (role != UserRole.SUPER_ADMIN && role != UserRole.DEPT_ADMIN) {
            throw new DomainException(HttpStatus.FORBIDDEN, "admin_required");
        }
    }

    private SkillEntity requirePersonalSkill(String userId, String skillId) {
        SkillEntity skill = skillMapper.selectById(skillId);
        if (skill == null
                || skill.getDeletedAt() != null
                || !SkillModels.SCOPE_PERSONAL.equals(skill.getScope())
                || !userId.equals(skill.getOwnerId())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "skill_not_found");
        }
        return skill;
    }

    private SkillEntity requireManageableAdminSkill(String userId, String skillId) {
        SkillEntity skill = skillMapper.selectById(skillId);
        if (skill == null
                || skill.getDeletedAt() != null
                || SkillModels.SCOPE_PERSONAL.equals(skill.getScope())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "skill_not_found");
        }
        accessPolicyService.requireManageable(userId, toAccessTarget(skill), "skill_not_found");
        return skill;
    }

    private SkillEntity lockAndRequireManageableAdminSkill(String userId, String skillId) {
        SkillEntity skill = lockSkillForUpdate(skillId);
        if (skill == null
                || skill.getDeletedAt() != null
                || SkillModels.SCOPE_PERSONAL.equals(skill.getScope())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "skill_not_found");
        }
        accessPolicyService.requireManageable(userId, toAccessTarget(skill), "skill_not_found");
        return skill;
    }

    private SkillEntity lockSkillForUpdate(String skillId) {
        SkillEntity locked = skillMapper.selectByIdForUpdate(skillId);
        return locked != null ? locked : skillMapper.selectById(skillId);
    }

    private void verifyCanCreateInScope(String userId, ResolvedVisibilityConfig resolvedVis) {
        if (!accessPolicyService.canCreateResource(
                userId,
                ResourceType.SKILL,
                resolvedVis.visibilityScope(),
                resolvedVis.ownerDepartmentId())) {
            throw new DomainException(HttpStatus.FORBIDDEN, "permission_denied");
        }
    }

    private void ensureActiveSlugAvailable(String scope, String ownerDeptId, String slug) {
        LambdaQueryWrapper<SkillEntity> qw =
                new LambdaQueryWrapper<SkillEntity>()
                        .eq(SkillEntity::getScope, scope)
                        .eq(SkillEntity::getSlug, slug)
                        .isNull(SkillEntity::getDeletedAt);
        if (SkillModels.SCOPE_DEPARTMENT.equals(scope)) {
            qw.eq(SkillEntity::getOwnerDepartmentId, ownerDeptId);
        }
        if (skillMapper.selectCount(qw) > 0) {
            throw new DomainException(HttpStatus.CONFLICT, "skill_slug_conflict");
        }
    }

    private List<SkillEntity> filterReadableSkills(String userId, List<SkillEntity> candidates) {
        if (candidates.isEmpty()) {
            return List.of();
        }
        List<ResourceAccessTarget> targets = candidates.stream().map(this::toAccessTarget).toList();
        List<ResourceAccessTarget> allowed =
                accessPolicyService.filterReadableTargets(userId, ResourceType.SKILL, targets);
        if (allowed.isEmpty()) {
            return List.of();
        }
        Map<String, SkillEntity> byId = new LinkedHashMap<>();
        for (SkillEntity s : candidates) {
            byId.put(s.getId(), s);
        }
        List<SkillEntity> result = new ArrayList<>(allowed.size());
        for (ResourceAccessTarget t : allowed) {
            SkillEntity s = byId.get(t.resourceId());
            if (s != null) {
                result.add(s);
            }
        }
        return result;
    }

    private ResourceAccessTarget toAccessTarget(SkillEntity skill) {
        return new ResourceAccessTarget(
                ResourceType.SKILL,
                skill.getId(),
                VisibilityScope.fromValue(skill.getScope()),
                skill.getOwnerId(),
                skill.getOwnerDepartmentId());
    }

    private List<SkillSummaryResponse> buildSummaries(List<SkillEntity> skills) {
        if (skills.isEmpty()) {
            return List.of();
        }
        List<String> skillIds = skills.stream().map(SkillEntity::getId).toList();
        Map<String, List<VisibilityGrant>> grantsMap =
                accessPolicyService.listGrantsForResources(ResourceType.SKILL, skillIds);
        List<SkillSummaryResponse> result = new ArrayList<>(skills.size());
        for (SkillEntity skill : skills) {
            SkillVersionEntity ver =
                    skill.getCurrentVersionId() != null
                            ? versionMapper.selectById(skill.getCurrentVersionId())
                            : null;
            List<VisibilityGrant> grants = grantsMap.getOrDefault(skill.getId(), List.of());
            result.add(SkillSummaryResponse.from(skill, ver, grants));
        }
        return result;
    }

    private SkillAdminDetailsResponse buildAdminDetails(SkillEntity skill) {
        List<SkillVersionEntity> versions =
                versionMapper.selectList(
                        new LambdaQueryWrapper<SkillVersionEntity>()
                                .eq(SkillVersionEntity::getSkillId, skill.getId())
                                .orderByDesc(SkillVersionEntity::getOrdinal));
        SkillVersionEntity current =
                versions.stream()
                        .filter(v -> Objects.equals(v.getId(), skill.getCurrentVersionId()))
                        .findFirst()
                        .orElse(versions.isEmpty() ? null : versions.get(0));
        List<VisibilityGrant> grants =
                accessPolicyService.listGrants(ResourceType.SKILL, skill.getId());
        return SkillAdminDetailsResponse.from(skill, current, grants, versions);
    }

    private SkillVersionEntity insertMarkdownVersion(
            String versionId,
            String skillId,
            int ordinal,
            String label,
            SkillDraft draft,
            Map<String, Object> manifest,
            String sha256,
            String createdBy,
            String requestOperation,
            String idempotencyKey,
            String fingerprint,
            String targetSkillId,
            Instant now) {
        SkillVersionEntity version = new SkillVersionEntity();
        version.setId(versionId);
        version.setSkillId(skillId);
        version.setOrdinal(ordinal);
        version.setLabel(label);
        version.setGuide(draft.guide());
        version.setManifest(manifest);
        version.setObjectKey(null);
        version.setPackageSha256(sha256);
        version.setDependencyRequirements(List.of());
        version.setDependencyCheck(defaultSatisfiedDependencyCheck(now));
        version.setCreatedBy(createdBy);
        version.setRequestOperation(requestOperation);
        version.setIdempotencyKey(idempotencyKey);
        version.setRequestFingerprint(fingerprint);
        version.setRequestTargetSkillId(targetSkillId);
        version.setCreatedAt(now);
        versionMapper.insert(version);
        return version;
    }

    private SkillVersionEntity insertPackageVersion(
            String versionId,
            String skillId,
            int ordinal,
            String label,
            ValidatedSkillPackage pkg,
            String objectKey,
            String createdBy,
            String requestOperation,
            String idempotencyKey,
            String fingerprint,
            String targetSkillId,
            Instant now) {
        SkillVersionEntity version = new SkillVersionEntity();
        version.setId(versionId);
        version.setSkillId(skillId);
        version.setOrdinal(ordinal);
        version.setLabel(label);
        version.setGuide(pkg.guide());
        version.setManifest(pkg.manifestMap());
        version.setObjectKey(objectKey);
        version.setPackageSha256(pkg.packageSha256());
        version.setDependencyRequirements(pkg.dependencies());
        version.setDependencyCheck(defaultSatisfiedDependencyCheck(now));
        version.setCreatedBy(createdBy);
        version.setRequestOperation(requestOperation);
        version.setIdempotencyKey(idempotencyKey);
        version.setRequestFingerprint(fingerprint);
        version.setRequestTargetSkillId(targetSkillId);
        version.setCreatedAt(now);
        versionMapper.insert(version);
        return version;
    }

    private SkillVersionEntity findIdempotentVersion(
            String userId, String operation, String key, String fingerprint) {
        SkillVersionEntity existing =
                versionMapper.selectOne(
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

    private static String requireIdempotencyKey(String key) {
        if (key == null || key.isBlank() || key.trim().length() > 128) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "idempotency_key_invalid");
        }
        return key.trim();
    }

    private static String buildGeneratedSlug(String name, String skillId) {
        String ascii =
                name.toLowerCase(Locale.ROOT)
                        .replaceAll("[^a-z0-9]+", "-")
                        .replaceAll("^-+|-+$", "");
        String suffix = skillId.length() > 8 ? skillId.substring(skillId.length() - 8) : skillId;
        String base = ascii.isEmpty() ? "skill" : ascii;
        if (base.length() > 54) {
            base = base.substring(0, 54).replaceAll("-+$", "");
        }
        return base + "-" + suffix;
    }

    private static List<VisibilityGrantInput> toDomainGrants(List<VisibilityGrantRequestDto> dtos) {
        if (dtos == null) {
            return null;
        }
        return dtos.stream().map(VisibilityGrantRequestDto::toDomain).toList();
    }

    private static Map<String, Object> defaultSatisfiedDependencyCheck(Instant now) {
        Map<String, Object> check = new LinkedHashMap<>();
        check.put("status", "satisfied");
        check.put("python_version", "3.12");
        check.put("python_implementation", "CPython");
        check.put("checked_at", now.toString());
        check.put("items", List.of());
        return check;
    }

    private static String computeFingerprint(Map<String, String> payload) {
        try {
            List<String> keys = new ArrayList<>(payload.keySet());
            keys.sort(Comparator.naturalOrder());
            Map<String, String> sorted = new LinkedHashMap<>();
            for (String k : keys) {
                sorted.put(k, payload.get(k));
            }
            byte[] jsonBytes = JSON_MAPPER.writeValueAsBytes(sorted);
            return MarkdownSkillParser.sha256Hex(jsonBytes);
        } catch (Exception e) {
            throw new IllegalStateException("fingerprint_error", e);
        }
    }
}
