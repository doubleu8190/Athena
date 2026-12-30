package com.athena.tool.pipeline;

import com.athena.common.Hashes;
import com.athena.common.policy.ApprovalConditionEvaluator;
import com.athena.common.policy.ApprovalOverrideRule;
import com.athena.graph.core.InterruptSpec;
import com.athena.graph.core.InterruptType;
import com.athena.graph.core.NodeContext;
import com.athena.graph.runtime.IdempotencyScope.PrefixedKeySpec;

import org.springframework.lang.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** 人工修订参数后的重校验器，依次执行 Schema 校验、身份重绑定、发起人权限复核与升级审批检测。 */
public final class ToolPostEditValidator {

    private static final String ERROR_SCHEMA_INVALID = "post_edit_schema_invalid";
    private static final String ERROR_ACCESS_DENIED = "post_edit_access_denied";
    private static final String ERROR_ESCALATION_DENIED = "post_edit_escalation_denied";
    private static final String REASON_RISK_ESCALATION = "post_edit_risk_escalation";
    private static final String KEY_REASON = "reason";
    private static final String KEY_TOOL_ID = "tool_id";
    private static final String KEY_FUNCTION_NAME = "function_name";
    private static final String KEY_PROPOSED_ARGUMENTS = "proposed_arguments";
    private static final String KEY_EFFECTIVE_ARGUMENTS = "effective_arguments";
    private static final String ESCALATION_TICKET_PREFIX = "tkt_esc_";
    private static final int ESCALATION_HASH_LENGTH = 20;

    private final @Nullable SchemaValidationPort schemaValidator;
    private final @Nullable IdentityBindingPort identityBindingPort;
    private final @Nullable ResourceAccessPort resourceAccessPort;
    private final @Nullable ApprovalConditionEvaluator conditionEvaluator;

    /**
     * 构造修订后重校验器实例。
     *
     * @param schemaValidator 可选的参数 Schema 校验端口
     * @param identityBindingPort 可选的身份参数绑定端口
     * @param resourceAccessPort 可选的资源访问鉴权端口
     * @param conditionEvaluator 可选的审批条件求值器
     */
    public ToolPostEditValidator(
            @Nullable SchemaValidationPort schemaValidator,
            @Nullable IdentityBindingPort identityBindingPort,
            @Nullable ResourceAccessPort resourceAccessPort,
            @Nullable ApprovalConditionEvaluator conditionEvaluator) {
        this.schemaValidator = schemaValidator;
        this.identityBindingPort = identityBindingPort;
        this.resourceAccessPort = resourceAccessPort;
        this.conditionEvaluator = conditionEvaluator;
    }

    /**
     * 对人工修订后的工具调用执行重校验。
     *
     * @param invocation 待重校验的工具调用上下文
     * @return 密封重校验结果，区分通过（含重绑定后的调用）、失败与触发升级审批三种情况
     */
    public RevalidationOutcome revalidate(ToolInvocation invocation) {
        if (!invocation.resumedAfterEdit()) {
            return RevalidationOutcome.passed(invocation);
        }

        if (schemaValidator != null) {
            String error =
                    schemaValidator.validate(invocation.arguments(), invocation.inputSchema());
            if (error != null && !error.isBlank()) {
                return RevalidationOutcome.failed(
                        ToolInvocationResult.error(ERROR_SCHEMA_INVALID, error));
            }
        }

        ToolInvocation effective = invocation;
        if (identityBindingPort != null) {
            BoundArguments rebound = identityBindingPort.bind(effective);
            if (!rebound.ok()) {
                return RevalidationOutcome.failed(
                        ToolInvocationResult.error(rebound.errorCode(), rebound.errorMessage()));
            }
            effective = effective.withBoundArguments(rebound.arguments(), rebound.lockedFields());
        }

        String actorId = resolveInitiatorActorId(effective);
        if (resourceAccessPort != null && !resourceAccessPort.canAccess(actorId, effective)) {
            return RevalidationOutcome.failed(
                    ToolInvocationResult.error(ERROR_ACCESS_DENIED, "修订后参数超出当前发起人资源访问权限。"));
        }

        return evaluateEscalation(effective);
    }

    /**
     * 计算参数修订触发升级审批时的确定性票据标识。
     *
     * @param ctx 当前节点执行上下文；可为 {@code null}
     * @param toolCallSeq 同一任务内的工具调用序号
     * @param functionName 工具函数名称；可为 {@code null}
     * @return 以 {@code tkt_esc_} 开头的确定性升级审批标识
     */
    public static String escalationInterruptIdFor(
            @Nullable NodeContext ctx, int toolCallSeq, @Nullable String functionName) {
        String op = toolCallSeq + "|" + (functionName == null ? "" : functionName);
        if (ctx == null) {
            return ESCALATION_TICKET_PREFIX
                    + Hashes.sha256Hex("tool_escalation|" + op)
                            .substring(0, ESCALATION_HASH_LENGTH);
        }
        return ctx.idempotencyScope()
                .derivePrefixedKey(
                        new PrefixedKeySpec(
                                ESCALATION_TICKET_PREFIX,
                                "tool_escalation",
                                ctx.runId() + "|" + op,
                                ESCALATION_HASH_LENGTH));
    }

