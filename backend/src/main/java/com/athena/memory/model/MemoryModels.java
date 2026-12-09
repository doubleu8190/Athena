package com.athena.memory.model;

import com.athena.preference.model.PreferenceModels.UserMemoryResponse;
import com.athena.web.DomainException;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.List;
import java.util.Locale;
import org.springframework.http.HttpStatus;

/**
 * 记忆系统领域模型、作用域/分类枚举与预算常量。
 */
public final class MemoryModels {

    public static final int MAX_MEMORIES_PER_USER = 500;
    public static final int MAX_PINNED_PER_SCOPE = 20;
    public static final int MAX_CONTENT_LENGTH = 500;

    public static final int PINNED_TOKEN_BUDGET = 600;
    public static final int AUTO_RECALL_TOKEN_BUDGET = 1200;
    public static final int AUTO_RECALL_MAX_ITEMS = 6;
    public static final long AUTO_RECALL_TIMEOUT_MS = 1500L;

    public static final int DEFAULT_TOOL_SEARCH_LIMIT = 8;
    public static final int MAX_TOOL_SEARCH_LIMIT = 20;
    public static final long TOOL_SEARCH_TIMEOUT_MS = 4000L;

    public static final int DEFAULT_PAGE_SIZE = 20;
    public static final int MAX_PAGE_SIZE = 100;

    private MemoryModels() {}

    public enum MemoryScope {
        PERSONAL("personal", "个人"),
        PROJECT("project", "项目");

        private final String value;
        private final String label;

        MemoryScope(String value, String label) {
            this.value = value;
            this.label = label;
        }

        @JsonValue
        public String value() {
            return value;
        }

        public String label() {
            return label;
        }

        public static MemoryScope fromValue(String raw) {
            if (raw == null || raw.isBlank()) {
                return PERSONAL;
            }
            String normalized = raw.trim().toLowerCase(Locale.ROOT);
            for (MemoryScope scope : values()) {
                if (scope.value.equals(normalized)) {
                    return scope;
                }
            }
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "memory_scope_invalid");
        }
    }

    public enum MemoryCategory {
        PREFERENCE("preference", "偏好"),
        FACT("fact", "事实"),
        DECISION("decision", "决策"),
        EXPERIENCE("experience", "经历");

        private final String value;
        private final String label;

        MemoryCategory(String value, String label) {
            this.value = value;
            this.label = label;
        }

        @JsonValue
        public String value() {
            return value;
        }

        public String label() {
            return label;
        }

        public static MemoryCategory fromValue(String raw) {
            if (raw == null || raw.isBlank()) {
                return FACT;
            }
            String normalized = raw.trim().toLowerCase(Locale.ROOT);
            for (MemoryCategory cat : values()) {
                if (cat.value.equals(normalized)) {
                    return cat;
                }
            }
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "memory_category_invalid");
        }
    }

    public enum SaveMemoryStatus {
        CREATED("created"),
        UNCHANGED("unchanged");

        private final String value;

        SaveMemoryStatus(String value) {
            this.value = value;
        }

        @JsonValue
        public String value() {
            return value;
        }
    }

    public record SaveMemoryOutcome(SaveMemoryStatus status, UserMemoryResponse memory) {}

    public record SearchMemoriesOutcome(
            List<UserMemoryResponse> items, boolean degraded, String fallbackReason) {}
}
