package com.athena.tool.pipeline;

import com.athena.common.Hashes;
import com.athena.common.policy.ApprovalConditionEvaluator;
import com.athena.common.policy.ApprovalOverrideRule;
import com.athena.graph.core.InterruptSpec;
import com.athena.graph.core.InterruptType;
import com.athena.graph.core.NodeContext;
import com.athena.tool.pipeline.IdentityParamBindingInterceptor.BoundArguments;
import com.athena.tool.pipeline.IdentityParamBindingInterceptor.IdentityBindingPort;
import com.athena.tool.pipeline.PolicyIntersectionInterceptor.ResourceAccessPort;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.lang.Nullable;

public final class PostEditRevalidationInterceptor implements ToolInterceptor {

    @FunctionalInterface
    public interface SchemaValidationPort {
        String validate(Map<String, Object> arguments, Map<String, Object> schema);
    }

    private final SchemaValidationPort schemaValidator;
    private final IdentityBindingPort identityBindingPort;
    private final ResourceAccessPort resourceAccessPort;
    private final ApprovalConditionEvaluator conditionEvaluator;

    public PostEditRevalidationInterceptor(
            SchemaValidationPort schemaValidator,
            IdentityBindingPort identityBindingPort,
            ResourceAccessPort resourceAccessPort,
            ApprovalConditionEvaluator conditionEvaluator) {
        this.schemaValidator = schemaValidator;
        this.identityBindingPort = identityBindingPort;
        this.resourceAccessPort = resourceAccessPort;
        this.conditionEvaluator = conditionEvaluator;
    }

    @Override
    public ToolInvocationResult intercept(ToolInvocation invocation, ToolInvocationChain next) {
        if (!invocation.resumedAfterEdit()) {
            return next.proceed(invocation);
        }

        if (schemaValidator != null) {
            String error = schemaValidator.validate(invocation.arguments(), invocation.inputSchema());
            if (error != null && !error.isBlank()) {
                return ToolInvocationResult.error("post_edit_schema_invalid", error);
            }
        }

        ToolInvocation effective = invocation;
        if (identityBindingPort != null) {
            BoundArguments rebound = identityBindingPort.bind(effective);
            if (!rebound.ok()) {
                return ToolInvocationResult.error(rebound.errorCode(), rebound.errorMessage());
            }
            effective = effective.withBoundArguments(rebound.arguments(), rebound.lockedFields());
        }

        String actorId = resolveInitiatorActorId(effective);
        if (resourceAccessPort != null && !resourceAccessPort.canAccess(actorId, effective)) {
            return ToolInvocationResult.error(
                    "post_edit_access_denied",
                    "修订后参数超出当前发起人资源访问权限。");
        }

        ApprovalOverrideRule escalated = findEscalatedRule(effective).orElse(null);
        if (escalated != null) {
            String escId = escalationInterruptIdFor(
                    effective.nodeContext(),
                    effective.toolCallSeq(),
                    effective.functionName());
            Object escResume = effective.nodeContext() != null
                    ? effective.nodeContext().resumePayloadFor(escId)
                    : null;
            if (escResume == null) {
                throw buildEscalationInterrupt(effective, escalated, escId);
            }
            if (ToolResumeSupport.isRejectedDecision(escResume)
                    || ToolResumeSupport.isExpiredDecision(escResume)) {
                return ToolInvocationResult.error(
                        "post_edit_escalation_denied",
                        "修订后触发的升级审批已被拒绝或超时。");
            }
        }

        return next.proceed(effective);
    }

    public static String escalationInterruptIdFor(
            NodeContext ctx, int toolCallSeq, String functionName) {
        String scope = ctx == null
                ? ""
                : ctx.threadId() + "|" + ctx.checkpointNs() + "|" + ctx.taskId() + "|";
        String seed = scope + toolCallSeq + "|" + (functionName == null ? "" : functionName);
        return "tkt_esc_" + Hashes.sha256Hex(seed).substring(0, 20);
    }

    private static String resolveInitiatorActorId(ToolInvocation invocation) {
        if (invocation.nodeContext() == null || invocation.nodeContext().storeAccessContext() == null) {
            return null;
        }
        return invocation.nodeContext().storeAccessContext().actorId();
    }

    private Optional<ApprovalOverrideRule> findEscalatedRule(ToolInvocation effective) {
        ApprovalOverrideRule originalRule =
                effective.effectivePolicy().toolPolicy().matchApprovalOverride(
                        effective.toAccessQuery(), effective.proposedArguments(), conditionEvaluator)
                        .orElse(null);
        ApprovalOverrideRule currentRule =
                effective.effectivePolicy().toolPolicy().matchApprovalOverride(
                        effective.toAccessQuery(), effective.arguments(), conditionEvaluator)
                        .orElse(null);
        if (currentRule == null || !currentRule.requireApproval()) {
            return Optional.empty();
        }
        boolean escalated = !effective.approved() || isEscalatedRule(originalRule, currentRule);
        return escalated ? Optional.of(currentRule) : Optional.empty();
    }

    private static ToolApprovalInterruptException buildEscalationInterrupt(
            ToolInvocation effective, ApprovalOverrideRule rule, String id) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("reason", "post_edit_risk_escalation");
        payload.put("tool_id", effective.toolId() == null ? "" : effective.toolId());
        payload.put("function_name", effective.functionName());
        payload.put("proposed_arguments", effective.proposedArguments());
        payload.put("effective_arguments", effective.arguments());
        return new ToolApprovalInterruptException(
                new InterruptSpec(
                        id,
                        InterruptType.TOOL_APPROVAL,
                        payload,
                        ApprovalRoutingInterceptor.stripLockedFields(
                                effective.inputSchema(), effective.lockedFields()),
                        rule.routingPolicy()));
    }

    private static boolean isEscalatedRule(
            @Nullable ApprovalOverrideRule original, ApprovalOverrideRule current) {
        if (original == null || !original.requireApproval()) {
            return true;
        }
        return !java.util.Objects.equals(original.routingPolicy(), current.routingPolicy());
    }
}
