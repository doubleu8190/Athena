package com.athena.common.policy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

public record CapabilityPolicy(
        int maxSupersteps,
        int maxFanOut,
        int maxTokens,
        Duration nodeTimeout,
        Set<String> allowedTargets,
        Set<String> allowedTools,
        Set<String> deniedTools,
        boolean allowApprovalTools,
        Set<String> allowedModels,
        String maxReasoningEffort,
        List<ApprovalOverrideRule> approvalOverrides,
        DataBoundary dataBoundary) {

    private static final ApprovalConditionEvaluator DEFAULT_CONDITION_EVALUATOR =
            java.util.ServiceLoader.load(ApprovalConditionEvaluator.class)
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException(
                            "No ApprovalConditionEvaluator implementation registered via ServiceLoader"));

    public record ApprovalOverrideRule(
            String toolPattern,
            Map<String, Object> argConditions,
            boolean requireApproval,
            Map<String, Object> routingPolicy,
            String conditionExpr,
            String sideEffectLevel) {

        public ApprovalOverrideRule {
            Objects.requireNonNull(toolPattern, "toolPattern");
            argConditions = argConditions == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(argConditions));
            routingPolicy = routingPolicy == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(routingPolicy));
            conditionExpr = conditionExpr == null || conditionExpr.isBlank() ? null : conditionExpr.trim();
            sideEffectLevel = sideEffectLevel == null || sideEffectLevel.isBlank()
                    ? null
                    : sideEffectLevel.trim().toLowerCase(Locale.ROOT);
        }

        public ApprovalOverrideRule(
                String toolPattern,
                Map<String, Object> argConditions,
                boolean requireApproval,
                Map<String, Object> routingPolicy) {
            this(toolPattern, argConditions, requireApproval, routingPolicy, null, null);
        }

        public boolean matches(ToolAccessQuery query, Map<String, Object> arguments) {
            return matches(query, arguments, DEFAULT_CONDITION_EVALUATOR);
        }

        public boolean matches(
                ToolAccessQuery query, Map<String, Object> arguments, ApprovalConditionEvaluator evaluator) {
            if (!matchesAnyPattern(Set.of(toolPattern), query)) {
                return false;
            }
            if (sideEffectLevel != null && !matchesSideEffectClass(sideEffectLevel, query.sideEffectLevel())) {
                return false;
            }
            Map<String, Object> args = arguments == null ? Map.of() : arguments;
            if (!argConditions.isEmpty()) {
                for (Map.Entry<String, Object> entry : argConditions.entrySet()) {
                    if (!Objects.equals(entry.getValue(), args.get(entry.getKey()))) {
                        return false;
                    }
                }
            }
            if (conditionExpr != null) {
                Map<String, Object> state = new LinkedHashMap<>();
                state.put("args", args);
                state.put("tool_id", query.toolId() == null ? "" : query.toolId());
                state.put("function_name", query.functionName() == null ? "" : query.functionName());
                state.put("side_effect", query.sideEffectLevel() == null ? "" : query.sideEffectLevel());
                return evaluator.evaluate(conditionExpr, state, args);
            }
            return true;
        }
    }

    public record DataBoundary(
            Set<String> allowedKnowledgeBaseIds,
            Set<String> allowedStoreNamespacePrefixes) {

        private static final DataBoundary UNRESTRICTED = new DataBoundary(null, null);

        public DataBoundary {
            allowedKnowledgeBaseIds = copyOrNull(allowedKnowledgeBaseIds);
            allowedStoreNamespacePrefixes = copyOrNull(allowedStoreNamespacePrefixes);
        }

        public static DataBoundary unrestricted() {
            return UNRESTRICTED;
        }

        public DataBoundary intersect(DataBoundary other) {
            if (other == null) {
                return this;
            }
            return new DataBoundary(
                    intersectExactSets(this.allowedKnowledgeBaseIds, other.allowedKnowledgeBaseIds),
                    intersectNamespacePrefixes(
                            this.allowedStoreNamespacePrefixes,
                            other.allowedStoreNamespacePrefixes));
        }

        public boolean allowsKnowledgeBase(String kbId) {
            if (allowedKnowledgeBaseIds == null) {
                return true;
            }
            return kbId != null && allowedKnowledgeBaseIds.contains(kbId);
        }

        public boolean allowsStoreNamespace(List<String> namespace) {
            if (allowedStoreNamespacePrefixes == null) {
                return true;
            }
            if (allowedStoreNamespacePrefixes.isEmpty() || namespace == null || namespace.isEmpty()) {
                return false;
            }
            String path = String.join("/", namespace);
            for (String prefix : allowedStoreNamespacePrefixes) {
                if (prefixMatches(prefix, path)) {
                    return true;
                }
            }
            return false;
        }
    }

    public record ToolAccessQuery(
            String toolId,
            String functionName,
            String serverId,
            Set<String> tags,
            boolean requiresApproval,
            boolean approvalWorkflowAccess,
            String sideEffectLevel) {

        public ToolAccessQuery {
            tags = tags == null ? Set.of() : Set.copyOf(tags);
            sideEffectLevel = sideEffectLevel == null || sideEffectLevel.isBlank()
                    ? null
                    : sideEffectLevel.trim().toLowerCase(Locale.ROOT);
        }

        public ToolAccessQuery(
                String toolId,
                String functionName,
                String serverId,
                Set<String> tags,
                boolean requiresApproval,
                boolean approvalWorkflowAccess) {
            this(toolId, functionName, serverId, tags, requiresApproval, approvalWorkflowAccess, null);
        }

        public static ToolAccessQuery of(
                String toolId,
                String functionName,
                boolean requiresApproval,
                boolean approvalWorkflowAccess) {
            return new ToolAccessQuery(
                    toolId, functionName, null, Set.of(), requiresApproval, approvalWorkflowAccess, null);
        }
    }

    public static final Set<String> MAIN_AGENT_BASE_TOOLS = Set.of(
            "builtin_dispatch_subagents",
            "dispatch_subagents",
            "builtin_request_user_input",
            "request_user_input",
            "builtin_memory_search",
            "memory_search",
            "builtin_memory_save",
            "memory_save",
            "builtin_memory_update",
            "memory_update",
            "builtin_memory_delete",
            "memory_delete",
            "builtin_session_file_list",
            "list_session_files",
            "builtin_session_file_read",
            "read_session_file",
            "builtin_session_history_search",
            "search_session_history",
            "builtin_tool_call_result_get",
            "get_tool_call_result");

    public CapabilityPolicy {
        if (maxSupersteps < 1) {
            throw new IllegalArgumentException("maxSupersteps must be >= 1");
        }
        if (maxFanOut < 1) {
            throw new IllegalArgumentException("maxFanOut must be >= 1");
        }
        if (nodeTimeout == null || nodeTimeout.isNegative() || nodeTimeout.isZero()) {
            throw new IllegalArgumentException("nodeTimeout must be positive");
        }
        allowedTargets = allowedTargets == null ? Set.of() : Set.copyOf(allowedTargets);
        allowedTools = copyOrNull(allowedTools);
        deniedTools = deniedTools == null ? Set.of() : Set.copyOf(deniedTools);
        allowedModels = copyOrNull(allowedModels);
        maxReasoningEffort = normalizeEffort(maxReasoningEffort);
        approvalOverrides = approvalOverrides == null ? List.of() : List.copyOf(approvalOverrides);
        dataBoundary = dataBoundary == null ? DataBoundary.unrestricted() : dataBoundary;
    }

    public CapabilityPolicy(
            int maxSupersteps, int maxFanOut, Duration nodeTimeout, Set<String> allowedTargets) {
        this(
                maxSupersteps,
                maxFanOut,
                0,
                nodeTimeout,
                allowedTargets,
                null,
                Set.of(),
                true,
                null,
                null,
                List.of(),
                DataBoundary.unrestricted());
    }

    public static CapabilityPolicy defaults() {
        return new CapabilityPolicy(64, 32, Duration.ofMinutes(2), Set.of());
    }

    public static CapabilityPolicy mainAgentDefault() {
        return builder()
                .allowedTools(MAIN_AGENT_BASE_TOOLS)
                .deniedTools(Set.of())
                .allowApprovalTools(true)
                .build();
    }

    public static CapabilityPolicy subagentRestricted(
            Set<String> allowedToolIds,
            Set<String> defaultToolIds,
            Set<String> forbiddenToolIds) {
        Set<String> merged = new LinkedHashSet<>();
        if (allowedToolIds != null) {
            merged.addAll(allowedToolIds);
        }
        if (defaultToolIds != null) {
            merged.addAll(defaultToolIds);
        }
        return builder()
                .allowedTools(merged)
                .deniedTools(forbiddenToolIds == null ? Set.of() : forbiddenToolIds)
                .allowApprovalTools(false)
                .build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public CapabilityPolicy intersect(CapabilityPolicy other) {
        if (other == null) {
            return this;
        }
        int effectiveMaxTokens = intersectPositiveLimit(this.maxTokens, other.maxTokens);
        Duration effectiveTimeout = this.nodeTimeout.compareTo(other.nodeTimeout) <= 0
                ? this.nodeTimeout
                : other.nodeTimeout;
        Set<String> effectiveTargets = intersectAllowedTargets(this.allowedTargets, other.allowedTargets);
        Set<String> effectiveDenied = unionSets(this.deniedTools, other.deniedTools);
        Set<String> effectiveAllowed = intersectToolPatterns(this.allowedTools, other.allowedTools);
        Set<String> effectiveModels = intersectExactSets(this.allowedModels, other.allowedModels);
        String effectiveEffort = minEffort(this.maxReasoningEffort, other.maxReasoningEffort);
        List<ApprovalOverrideRule> mergedOverrides = new ArrayList<>(this.approvalOverrides);
        mergedOverrides.addAll(other.approvalOverrides);
        return new CapabilityPolicy(
                Math.min(this.maxSupersteps, other.maxSupersteps),
                Math.min(this.maxFanOut, other.maxFanOut),
                effectiveMaxTokens,
                effectiveTimeout,
                effectiveTargets,
                effectiveAllowed,
                effectiveDenied,
                this.allowApprovalTools && other.allowApprovalTools,
                effectiveModels,
                effectiveEffort,
                mergedOverrides,
                this.dataBoundary.intersect(other.dataBoundary));
    }

    public boolean allowsTool(ToolAccessQuery query) {
        if (query == null) {
            return false;
        }
        if (!deniedTools.isEmpty() && matchesAnyPattern(deniedTools, query)) {
            return false;
        }
        if (allowApprovalTools && (query.requiresApproval() || query.approvalWorkflowAccess())) {
            return true;
        }
        if (allowedTools == null) {
            return true;
        }
        if (allowedTools.isEmpty()) {
            return false;
        }
        return matchesAnyPattern(allowedTools, query);
    }

    public boolean allowsModel(String modelId) {
        if (allowedModels == null) {
            return true;
        }
        return modelId != null && allowedModels.contains(modelId);
    }

    public boolean allowsReasoningEffort(String effort) {
        int cap = effortRank(maxReasoningEffort);
        if (cap == 0) {
            return true;
        }
        int requested = effortRank(effort);
        return requested == 0 || requested <= cap;
    }

    public boolean allowsStoreNamespace(List<String> namespace) {
        return dataBoundary.allowsStoreNamespace(namespace);
    }

    public Optional<ApprovalOverrideRule> matchApprovalOverride(
            ToolAccessQuery query, Map<String, Object> arguments) {
        if (query == null || approvalOverrides.isEmpty()) {
            return Optional.empty();
        }
        ApprovalOverrideRule firstMatch = null;
        for (ApprovalOverrideRule rule : approvalOverrides) {
            if (!rule.matches(query, arguments)) {
                continue;
            }
            if (rule.requireApproval()) {
                return Optional.of(rule);
            }
            if (firstMatch == null) {
                firstMatch = rule;
            }
        }
        return Optional.ofNullable(firstMatch);
    }

    private static Set<String> copyOrNull(Set<String> source) {
        return source == null ? null : Set.copyOf(source);
    }

    private static int intersectPositiveLimit(int a, int b) {
        if (a <= 0) {
            return Math.max(0, b);
        }
        if (b <= 0) {
            return a;
        }
        return Math.min(a, b);
    }

    private static Set<String> unionSets(Set<String> a, Set<String> b) {
        Set<String> union = new LinkedHashSet<>(a);
        union.addAll(b);
        return Set.copyOf(union);
    }

    private static Set<String> intersectExactSets(Set<String> a, Set<String> b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        Set<String> result = new LinkedHashSet<>(a);
        result.retainAll(b);
        return Set.copyOf(result);
    }

    private static Set<String> intersectAllowedTargets(Set<String> a, Set<String> b) {
        if (a.isEmpty()) {
            return b;
        }
        if (b.isEmpty()) {
            return a;
        }
        Set<String> result = new LinkedHashSet<>(a);
        result.retainAll(b);
        return Set.copyOf(result);
    }

    private static Set<String> intersectToolPatterns(Set<String> a, Set<String> b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        if (a.isEmpty() || b.isEmpty()) {
            return Set.of();
        }
        Set<String> narrowed = new LinkedHashSet<>();
        for (String pa : a) {
            for (String pb : b) {
                String moreSpecific = narrowPatternPair(pa, pb);
                if (moreSpecific != null) {
                    narrowed.add(moreSpecific);
                }
            }
        }
        return Set.copyOf(narrowed);
    }

    private static String narrowPatternPair(String pa, String pb) {
        if (pa.equals(pb)) {
            return pa;
        }
        if (patternMatchesText(pa, pb)) {
            return pb;
        }
        if (patternMatchesText(pb, pa)) {
            return pa;
        }
        return null;
    }

    private static Set<String> intersectNamespacePrefixes(Set<String> a, Set<String> b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        if (a.isEmpty() || b.isEmpty()) {
            return Set.of();
        }
        Set<String> narrowed = new LinkedHashSet<>();
        for (String pa : a) {
            for (String pb : b) {
                if (prefixMatches(pa, pb)) {
                    narrowed.add(pb);
                } else if (prefixMatches(pb, pa)) {
                    narrowed.add(pa);
                }
            }
        }
        return Set.copyOf(narrowed);
    }

    private static boolean prefixMatches(String prefix, String candidate) {
        if (prefix == null || candidate == null || prefix.isBlank()) {
            return false;
        }
        return candidate.equals(prefix) || candidate.startsWith(prefix + "/");
    }

    private static boolean matchesAnyPattern(Set<String> patterns, ToolAccessQuery query) {
        List<String> candidates = buildToolPatternCandidates(query);
        for (String pattern : patterns) {
            for (String candidate : candidates) {
                if (patternMatchesText(pattern, candidate)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static List<String> buildToolPatternCandidates(ToolAccessQuery query) {
        List<String> candidates = new ArrayList<>();
        addIfNotBlank(candidates, query.toolId());
        addIfNotBlank(candidates, query.functionName());
        if (query.serverId() != null && !query.serverId().isBlank()) {
            candidates.add("mcp:" + query.serverId() + ":*");
            if (query.functionName() != null && !query.functionName().isBlank()) {
                candidates.add("mcp:" + query.serverId() + ":" + query.functionName());
            }
        }
        for (String tag : query.tags()) {
            if (tag != null && !tag.isBlank()) {
                candidates.add("tag:" + tag);
            }
        }
        if (query.sideEffectLevel() != null && !query.sideEffectLevel().isBlank()) {
            String normalized = query.sideEffectLevel().toLowerCase(Locale.ROOT);
            candidates.add("side_effect:" + normalized);
            candidates.add("class:" + normalizeReadWriteClass(normalized));
        }
        return candidates;
    }

    private static void addIfNotBlank(List<String> list, String value) {
        if (value != null && !value.isBlank()) {
            list.add(value);
        }
    }

    private static boolean matchesSideEffectClass(String required, String actual) {
        if (actual == null || actual.isBlank()) {
            return false;
        }
        String req = required.trim().toLowerCase(Locale.ROOT);
        String act = actual.trim().toLowerCase(Locale.ROOT);
        if (req.equals(act) || patternMatchesText(req, act)) {
            return true;
        }
        return normalizeReadWriteClass(req).equals(normalizeReadWriteClass(act));
    }

    private static String normalizeReadWriteClass(String level) {
        if (level == null || level.isBlank()) {
            return "read";
        }
        return switch (level.trim().toLowerCase(Locale.ROOT)) {
            case "read", "read_only", "readonly", "none" -> "read";
            default -> "write";
        };
    }

    public static boolean patternMatchesText(String pattern, String text) {
        if (pattern == null || text == null) {
            return false;
        }
        if ("*".equals(pattern) || pattern.equals(text)) {
            return true;
        }
        if (!pattern.contains("*")) {
            return false;
        }
        String[] parts = pattern.split("\\*", -1);
        int idx = 0;
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (part.isEmpty()) {
                continue;
            }
            if (i == 0) {
                if (!text.startsWith(part)) {
                    return false;
                }
                idx = part.length();
                continue;
            }
            int found = text.indexOf(part, idx);
            if (found < 0) {
                return false;
            }
            idx = found + part.length();
        }
        String tail = parts[parts.length - 1];
        return tail.isEmpty() || text.endsWith(tail);
    }

    private static String normalizeEffort(String effort) {
        if (effort == null || effort.isBlank()) {
            return null;
        }
        return effort.trim().toLowerCase(Locale.ROOT);
    }

    private static int effortRank(String effort) {
        if (effort == null || effort.isBlank()) {
            return 0;
        }
        return switch (effort.trim().toLowerCase(Locale.ROOT)) {
            case "low" -> 1;
            case "medium" -> 2;
            case "high" -> 3;
            default -> 0;
        };
    }

    private static String minEffort(String a, String b) {
        int ra = effortRank(a);
        int rb = effortRank(b);
        if (ra == 0) {
            return b;
        }
        if (rb == 0) {
            return a;
        }
        return ra <= rb ? a : b;
    }

    public static final class Builder {
        private int maxSupersteps = 64;
        private int maxFanOut = 32;
        private int maxTokens = 0;
        private Duration nodeTimeout = Duration.ofMinutes(2);
        private Set<String> allowedTargets = Set.of();
        private Set<String> allowedTools = null;
        private Set<String> deniedTools = Set.of();
        private boolean allowApprovalTools = true;
        private Set<String> allowedModels = null;
        private String maxReasoningEffort = null;
        private List<ApprovalOverrideRule> approvalOverrides = List.of();
        private DataBoundary dataBoundary = DataBoundary.unrestricted();

        public Builder maxSupersteps(int maxSupersteps) {
            this.maxSupersteps = maxSupersteps;
            return this;
        }

        public Builder maxFanOut(int maxFanOut) {
            this.maxFanOut = maxFanOut;
            return this;
        }

        public Builder maxTokens(int maxTokens) {
            this.maxTokens = maxTokens;
            return this;
        }

        public Builder nodeTimeout(Duration nodeTimeout) {
            this.nodeTimeout = nodeTimeout;
            return this;
        }

        public Builder allowedTargets(Set<String> allowedTargets) {
            this.allowedTargets = allowedTargets;
            return this;
        }

        public Builder allowedTools(Set<String> allowedTools) {
            this.allowedTools = allowedTools;
            return this;
        }

        public Builder deniedTools(Set<String> deniedTools) {
            this.deniedTools = deniedTools;
            return this;
        }

        public Builder allowApprovalTools(boolean allowApprovalTools) {
            this.allowApprovalTools = allowApprovalTools;
            return this;
        }

        public Builder allowedModels(Set<String> allowedModels) {
            this.allowedModels = allowedModels;
            return this;
        }

        public Builder maxReasoningEffort(String maxReasoningEffort) {
            this.maxReasoningEffort = maxReasoningEffort;
            return this;
        }

        public Builder approvalOverrides(List<ApprovalOverrideRule> approvalOverrides) {
            this.approvalOverrides = approvalOverrides;
            return this;
        }

        public Builder dataBoundary(DataBoundary dataBoundary) {
            this.dataBoundary = dataBoundary;
            return this;
        }

        public CapabilityPolicy build() {
            return new CapabilityPolicy(
                    maxSupersteps,
                    maxFanOut,
                    maxTokens,
                    nodeTimeout,
                    allowedTargets,
                    allowedTools,
                    deniedTools,
                    allowApprovalTools,
                    allowedModels,
                    maxReasoningEffort,
                    approvalOverrides,
                    dataBoundary);
        }
    }
}
