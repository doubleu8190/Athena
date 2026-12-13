package com.athena.security.model;

import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserStatus;
import com.athena.security.enums.UserRole;
import java.time.Instant;

/**
 * 已认证用户视图（供安全过滤器和业务服务消费）。
 */
public record AuthUser(
                String id,
                String email,
                String displayName,
                UserStatus status,
                UserRole role,
                AuthProvider authProvider,
                String avatarUrl,
                String jobTitle,
                Instant createdAt,
                Instant updatedAt) {
}
