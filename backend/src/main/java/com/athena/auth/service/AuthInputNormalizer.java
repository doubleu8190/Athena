package com.athena.auth.service;

import com.athena.common.Ids;
import com.athena.org.entity.UserEntity;
import com.athena.org.model.OrgModels.FeishuUserIdentity;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.security.model.AuthUser;
import com.athena.web.DomainException;
import java.time.Instant;
import java.util.Locale;
import java.util.function.Predicate;
import org.springframework.http.HttpStatus;

/**
 * 认证输入参数校验、归一化与用户实体投影工具。
 */
final class AuthInputNormalizer {

    static final int MIN_PASSWORD_LENGTH = 12;
    static final int MAX_PASSWORD_LENGTH = 128;
    static final int MAX_EMAIL_LENGTH = 320;
    static final int MAX_DISPLAY_NAME_LENGTH = 80;

    private AuthInputNormalizer() {
    }

    static AuthUser toAuthUser(UserEntity user) {
        return new AuthUser(
                user.getId(),
                user.getEmail(),
                user.getDisplayName(),
                user.getStatus(),
                user.getRole(),
                user.getAuthProvider(),
                user.getAvatarUrl(),
                user.getJobTitle(),
                user.getCreatedAt(),
                user.getUpdatedAt());
    }

    static String normalizeEmail(String email) {
        if (email == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_email");
        }
        String candidate = email.strip().toLowerCase(Locale.ROOT);
        if (candidate.isEmpty() || candidate.length() > MAX_EMAIL_LENGTH || !candidate.contains("@")) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_email");
        }
        return candidate;
    }

    static String normalizeOptionalEmail(String email) {
        if (email == null) {
            return null;
        }
        String candidate = email.strip().toLowerCase(Locale.ROOT);
        if (candidate.isEmpty() || candidate.length() > MAX_EMAIL_LENGTH || !candidate.contains("@")) {
            return null;
        }
        return candidate;
    }

    static String normalizeEmailKeyForLimit(String email) {
        if (email == null) {
            return "empty";
        }
        String candidate = email.strip().toLowerCase(Locale.ROOT);
        if (candidate.isEmpty()) {
            return "empty";
        }
        return candidate.length() > MAX_EMAIL_LENGTH
                ? candidate.substring(0, MAX_EMAIL_LENGTH)
                : candidate;
    }

    static void validatePassword(String password) {
        if (password == null
                || password.length() < MIN_PASSWORD_LENGTH
                || password.length() > MAX_PASSWORD_LENGTH) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "password_invalid");
        }
    }

    static String normalizeDisplayName(String displayName) {
        if (displayName == null) {
            return null;
        }
        String normalized = displayName.strip();
        if (normalized.isEmpty()) {
            return null;
        }
        if (normalized.length() > MAX_DISPLAY_NAME_LENGTH) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "display_name_invalid");
        }
        for (int i = 0; i < normalized.length();) {
            int cp = normalized.codePointAt(i);
            if (Character.getType(cp) == Character.CONTROL) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "display_name_invalid");
            }
            i += Character.charCount(cp);
        }
        return normalized;
    }

    static String normalizeOptionalDisplayName(String displayName) {
        if (displayName == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < displayName.length();) {
            int cp = displayName.codePointAt(i);
            if (Character.getType(cp) != Character.CONTROL) {
                sb.appendCodePoint(cp);
            }
            i += Character.charCount(cp);
        }
        String sanitized = sb.toString().strip();
        if (sanitized.isEmpty()) {
            return null;
        }
        return sanitized.length() > MAX_DISPLAY_NAME_LENGTH
                ? sanitized.substring(0, MAX_DISPLAY_NAME_LENGTH)
                : sanitized;
    }

    static String normalizeClientKey(String clientKey) {
        if (clientKey == null || clientKey.isBlank()) {
            return "unknown";
        }
        String trimmed = clientKey.trim();
        return trimmed.length() > 128 ? trimmed.substring(0, 128) : trimmed;
    }

    static void applyFeishuProfileUpdates(
            UserEntity existing,
            FeishuUserIdentity identity,
            Predicate<String> emailAvailable,
            Instant now) {
        if (identity.unionId() != null) {
            existing.setExternalUnionId(identity.unionId());
        }
        if (identity.openId() != null) {
            existing.setExternalOpenId(identity.openId());
        }
        String safeName = normalizeOptionalDisplayName(identity.name());
        if (safeName != null) {
            existing.setDisplayName(safeName);
        }
        String safeEmail = normalizeOptionalEmail(identity.email());
        if (safeEmail != null && emailAvailable.test(safeEmail)) {
            existing.setEmail(safeEmail);
        }
        if (identity.avatarUrl() != null) {
            existing.setAvatarUrl(identity.avatarUrl());
        }
        if (identity.employeeNo() != null) {
            existing.setEmployeeNo(identity.employeeNo());
        }
        if (identity.jobTitle() != null) {
            existing.setJobTitle(identity.jobTitle());
        }
        existing.setLastSyncedAt(now);
        existing.setUpdatedAt(now);
    }

    static UserEntity buildNewFeishuUser(
            FeishuUserIdentity identity, Predicate<String> emailAvailable, Instant now) {
        String safeEmail = normalizeOptionalEmail(identity.email());
        if (safeEmail != null && !emailAvailable.test(safeEmail)) {
            safeEmail = null;
        }
        UserEntity created = new UserEntity();
        created.setId(Ids.newId("usr"));
        created.setEmail(safeEmail);
        created.setDisplayName(normalizeOptionalDisplayName(identity.name()));
        created.setStatus(UserStatus.ACTIVE);
        created.setRole(UserRole.MEMBER);
        created.setAuthProvider(AuthProvider.FEISHU);
        created.setExternalUnionId(identity.unionId());
        created.setExternalOpenId(identity.openId());
        created.setEmployeeNo(identity.employeeNo());
        created.setAvatarUrl(identity.avatarUrl());
        created.setJobTitle(identity.jobTitle());
        created.setLastSyncedAt(now);
        created.setCreatedAt(now);
        created.setUpdatedAt(now);
        return created;
    }
}
