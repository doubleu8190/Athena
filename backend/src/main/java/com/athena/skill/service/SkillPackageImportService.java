package com.athena.skill.service;

import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.access.model.AccessModels.ResolvedVisibilityConfig;
import com.athena.access.model.AccessModels.VisibilityGrantRequestDto;
import com.athena.access.service.AccessPolicyService;
import com.athena.access.service.ScopedResourceSupport;
import com.athena.common.Ids;
import com.athena.security.model.AuthContext;
import com.athena.skill.entity.SkillEntity;
import com.athena.skill.entity.SkillVersionEntity;
import com.athena.skill.enums.SkillFormat;
import com.athena.skill.enums.SkillRequestOperation;
import com.athena.skill.mapper.SkillMapper;
import com.athena.skill.mapper.SkillVersionMapper;
import com.athena.skill.model.SkillModels.SkillAdminDetailsResponse;
import com.athena.skill.model.SkillModels.ValidatedSkillPackage;
import com.athena.skill.runtime.MarkdownSkillParser;
import com.athena.skill.runtime.SkillPackageService;
import com.athena.web.DomainException;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class SkillPackageImportService {

    private final SkillMapper skillMapper;
    private final SkillVersionMapper versionMapper;
    private final MarkdownSkillParser markdownParser;
    private final SkillPackageService packageService;
    private final AccessPolicyService accessPolicyService;
    private final TransactionTemplate transactionTemplate;

    @Autowired
    public SkillPackageImportService(
            SkillMapper skillMapper,
            SkillVersionMapper versionMapper,
            MarkdownSkillParser markdownParser,
            SkillPackageService packageService,
            AccessPolicyService accessPolicyService,
            TransactionTemplate transactionTemplate) {
        this.skillMapper = skillMapper;
        this.versionMapper = versionMapper;
        this.markdownParser = markdownParser;
        this.packageService = packageService;
        this.accessPolicyService = accessPolicyService;
        this.transactionTemplate = transactionTemplate;
    }

    public SkillAdminDetailsResponse importPackage(
            SkillService owner,
            AuthContext actor,
            byte[] zipBytes,
            String idempotencyKey,
            String label,
            String scope,
            String ownerDepartmentId,
            List<VisibilityGrantRequestDto> grantsDto) {
        String userId = actor.user().id();
        ScopedResourceSupport.requireAdminOrDeptAdmin(actor);
        String normKey = SkillService.requireIdempotencyKey(idempotencyKey);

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

        String fingerprint = importFingerprint(pkg, resolvedVis);
        SkillVersionEntity existingOp = owner.findIdempotentVersion(
                userId, SkillRequestOperation.IMPORT, normKey, fingerprint);
        if (existingOp != null) {
            return owner.buildAdminDetails(owner.requireManageableAdminSkill(userId, existingOp.getSkillId()));
        }
        owner.ensureActiveSlugAvailable(
                resolvedVis.visibilityScope(), resolvedVis.ownerDepartmentId(), pkg.slug());

        Instant now = Instant.now();
        String skillId = Ids.newId("skill");
        String versionId = Ids.newId("skillver");
        String versionLabel = markdownParser.resolveVersionLabel(label, 1);
        String objectKey = "skills/" + skillId + "/" + versionId + ".zip";

        packageService.uploadPackage(objectKey, zipBytes);
        AtomicBoolean uploadUsed = new AtomicBoolean(false);
        AtomicBoolean cleanupRegistered = new AtomicBoolean(false);
        try {
            SkillAdminDetailsResponse response = transactionTemplate.execute(status -> {
                SkillVersionEntity replay = owner.findIdempotentVersion(
                        userId, SkillRequestOperation.IMPORT, normKey, fingerprint);
                if (replay != null) {
                    return owner.buildAdminDetails(owner.requireManageableAdminSkill(userId, replay.getSkillId()));
                }
                try {
                    owner.ensureActiveSlugAvailable(
                            resolvedVis.visibilityScope(), resolvedVis.ownerDepartmentId(), pkg.slug());
                } catch (DomainException ex) {
                    replay = owner.findIdempotentVersion(
                            userId, SkillRequestOperation.IMPORT, normKey, fingerprint);
                    if (replay != null) {
                        return owner.buildAdminDetails(owner.requireManageableAdminSkill(userId, replay.getSkillId()));
                    }
                    throw ex;
                }
                uploadUsed.set(true);
                cleanupRegistered.set(registerRollbackCleanup(objectKey));
                return persistImportedPackage(
                        owner, userId, normKey, pkg, resolvedVis, fingerprint, skillId, versionId,
                        versionLabel, objectKey, now);
            });
            if (!uploadUsed.get()) {
                packageService.deletePackageQuietly(objectKey);
            }
            return response;
        } catch (RuntimeException | Error e) {
            if (!cleanupRegistered.get()) {
                packageService.deletePackageQuietly(objectKey);
            }
            if (e instanceof DataIntegrityViolationException die) {
                SkillVersionEntity replay = owner.findIdempotentVersion(
                        userId, SkillRequestOperation.IMPORT, normKey, fingerprint);
                if (replay != null) {
                    return owner.buildAdminDetails(owner.requireManageableAdminSkill(userId, replay.getSkillId()));
                }
                throw mapSkillIntegrityException(die);
            }
            throw e;
        }
    }

    public SkillAdminDetailsResponse addAdminVersion(
            SkillService owner,
            AuthContext actor,
            String skillId,
            byte[] zipBytes,
            String idempotencyKey,
            String label,
            boolean activate) {
        String userId = actor.user().id();
        ScopedResourceSupport.requireAdminOrDeptAdmin(actor);
        String normKey = SkillService.requireIdempotencyKey(idempotencyKey);

        ValidatedSkillPackage pkg = packageService.validateZipBytes(zipBytes);
        String fingerprint = addPackageVersionFingerprint(skillId, pkg, activate);
        SkillVersionEntity existingOp = owner.findIdempotentVersion(
                userId, SkillRequestOperation.ADD_VERSION, normKey, fingerprint);
        if (existingOp != null) {
            return owner.buildAdminDetails(owner.requireManageableAdminSkill(userId, existingOp.getSkillId()));
        }
        SkillEntity preflightSkill = owner.requireManageableAdminSkill(userId, skillId);
        validatePackageVersionTarget(preflightSkill, pkg);

        String versionId = Ids.newId("skillver");
        String objectKey = "skills/" + skillId + "/" + versionId + ".zip";
        Instant now = Instant.now();

        packageService.uploadPackage(objectKey, zipBytes);
        AtomicBoolean uploadUsed = new AtomicBoolean(false);
        AtomicBoolean cleanupRegistered = new AtomicBoolean(false);
        try {
            SkillAdminDetailsResponse response = transactionTemplate.execute(status -> {
                SkillVersionEntity replay = owner.findIdempotentVersion(
                        userId, SkillRequestOperation.ADD_VERSION, normKey, fingerprint);
                if (replay != null) {
                    return owner.buildAdminDetails(owner.requireManageableAdminSkill(userId, replay.getSkillId()));
                }
                SkillEntity skill = owner.validateManageableAdminSkill(
                        userId, owner.lockSkillForUpdate(skillId));
                replay = owner.findIdempotentVersion(
                        userId, SkillRequestOperation.ADD_VERSION, normKey, fingerprint);
                if (replay != null) {
                    return owner.buildAdminDetails(owner.requireManageableAdminSkill(userId, replay.getSkillId()));
                }
                validatePackageVersionTarget(skill, pkg);
                uploadUsed.set(true);
                cleanupRegistered.set(registerRollbackCleanup(objectKey));
                return persistAddedPackageVersion(
                        owner, userId, skill, versionId, objectKey, pkg, label, normKey,
                        fingerprint, activate, now);
            });
            if (!uploadUsed.get()) {
                packageService.deletePackageQuietly(objectKey);
            }
            return response;
        } catch (RuntimeException | Error e) {
            if (!cleanupRegistered.get()) {
                packageService.deletePackageQuietly(objectKey);
            }
            if (e instanceof DataIntegrityViolationException) {
                SkillVersionEntity replay = owner.findIdempotentVersion(
                        userId, SkillRequestOperation.ADD_VERSION, normKey, fingerprint);
                if (replay != null) {
                    return owner.buildAdminDetails(owner.requireManageableAdminSkill(userId, replay.getSkillId()));
                }
            }
            throw e;
        }
    }

    private SkillAdminDetailsResponse persistImportedPackage(
            SkillService owner,
            String userId,
            String normKey,
            ValidatedSkillPackage pkg,
            ResolvedVisibilityConfig resolvedVis,
            String fingerprint,
            String skillId,
            String versionId,
            String versionLabel,
            String objectKey,
            Instant now) {
        SkillEntity skill = SkillService.newAdminSkillEntity(
                skillId, pkg.slug(), resolvedVis, false, SkillFormat.PACKAGE, false, null, userId, now);
        skillMapper.insert(skill);
        SkillVersionEntity version = owner.insertPackageVersion(
                versionId, skillId, 1, versionLabel, pkg, objectKey, userId,
                SkillRequestOperation.IMPORT, normKey, fingerprint, null, now);
        skill.setCurrentVersionId(version.getId());
        skillMapper.updateById(skill);
        ScopedResourceSupport.syncResourceGrants(accessPolicyService, ResourceType.SKILL, skillId, resolvedVis);
        return owner.buildAdminDetails(skill);
    }

    private SkillAdminDetailsResponse persistAddedPackageVersion(
            SkillService owner,
            String userId,
            SkillEntity skill,
            String versionId,
            String objectKey,
            ValidatedSkillPackage pkg,
            String label,
            String normKey,
            String fingerprint,
            boolean activate,
            Instant now) {
        int nextOrdinal = versionMapper.selectMaxOrdinal(skill.getId()) + 1;
        String versionLabel = markdownParser.resolveVersionLabel(label, nextOrdinal);
        owner.insertPackageVersion(
                versionId, skill.getId(), nextOrdinal, versionLabel, pkg, objectKey, userId,
                SkillRequestOperation.ADD_VERSION, normKey, fingerprint, skill.getId(), now);
        if (activate) {
            skill.setCurrentVersionId(versionId);
            skill.setVersion(skill.getVersion() + 1);
            skill.setUpdatedAt(now);
            skillMapper.updateById(skill);
        }
        return owner.buildAdminDetails(skill);
    }

    private boolean registerRollbackCleanup(String objectKey) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return false;
        }
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        if (status == TransactionSynchronization.STATUS_ROLLED_BACK) {
                            packageService.deletePackageQuietly(objectKey);
                        }
                    }
                });
        return true;
    }

    private static void validatePackageVersionTarget(SkillEntity skill, ValidatedSkillPackage pkg) {
        if (skill.getFormat() != SkillFormat.PACKAGE) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "skill_format_mismatch");
        }
        if (!skill.getSlug().equals(pkg.slug())) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "skill_slug_mismatch");
        }
    }

    private static DomainException mapSkillIntegrityException(DataIntegrityViolationException ex) {
        String msg = ex.getMostSpecificCause() != null
                ? ex.getMostSpecificCause().getMessage()
                : ex.getMessage();
        String lower = msg != null ? msg.toLowerCase(Locale.ROOT) : "";
        if (lower.contains("unique") || lower.contains("duplicate key")) {
            if (lower.contains("idempotency")) {
                return new DomainException(HttpStatus.CONFLICT, "idempotency_key_conflict");
            }
            return new DomainException(HttpStatus.CONFLICT, "skill_slug_conflict");
        }
        if (lower.contains("foreign key") || lower.contains("check constraint")) {
            return new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "skill_persistence_invalid");
        }
        return new DomainException(HttpStatus.INTERNAL_SERVER_ERROR, "skill_persistence_failed");
    }

    private static String importFingerprint(ValidatedSkillPackage pkg, ResolvedVisibilityConfig vis) {
        return SkillService.computeFingerprint(
                "op", "import",
                "package_sha256", pkg.packageSha256(),
                "slug", pkg.slug(),
                "scope", vis.visibilityScope().value(),
                "owner_department_id", vis.ownerDepartmentId());
    }

    private static String addPackageVersionFingerprint(
            String skillId, ValidatedSkillPackage pkg, boolean activate) {
        return SkillService.computeFingerprint(
                "op", "add_version",
                "skill_id", skillId,
                "package_sha256", pkg.packageSha256(),
                "activate", String.valueOf(activate));
    }
}
