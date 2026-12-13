package com.athena.org.model;

import com.athena.security.enums.AuthProvider;
import com.athena.org.enums.DepartmentStatus;
import com.athena.security.enums.UserStatus;
import com.athena.security.enums.UserRole;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;

/**
 * 组织架构、部门分权管理与飞书同步模型与 DTO 集合。
 */
public final class OrgModels {

        private OrgModels() {
        }

        public record DepartmentResponse(
                        String id,
                        String externalId,
                        String parentId,
                        String name,
                        String path,
                        int sortOrder,
                        DepartmentStatus status,
                        long userCount,
                        Instant lastSyncedAt,
                        Instant createdAt,
                        Instant updatedAt) {
        }

        public record DepartmentListResponse(List<DepartmentResponse> items) {
        }

        public record UserDepartmentItem(
                        String id,
                        String name,
                        String path,
                        boolean primaryDepartment) {
        }

        public record UserOrgMembership(
                        List<UserDepartmentItem> departments,
                        List<String> managedDepartmentIds) {
        }

        public record DeptAdminScopeResponse(
                        String departmentId,
                        String departmentName,
                        String departmentPath,
                        boolean includeSubdepartments) {
        }

        public record OrgUserResponse(
                        String id,
                        String email,
                        String displayName,
                        UserRole role,
                        UserStatus status,
                        AuthProvider authProvider,
                        String employeeNo,
                        String jobTitle,
                        String avatarUrl,
                        Instant lastSyncedAt,
                        Instant createdAt,
                        Instant updatedAt,
                        List<UserDepartmentItem> departments,
                        List<DeptAdminScopeResponse> managedDepartments,
                        List<String> managedDepartmentIds) {
        }

        public record OrgUserListResponse(
                        List<OrgUserResponse> items,
                        long total,
                        int page,
                        int pageSize) {
        }

        public record ManagedDepartmentInput(
                        @NotBlank @Size(min = 1, max = 64) String departmentId,
                        boolean includeSubdepartments) {
        }

        public record UpdateUserRoleRequest(
                        @NotNull UserRole role,
                        @Valid List<ManagedDepartmentInput> managedDepartments) {
        }

        public record UpdateUserStatusRequest(@NotNull UserStatus status) {
        }

        public record FeishuSyncResponse(
                        int departmentsUpserted,
                        int departmentsArchived,
                        int usersUpserted,
                        int usersDisabled,
                        int sessionsRevoked,
                        Instant syncedAt) {
        }

        public record FeishuUserIdentity(
                        String unionId,
                        String openId,
                        String name,
                        String email,
                        String avatarUrl,
                        String employeeNo,
                        String jobTitle) {
        }

        public record RemoteDepartment(
                        String externalId,
                        String parentExternalId,
                        String name,
                        int orderIndex,
                        boolean isDeleted) {
        }

        public record RemoteEmployee(
                        String unionId,
                        String openId,
                        String name,
                        String email,
                        String employeeNo,
                        String avatarUrl,
                        String jobTitle,
                        List<String> departmentExternalIds,
                        boolean isActive) {
        }
}
