package com.athena.skill.service;

import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.access.model.AccessModels.ResolvedVisibilityConfig;
import com.athena.access.model.AccessModels.UserAccessSnapshot;
import com.athena.access.model.AccessModels.VisibilityGrantInput;
import com.athena.access.model.AccessModels.VisibilityGrantRequestDto;
import com.athena.access.service.AccessPolicyEvaluator;
import com.athena.access.service.AccessPolicyService;
import com.athena.access.service.ScopedResourceSupport;
import com.athena.common.Ids;
import com.athena.security.model.AuthContext;
import com.athena.skill.entity.SkillEntity;
import com.athena.skill.entity.SkillExecutionEntity;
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
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Skill 全生命周期应用服务：用户可见目录、个人 Markdown 技能、企业技能包与执行排查。
 */
@Service
public class SkillService {

    private final SkillMapper skillMapper;
    private final SkillVersionMapper versionMapper;
    private final MarkdownSkillParser markdownParser;
    private final SkillPackageService packageService;
    private final AccessPolicyService accessPolicyService;
    private final ObjectStorageService objectStorageService;
    private final SkillPersistenceSupport support;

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
        this.markdownParser = markdownParser;
        this.packageService = packageService;
        this.accessPolicyService = accessPolicyService;
        this.objectStorageService = objectStorageService;
        this.support = new SkillPersistenceSupport(
                skillMapper, versionMapper, executionMapper, accessPolicyService);
    }

    /**
     * 返回当前登录用户可见且已启用的技能目录（经 AccessPolicyService 实时过滤）。
     */
    public SkillListResponse userDirectory(AuthContext actor) {
        List<SkillEntity> visible = listEnabledSkillsForUser(actor.user().id());
        return new SkillListResponse(support.buildSummaries(visible));
    }

    /**
     * 供 Run 工具桥实时查询当前用户可见且启用的技能实体。
     */
    @SuppressWarnings("null")
    public List<SkillEntity> listEnabledSkillsForUser(String userId) {
        List<SkillEntity> candidates = skillMapper.selectList(
                new LambdaQueryWrapper<SkillEntity>()
                        .eq(SkillEntity::getEnabled, true)
                        .isNull(SkillEntity::getDeletedAt)
                        .orderByAsc(SkillEntity::getSlug)
                        .orderByAsc(SkillEntity::getId));
        return support.filterReadableSkills(userId, candidates);
    }

    public SkillVersionEntity getVersionEntity(String versionId) {
        if (versionId == null || versionId.isBlank()) {
            return null;
        }
        return versionMapper.selectById(versionId);
    }

    @SuppressWarnings("null")
    public SkillListResponse listAdmin(AuthContext actor) {
        support.requireAdminOrDeptAdmin(actor);
        List<SkillEntity> allAdminSkills = skillMapper.selectList(
                new LambdaQueryWrapper<SkillEntity>()
                        .in(
                                SkillEntity::getVisibilityScope,
                                List.of(
                                        VisibilityScope.COMPANY,
                                        VisibilityScope.DEPARTMENT))
                        .isNull(SkillEntity::getDeletedAt)
                        .orderByAsc(SkillEntity::getSlug)
                        .orderByAsc(SkillEntity::getId));

        UserAccessSnapshot snapshot = accessPolicyService.getUserSnapshot(actor.user().id());
        List<SkillEntity> visible = new ArrayList<>();
        for (SkillEntity s : allAdminSkills) {
            if (AccessPolicyEvaluator.evaluateCanManage(
                    snapshot,
                    ResourceType.SKILL,
                    s.getVisibilityScope(),
                    s.getOwnerId(),
                    s.getOwnerDepartmentId())) {
                visible.add(s);
            }
        }
        return new SkillListResponse(support.buildSummaries(visible));
    }

    public SkillMarkdownParseResponse parseAdminMarkdown(
            AuthContext actor, String filename, byte[] rawBytes) {
        support.requireAdminOrDeptAdmin(actor);
        return parseMarkdownDocument(filename, rawBytes);
    }

    SkillMarkdownParseResponse parseMarkdownDocument(String filename, byte[] rawBytes) {
        SkillDraft draft = markdownParser.parseUploadedMarkdown(filename, rawBytes);
        return new SkillMarkdownParseResponse(draft.name(), draft.description(), draft.guide());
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
        support.requireAdminOrDeptAdmin(actor);
        String normKey = requireIdempotencyKey(idempotencyKey);

        ValidatedSkillPackage pkg = packageService.validateZipBytes(zipBytes);
        VisibilityScope targetScope = VisibilityScope.fromValue(
                scope != null && !scope.isBlank() ? scope : VisibilityScope.COMPANY.value());
        ResolvedVisibilityConfig resolvedVis = accessPolicyService.resolveAndValidateVisibility(
                userId,
                ResourceType.SKILL,
                targetScope,
                ownerDepartmentId,
                ScopedResourceSupport.toDomainGrants(grantsDto),
                true,
                null,
                false);

        String fingerprint = SkillPersistenceSupport.importFingerprint(pkg, resolvedVis);
        SkillVersionEntity existingOp = findIdempotentVersion(userId, SkillRequestOperation.IMPORT, normKey,
                fingerprint);
        if (existingOp != null) {
            return support.buildAdminDetails(
                    support.requireManageableAdminSkill(userId, existingOp.getSkillId()));
        }
        support.ensureActiveSlugAvailable(
                resolvedVis.visibilityScope(), resolvedVis.ownerDepartmentId(), pkg.slug());

        Instant now = Instant.now();
        String skillId = Ids.newId("skill");
        String versionId = Ids.newId("skillver");
        String versionLabel = markdownParser.resolveVersionLabel(label, 1);
        String objectKey = "skills/" + skillId + "/" + versionId + ".zip";

        // 上传 ZIP 至对象存储，若后续数据库写入失败则在 catch 中补偿删除
        packageService.uploadPackage(objectKey, zipBytes);
        try {
            SkillEntity skill = SkillPersistenceSupport.newAdminSkillEntity(
                    skillId, pkg.slug(), resolvedVis, false, SkillFormat.PACKAGE, false, null, userId, now);
            skillMapper.insert(skill);
            SkillVersionEntity version = support.insertPackageVersion(
                    versionId, skillId, 1, versionLabel, pkg, objectKey, userId,
                    SkillRequestOperation.IMPORT, normKey, fingerprint, null, now);
            skill.setCurrentVersionId(version.getId());
            skillMapper.updateById(skill);
            ScopedResourceSupport.syncResourceGrants(accessPolicyService, ResourceType.SKILL, skillId, resolvedVis);
            return support.buildAdminDetails(skill);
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
        support.requireAdminOrDeptAdmin(actor);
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

        String fingerprint = SkillPersistenceSupport.adminMarkdownCreateFingerprint(
                draft, resolvedVis, optionalSlug);
        SkillVersionEntity existingOp = findIdempotentVersion(userId, SkillRequestOperation.IMPORT, normKey,
                fingerprint);
        if (existingOp != null) {
            return support.buildAdminDetails(
                    support.requireManageableAdminSkill(userId, existingOp.getSkillId()));
        }
        Instant now = Instant.now();
        String skillId = Ids.newId("skill");
        String slug = optionalSlug != null ? optionalSlug : buildGeneratedSlug(draft.name(), skillId);
        support.ensureActiveSlugAvailable(
                resolvedVis.visibilityScope(), resolvedVis.ownerDepartmentId(), slug);

        String versionId = Ids.newId("skillver");
        String guideSha256 = MarkdownSkillParser.sha256Hex(draft.guide().getBytes(StandardCharsets.UTF_8));
        SkillManifest manifest = markdownParser.buildMarkdownManifest(slug, draft, guideSha256);

        SkillEntity skill = SkillPersistenceSupport.newAdminSkillEntity(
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
        return support.buildAdminDetails(skill);
    }

    public SkillAdminDetailsResponse getAdminDetails(AuthContext actor, String skillId) {
        support.requireAdminOrDeptAdmin(actor);
        return support.buildAdminDetails(
                support.requireManageableAdminSkill(actor.user().id(), skillId));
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
        support.requireAdminOrDeptAdmin(actor);
        String normKey = requireIdempotencyKey(idempotencyKey);

        ValidatedSkillPackage pkg = packageService.validateZipBytes(zipBytes);
        String fingerprint = SkillPersistenceSupport.addPackageVersionFingerprint(skillId, pkg, activate);
        SkillVersionEntity existingOp = findIdempotentVersion(
                userId, SkillRequestOperation.ADD_VERSION, normKey, fingerprint);
        if (existingOp != null) {
            return support.buildAdminDetails(
                    support.requireManageableAdminSkill(userId, existingOp.getSkillId()));
        }

        SkillEntity skill = support.lockAndRequireManageableAdminSkill(userId, skillId);
        if (skill.getFormat() != SkillFormat.PACKAGE) {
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
            support.insertPackageVersion(
                    versionId, skillId, nextOrdinal, versionLabel, pkg, objectKey, userId,
                    SkillRequestOperation.ADD_VERSION, normKey, fingerprint, skillId, now);
            if (activate) {
                skill.setCurrentVersionId(versionId);
                skill.setVersion(skill.getVersion() + 1);
                skill.setUpdatedAt(now);
                skillMapper.updateById(skill);
            }
            return support.buildAdminDetails(skill);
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
        support.requireAdminOrDeptAdmin(actor);
        String normKey = requireIdempotencyKey(idempotencyKey);

        SkillDraft draft = markdownParser.validateContent(req.name(), req.description(), req.guide());
        boolean activate = req.activate() == null || req.activate();
        String fingerprint = SkillPersistenceSupport.addMarkdownVersionFingerprint(skillId, draft, activate);
        SkillVersionEntity existingOp = findIdempotentVersion(
                userId, SkillRequestOperation.ADD_VERSION, normKey, fingerprint);
        if (existingOp != null) {
            return support.buildAdminDetails(
                    support.requireManageableAdminSkill(userId, existingOp.getSkillId()));
        }

        SkillEntity skill = support.lockAndRequireManageableAdminSkill(userId, skillId);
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
        return support.buildAdminDetails(skill);
    }

    public SkillVersionListResponse listVersions(
            AuthContext actor, String skillId, int page, int pageSize) {
        support.requireAdminOrDeptAdmin(actor);
        support.requireManageableAdminSkill(actor.user().id(), skillId);
        return support.listSkillVersions(skillId, page, pageSize);
    }

    public SkillVersionResponse getVersion(
            AuthContext actor, String skillId, String versionId) {
        support.requireAdminOrDeptAdmin(actor);
        support.requireManageableAdminSkill(actor.user().id(), skillId);
        return support.getSkillVersion(skillId, versionId);
    }

    @Transactional
    public SkillAdminDetailsResponse configureSkill(
            AuthContext actor, String skillId, SkillConfigurationRequest req) {
        String userId = actor.user().id();
        support.requireAdminOrDeptAdmin(actor);

        // 事务内锁定技能行并复核管理员权限
        SkillEntity skill = support.lockAndRequireManageableAdminSkill(userId, skillId);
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
                support.toAccessTarget(skill),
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
        return support.buildAdminDetails(skill);
    }

    @Transactional
    public void deleteAdminSkill(AuthContext actor, String skillId, int expectedVersion) {
        if (expectedVersion < 1) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "skill_revision_invalid");
        }
        String userId = actor.user().id();
        support.requireAdminOrDeptAdmin(actor);
        SkillEntity skill = support.lockAndRequireManageableAdminSkill(userId, skillId);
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
        support.requireAdminOrDeptAdmin(actor);
        SkillExecutionEntity entity = support.findExecutionByCallId(actor.user().id(), callId);
        return SkillExecutionResponse.fromEntity(entity);
    }

    public InputStream openExecutionLog(AuthContext actor, String callId) {
        support.requireAdminOrDeptAdmin(actor);
        SkillExecutionEntity entity = support.findExecutionByCallId(actor.user().id(), callId);
        if (entity.getLogObjectKey() == null || entity.getLogObjectKey().isBlank()) {
            throw new DomainException(HttpStatus.NOT_FOUND, "skill_execution_log_not_found");
        }
        return objectStorageService.getStream(entity.getLogObjectKey());
    }

    SkillEntity requirePersonalSkill(String userId, String skillId) {
        return support.requirePersonalSkill(userId, skillId);
    }

    SkillEntity lockSkillForUpdate(String skillId) {
        return support.lockSkillForUpdate(skillId);
    }

    List<SkillSummaryResponse> buildSummaries(List<SkillEntity> skills) {
        return support.buildSummaries(skills);
    }

    SkillAdminDetailsResponse buildAdminDetails(SkillEntity skill) {
        return support.buildAdminDetails(skill);
    }

    SkillVersionEntity insertMarkdownVersion(
            String versionId,
            String skillId,
            int ordinal,
            String label,
            SkillDraft draft,
            SkillManifest manifest,
            String sha256,
            String createdBy,
            SkillRequestOperation requestOperation,
            String idempotencyKey,
            String fingerprint,
            String targetSkillId,
            Instant now) {
        return support.insertMarkdownVersion(
                versionId, skillId, ordinal, label, draft, manifest, sha256, createdBy,
                requestOperation, idempotencyKey, fingerprint, targetSkillId, now);
    }

    SkillVersionEntity findIdempotentVersion(
            String userId, SkillRequestOperation operation, String key, String fingerprint) {
        return support.findIdempotentVersion(userId, operation, key, fingerprint);
    }

    static String requireIdempotencyKey(String key) {
        return SkillPersistenceSupport.requireIdempotencyKey(key);
    }

    static String buildGeneratedSlug(String name, String skillId) {
        return SkillPersistenceSupport.buildGeneratedSlug(name, skillId);
    }

    static String computeFingerprint(Map<String, String> payload) {
        return SkillPersistenceSupport.computeFingerprint(payload);
    }
}
