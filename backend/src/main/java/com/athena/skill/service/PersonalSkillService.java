package com.athena.skill.service;

import com.athena.access.enums.VisibilityScope;
import com.athena.common.Ids;
import com.athena.security.model.AuthContext;
import com.athena.skill.entity.SkillEntity;
import com.athena.skill.entity.SkillVersionEntity;
import com.athena.skill.enums.SkillFormat;
import com.athena.skill.enums.SkillRequestOperation;
import com.athena.skill.mapper.SkillMapper;
import com.athena.skill.mapper.SkillVersionMapper;
import com.athena.skill.model.SkillModels;
import com.athena.skill.model.SkillModels.SkillAdminDetailsResponse;
import com.athena.skill.model.SkillModels.SkillDraft;
import com.athena.skill.model.SkillModels.SkillListResponse;
import com.athena.skill.model.SkillModels.SkillManifest;
import com.athena.skill.model.SkillModels.SkillMarkdownParseResponse;
import com.athena.skill.model.SkillModels.SkillPersonalCreateRequest;
import com.athena.skill.model.SkillModels.SkillPersonalToggleRequest;
import com.athena.skill.model.SkillModels.SkillPersonalVersionRequest;
import com.athena.skill.runtime.MarkdownSkillParser;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 个人 Markdown Skill 管理服务（/api/v1/me/skills）。
 */
@Service
public class PersonalSkillService {

    private final SkillService skillService;
    private final SkillMapper skillMapper;
    private final SkillVersionMapper versionMapper;
    private final MarkdownSkillParser markdownParser;

    public PersonalSkillService(
            SkillService skillService,
            SkillMapper skillMapper,
            SkillVersionMapper versionMapper,
            MarkdownSkillParser markdownParser) {
        this.skillService = skillService;
        this.skillMapper = skillMapper;
        this.versionMapper = versionMapper;
        this.markdownParser = markdownParser;
    }

    /**
     * 列出当前用户的全部个人 Markdown 技能。
     */
    public SkillListResponse listPersonal(AuthContext actor) {
        List<SkillEntity> rows =
                skillMapper.selectList(
                        new LambdaQueryWrapper<SkillEntity>()
                                .eq(SkillEntity::getVisibilityScope, VisibilityScope.PERSONAL)
                                .eq(SkillEntity::getOwnerId, actor.user().id())
                                .isNull(SkillEntity::getDeletedAt)
                                .orderByDesc(SkillEntity::getUpdatedAt)
                                .orderByAsc(SkillEntity::getId));
        return new SkillListResponse(skillService.buildSummaries(rows));
    }

    /**
     * 预解析用户上传的 Markdown 技能文档。
     */
    public SkillMarkdownParseResponse parsePersonalDocument(String filename, byte[] rawBytes) {
        return skillService.parseMarkdownDocument(filename, rawBytes);
    }

    /**
     * 幂等创建个人 Markdown 技能及首个版本。
     */
    @Transactional
    public SkillAdminDetailsResponse createPersonal(
            AuthContext actor, SkillPersonalCreateRequest req, String idempotencyKey) {
        String userId = actor.user().id();
        String normKey = SkillService.requireIdempotencyKey(idempotencyKey);
        SkillDraft draft = markdownParser.validateContent(req.name(), req.description(), req.guide());
        String fingerprint =
                SkillService.computeFingerprint(
                        Map.of(
                                "op",
                                SkillRequestOperation.PERSONAL_CREATE.value(),
                                "name",
                                draft.name(),
                                "description",
                                draft.description(),
                                "guide",
                                draft.guide()));

        // 幂等重放检查
        SkillVersionEntity existingOp =
                skillService.findIdempotentVersion(userId, SkillRequestOperation.PERSONAL_CREATE, normKey, fingerprint);
        if (existingOp != null) {
            return skillService.buildAdminDetails(
                    skillService.requirePersonalSkill(userId, existingOp.getSkillId()));
        }

        Instant now = Instant.now();
        String skillId = Ids.newId("skill");
        String slug = SkillService.buildGeneratedSlug(draft.name(), skillId);
        String versionId = Ids.newId("skillver");
        String guideSha256 =
                MarkdownSkillParser.sha256Hex(draft.guide().getBytes(StandardCharsets.UTF_8));
        SkillManifest manifest =
                markdownParser.buildMarkdownManifest(slug, draft, guideSha256);

        SkillEntity skill = new SkillEntity();
        skill.setId(skillId);
        skill.setSlug(slug);
        skill.setVisibilityScope(VisibilityScope.PERSONAL);
        skill.setOwnerId(userId);
        skill.setOwnerDepartmentId(null);
        skill.setDeletedAt(null);
        skill.setCurrentVersionId(null);
        skill.setEnabled(true);
        skill.setScriptRequiresApproval(false);
        skill.setFormat(SkillFormat.MARKDOWN);
        skill.setFeatured(false);
        skill.setStarterPrompt(null);
        skill.setVersion(1);
        skill.setCreatedBy(userId);
        skill.setCreatedAt(now);
        skill.setUpdatedAt(now);
        skillMapper.insert(skill);

        SkillVersionEntity version =
                skillService.insertMarkdownVersion(
                        versionId,
                        skillId,
                        1,
                        "v1",
                        draft,
                        manifest,
                        guideSha256,
                        userId,
                        SkillRequestOperation.PERSONAL_CREATE,
                        normKey,
                        fingerprint,
                        null,
                        now);

        skill.setCurrentVersionId(version.getId());
        skillMapper.updateById(skill);
        return SkillAdminDetailsResponse.from(skill, version, List.of(), List.of(version));
    }

