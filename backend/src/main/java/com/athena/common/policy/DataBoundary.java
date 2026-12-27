package com.athena.common.policy;

import java.util.List;
import java.util.Set;

public record DataBoundary(
        Set<String> allowedKnowledgeBaseIds,
        Set<String> allowedStoreNamespacePrefixes) {

    public static final DataBoundary UNRESTRICTED = new DataBoundary(null, null);

    public DataBoundary {
        allowedKnowledgeBaseIds = ToolPatternMatcher.copyOrNull(allowedKnowledgeBaseIds);
        allowedStoreNamespacePrefixes = ToolPatternMatcher.copyOrNull(allowedStoreNamespacePrefixes);
    }

    public static DataBoundary unrestricted() {
        return UNRESTRICTED;
    }

    public DataBoundary intersect(DataBoundary other) {
        if (other == null) {
            return this;
        }
        return new DataBoundary(
                ToolPatternMatcher.intersectExactSets(
                        this.allowedKnowledgeBaseIds, other.allowedKnowledgeBaseIds),
                ToolPatternMatcher.intersectNamespacePrefixes(
                        this.allowedStoreNamespacePrefixes, other.allowedStoreNamespacePrefixes));
    }

    public boolean allowsKnowledgeBase(String knowledgeBaseId) {
        if (allowedKnowledgeBaseIds == null) {
            return true;
        }
        return knowledgeBaseId != null && allowedKnowledgeBaseIds.contains(knowledgeBaseId);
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
            if (ToolPatternMatcher.prefixMatches(prefix, path)) {
                return true;
            }
        }
        return false;
    }
}
