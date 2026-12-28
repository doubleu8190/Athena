package com.athena.graph.checkpoint.model;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public record ResolvedInterruptRoute(
        String initiatorId,
        List<String> assignedActorIds,
        List<String> assignedRoleIds,
        String approvalMode,
        List<String> requiredActorIds,
        Instant expiresAt,
        String timeoutAction,
        Map<String, Object> escalationPolicy,
        String summaryForInitiator) {

    public ResolvedInterruptRoute {
        assignedActorIds = assignedActorIds == null ? List.of() : List.copyOf(assignedActorIds);
        assignedRoleIds = assignedRoleIds == null ? List.of() : List.copyOf(assignedRoleIds);
        approvalMode = "ALL".equalsIgnoreCase(approvalMode) ? "ALL" : "ANY";
        requiredActorIds = requiredActorIds == null ? List.of() : List.copyOf(requiredActorIds);
        timeoutAction = timeoutAction == null || timeoutAction.isBlank()
                ? "EXPIRE"
                : timeoutAction.trim().toUpperCase();
        escalationPolicy = escalationPolicy == null ? null : Map.copyOf(escalationPolicy);
    }
}
