package com.athena.common.policy;

import java.util.Locale;
import java.util.Set;

public record ModelPolicy(
        Set<String> allowedModels,
        String maxReasoningEffort) {

    public static final ModelPolicy UNRESTRICTED = new ModelPolicy(null, null);

    public ModelPolicy {
        allowedModels = ToolPatternMatcher.copyOrNull(allowedModels);
        maxReasoningEffort = ToolPatternMatcher.normalizeOptionalToken(maxReasoningEffort);
    }

    public static ModelPolicy unrestricted() {
        return UNRESTRICTED;
    }

    public ModelPolicy intersect(ModelPolicy other) {
        if (other == null) {
            return this;
        }
        return new ModelPolicy(
                ToolPatternMatcher.intersectExactSets(this.allowedModels, other.allowedModels),
                minEffort(this.maxReasoningEffort, other.maxReasoningEffort));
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

    private static String minEffort(String first, String second) {
        int firstRank = effortRank(first);
        int secondRank = effortRank(second);
        if (firstRank == 0) {
            return second;
        }
        if (secondRank == 0) {
            return first;
        }
        return firstRank <= secondRank ? first : second;
    }
}
