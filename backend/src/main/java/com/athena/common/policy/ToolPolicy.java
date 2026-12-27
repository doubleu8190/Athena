package com.athena.common.policy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public record ToolPolicy(
        Set<String> allowedTools,
        Set<String> deniedTools,
        boolean allowApprovalTools,
        List<ApprovalOverrideRule> approvalOverrides) {

    public static final ToolPolicy UNRESTRICTED = new ToolPolicy(null, Set.of(), true, List.of());

    public ToolPolicy {
        allowedTools = ToolPatternMatcher.copyOrNull(allowedTools);
        deniedTools = deniedTools == null ? Set.of() : Set.copyOf(deniedTools);
        approvalOverrides = approvalOverrides == null ? List.of() : List.copyOf(approvalOverrides);
    }

    public static ToolPolicy unrestricted() {
        return UNRESTRICTED;
    }

    public ToolPolicy intersect(ToolPolicy other) {
        if (other == null) {
            return this;
        }
        List<ApprovalOverrideRule> mergedOverrides = new ArrayList<>(this.approvalOverrides);
        mergedOverrides.addAll(other.approvalOverrides);
        return new ToolPolicy(
                ToolPatternMatcher.intersectToolPatterns(this.allowedTools, other.allowedTools),
                ToolPatternMatcher.unionSets(this.deniedTools, other.deniedTools),
                this.allowApprovalTools && other.allowApprovalTools,
                mergedOverrides);
    }

    public boolean allowsTool(ToolAccessQuery query) {
        if (query == null) {
            return false;
        }
        if (!deniedTools.isEmpty() && ToolPatternMatcher.matchesAnyPattern(deniedTools, query)) {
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
        return ToolPatternMatcher.matchesAnyPattern(allowedTools, query);
    }

    public Optional<ApprovalOverrideRule> matchApprovalOverride(
            ToolAccessQuery query,
            Map<String, Object> arguments,
            ApprovalConditionEvaluator evaluator) {
        if (query == null || approvalOverrides.isEmpty()) {
            return Optional.empty();
        }
        ApprovalOverrideRule firstMatch = null;
        for (ApprovalOverrideRule rule : approvalOverrides) {
            if (!rule.matches(query, arguments, evaluator)) {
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

    public ToolPolicy withAllowedTools(Set<String> allowedTools) {
        return new ToolPolicy(allowedTools, deniedTools, allowApprovalTools, approvalOverrides);
    }

    public ToolPolicy withDeniedTools(Set<String> deniedTools) {
        return new ToolPolicy(allowedTools, deniedTools, allowApprovalTools, approvalOverrides);
    }

    public ToolPolicy withAllowApprovalTools(boolean allowApprovalTools) {
        return new ToolPolicy(allowedTools, deniedTools, allowApprovalTools, approvalOverrides);
    }

    public ToolPolicy withApprovalOverrides(List<ApprovalOverrideRule> approvalOverrides) {
        return new ToolPolicy(allowedTools, deniedTools, allowApprovalTools, approvalOverrides);
    }
}