    /**
     * 读取个人技能详情。
     */
    public SkillAdminDetailsResponse getPersonal(AuthContext actor, String skillId) {
        SkillEntity skill = skillService.requirePersonalSkill(actor.user().id(), skillId);
        return skillService.buildAdminDetails(skill);
    }

    /**
     * 幂等发布个人 Markdown 技能新版本（带乐观锁 revision 校验）。
     */
    @Transactional
    public SkillAdminDetailsResponse publishPersonalVersion(
            AuthContext actor,
            String skillId,
            SkillPersonalVersionRequest req,
            String idempotencyKey) {
        String userId = actor.user().id();
        String normKey = SkillService.requireIdempotencyKey(idempotencyKey);
        SkillDraft draft = markdownParser.validateContent(req.name(), req.description(), req.guide());
        String fingerprint =
                SkillService.computeFingerprint(
                        Map.of(
                                "op",
                                SkillRequestOperation.PERSONAL_PUBLISH.value(),
                                "skill_id",
                                skillId,
                                "name",
                                draft.name(),
                                "description",
                                draft.description(),
                                "guide",
                                draft.guide()));

        SkillVersionEntity existingOp =
                skillService.findIdempotentVersion(userId, SkillRequestOperation.PERSONAL_PUBLISH, normKey, fingerprint);
        if (existingOp != null) {
            return skillService.buildAdminDetails(
                    skillService.requirePersonalSkill(userId, existingOp.getSkillId()));
        }

        // 加行锁并核对个人归属与乐观锁版本号
        SkillEntity skill = skillService.lockSkillForUpdate(skillId);
        if (skill == null
                || skill.getDeletedAt() != null
                || skill.getVisibilityScope() != VisibilityScope.PERSONAL
                || !userId.equals(skill.getOwnerId())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "skill_not_found");
        }
        if (!Objects.equals(skill.getVersion(), req.expectedVersion())) {
            throw new DomainException(HttpStatus.CONFLICT, "skill_revision_conflict");
        }

        int nextOrdinal = versionMapper.selectMaxOrdinal(skillId) + 1;
        Instant now = Instant.now();
        String versionId = Ids.newId("skillver");
        String guideSha256 =
                MarkdownSkillParser.sha256Hex(draft.guide().getBytes(StandardCharsets.UTF_8));
        SkillManifest manifest =
                markdownParser.buildMarkdownManifest(skill.getSlug(), draft, guideSha256);

        skillService.insertMarkdownVersion(
                versionId,
                skillId,
                nextOrdinal,
                "v" + nextOrdinal,
                draft,
                manifest,
                guideSha256,
                userId,
                SkillRequestOperation.PERSONAL_PUBLISH,
                normKey,
                fingerprint,
                skillId,
                now);

        skill.setCurrentVersionId(versionId);
        skill.setVersion(skill.getVersion() + 1);
        skill.setUpdatedAt(now);
        skillMapper.updateById(skill);
        return skillService.buildAdminDetails(skill);
    }

    /**
     * 启停个人技能（带乐观锁 version 校验）。
     */
    @Transactional
    public SkillAdminDetailsResponse togglePersonal(
            AuthContext actor, String skillId, SkillPersonalToggleRequest req) {
        String userId = actor.user().id();
        SkillEntity skill = skillService.lockSkillForUpdate(skillId);
        if (skill == null
                || skill.getDeletedAt() != null
                || skill.getVisibilityScope() != VisibilityScope.PERSONAL
                || !userId.equals(skill.getOwnerId())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "skill_not_found");
        }
        if (!Objects.equals(skill.getVersion(), req.expectedVersion())) {
            throw new DomainException(HttpStatus.CONFLICT, "skill_revision_conflict");
        }
        skill.setEnabled(Boolean.TRUE.equals(req.enabled()));
        skill.setVersion(skill.getVersion() + 1);
        skill.setUpdatedAt(Instant.now());
        skillMapper.updateById(skill);
        return skillService.buildAdminDetails(skill);
    }

    /**
     * 软删除个人技能（带乐观锁 version 校验）。
     */
    @Transactional
    public void deletePersonal(AuthContext actor, String skillId, int expectedVersion) {
        if (expectedVersion < 1) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "skill_revision_invalid");
        }
        String userId = actor.user().id();
        SkillEntity skill = skillService.lockSkillForUpdate(skillId);
        if (skill == null
                || skill.getDeletedAt() != null
                || skill.getVisibilityScope() != VisibilityScope.PERSONAL
                || !userId.equals(skill.getOwnerId())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "skill_not_found");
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
}
