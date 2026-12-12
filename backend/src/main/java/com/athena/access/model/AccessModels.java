package com.athena.access.model;

import com.athena.access.enums.GrantTargetType;
import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.security.enums.UserRole;
import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * 统一三层权限引擎核心模型集合。
 */
public final class AccessModels {

    private AccessModels() {}

    /**
     * 创建或更新资源可见性授权时的单条输入。
     */
    public record VisibilityGrantInput(
            GrantTargetType targetType,
            String targetId,
            boolean includeSubdepartments) {}

    /**
     * 已持久化的单条资源可见性授权记录。
     */
    public record VisibilityGrant(
            String id,
            ResourceType resourceType,
            String resourceId,
            GrantTargetType targetType,
            String targetId,
            boolean includeSubdepartments,
            Instant createdAt) {}

    /**
     * 权限判定所需的最小资源归属投影。
     */
    public record ResourceAccessTarget(
            ResourceType resourceType,
            String resourceId,
            VisibilityScope visibilityScope,
            String ownerId,
            String ownerDepartmentId) {}

    /**
     * 实时从数据库加载的用户角色、状态、部门祖先链及部门管理员管辖子树快照。
     */
    public record UserAccessSnapshot(
            String userId,
            UserRole role,
            boolean isActive,
            Set<String> directDepartmentIds,
            Set<String> ancestorDepartmentIds,
            Set<String> managedDepartmentIds,
            Set<String> subtreeManagedDepartmentIds) {}

    /**
     * resolveAndValidateVisibility 的校验结果；grants 为 null 表示更新操作保持原有授权不变。
     */
    public record ResolvedVisibilityConfig(
            VisibilityScope visibilityScope,
            String ownerDepartmentId,
            List<VisibilityGrantInput> grants) {}
}