    private RevalidationOutcome evaluateEscalation(ToolInvocation effective) {
        ApprovalOverrideRule escalated = findEscalatedRule(effective).orElse(null);
        if (escalated == null) {
            return RevalidationOutcome.passed(effective);
        }
        String escId =
                escalationInterruptIdFor(
                        effective.nodeContext(), effective.toolCallSeq(), effective.functionName());
        Object escResume =
                effective.nodeContext() != null
                        ? effective.nodeContext().resumePayloadFor(escId)
                        : null;
        if (escResume == null) {
            return RevalidationOutcome.escalated(
                    buildEscalationInterrupt(effective, escalated, escId));
        }
        if (ToolResumeSupport.isRejectedDecision(escResume)) {
            return RevalidationOutcome.failed(
                    ToolInvocationResult.error(ERROR_ESCALATION_DENIED, "修订后触发的升级审批已被拒绝。"));
        }
        return RevalidationOutcome.passed(effective);
    }

    @Nullable
    private static String resolveInitiatorActorId(ToolInvocation invocation) {
        if (invocation.nodeContext() == null
                || invocation.nodeContext().storeAccessContext() == null) {
            return null;
        }
        return invocation.nodeContext().storeAccessContext().actorId();
    }

    private Optional<ApprovalOverrideRule> findEscalatedRule(ToolInvocation effective) {
        ApprovalOverrideRule originalRule =
                effective
                        .effectivePolicy()
                        .toolPolicy()
                        .matchApprovalOverride(
                                effective.toAccessQuery(),
                                effective.proposedArguments(),
                                conditionEvaluator)
                        .orElse(null);
        ApprovalOverrideRule currentRule =
                effective
                        .effectivePolicy()
                        .toolPolicy()
                        .matchApprovalOverride(
                                effective.toAccessQuery(),
                                effective.arguments(),
                                conditionEvaluator)
                        .orElse(null);
        if (currentRule == null || !currentRule.requireApproval()) {
            return Optional.empty();
        }
        boolean escalated = !effective.approved() || isEscalatedRule(originalRule, currentRule);
        return escalated ? Optional.of(currentRule) : Optional.empty();
    }

    private static InterruptSpec buildEscalationInterrupt(
            ToolInvocation effective, ApprovalOverrideRule rule, String id) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(KEY_REASON, REASON_RISK_ESCALATION);
        payload.put(KEY_TOOL_ID, effective.toolId() == null ? "" : effective.toolId());
        payload.put(KEY_FUNCTION_NAME, effective.functionName());
        payload.put(KEY_PROPOSED_ARGUMENTS, effective.proposedArguments());
        payload.put(KEY_EFFECTIVE_ARGUMENTS, effective.arguments());
        return new InterruptSpec(
                id,
                InterruptType.TOOL_APPROVAL,
                payload,
                ToolApprovalGate.stripLockedFields(
                        effective.inputSchema(), effective.lockedFields()));
    }

    private static boolean isEscalatedRule(
            @Nullable ApprovalOverrideRule original, ApprovalOverrideRule current) {
        return original == null || !original.requireApproval();
    }

    /** 修订后重校验的密封结果类型。 */
    public sealed interface RevalidationOutcome
            permits RevalidationOutcome.Passed,
                    RevalidationOutcome.Failed,
                    RevalidationOutcome.Escalated {

        /**
         * 重校验通过的结果分支。
         *
         * @param invocation 重绑定后的生效工具调用上下文
         */
        record Passed(ToolInvocation invocation) implements RevalidationOutcome {
            public Passed {
                Objects.requireNonNull(invocation, "invocation");
            }
        }

        /**
         * 重校验失败的结果分支。
         *
         * @param errorResult 拒绝继续执行的错误结果
         */
        record Failed(ToolInvocationResult errorResult) implements RevalidationOutcome {
            public Failed {
                Objects.requireNonNull(errorResult, "errorResult");
            }
        }

        /**
         * 修订后参数触发更高风险审批的结果分支。
         *
         * @param interruptSpec 升级审批中断规范
         */
        record Escalated(InterruptSpec interruptSpec) implements RevalidationOutcome {
            public Escalated {
                Objects.requireNonNull(interruptSpec, "interruptSpec");
            }
        }

        /**
         * 构造通过分支结果。
         *
         * @param invocation 生效的工具调用上下文
         * @return {@link Passed} 实例
         */
        static RevalidationOutcome passed(ToolInvocation invocation) {
            return new Passed(invocation);
        }

        /**
         * 构造失败分支结果。
         *
         * @param errorResult 错误结果
         * @return {@link Failed} 实例
         */
        static RevalidationOutcome failed(ToolInvocationResult errorResult) {
            return new Failed(errorResult);
        }

        /**
         * 构造升级审批分支结果。
         *
         * @param interruptSpec 升级审批中断规范
         * @return {@link Escalated} 实例
         */
        static RevalidationOutcome escalated(InterruptSpec interruptSpec) {
            return new Escalated(interruptSpec);
        }
    }
}
