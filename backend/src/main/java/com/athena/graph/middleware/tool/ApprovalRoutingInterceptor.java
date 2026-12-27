package com.athena.graph.middleware.tool;

import com.athena.common.Hashes;
import com.athena.common.Ids;
import com.athena.common.policy.ApprovalConditionEvaluator;
import com.athena.common.policy.ApprovalOverrideRule;
import com.athena.graph.core.InterruptSpec;
import com.athena.graph.core.InterruptType;
import com.athena.graph.core.NodeContext;
import com.athena.graph.middleware.StepTelemetryCollector;
import com.athena.graph.middleware.ToolAuditRecord;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public final class ApprovalRoutingInterceptor implements ToolInterceptor {

    private final ApprovalConditionEvaluator conditionEvaluator;

    public ApprovalRoutingInterceptor(ApprovalConditionEvaluator conditionEvaluator) {
        this.conditionEvaluator = conditionEvaluator;
    }

    @Override
    public ToolInvocationResult intercept(ToolInvocation invocation, ToolInvocationChain next) {
        Optional<ApprovalOverrideRule> override =
                invocation.effectivePolicy().toolPolicy().matchApprovalOverride(
                        invocation.toAccessQuery(), invocation.arguments(), conditionEvaluator);
        boolean requireApproval = override.map(ApprovalOverrideRule::requireApproval)
                .orElse(invocation.requiresApproval());

        if (!requireApproval || invocation.approved()) {
            return next.proceed(invocation);
        }

        Map<String, Object> routingPolicy = override
                .map(ApprovalOverrideRule::routingPolicy)
                .filter(map -> !map.isEmpty())
                .orElse(Map.of("mode", "SESSION_OWNER"));
        Map<String, Object> editableSchema = stripLockedFields(
                invocation.inputSchema(), invocation.lockedFields());
        String interruptId = interruptIdFor(
                invocation.nodeContext(), invocation.toolCallSeq(), invocation.functionName());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tool_id", invocation.toolId() == null ? "" : invocation.toolId());
        payload.put("function_name", invocation.functionName() == null ? "" : invocation.functionName());
        if (invocation.protocolToolCallId() != null && !invocation.protocolToolCallId().isBlank()) {
            payload.put("protocol_tool_call_id", invocation.protocolToolCallId());
        }
        payload.put("tool_kind", invocation.toolKind());
        payload.put("ordinal", invocation.ordinal());
        payload.put("proposed_arguments", invocation.proposedArguments());
        payload.put("effective_arguments", invocation.arguments());
        if (!invocation.approvalMetadata().isEmpty()) {
            payload.putAll(invocation.approvalMetadata());
        }

        recordPendingAudit(invocation);

        throw new ToolApprovalInterruptException(
                new InterruptSpec(
                        interruptId,
                        InterruptType.TOOL_APPROVAL,
                        payload,
                        editableSchema,
                        routingPolicy));
    }

    public static String interruptIdFor(NodeContext ctx, int toolCallSeq, String functionName) {
        String seed = (ctx == null ? "" : ctx.threadId() + "|" + ctx.checkpointNs() + "|" + ctx.taskId())
                + "|"
                + toolCallSeq
                + "|"
                + (functionName == null ? "" : functionName);
        return "tkt_" + Hashes.sha256Hex(seed).substring(0, 24);
    }

    private static void recordPendingAudit(ToolInvocation invocation) {
        NodeContext ctx = invocation.nodeContext();
        if (ctx == null) {
            return;
        }
        StepTelemetryCollector collector = ctx.telemetryCollector();
        if (collector == null) {
            return;
        }
        collector.recordToolAudit(
                new ToolAuditRecord(
                        Ids.newId("aud"),
                        ctx.checkpointNs(),
                        invocation.toolId() == null ? invocation.functionName() : invocation.toolId(),
                        invocation.protocolToolCallId(),
                        invocation.functionName(),
                        invocation.toolKind(),
                        invocation.ordinal(),
                        invocation.proposedArguments(),
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        "PENDING_APPROVAL",
                        null,
                        null));
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> stripLockedFields(
            Map<String, Object> inputSchema, Set<String> lockedFields) {
        if (inputSchema == null || inputSchema.isEmpty()) {
            return Map.of();
        }
        if (lockedFields == null || lockedFields.isEmpty()) {
            return inputSchema;
        }
        Map<String, Object> editable = new LinkedHashMap<>(inputSchema);
        Object rawProps = inputSchema.get("properties");
        if (rawProps instanceof Map<?, ?> propsMap) {
            Map<String, Object> filteredProps = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : propsMap.entrySet()) {
                String key = String.valueOf(entry.getKey());
                if (!lockedFields.contains(key)) {
                    filteredProps.put(key, entry.getValue());
                }
            }
            editable.put("properties", filteredProps);
        }
        Object rawReq = inputSchema.get("required");
        if (rawReq instanceof List<?> reqList) {
            editable.put(
                    "required",
                    reqList.stream()
                            .filter(item -> !lockedFields.contains(String.valueOf(item)))
                            .toList());
        }
        return editable;
    }
}
