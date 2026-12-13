package com.athena.access.service;

import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.model.AccessModels.UserAccessSnapshot;
import com.athena.access.model.AccessModels.VisibilityGrant;
import com.athena.security.enums.UserRole;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import com.athena.access.enums.GrantTargetType;
import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;

/**
 * 统一三层权限引擎纯领域判定规则（无 I/O 与框架依赖）。
 */
public final class AccessPolicyEvaluator {

    private AccessPolicyEvaluator() {
    }

    /**
     * 从规范物化路径 /&lt;root_id&gt;/.../&lt;self_id&gt;/ 解析去重后的全部部门 ID。
     */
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

    /**
     * 判定指定用户实时快照是否对目标资源拥有读权限。
     *
     * <p>
     * 权限边界：
     * 1. 停用或不存在用户一律拒绝；
     * 2. personal 仅 owner 本人可读，超级管理员亦不可越权查看他人私有资产；
     * 3. company 对全体活跃登录用户开放；
     * 4. department 按 super_admin、管辖该归属部门的 dept_admin、或命中有效 grants 放行。
     */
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

    /**
     * 判定指定用户是否拥有目标资源的创建/写/管理权限。
     */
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
        if (visibilityScope == VisibilityScope.COMPANY) {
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
}
