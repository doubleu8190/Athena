package com.athena.common.policy;

import java.util.Set;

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
        sideEffectLevel = ToolPatternMatcher.normalizeOptionalToken(sideEffectLevel);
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
