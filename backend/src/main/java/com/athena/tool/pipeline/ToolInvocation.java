package com.athena.tool.pipeline;

import com.athena.common.policy.CapabilityPolicy;
import com.athena.common.policy.ToolAccessQuery;
import com.athena.graph.core.NodeContext;

import org.springframework.lang.Nullable;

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
        CircuitBreakerState circuitBreakerState,
        boolean supportsIdempotencyKey,
        @Nullable String idempotencyKey) {

    public ToolInvocation {
        toolKind = toolKind == null || toolKind.isBlank() ? "builtin" : toolKind;
        tags = tags == null ? Set.of() : Set.copyOf(tags);
        inputSchema =
                inputSchema == null
                        ? Map.of()
                        : Collections.unmodifiableMap(new LinkedHashMap<>(inputSchema));
        arguments =
                arguments == null
                        ? Map.of()
                        : Collections.unmodifiableMap(new LinkedHashMap<>(arguments));
        proposedArguments =
                proposedArguments == null
                        ? arguments
                        : Collections.unmodifiableMap(new LinkedHashMap<>(proposedArguments));
        approvalMetadata =
                approvalMetadata == null
                        ? Map.of()
                        : Collections.unmodifiableMap(new LinkedHashMap<>(approvalMetadata));
        lockedFields = lockedFields == null ? Set.of() : Set.copyOf(lockedFields);
        effectivePolicy = effectivePolicy == null ? CapabilityPolicy.defaults() : effectivePolicy;
        circuitBreakerState =
                circuitBreakerState == null ? CircuitBreakerState.empty() : circuitBreakerState;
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
                CircuitBreakerState.empty(),
                false,
                null);
    }

    public ToolInvocation(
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
        this(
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
                circuitBreakerState,
                false,
                null);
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
                circuitBreakerState,
                supportsIdempotencyKey,
                idempotencyKey);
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
                circuitBreakerState,
                supportsIdempotencyKey,
                idempotencyKey);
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
                state,
                supportsIdempotencyKey,
                idempotencyKey);
    }

    /** 返回绑定指定幂等键的新调用快照，用于向远端 MCP 透传 Idempotency-Key。 */
    public ToolInvocation withIdempotencyKey(@Nullable String key) {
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
                circuitBreakerState,
                supportsIdempotencyKey,
                key);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {

        private String toolId;
        private String functionName;
        private String protocolToolCallId;
        private String toolKind;
        private long ordinal;
        private boolean ordinalSet;
        private String serverId;
        private Set<String> tags = Set.of();
        private String sideEffectLevel;
        private boolean requiresApproval;
        private boolean approvalWorkflowAccess;
        private Map<String, Object> inputSchema = Map.of();
        private Map<String, Object> arguments = Map.of();
        private Map<String, Object> proposedArguments;
        private Map<String, Object> approvalMetadata = Map.of();
        private Set<String> lockedFields = Set.of();
        private boolean approved;
        private boolean resumedAfterEdit;
        private String approvedBy;
        private Instant approvedAt;
        private CapabilityPolicy effectivePolicy;
        private NodeContext nodeContext;
        private int toolCallSeq;
        private CircuitBreakerState circuitBreakerState;
        private boolean supportsIdempotencyKey;
        private @Nullable String idempotencyKey;

        public Builder toolId(String toolId) {
            this.toolId = toolId;
            return this;
        }

        public Builder functionName(String functionName) {
            this.functionName = functionName;
            return this;
        }

        public Builder protocolToolCallId(String protocolToolCallId) {
            this.protocolToolCallId = protocolToolCallId;
            return this;
        }

        public Builder toolKind(String toolKind) {
            this.toolKind = toolKind;
            return this;
        }

        public Builder ordinal(long ordinal) {
            this.ordinal = ordinal;
            this.ordinalSet = true;
            return this;
        }

        public Builder serverId(String serverId) {
            this.serverId = serverId;
            return this;
        }

        public Builder tags(Set<String> tags) {
            this.tags = tags;
            return this;
        }

        public Builder sideEffectLevel(String sideEffectLevel) {
            this.sideEffectLevel = sideEffectLevel;
            return this;
        }

        public Builder requiresApproval(boolean requiresApproval) {
            this.requiresApproval = requiresApproval;
            return this;
        }

        public Builder approvalWorkflowAccess(boolean approvalWorkflowAccess) {
            this.approvalWorkflowAccess = approvalWorkflowAccess;
            return this;
        }

        public Builder inputSchema(Map<String, Object> inputSchema) {
            this.inputSchema = inputSchema;
            return this;
        }

        public Builder arguments(Map<String, Object> arguments) {
            this.arguments = arguments;
            return this;
        }

        public Builder proposedArguments(Map<String, Object> proposedArguments) {
            this.proposedArguments = proposedArguments;
            return this;
        }

        public Builder approvalMetadata(Map<String, Object> approvalMetadata) {
            this.approvalMetadata = approvalMetadata;
            return this;
        }

        public Builder lockedFields(Set<String> lockedFields) {
            this.lockedFields = lockedFields;
            return this;
        }

        public Builder approved(boolean approved) {
            this.approved = approved;
            return this;
        }

        public Builder resumedAfterEdit(boolean resumedAfterEdit) {
            this.resumedAfterEdit = resumedAfterEdit;
            return this;
        }

        public Builder approvedBy(String approvedBy) {
            this.approvedBy = approvedBy;
            return this;
        }

        public Builder approvedAt(Instant approvedAt) {
            this.approvedAt = approvedAt;
            return this;
        }

        public Builder effectivePolicy(CapabilityPolicy effectivePolicy) {
            this.effectivePolicy = effectivePolicy;
            return this;
        }

        public Builder nodeContext(NodeContext nodeContext) {
            this.nodeContext = nodeContext;
            return this;
        }

        public Builder toolCallSeq(int toolCallSeq) {
            this.toolCallSeq = toolCallSeq;
            return this;
        }

        public Builder circuitBreakerState(CircuitBreakerState circuitBreakerState) {
            this.circuitBreakerState = circuitBreakerState;
            return this;
        }

        public Builder supportsIdempotencyKey(boolean supportsIdempotencyKey) {
            this.supportsIdempotencyKey = supportsIdempotencyKey;
            return this;
        }

        public Builder idempotencyKey(@Nullable String idempotencyKey) {
            this.idempotencyKey = idempotencyKey;
            return this;
        }

        public ToolInvocation build() {
            return new ToolInvocation(
                    toolId,
                    functionName,
                    protocolToolCallId,
                    toolKind,
                    ordinalSet ? ordinal : toolCallSeq,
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
                    circuitBreakerState,
                    supportsIdempotencyKey,
                    idempotencyKey);
        }
    }
}
