package com.athena.security.model;

import java.time.Instant;

/**
 * 已认证用户视图（供安全过滤器和业务服务消费）。
 */
public record AuthUser(
        String id,
        String email,
        String displayName,
        String status,
        UserRole role,
        String authProvider,
        String avatarUrl,
        String jobTitle,
        Instant createdAt,
        Instant updatedAt) {}
