package com.athena.access.service;

import com.athena.access.enums.GrantTargetType;
import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.model.AccessModels.UserAccessSnapshot;
import com.athena.access.model.AccessModels.VisibilityGrant;
import com.athena.security.enums.UserRole;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public final class AccessPolicyEvaluator {

    private AccessPolicyEvaluator() {
    }

    public static List<String> parseDepartmentPathIds(String path) {
        if (path == null || path.isEmpty()) {
            return List.of();
        }
        Set<String> unique = new LinkedHashSet<>();
        for (String segment : path.split("/")) {
            if (!segment.isEmpty()) {
                unique.add(segment);
            }
        }
        return new ArrayList<>(unique);
    }

    public static boolean evaluateCanRead(
            UserAccessSnapshot snapshot,
            ResourceAccessTarget target,
            List<VisibilityGrant> grants,
            Set<String> activeGrantDepartmentIds) {
        if (snapshot == null || !snapshot.isActive() || target == null) {
            return false;
        }
        if (target.visibilityScope() == VisibilityScope.PERSONAL) {
            return target.ownerId() != null && target.ownerId().equals(snapshot.userId());
        }
        if (target.visibilityScope() == VisibilityScope.COMPANY) {
            return true;
        }
        if (target.visibilityScope() == VisibilityScope.RESTRICTED) {
            return matchesAnyGrant(snapshot, grants, activeGrantDepartmentIds);
        }
        if (snapshot.role() == UserRole.SUPER_ADMIN) {
            return true;
        }
        if (snapshot.role() == UserRole.DEPT_ADMIN
                && target.ownerDepartmentId() != null
                && snapshot.managedDepartmentIds().contains(target.ownerDepartmentId())) {
            return true;
        }
        return matchesAnyGrant(snapshot, grants, activeGrantDepartmentIds);
    }

    public static boolean evaluateCanManage(
            UserAccessSnapshot snapshot,
            ResourceType resourceType,
            VisibilityScope visibilityScope,
            String ownerId,
            String ownerDepartmentId) {
        if (snapshot == null || !snapshot.isActive() || resourceType == null || visibilityScope == null) {
            return false;
        }
        if (visibilityScope == VisibilityScope.PERSONAL) {
            if (!resourceType.supportsPersonalScope()) {
                return false;
            }
            return ownerId != null && ownerId.equals(snapshot.userId());
        }
        if (visibilityScope == VisibilityScope.COMPANY
                || visibilityScope == VisibilityScope.RESTRICTED) {
            return snapshot.role() == UserRole.SUPER_ADMIN;
        }
        if (snapshot.role() == UserRole.SUPER_ADMIN) {
            return true;
        }
        if (snapshot.role() == UserRole.DEPT_ADMIN) {
            return resourceType.isDeptAdminManageable()
                    && ownerDepartmentId != null
                    && snapshot.managedDepartmentIds().contains(ownerDepartmentId);
        }
        return false;
    }

    private static boolean matchesAnyGrant(
            UserAccessSnapshot snapshot,
            List<VisibilityGrant> grants,
            Set<String> activeGrantDepartmentIds) {
        if (grants == null || grants.isEmpty()) {
            return false;
        }
        for (VisibilityGrant grant : grants) {
            if (matchesGrant(snapshot, grant, activeGrantDepartmentIds)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesGrant(
            UserAccessSnapshot snapshot,
            VisibilityGrant grant,
            Set<String> activeGrantDepartmentIds) {
        if (grant.targetType() == GrantTargetType.DEPARTMENT) {
            return matchesDepartmentGrant(snapshot, grant, activeGrantDepartmentIds);
        }
        if (grant.targetType() == GrantTargetType.ROLE) {
            return grant.targetId().equals(snapshot.role().value());
        }
        if (grant.targetType() == GrantTargetType.USER) {
            return grant.targetId().equals(snapshot.userId());
        }
        return false;
    }

    private static boolean matchesDepartmentGrant(
            UserAccessSnapshot snapshot,
            VisibilityGrant grant,
            Set<String> activeGrantDepartmentIds) {
        // 被授权的目标部门已归档（非 active）时，该条授权自动失效
        if (activeGrantDepartmentIds == null
                || !activeGrantDepartmentIds.contains(grant.targetId())) {
            return false;
        }
        return grant.includeSubdepartments()
                ? snapshot.ancestorDepartmentIds().contains(grant.targetId())
                : snapshot.directDepartmentIds().contains(grant.targetId());
    }

    static List<String> pruneRedundantPrefixes(List<String> prefixes) {
        if (prefixes == null || prefixes.isEmpty()) {
            return List.of();
        }
        List<String> sorted = new ArrayList<>();
        for (String prefix : prefixes) {
            if (prefix != null && !prefix.isEmpty()) {
                sorted.add(prefix);
            }
        }
        if (sorted.isEmpty()) {
            return List.of();
        }
        sorted.sort(Comparator.comparingInt(String::length).thenComparing(Comparator.naturalOrder()));
        List<String> minimal = new ArrayList<>(sorted.size());
        for (String candidate : sorted) {
            boolean covered = false;
            for (String kept : minimal) {
                if (candidate.startsWith(kept)) {
                    covered = true;
                    break;
                }
            }
            if (!covered) {
                minimal.add(candidate);
            }
        }
        return minimal;
    }

    static String escapeLikePrefix(String prefix) {
        StringBuilder escaped = new StringBuilder(prefix.length() + 4);
        for (int i = 0; i < prefix.length(); i++) {
            char c = prefix.charAt(i);
            if (c == '\\' || c == '%' || c == '_') {
                escaped.append('\\');
            }
            escaped.append(c);
        }
        return escaped.toString();
    }
}
