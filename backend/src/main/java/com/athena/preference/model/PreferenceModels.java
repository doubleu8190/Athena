package com.athena.preference.model;

import com.athena.preference.enums.MemoryCategory;
import com.athena.preference.enums.MemoryScope;
import com.athena.preference.enums.UserMemorySource;
import com.athena.web.DomainException;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.util.List;
import org.springframework.http.HttpStatus;

/**
 * 个人工作偏好与显式记忆 HTTP DTO 与领域校验工具。
 */
public final class PreferenceModels {

    public static final int MAX_CUSTOM_INSTRUCTIONS_LENGTH = 4000;
    public static final int MIN_USER_MEMORY_CONTENT_LENGTH = 1;
    public static final int MAX_USER_MEMORY_CONTENT_LENGTH = 500;
    public static final int MAX_USER_MEMORIES_PER_USER = 500;
    public static final int MAX_PINNED_MEMORIES_PER_SCOPE = 20;

    private PreferenceModels() {
    }

    public record UpdateUserWorkProfileRequest(
            @NotNull String customInstructions,
            @NotNull Boolean memoryEnabled) {
    }

    public record UserWorkProfileResponse(
            String customInstructions,
            boolean memoryEnabled,
            Instant updatedAt) {
    }

    public record CreateUserMemoryRequest(
            @NotNull String content,
            MemoryScope scope,
            String projectId,
            MemoryCategory category,
            Boolean pinned) {

        public CreateUserMemoryRequest(String content) {
            this(content, null, null, null, null);
        }
    }

    public record UpdateUserMemoryRequest(
            String content,
            MemoryCategory category,
            Boolean pinned) {

        public UpdateUserMemoryRequest(String content) {
            this(content, null, null);
        }
    }

    public record UserMemoryResponse(
            String id,
            String content,
            MemoryScope scope,
            String projectId,
            String projectName,
            MemoryCategory category,
            boolean pinned,
            UserMemorySource source,
            String sourceSessionId,
            Instant createdAt,
            Instant updatedAt) {

        public UserMemoryResponse(
                String id,
                String content,
                UserMemorySource source,
                Instant createdAt,
                Instant updatedAt) {
            this(id, content, MemoryScope.PERSONAL, null, null, MemoryCategory.PREFERENCE, true, source, null,
                    createdAt, updatedAt);
        }
    }

    public record UserMemoryListResponse(
            List<UserMemoryResponse> items,
            int total,
            int limit,
            int page,
            int pageSize,
            int pinnedCount,
            int pinnedLimit) {

        public UserMemoryListResponse(List<UserMemoryResponse> items, int total, int limit) {
            this(items, total, limit, 1, Math.max(1, items != null ? items.size() : 20), 0,
                    MAX_PINNED_MEMORIES_PER_SCOPE);
        }
    }

    public record PreferenceContext(
            String customInstructions,
            boolean memoryEnabled,
            List<UserMemoryResponse> memories) {
    }

    /**
     * 检查字符串是否包含除换行、回车与制表符以外的 Unicode Cc 控制字符。
     */
    public static boolean hasForbiddenControlChar(String value) {
        for (int i = 0; i < value.length();) {
            int cp = value.codePointAt(i);
            if (Character.getType(cp) == Character.CONTROL
                    && cp != '\n'
                    && cp != '\r'
                    && cp != '\t') {
                return true;
            }
            i += Character.charCount(cp);
        }
        return false;
    }

    public static String validateCustomInstructions(String value) {
        if (value == null || hasForbiddenControlChar(value)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "custom_instructions_invalid");
        }
        String normalized = value.strip();
        if (normalized.length() > MAX_CUSTOM_INSTRUCTIONS_LENGTH) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "custom_instructions_invalid");
        }
        return normalized;
    }

    public static String validateUserMemoryContent(String value) {
        if (value == null || hasForbiddenControlChar(value)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "user_memory_content_invalid");
        }
        String normalized = value.strip();
        if (normalized.length() < MIN_USER_MEMORY_CONTENT_LENGTH
                || normalized.length() > MAX_USER_MEMORY_CONTENT_LENGTH) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "user_memory_content_invalid");
        }
        return normalized;
    }
}
