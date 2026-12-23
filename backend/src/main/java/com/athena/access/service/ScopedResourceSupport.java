package com.athena.access.service;

import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.access.model.AccessModels.ResolvedVisibilityConfig;
import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.model.AccessModels.VisibilityGrant;
import com.athena.access.model.AccessModels.VisibilityGrantInput;
import com.athena.access.model.AccessModels.VisibilityGrantRequestDto;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.springframework.http.HttpStatus;

/**
 * 通用作用域资源权限治理骨架：统一管理员门禁、可见性过滤、授权转换、更新解析与授权同步。
 */
public final class ScopedResourceSupport {

    private ScopedResourceSupport() {
    }

    public static void requireAdminOrDeptAdmin(AuthContext actor) {
        if (actor == null || actor.user() == null) {
            throw new DomainException(HttpStatus.FORBIDDEN, "admin_required");
        }
        UserRole role = actor.user().role();
        if (role != UserRole.SUPER_ADMIN && role != UserRole.DEPT_ADMIN) {
            throw new DomainException(HttpStatus.FORBIDDEN, "admin_required");
        }
    }

    public static List<VisibilityGrantInput> toDomainGrants(List<VisibilityGrantRequestDto> dtos) {
        if (dtos == null) {
            return null;
        }
        return dtos.stream().map(VisibilityGrantRequestDto::toDomain).toList();
    }

    public static <T> List<T> filterReadable(
            AccessPolicyService accessPolicyService,
            String userId,
            ResourceType type,
            List<T> candidates,
            Function<T, ResourceAccessTarget> toTarget,
            Function<T, String> idExtractor) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        List<ResourceAccessTarget> targets = candidates.stream().map(toTarget).toList();
        List<ResourceAccessTarget> allowed =
                accessPolicyService.filterReadableTargets(userId, type, targets);
        if (allowed.isEmpty()) {
            return List.of();
        }
        Map<String, T> byId = new LinkedHashMap<>();
        for (T item : candidates) {
            byId.put(idExtractor.apply(item), item);
        }
        List<T> result = new ArrayList<>(allowed.size());
        for (ResourceAccessTarget t : allowed) {
            T item = byId.get(t.resourceId());
            if (item != null) {
                result.add(item);
            }
        }
        return result;
    }

    public static <T> List<T> filterManageable(
            AccessPolicyService accessPolicyService,
            String userId,
            List<T> candidates,
            Function<T, ResourceAccessTarget> toTarget) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        List<T> manageable = new ArrayList<>();
        for (T item : candidates) {
            if (accessPolicyService.canManageResource(userId, toTarget.apply(item))) {
                manageable.add(item);
            }
        }
        return manageable;
    }

    public static ResolvedVisibilityConfig resolveUpdatedVisibility(
            AccessPolicyService accessPolicyService,
            String userId,
            ResourceType resourceType,
            ResourceAccessTarget existingTarget,
            VisibilityScope targetScope,
            String targetDept,
            boolean grantsProvided,
            List<VisibilityGrantInput> grantInputs) {
        return accessPolicyService.resolveAndValidateVisibility(
                userId,
                resourceType,
                targetScope,
                targetDept,
                grantsProvided ? grantInputs : null,
                false,
                existingTarget,
                !grantsProvided);
    }

    public static List<VisibilityGrant> syncResourceGrants(
            AccessPolicyService accessPolicyService,
            ResourceType resourceType,
            String resourceId,
            ResolvedVisibilityConfig resolved) {
        if (resolved.visibilityScope() != VisibilityScope.DEPARTMENT
                && resolved.visibilityScope() != VisibilityScope.RESTRICTED) {
            accessPolicyService.deleteResourceGrants(resourceType, resourceId);
            return List.of();
        }
        if (resolved.grants() != null) {
            return accessPolicyService.replaceResourceGrants(
                    resourceType, resourceId, resolved.grants());
        }
        return accessPolicyService.listGrants(resourceType, resourceId);
    }
}
