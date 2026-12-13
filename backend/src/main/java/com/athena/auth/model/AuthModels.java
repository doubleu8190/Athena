package com.athena.auth.model;

import com.athena.common.Hashes;
import com.athena.security.enums.AuthProvider;
import com.athena.security.model.AuthUser;
import com.athena.security.enums.UserRole;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;

/**
 * 认证模块 HTTP DTO、内部凭证结果与 Token 摘要工具集合。
 */
public final class AuthModels {

        private AuthModels() {
        }

        public record AuthProvidersResponse(
                        boolean feishuEnabled,
                        boolean localLoginEnabled,
                        boolean mockEnabled) {
        }

        public record LoginRequest(
                        @NotNull String email,
                        @NotNull String password,
                        boolean rememberMe) {
        }

        public record ChangePasswordRequest(
                        @NotNull String currentPassword,
                        @NotNull String newPassword) {
        }

        public record UpdateCurrentUserRequest(String displayName) {
        }

        public record MockLoginRequest(@NotNull @Size(min = 1, max = 128) String userId) {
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

        public record UserResponse(
                        String id,
                        String email,
                        String displayName,
                        Instant createdAt,
                        UserRole role,
                        AuthProvider authProvider,
                        String employeeNo,
                        String jobTitle,
                        String avatarUrl,
                        List<UserDepartmentItem> departments,
                        List<String> managedDepartmentIds) {
        }

        public record MockUserResponse(
                        String id,
                        String displayName,
                        String email,
                        UserRole role,
                        String employeeNo,
                        String jobTitle,
                        String avatarUrl,
                        List<UserDepartmentItem> departments,
                        List<String> managedDepartmentIds) {
        }

        public record MockUserListResponse(List<MockUserResponse> items) {
        }

        public record IssuedAuthResult(
                        AuthUser user,
                        String token,
                        Instant expiresAt,
                        int maxAgeSeconds) {
        }

        /**
         * 对高熵原始 Session Token 计算 SHA-256 小写十六进制摘要。
         */
        public static String sha256Hex(String token) {
                if (token == null) {
                        throw new IllegalArgumentException("token_null");
                }
                return Hashes.sha256Hex(token);
        }
}
