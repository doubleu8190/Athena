package com.athena.config.properties;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "athena.llm")
public record LlmProperties(
        @DefaultValue("48000") long defaultTriggerTokens,
        @DefaultValue("0.75") double defaultTriggerRatio,
        @DefaultValue("0.55") double defaultTargetRatio,
        @DefaultValue("0.25") double defaultRecentRatio,
        @DefaultValue("20000") long defaultRecentTokenCap,
        @DefaultValue("0.08") double defaultSummaryRatio,
        @DefaultValue("4000") long defaultSummaryTokenCap,
        @DefaultValue("1000") long cancelPollIntervalMillis,
        @DefaultValue("16000") int compressionChunkMaxInputTokens,
        @DefaultValue("4") int episodeFoldBatchSize,
        @DefaultValue("16000") int maxToolResultContextChars,
        @DefaultValue("true") boolean piiMaskingEnabled,
        @DefaultValue("16") int maxConcurrentPerModel,
        @DefaultValue("4") int maxConcurrentBackground,
        @DefaultValue("15000") long rateLimitAcquireTimeoutMillis,
        @DefaultValue("0") int maxRpmPerModel,
        @DefaultValue("30000") long rateLimitLeaseMillis,
        @DefaultValue("10000") long rateLimitRenewIntervalMillis,
        @DefaultValue("false") boolean promptCacheKeyEnabled,
        @DefaultValue("false") boolean allowPrivateEndpoints,
        List<String> allowedPrivateHosts,
        List<String> toolClearingExcludeTools) {

    public static final long MIN_RATE_LIMIT_LEASE_MILLIS = 300L;
    public static final List<String> DEFAULT_TOOL_CLEARING_EXCLUDE_TOOLS = List.of(
            "builtin_memory_search",
            "memory_search",
            "builtin_memory_save",
            "memory_save",
            "builtin_memory_update",
            "memory_update",
            "builtin_session_history_search",
            "search_session_history",
            "builtin_tool_call_result_get",
            "get_tool_call_result");
    private static final Map<String, String> BUILTIN_TOOL_DUAL_NAMES = Map.ofEntries(
            Map.entry("builtin_memory_search", "memory_search"),
            Map.entry("memory_search", "builtin_memory_search"),
            Map.entry("builtin_memory_save", "memory_save"),
            Map.entry("memory_save", "builtin_memory_save"),
            Map.entry("builtin_memory_update", "memory_update"),
            Map.entry("memory_update", "builtin_memory_update"),
            Map.entry("builtin_memory_delete", "memory_delete"),
            Map.entry("memory_delete", "builtin_memory_delete"),
            Map.entry("builtin_session_history_search", "search_session_history"),
            Map.entry("search_session_history", "builtin_session_history_search"),
            Map.entry("builtin_tool_call_result_get", "get_tool_call_result"),
            Map.entry("get_tool_call_result", "builtin_tool_call_result_get"));

    public LlmProperties {
        defaultTriggerTokens = positiveOrDefault(defaultTriggerTokens, 48_000L);
        defaultTriggerRatio = normalizeRatio(defaultTriggerRatio, 0.75);
        defaultTargetRatio = normalizeRatio(defaultTargetRatio, 0.55);
        defaultRecentRatio = normalizeRatio(defaultRecentRatio, 0.25);
        defaultRecentTokenCap = positiveOrDefault(defaultRecentTokenCap, 20_000L);
        defaultSummaryRatio = normalizeRatio(defaultSummaryRatio, 0.08);
        defaultSummaryTokenCap = positiveOrDefault(defaultSummaryTokenCap, 4_000L);
        cancelPollIntervalMillis = atLeastOrDefault(cancelPollIntervalMillis, 20L, 1_000L);
        compressionChunkMaxInputTokens = positiveOrDefault(compressionChunkMaxInputTokens, 16_000);
        episodeFoldBatchSize = atLeastOrDefault(episodeFoldBatchSize, 2, 4);
        maxToolResultContextChars = atLeastOrDefault(maxToolResultContextChars, 500, 16_000);
        maxConcurrentPerModel = positiveOrDefault(maxConcurrentPerModel, 16);
        maxConcurrentBackground = positiveOrDefault(maxConcurrentBackground, 4);
        rateLimitAcquireTimeoutMillis = positiveOrDefault(rateLimitAcquireTimeoutMillis, 15_000L);
        maxRpmPerModel = Math.max(0, maxRpmPerModel);
        rateLimitLeaseMillis = normalizeRateLimitLeaseMillis(rateLimitLeaseMillis);
        rateLimitRenewIntervalMillis =
                normalizeRateLimitRenewIntervalMillis(rateLimitRenewIntervalMillis, rateLimitLeaseMillis);
        allowedPrivateHosts = normalizeHosts(allowedPrivateHosts);
        toolClearingExcludeTools = normalizeToolClearingExcludeTools(toolClearingExcludeTools);
    }

    private static List<String> normalizeHosts(List<String> rawHosts) {
        if (rawHosts == null || rawHosts.isEmpty()) {
            return List.of();
        }
        return rawHosts.stream()
                .filter(host -> host != null && !host.isBlank())
                .map(host -> host.trim().toLowerCase(Locale.ROOT))
                .distinct()
                .toList();
    }

    private static List<String> normalizeToolClearingExcludeTools(List<String> rawTools) {
        if (rawTools == null) {
            return DEFAULT_TOOL_CLEARING_EXCLUDE_TOOLS;
        }
        if (rawTools.isEmpty()) {
            return List.of();
        }
        return rawTools.stream()
                .filter(tool -> tool != null && !tool.isBlank())
                .map(tool -> tool.trim().toLowerCase(Locale.ROOT))
                .distinct()
                .toList();
    }

    private static long positiveOrDefault(long value, long fallback) {
        return value > 0L ? value : fallback;
    }

    private static int positiveOrDefault(int value, int fallback) {
        return value > 0 ? value : fallback;
    }

    private static long atLeastOrDefault(long value, long minInclusive, long fallback) {
        return value >= minInclusive ? value : fallback;
    }

    private static int atLeastOrDefault(int value, int minInclusive, int fallback) {
        return value >= minInclusive ? value : fallback;
    }

    private static long normalizeRateLimitLeaseMillis(long leaseMillis) {
        if (leaseMillis <= 0L) {
            return 30_000L;
        }
        return Math.max(MIN_RATE_LIMIT_LEASE_MILLIS, leaseMillis);
    }

    private static long normalizeRateLimitRenewIntervalMillis(long renewMillis, long leaseMillis) {
        long normalized = renewMillis > 0L ? renewMillis : 10_000L;
        return normalized >= leaseMillis / 2 ? Math.max(50L, leaseMillis / 3) : normalized;
    }

    private static double normalizeRatio(double value, double fallback) {
        return Double.isFinite(value) && value > 0.0 && value < 1.0 ? value : fallback;
    }

    public Duration resolveCancelPollInterval() {
        return Duration.ofMillis(Math.max(20L, cancelPollIntervalMillis));
    }

    /** 返回展开双名（工具 ID 与函数名）后的 Tool Clearing 排除集合（小写）。 */
    public Set<String> expandedToolClearingExcludeTools() {
        if (toolClearingExcludeTools == null || toolClearingExcludeTools.isEmpty()) {
            return Set.of();
        }
        Set<String> expanded = new HashSet<>();
        for (String tool : toolClearingExcludeTools) {
            if (tool == null || tool.isBlank()) {
                continue;
            }
            String normalized = tool.trim().toLowerCase(Locale.ROOT);
            expanded.add(normalized);
            String dual = BUILTIN_TOOL_DUAL_NAMES.get(normalized);
            if (dual != null) {
                expanded.add(dual);
            }
        }
        return Set.copyOf(expanded);
    }

    public static LlmProperties defaults() {
        return new LlmProperties(
                48_000L, 0.75, 0.55, 0.25, 20_000L, 0.08, 4_000L, 1_000L, 16_000, 4, 16_000, true,
                16, 4, 15_000L, 0, 30_000L, 10_000L, false, false, List.of(),
                DEFAULT_TOOL_CLEARING_EXCLUDE_TOOLS);
    }
}
