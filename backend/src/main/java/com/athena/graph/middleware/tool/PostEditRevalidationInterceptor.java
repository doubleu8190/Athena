package com.athena.graph.middleware.tool;

import com.athena.common.Hashes;
import com.athena.graph.core.CapabilityPolicy.ApprovalOverrideRule;
import com.athena.graph.core.InterruptSpec;
import com.athena.graph.core.InterruptType;
import com.athena.graph.middleware.tool.IdentityParamBindingInterceptor.BoundArguments;
import com.athena.graph.middleware.tool.IdentityParamBindingInterceptor.IdentityBindingPort;
import com.athena.graph.middleware.tool.PolicyIntersectionInterceptor.ResourceAccessPort;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

public final class PostEditRevalidationInterceptor implements ToolInterceptor {

    @FunctionalInterface
    public interface SchemaValidationPort {
        String validate(Map<String, Object> arguments, Map<String, Object> schema);
    }

    private final SchemaValidationPort schemaValidator;
    private final IdentityBindingPort identityBindingPort;
    private final ResourceAccessPort resourceAccessPort;

    public PostEditRevalidationInterceptor(
            SchemaValidationPort schemaValidator,
            IdentityBindingPort identityBindingPort,
            ResourceAccessPort resourceAccessPort) {
        this.schemaValidator = schemaValidator;
        this.identityBindingPort = identityBindingPort;
        this.resourceAccessPort = resourceAccessPort;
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

        String actorId = effective.nodeContext() != null && effective.nodeContext().storeAccessContext() != null
                ? effective.nodeContext().storeAccessContext().actorId()
                : null;
        if (resourceAccessPort != null && !resourceAccessPort.canAccess(actorId, effective)) {
            return ToolInvocationResult.error(
                    "post_edit_access_denied",
                    "修订后参数超出当前发起人资源访问权限。");
        }

        Optional<ApprovalOverrideRule> escalated =
                effective.effectivePolicy().matchApprovalOverride(
                        effective.toAccessQuery(), effective.arguments());
        if (escalated.isPresent() && escalated.get().requireApproval() && !effective.approved()) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("reason", "post_edit_risk_escalation");
            payload.put("tool_id", effective.toolId() == null ? "" : effective.toolId());
            payload.put("function_name", effective.functionName());
            payload.put("effective_arguments", effective.arguments());
            String id = "tkt_esc_" + Hashes.sha256Hex(effective.functionName() + "|" + effective.arguments())
                    .substring(0, 20);
            throw new ToolApprovalInterruptException(
                    new InterruptSpec(
                            id,
                            InterruptType.TOOL_APPROVAL,
                            payload,
                            ApprovalRoutingInterceptor.stripLockedFields(
                                    effective.inputSchema(), effective.lockedFields()),
                            escalated.get().routingPolicy()));
        }

        return next.proceed(effective);
    }
}
