package com.athena.common.policy;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public record ApprovalOverrideRule(
        String toolPattern,
        Map<String, Object> argConditions,
        boolean requireApproval,
        Map<String, Object> routingPolicy,
        String conditionExpr,
        String sideEffectLevel) {

    public ApprovalOverrideRule {
        Objects.requireNonNull(toolPattern, "toolPattern");
        argConditions = ToolPatternMatcher.immutableMapOrEmpty(argConditions);
        routingPolicy = ToolPatternMatcher.immutableMapOrEmpty(routingPolicy);
        conditionExpr = conditionExpr == null || conditionExpr.isBlank() ? null : conditionExpr.trim();
        sideEffectLevel = ToolPatternMatcher.normalizeOptionalToken(sideEffectLevel);
    }

    public ApprovalOverrideRule(
            String toolPattern,
            Map<String, Object> argConditions,
            boolean requireApproval,
            Map<String, Object> routingPolicy) {
        this(toolPattern, argConditions, requireApproval, routingPolicy, null, null);
    }

    public boolean matches(
            ToolAccessQuery query,
            Map<String, Object> arguments,
            ApprovalConditionEvaluator evaluator) {
        if (!ToolPatternMatcher.matchesAnyPattern(Set.of(toolPattern), query)) {
            return false;
        }
        if (sideEffectLevel != null
                && !ToolPatternMatcher.matchesSideEffectClass(sideEffectLevel, query.sideEffectLevel())) {
            return false;
        }
        Map<String, Object> effectiveArgs = arguments == null ? Map.of() : arguments;
        if (!matchesArgConditions(effectiveArgs)) {
            return false;
        }
        if (conditionExpr == null) {
            return true;
        }
        if (evaluator == null) {
            throw new IllegalStateException(
                    "ApprovalConditionEvaluator is required when conditionExpr is set");
        }
        return evaluator.evaluate(conditionExpr, buildEvaluationState(query, effectiveArgs), effectiveArgs);
    }

    private boolean matchesArgConditions(Map<String, Object> arguments) {
        for (Map.Entry<String, Object> entry : argConditions.entrySet()) {
            if (!Objects.equals(entry.getValue(), arguments.get(entry.getKey()))) {
                return false;
            }
        }
        return true;
    }

    private static Map<String, Object> buildEvaluationState(
            ToolAccessQuery query, Map<String, Object> arguments) {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("args", arguments);
        state.put("tool_id", query.toolId() == null ? "" : query.toolId());
        state.put("function_name", query.functionName() == null ? "" : query.functionName());
        state.put("side_effect", query.sideEffectLevel() == null ? "" : query.sideEffectLevel());
        return state;
    }
}
