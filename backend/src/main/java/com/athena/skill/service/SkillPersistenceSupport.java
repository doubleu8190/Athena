package com.athena.skill.service;

import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.access.model.AccessModels.ResolvedVisibilityConfig;
import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.model.AccessModels.VisibilityGrant;
import com.athena.access.model.AccessModels.VisibilityGrantInput;
import com.athena.access.service.AccessPolicyService;
import com.athena.access.service.ScopedResourceSupport;
import com.athena.config.JacksonConfig;
import com.athena.security.model.AuthContext;
import com.athena.skill.entity.SkillEntity;
import com.athena.skill.entity.SkillExecutionEntity;
import com.athena.skill.entity.SkillVersionEntity;
import com.athena.skill.enums.SkillFormat;
import com.athena.skill.enums.SkillRequestOperation;
import com.athena.skill.mapper.SkillExecutionMapper;
import com.athena.skill.mapper.SkillMapper;
import com.athena.skill.mapper.SkillVersionMapper;
import com.athena.skill.model.SkillModels.SkillAdminDetailsResponse;
import com.athena.skill.model.SkillModels.SkillDependencyCheckResponse;
import com.athena.skill.model.SkillModels.SkillDraft;
import com.athena.skill.model.SkillModels.SkillManifest;
import com.athena.skill.model.SkillModels.SkillSummaryResponse;
import com.athena.skill.model.SkillModels.SkillVersionListResponse;
import com.athena.skill.model.SkillModels.SkillVersionResponse;
import com.athena.skill.model.SkillModels.ValidatedSkillPackage;
import com.athena.skill.model.SkillModels.VisibilityGrantRequestDto;
import com.athena.skill.runtime.MarkdownSkillParser;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.springframework.http.HttpStatus;

/**
 * Skill 持久化、访问策略校验、幂等重放与响应组装协作者（包内专用）。
 */
final class SkillPersistenceSupport {

    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();
    private static final int MAX_VERSION_PAGE_SIZE = 100;

    private final SkillMapper skillMapper;
    private final SkillVersionMapper versionMapper;
    private final SkillExecutionMapper executionMapper;
    private final AccessPolicyService accessPolicyService;

    SkillPersistenceSupport(
            SkillMapper skillMapper,
            SkillVersionMapper versionMapper,
            SkillExecutionMapper executionMapper,
            AccessPolicyService accessPolicyService) {
        this.skillMapper = skillMapper;
        this.versionMapper = versionMapper;
        this.executionMapper = executionMapper;
        this.accessPolicyService = accessPolicyService;
    }

    void requireAdminOrDeptAdmin(AuthContext actor) {
        ScopedResourceSupport.requireAdminOrDeptAdmin(actor);
    }

