package com.athena.common.policy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BinaryOperator;

public final class ToolPatternMatcher {

    private static final String WILDCARD = "*";
    private static final String PREFIX_MCP = "mcp:";
    private static final String PREFIX_TAG = "tag:";
    private static final String PREFIX_SIDE_EFFECT = "side_effect:";
    private static final String PREFIX_CLASS = "class:";

    private ToolPatternMatcher() {
    }

    public static boolean patternMatchesText(String pattern, String text) {
        if (pattern == null || text == null) {
            return false;
        }
        if (WILDCARD.equals(pattern) || pattern.equals(text)) {
            return true;
        }
        if (!pattern.contains(WILDCARD)) {
            return false;
        }
        String[] parts = pattern.split("\\*", -1);
        int searchOffset = 0;
        if (!parts[0].isEmpty()) {
            if (!text.startsWith(parts[0])) {
                return false;
            }
            searchOffset = parts[0].length();
        }
        for (int index = 1; index < parts.length; index++) {
            String part = parts[index];
            if (part.isEmpty()) {
                continue;
            }
            int foundIndex = text.indexOf(part, searchOffset);
            if (foundIndex < 0) {
                return false;
            }
            searchOffset = foundIndex + part.length();
        }
        String tail = parts[parts.length - 1];
        return tail.isEmpty() || text.endsWith(tail);
    }

    public static boolean matchesAnyPattern(Set<String> patterns, ToolAccessQuery query) {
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

    public static Set<String> intersectToolPatterns(Set<String> first, Set<String> second) {
        return intersectByNarrowing(first, second, ToolPatternMatcher::narrowPatternPair);
    }

    public static Set<String> intersectNamespacePrefixes(Set<String> first, Set<String> second) {
        return intersectByNarrowing(first, second, ToolPatternMatcher::narrowPrefixPair);
    }

    public static boolean prefixMatches(String prefix, String candidate) {
        if (prefix == null || candidate == null || prefix.isBlank()) {
            return false;
        }
        return candidate.equals(prefix) || candidate.startsWith(prefix + "/");
    }

    public static boolean matchesSideEffectClass(String required, String actual) {
        if (actual == null || actual.isBlank()) {
            return false;
        }
        String normalizedRequired = required.trim().toLowerCase(Locale.ROOT);
        String normalizedActual = actual.trim().toLowerCase(Locale.ROOT);
        if (normalizedRequired.equals(normalizedActual)
                || patternMatchesText(normalizedRequired, normalizedActual)) {
            return true;
        }
        return normalizeReadWriteClass(normalizedRequired)
                .equals(normalizeReadWriteClass(normalizedActual));
    }

    public static String normalizeReadWriteClass(String level) {
        if (level == null || level.isBlank()) {
            return "read";
        }
        return switch (level.trim().toLowerCase(Locale.ROOT)) {
            case "read", "read_only", "readonly", "none" -> "read";
            default -> "write";
        };
    }

    public static Set<String> intersectExactSets(Set<String> first, Set<String> second) {
        if (first == null) {
            return second;
        }
        if (second == null) {
            return first;
        }
        Set<String> result = new LinkedHashSet<>(first);
        result.retainAll(second);
        return Set.copyOf(result);
    }

    public static Set<String> unionSets(Set<String> first, Set<String> second) {
        Set<String> union = new LinkedHashSet<>(first);
        union.addAll(second);
        return Set.copyOf(union);
    }

    // 保留 null 与空集合的语义差异：null 表示不限制，Set.of() 表示全部拒绝
    public static Set<String> copyOrNull(Set<String> source) {
        return source == null ? null : Set.copyOf(source);
    }

    // 允许条件或路由策略 Map 中存在 null 值，不使用会拒绝 null 值的 Map.copyOf
    public static Map<String, Object> immutableMapOrEmpty(Map<String, Object> source) {
        return source == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }

    public static String normalizeOptionalToken(String rawValue) {
        if (rawValue == null || rawValue.isBlank()) {
            return null;
        }
        return rawValue.trim().toLowerCase(Locale.ROOT);
    }

    private static Set<String> intersectByNarrowing(
            Set<String> first, Set<String> second, BinaryOperator<String> narrower) {
        if (first == null) {
            return second;
        }
        if (second == null) {
            return first;
        }
        if (first.isEmpty() || second.isEmpty()) {
            return Set.of();
        }
        Set<String> narrowed = new LinkedHashSet<>();
        for (String leftItem : first) {
            for (String rightItem : second) {
                String moreSpecific = narrower.apply(leftItem, rightItem);
                if (moreSpecific != null) {
                    narrowed.add(moreSpecific);
                }
            }
        }
        return Set.copyOf(narrowed);
    }

    private static String narrowPatternPair(String leftPattern, String rightPattern) {
        if (leftPattern.equals(rightPattern)) {
            return leftPattern;
        }
        if (patternMatchesText(leftPattern, rightPattern)) {
            return rightPattern;
        }
        if (patternMatchesText(rightPattern, leftPattern)) {
            return leftPattern;
        }
        return null;
    }

    private static String narrowPrefixPair(String leftPrefix, String rightPrefix) {
        if (prefixMatches(leftPrefix, rightPrefix)) {
            return rightPrefix;
        }
        if (prefixMatches(rightPrefix, leftPrefix)) {
            return leftPrefix;
        }
        return null;
    }

    private static List<String> buildToolPatternCandidates(ToolAccessQuery query) {
        List<String> candidates = new ArrayList<>();
        addIfNotBlank(candidates, query.toolId());
        addIfNotBlank(candidates, query.functionName());
        appendServerCandidates(candidates, query);
        for (String tag : query.tags()) {
            if (tag != null && !tag.isBlank()) {
                candidates.add(PREFIX_TAG + tag);
            }
        }
        appendSideEffectCandidates(candidates, query.sideEffectLevel());
        return candidates;
    }

    private static void appendServerCandidates(List<String> candidates, ToolAccessQuery query) {
        if (query.serverId() == null || query.serverId().isBlank()) {
            return;
        }
        candidates.add(PREFIX_MCP + query.serverId() + ":" + WILDCARD);
        if (query.functionName() != null && !query.functionName().isBlank()) {
            candidates.add(PREFIX_MCP + query.serverId() + ":" + query.functionName());
        }
    }

    private static void appendSideEffectCandidates(List<String> candidates, String sideEffectLevel) {
        if (sideEffectLevel == null || sideEffectLevel.isBlank()) {
            return;
        }
        String normalized = sideEffectLevel.toLowerCase(Locale.ROOT);
        candidates.add(PREFIX_SIDE_EFFECT + normalized);
        candidates.add(PREFIX_CLASS + normalizeReadWriteClass(normalized));
    }

    private static void addIfNotBlank(List<String> list, String value) {
        if (value != null && !value.isBlank()) {
            list.add(value);
        }
    }
}
