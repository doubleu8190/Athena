package com.athena.memory.model;

import com.athena.memory.enums.SaveMemoryStatus;
import com.athena.preference.model.PreferenceModels.UserMemoryResponse;
import java.util.List;

/**
 * 记忆系统领域模型与预算常量。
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

    public record SaveMemoryOutcome(SaveMemoryStatus status, UserMemoryResponse memory) {}

    public record SearchMemoriesOutcome(
            List<UserMemoryResponse> items, boolean degraded, String fallbackReason) {}
}