    @SuppressWarnings("null")
    SkillExecutionEntity findExecutionByCallId(String userId, String callId) {
        SkillExecutionEntity execution = executionMapper.selectOne(
                new LambdaQueryWrapper<SkillExecutionEntity>()
                        .eq(SkillExecutionEntity::getToolCallId, callId));
        if (execution == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "skill_execution_not_found");
        }
        // 复用关联 Skill 的管理员可见性边界，防止部门管理员跨部门查看执行日志
        requireManageableAdminSkill(userId, execution.getSkillId());
        return execution;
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
        SkillEntity skill = skillMapper.selectById(skillId);
        if (skill == null
                || skill.getDeletedAt() != null
                || skill.getVisibilityScope() == VisibilityScope.PERSONAL) {
            throw new DomainException(HttpStatus.NOT_FOUND, "skill_not_found");
        }
        accessPolicyService.requireManageable(userId, toAccessTarget(skill), "skill_not_found");
        return skill;
    }

    SkillEntity lockAndRequireManageableAdminSkill(String userId, String skillId) {
        SkillEntity skill = lockSkillForUpdate(skillId);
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

    void verifyCanCreateInScope(String userId, ResolvedVisibilityConfig resolvedVis) {
        if (!accessPolicyService.canCreateResource(
                userId,
                ResourceType.SKILL,
                resolvedVis.visibilityScope(),
                resolvedVis.ownerDepartmentId())) {
            throw new DomainException(HttpStatus.FORBIDDEN, "permission_denied");
        }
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

    @SuppressWarnings("null")
    List<SkillEntity> filterReadableSkills(String userId, List<SkillEntity> candidates) {
        return ScopedResourceSupport.filterReadable(
                accessPolicyService,
                userId,
                ResourceType.SKILL,
                candidates,
                this::toAccessTarget,
                SkillEntity::getId);
    }

    ResourceAccessTarget toAccessTarget(SkillEntity skill) {
        return ScopedResourceSupport.accessTarget(
                ResourceType.SKILL,
                skill.getId(),
                skill.getVisibilityScope(),
                skill.getOwnerId(),
                skill.getOwnerDepartmentId());
    }

    void replaceDepartmentGrantsIfNeeded(ResolvedVisibilityConfig resolvedVis, String skillId) {
        if (resolvedVis.visibilityScope() == VisibilityScope.DEPARTMENT
                && resolvedVis.grants() != null) {
            accessPolicyService.replaceResourceGrants(
                    ResourceType.SKILL, skillId, resolvedVis.grants());
        }
    }

    @SuppressWarnings("null")
    SkillVersionListResponse listSkillVersions(String skillId, int page, int pageSize) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(MAX_VERSION_PAGE_SIZE, Math.max(1, pageSize));
        List<SkillVersionEntity> all = versionMapper.selectList(
                new LambdaQueryWrapper<SkillVersionEntity>()
                        .eq(SkillVersionEntity::getSkillId, skillId)
                        .orderByDesc(SkillVersionEntity::getOrdinal));
        int from = Math.min((safePage - 1) * safeSize, all.size());
        int to = Math.min(from + safeSize, all.size());
        List<SkillVersionResponse> items = all.subList(from, to).stream().map(SkillVersionResponse::fromEntity)
                .toList();
        return new SkillVersionListResponse(items, all.size(), safePage, safeSize);
    }

    SkillVersionResponse getSkillVersion(String skillId, String versionId) {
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
        Map<String, List<VisibilityGrant>> grantsMap = accessPolicyService.listGrantsForResources(ResourceType.SKILL,
                skillIds);
        List<SkillSummaryResponse> result = new ArrayList<>(skills.size());
        for (SkillEntity skill : skills) {
            SkillVersionEntity ver = skill.getCurrentVersionId() != null
                    ? versionMapper.selectById(skill.getCurrentVersionId())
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

    SkillVersionEntity insertPackageVersion(
            String versionId,
            String skillId,
            int ordinal,
            String label,
            ValidatedSkillPackage pkg,
            String objectKey,
            String createdBy,
            SkillRequestOperation requestOperation,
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
        version.setManifest(pkg.manifest());
        version.setObjectKey(objectKey);
        version.setPackageSha256(pkg.packageSha256());
        version.setDependencyRequirements(pkg.dependencies());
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

    @SuppressWarnings("null")
    static List<VisibilityGrantInput> toDomainGrants(List<VisibilityGrantRequestDto> dtos) {
        if (dtos == null) {
            return null;
        }
        return dtos.stream().map(VisibilityGrantRequestDto::toDomain).toList();
    }

    static String importFingerprint(ValidatedSkillPackage pkg, ResolvedVisibilityConfig vis) {
        return computeFingerprint(
                Map.of(
                        "op", "import",
                        "package_sha256", pkg.packageSha256(),
                        "slug", pkg.slug(),
                        "scope", vis.visibilityScope().value(),
                        "owner_department_id",
                        vis.ownerDepartmentId() != null ? vis.ownerDepartmentId() : ""));
    }

    static String adminMarkdownCreateFingerprint(
            SkillDraft draft, ResolvedVisibilityConfig vis, String optionalSlug) {
        return computeFingerprint(
                Map.of(
                        "op", "admin_markdown_create",
                        "name", draft.name(),
                        "description", draft.description(),
                        "guide", draft.guide(),
                        "scope", vis.visibilityScope().value(),
                        "owner_department_id",
                        vis.ownerDepartmentId() != null ? vis.ownerDepartmentId() : "",
                        "slug", optionalSlug != null ? optionalSlug : ""));
    }

    static String addPackageVersionFingerprint(
            String skillId, ValidatedSkillPackage pkg, boolean activate) {
        return computeFingerprint(
                Map.of(
                        "op", "add_version",
                        "skill_id", skillId,
                        "package_sha256", pkg.packageSha256(),
                        "activate", String.valueOf(activate)));
    }

    static String addMarkdownVersionFingerprint(
            String skillId, SkillDraft draft, boolean activate) {
        return computeFingerprint(
                Map.of(
                        "op", "add_markdown_version",
                        "skill_id", skillId,
                        "name", draft.name(),
                        "description", draft.description(),
                        "guide", draft.guide(),
                        "activate", String.valueOf(activate)));
    }

    static String computeFingerprint(Map<String, String> payload) {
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
