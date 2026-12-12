package com.athena.access.service;

import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.security.model.AuthContext;
import com.athena.security.enums.UserRole;
import com.athena.web.DomainException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;

/**
 * 通用作用域资源 CRUD 与权限校验骨架：统一管理员角色门禁、可见性校验、404 查找、乐观锁版本比对与基础字段校验。
 */
public final class ScopedResourceSupport {

    private ScopedResourceSupport() {}

    public static void requireAdminOrDeptAdmin(AuthContext actor) {
        if (actor == null || actor.user() == null) {
            throw new DomainException(HttpStatus.FORBIDDEN, "admin_required");
        }
        UserRole role = actor.user().role();
        if (role != UserRole.SUPER_ADMIN && role != UserRole.DEPT_ADMIN) {
            throw new DomainException(HttpStatus.FORBIDDEN, "admin_required");
        }
    }

    public static void requireSuperAdmin(AuthContext actor, String errorCode) {
        if (actor == null
                || actor.user() == null
                || actor.user().role() != UserRole.SUPER_ADMIN) {
            throw new DomainException(HttpStatus.FORBIDDEN, errorCode);
        }
    }

    public static <T> T requireFound(T entity, String notFoundCode) {
        if (entity == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, notFoundCode);
        }
        return entity;
    }

    public static <T> T requireFound(Supplier<T> loader, String notFoundCode) {
        return requireFound(loader.get(), notFoundCode);
    }

    public static void requireVersionMatch(
            Integer expectedVersion, Integer actualVersion, String conflictCode) {
        if (expectedVersion == null || !Objects.equals(expectedVersion, actualVersion)) {
            throw new DomainException(HttpStatus.CONFLICT, conflictCode);
        }
    }

    public static String requireNonBlank(String raw, String errorCode) {
        if (raw == null || raw.isBlank()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, errorCode);
        }
        return raw.trim();
    }

    public static String requireMaxLength(String raw, int maxLen, String errorCode) {
        String trimmed = requireNonBlank(raw, errorCode);
        if (trimmed.length() > maxLen) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, errorCode);
        }
        return trimmed;
    }

    public static ResourceAccessTarget accessTarget(
            ResourceType type,
            String id,
            VisibilityScope visibilityScope,
            String ownerUserId,
            String ownerDepartmentId) {
        return new ResourceAccessTarget(
                type,
                id,
                visibilityScope,
                ownerUserId,
                ownerDepartmentId);
    }

    public static ResourceAccessTarget accessTarget(
            ResourceType type,
            String id,
            String visibilityScope,
            String ownerUserId,
            String ownerDepartmentId) {
        return new ResourceAccessTarget(
                type,
                id,
                VisibilityScope.fromValue(visibilityScope),
                ownerUserId,
                ownerDepartmentId);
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
}
