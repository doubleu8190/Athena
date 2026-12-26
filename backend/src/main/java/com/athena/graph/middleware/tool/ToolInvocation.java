package com.athena.graph.middleware.tool;

import com.athena.common.policy.CapabilityPolicy;
import com.athena.common.policy.CapabilityPolicy.ToolAccessQuery;
import com.athena.graph.core.NodeContext;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

public record ToolInvocation(
        String toolId,
        String functionName,
        String protocolToolCallId,
        String toolKind,
        long ordinal,
        String serverId,
        Set<String> tags,
        String sideEffectLevel,
        boolean requiresApproval,
        boolean approvalWorkflowAccess,
        Map<String, Object> inputSchema,
        Map<String, Object> arguments,
        Map<String, Object> proposedArguments,
        Map<String, Object> approvalMetadata,
        Set<String> lockedFields,
        boolean approved,
        boolean resumedAfterEdit,
        String approvedBy,
        Instant approvedAt,
        CapabilityPolicy effectivePolicy,
        NodeContext nodeContext,
        int toolCallSeq,
        CircuitBreakerState circuitBreakerState) {

    public ToolInvocation {
        toolKind = toolKind == null || toolKind.isBlank() ? "builtin" : toolKind;
        tags = tags == null ? Set.of() : Set.copyOf(tags);
        inputSchema = inputSchema == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(inputSchema));
        arguments = arguments == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(arguments));
        proposedArguments = proposedArguments == null
                ? arguments
                : Collections.unmodifiableMap(new LinkedHashMap<>(proposedArguments));
        approvalMetadata = approvalMetadata == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(approvalMetadata));
        lockedFields = lockedFields == null ? Set.of() : Set.copyOf(lockedFields);
        effectivePolicy = effectivePolicy == null
                ? CapabilityPolicy.defaults()
                : effectivePolicy;
        circuitBreakerState = circuitBreakerState == null
                ? CircuitBreakerState.empty()
                : circuitBreakerState;
    }

    public ToolInvocation(
            String toolId,
            String functionName,
            String serverId,
            Set<String> tags,
            String sideEffectLevel,
            boolean requiresApproval,
            boolean approvalWorkflowAccess,
            Map<String, Object> inputSchema,
            Map<String, Object> arguments,
            Map<String, Object> proposedArguments,
            Set<String> lockedFields,
            boolean approved,
            boolean resumedAfterEdit,
            String approvedBy,
            Instant approvedAt,
            CapabilityPolicy effectivePolicy,
            NodeContext nodeContext,
            int toolCallSeq) {
        this(
                toolId,
                functionName,
                null,
                "builtin",
                toolCallSeq,
                serverId,
                tags,
                sideEffectLevel,
                requiresApproval,
                approvalWorkflowAccess,
                inputSchema,
                arguments,
                proposedArguments,
                Map.of(),
                lockedFields,
                approved,
                resumedAfterEdit,
                approvedBy,
                approvedAt,
                effectivePolicy,
                nodeContext,
                toolCallSeq,
                CircuitBreakerState.empty());
    }

    public ToolAccessQuery toAccessQuery() {
        return new ToolAccessQuery(
                toolId,
                functionName,
                serverId,
                tags,
                requiresApproval,
                approvalWorkflowAccess,
                sideEffectLevel);
    }

    public ToolInvocation withBoundArguments(
            Map<String, Object> boundArgs, Set<String> newLockedFields) {
        return new ToolInvocation(
                toolId,
                functionName,
                protocolToolCallId,
                toolKind,
                ordinal,
                serverId,
                tags,
                sideEffectLevel,
                requiresApproval,
                approvalWorkflowAccess,
                inputSchema,
                boundArgs,
                proposedArguments,
                approvalMetadata,
                newLockedFields,
                approved,
                resumedAfterEdit,
                approvedBy,
                approvedAt,
                effectivePolicy,
                nodeContext,
                toolCallSeq,
                circuitBreakerState);
    }

    public ToolInvocation withResumedAfterEdit(boolean value) {
        return new ToolInvocation(
                toolId,
                functionName,
                protocolToolCallId,
                toolKind,
                ordinal,
                serverId,
                tags,
                sideEffectLevel,
                requiresApproval,
                approvalWorkflowAccess,
                inputSchema,
                arguments,
                proposedArguments,
                approvalMetadata,
                lockedFields,
                approved,
                value,
                approvedBy,
                approvedAt,
                effectivePolicy,
                nodeContext,
                toolCallSeq,
                circuitBreakerState);
    }

    public ToolInvocation withCircuitBreakerState(CircuitBreakerState state) {
        return new ToolInvocation(
                toolId,
                functionName,
                protocolToolCallId,
                toolKind,
                ordinal,
                serverId,
                tags,
                sideEffectLevel,
                requiresApproval,
                approvalWorkflowAccess,
                inputSchema,
                arguments,
                proposedArguments,
                approvalMetadata,
                lockedFields,
                approved,
                resumedAfterEdit,
                approvedBy,
                approvedAt,
                effectivePolicy,
                nodeContext,
                toolCallSeq,
                state);
    }
}
