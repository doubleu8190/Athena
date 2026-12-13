package com.athena.access.service;

import com.athena.access.enums.GrantTargetType;
import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.access.model.AccessModels.ResolvedVisibilityConfig;
import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.model.AccessModels.UserAccessSnapshot;
import com.athena.access.model.AccessModels.VisibilityGrantInput;
import com.athena.security.enums.UserRole;
import com.athena.web.DomainException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpStatus;

/**
 * 可见性范围、归属部门与显式授权清单的纯规则校验器（无 I/O）。
 */
final class VisibilityConfigValidator {

    private VisibilityConfigValidator() {
    }

    record ValidatedExplicitGrants(
            List<VisibilityGrantInput> normalized,
            List<String> departmentIdsToVerify) {
    }

    static void validateScopePreconditions(
            ResourceType resourceType,
            VisibilityScope visibilityScope,
            String normalizedDept,
            List<VisibilityGrantInput> visibilityGrants) {
        if (visibilityScope == VisibilityScope.PERSONAL && !resourceType.supportsPersonalScope()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "visibility_scope_unsupported");
        }
        if (visibilityScope == VisibilityScope.DEPARTMENT) {
            if (normalizedDept == null) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "owner_department_required");
            }
            return;
        }
        if (normalizedDept != null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "owner_department_not_allowed");
        }
        if (visibilityGrants != null && !visibilityGrants.isEmpty()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "visibility_grants_not_allowed");
        }
    }

    static void requireManagePermission(
            UserAccessSnapshot snapshot,
            ResourceType resourceType,
            VisibilityScope visibilityScope,
            String userId,
            String normalizedDept,
            boolean forCreate,
            ResourceAccessTarget existingTarget) {
        if (snapshot == null || !snapshot.isActive()) {
            throw new DomainException(HttpStatus.FORBIDDEN, "permission_denied");
        }
        if (existingTarget != null
                && !AccessPolicyEvaluator.evaluateCanManage(
                        snapshot,
                        existingTarget.resourceType(),
                        existingTarget.visibilityScope(),
                        existingTarget.ownerId(),
                        existingTarget.ownerDepartmentId())) {
            throw new DomainException(HttpStatus.FORBIDDEN, "permission_denied");
        }
        String targetOwnerId = forCreate
                ? userId
                : (existingTarget != null ? existingTarget.ownerId() : userId);
        if (!AccessPolicyEvaluator.evaluateCanManage(
                snapshot, resourceType, visibilityScope, targetOwnerId, normalizedDept)) {
            throw new DomainException(HttpStatus.FORBIDDEN, "permission_denied");
        }
    }

    static ResolvedVisibilityConfig resolveDefaultDepartmentGrants(
            UserAccessSnapshot snapshot,
            String normalizedDept,
            boolean forCreate,
            ResourceAccessTarget existingTarget,
            boolean preserveExistingGrantsWhenNone) {
        if (!forCreate
                && preserveExistingGrantsWhenNone
                && existingTarget != null
                && existingTarget.visibilityScope() == VisibilityScope.DEPARTMENT
                && normalizedDept.equals(existingTarget.ownerDepartmentId())) {
            return new ResolvedVisibilityConfig(VisibilityScope.DEPARTMENT, normalizedDept, null);
        }
        boolean defaultIncludeSub = snapshot.role() == UserRole.SUPER_ADMIN
                || snapshot.subtreeManagedDepartmentIds().contains(normalizedDept);
        VisibilityGrantInput defaultGrant = new VisibilityGrantInput(
                GrantTargetType.DEPARTMENT, normalizedDept, defaultIncludeSub);
        return new ResolvedVisibilityConfig(
                VisibilityScope.DEPARTMENT, normalizedDept, List.of(defaultGrant));
    }

    static ValidatedExplicitGrants validateExplicitGrants(
            UserAccessSnapshot snapshot,
            List<VisibilityGrantInput> grants) {
        Set<String> seen = new HashSet<>();
        List<VisibilityGrantInput> normalized = new ArrayList<>();
        List<String> deptIdsToCheck = new ArrayList<>();

        for (VisibilityGrantInput grant : grants) {
            if (grant == null || grant.targetType() == null) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "visibility_grant_invalid");
            }
            String targetId = normalizeGrantTargetId(grant.targetId());
            if (!seen.add(grant.targetType().value() + ":" + targetId)) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "visibility_grant_duplicate");
            }
            if (grant.targetType() == GrantTargetType.ROLE) {
                normalized.add(validateRoleGrant(snapshot, targetId));
            } else if (grant.targetType() == GrantTargetType.DEPARTMENT) {
                deptIdsToCheck.add(targetId);
                normalized.add(validateDepartmentGrant(snapshot, targetId, grant.includeSubdepartments()));
            }
        }
        return new ValidatedExplicitGrants(normalized, deptIdsToCheck);
    }

    private static String normalizeGrantTargetId(String rawTargetId) {
        String targetId = rawTargetId != null ? rawTargetId.trim() : "";
        if (targetId.isEmpty() || targetId.length() > 64) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "visibility_grant_target_invalid");
        }
        return targetId;
    }

    private static VisibilityGrantInput validateRoleGrant(
            UserAccessSnapshot snapshot, String targetId) {
        if (snapshot.role() != UserRole.SUPER_ADMIN) {
            throw new DomainException(HttpStatus.FORBIDDEN, "visibility_grant_forbidden");
        }
        try {
            UserRole.fromValue(targetId);
        } catch (IllegalArgumentException e) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "visibility_grant_role_invalid");
        }
        return new VisibilityGrantInput(GrantTargetType.ROLE, targetId, false);
    }

    private static VisibilityGrantInput validateDepartmentGrant(
            UserAccessSnapshot snapshot, String targetId, boolean includeSubdepartments) {
        if (snapshot.role() != UserRole.SUPER_ADMIN) {
            if (!snapshot.managedDepartmentIds().contains(targetId)) {
                throw new DomainException(HttpStatus.FORBIDDEN, "visibility_grant_forbidden");
            }
            if (includeSubdepartments && !snapshot.subtreeManagedDepartmentIds().contains(targetId)) {
                throw new DomainException(HttpStatus.FORBIDDEN, "visibility_grant_forbidden");
            }
        }
        return new VisibilityGrantInput(GrantTargetType.DEPARTMENT, targetId, includeSubdepartments);
    }
}
