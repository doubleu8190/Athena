package com.athena.access.model;

import com.athena.access.enums.GrantTargetType;
import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.security.enums.UserRole;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * 统一三层权限引擎核心模型集合。
 */
public final class AccessModels {

        private AccessModels() {
        }

        /**
         * 创建或更新资源可见性授权时的单条输入。
         */
        public record VisibilityGrantInput(
                        GrantTargetType targetType,
                        String targetId,
                        boolean includeSubdepartments) {
        }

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
                        Instant createdAt,
                        String targetLabel,
                        String targetSublabel) {

                public VisibilityGrant(
                                String id,
                                ResourceType resourceType,
                                String resourceId,
                                GrantTargetType targetType,
                                String targetId,
                                boolean includeSubdepartments,
                                Instant createdAt) {
                        this(id, resourceType, resourceId, targetType, targetId, includeSubdepartments, createdAt, null, null);
                }
        }

        /**
         * HTTP 响应层的可见性授权条目 DTO。
         */
        public record VisibilityGrantDto(
                        String id,
                        GrantTargetType targetType,
                        String targetId,
                        boolean includeSubdepartments,
                        Instant createdAt,
                        String targetLabel,
                        String targetSublabel) {

                public static VisibilityGrantDto fromDomain(VisibilityGrant grant) {
                        return new VisibilityGrantDto(
                                        grant.id(),
                                        grant.targetType(),
                                        grant.targetId(),
                                        grant.includeSubdepartments(),
                                        grant.createdAt(),
                                        grant.targetLabel(),
                                        grant.targetSublabel());
                }
        }

        /**
         * HTTP 请求层的可见性授权条目 DTO。
         */
        public record VisibilityGrantRequestDto(
                        @NotNull GrantTargetType targetType,
                        @NotBlank String targetId,
                        Boolean includeSubdepartments) {

                public VisibilityGrantInput toDomain() {
                        return new VisibilityGrantInput(
                                        targetType, targetId, Boolean.TRUE.equals(includeSubdepartments));
                }
        }

        /**
         * 权限判定所需的最小资源归属投影。
         */
        public record ResourceAccessTarget(
                        ResourceType resourceType,
                        String resourceId,
                        VisibilityScope visibilityScope,
                        String ownerId,
                        String ownerDepartmentId) {
        }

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
                        Set<String> subtreeManagedDepartmentIds) {
        }

        /**
         * 可读资源 SQL 下推的判定输入，语义与 {@code AccessPolicyService.evaluateCanRead} 保持一致。
         */
        public record ReadableResourceCriteria(
                        String userId,
                        String role,
                        boolean superAdmin,
                        boolean deptAdmin,
                        Set<String> directDepartmentIds,
                        Set<String> ancestorDepartmentIds,
                        Set<String> managedDepartmentIds) {

                public static ReadableResourceCriteria fromSnapshot(UserAccessSnapshot snapshot) {
                        if (snapshot == null || !snapshot.isActive()) {
                                return null;
                        }
                        return new ReadableResourceCriteria(
                                        snapshot.userId(),
                                        snapshot.role().value(),
                                        snapshot.role() == UserRole.SUPER_ADMIN,
                                        snapshot.role() == UserRole.DEPT_ADMIN,
                                        snapshot.directDepartmentIds(),
                                        snapshot.ancestorDepartmentIds(),
                                        snapshot.managedDepartmentIds());
                }
        }

        /**
         * resolveAndValidateVisibility 的校验结果；grants 为 null 表示更新操作保持原有授权不变。
         */
        public record ResolvedVisibilityConfig(
                        VisibilityScope visibilityScope,
                        String ownerDepartmentId,
                        List<VisibilityGrantInput> grants) {
        }
}
