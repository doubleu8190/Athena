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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** 工具审批闸门，根据工具声明与能力策略中的审批覆盖规则决定是否生成审批中断。 */
public final class ToolApprovalGate {

    private static final String KEY_TOOL_ID = "tool_id";
    private static final String KEY_FUNCTION_NAME = "function_name";
    private static final String KEY_PROTOCOL_TOOL_CALL_ID = "protocol_tool_call_id";
    private static final String KEY_TOOL_KIND = "tool_kind";
    private static final String KEY_ORDINAL = "ordinal";
    private static final String KEY_PROPOSED_ARGUMENTS = "proposed_arguments";
    private static final String KEY_EFFECTIVE_ARGUMENTS = "effective_arguments";
    private static final String SCHEMA_KEY_PROPERTIES = "properties";
    private static final String SCHEMA_KEY_REQUIRED = "required";
    private static final String DOMAIN_TOOL_APPROVAL = "tool_approval";
    private static final String TICKET_PREFIX = "tkt_";
    private static final int TICKET_HASH_LENGTH = 24;

    private final @Nullable ApprovalConditionEvaluator conditionEvaluator;
    private final ToolAuditRecorder auditRecorder;

    /**
     * 构造审批闸门实例。
     *
     * @param conditionEvaluator 可选的审批条件求值器；为 {@code null} 时按策略静态匹配
     * @param auditRecorder 可选的审计记录器；为 {@code null} 时使用新建实例
     */
    public ToolApprovalGate(
            @Nullable ApprovalConditionEvaluator conditionEvaluator,
            @Nullable ToolAuditRecorder auditRecorder) {
        this.conditionEvaluator = conditionEvaluator;
        this.auditRecorder = auditRecorder == null ? new ToolAuditRecorder() : auditRecorder;
    }

    /**
     * 检查工具调用是否需要人工审批；若需要审批则记录待审批审计并返回中断规范。
     *
     * @param invocation 待检查的工具调用上下文
     * @return 需要审批时返回 {@link InterruptSpec}；无需审批或已获批时返回 {@code null}
     */
    @SuppressWarnings("null")
    @Nullable
    public InterruptSpec checkApproval(ToolInvocation invocation) {
        Optional<ApprovalOverrideRule> override =
                invocation
                        .effectivePolicy()
                        .toolPolicy()
                        .matchApprovalOverride(
                                invocation.toAccessQuery(),
                                invocation.arguments(),
                                conditionEvaluator);
        boolean requireApproval =
                override.map(ApprovalOverrideRule::requireApproval)
                        .orElse(invocation.requiresApproval());

        if (!requireApproval || invocation.approved()) {
            return null;
        }

        Map<String, Object> editableSchema =
                stripLockedFields(invocation.inputSchema(), invocation.lockedFields());
        String interruptId =
                interruptIdFor(
                        invocation.nodeContext(),
                        invocation.toolCallSeq(),
                        invocation.functionName());
        Map<String, Object> payload = buildApprovalPayload(invocation);

        auditRecorder.recordPendingApproval(invocation);

        return new InterruptSpec(interruptId, InterruptType.TOOL_APPROVAL, payload, editableSchema);
    }

    /**
     * 计算工具审批中断的确定性票据标识。
     *
     * @param ctx 当前节点执行上下文；可为 {@code null}
     * @param toolCallSeq 同一任务内的工具调用序号
     * @param functionName 工具函数名称；可为 {@code null}
     * @return 以 {@code tkt_} 开头的确定性审批中断标识
     */
    public static String interruptIdFor(
            @Nullable NodeContext ctx, int toolCallSeq, @Nullable String functionName) {
        String op = toolCallSeq + "|" + (functionName == null ? "" : functionName);
        if (ctx == null) {
            return TICKET_PREFIX
                    + Hashes.sha256Hex(DOMAIN_TOOL_APPROVAL + "|" + op)
                            .substring(0, TICKET_HASH_LENGTH);
        }
        return ctx.idempotencyScope()
                .derivePrefixedKey(
                        new PrefixedKeySpec(
                                TICKET_PREFIX,
                                DOMAIN_TOOL_APPROVAL,
                                ctx.runId() + "|" + op,
                                TICKET_HASH_LENGTH));
    }

    static Map<String, Object> stripLockedFields(
            Map<String, Object> inputSchema, Set<String> lockedFields) {
        if (inputSchema == null || inputSchema.isEmpty()) {
            return Map.of();
        }
        if (lockedFields == null || lockedFields.isEmpty()) {
            return inputSchema;
        }
        Map<String, Object> editable = new LinkedHashMap<>(inputSchema);
        Object rawProps = inputSchema.get(SCHEMA_KEY_PROPERTIES);
        if (rawProps instanceof Map<?, ?> propsMap) {
            Map<String, Object> filteredProps = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : propsMap.entrySet()) {
                String key = String.valueOf(entry.getKey());
                if (!lockedFields.contains(key)) {
                    filteredProps.put(key, entry.getValue());
                }
            }
            editable.put(SCHEMA_KEY_PROPERTIES, filteredProps);
        }
        Object rawReq = inputSchema.get(SCHEMA_KEY_REQUIRED);
        if (rawReq instanceof List<?> reqList) {
            editable.put(
                    SCHEMA_KEY_REQUIRED,
                    reqList.stream()
                            .filter(item -> !lockedFields.contains(String.valueOf(item)))
                            .toList());
        }
        return editable;
    }

    private static Map<String, Object> buildApprovalPayload(ToolInvocation invocation) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(KEY_TOOL_ID, invocation.toolId() == null ? "" : invocation.toolId());
        payload.put(
                KEY_FUNCTION_NAME,
                invocation.functionName() == null ? "" : invocation.functionName());
        if (invocation.protocolToolCallId() != null && !invocation.protocolToolCallId().isBlank()) {
            payload.put(KEY_PROTOCOL_TOOL_CALL_ID, invocation.protocolToolCallId());
        }
        payload.put(KEY_TOOL_KIND, invocation.toolKind());
        payload.put(KEY_ORDINAL, invocation.ordinal());
        payload.put(KEY_PROPOSED_ARGUMENTS, invocation.proposedArguments());
        payload.put(KEY_EFFECTIVE_ARGUMENTS, invocation.arguments());
        if (!invocation.approvalMetadata().isEmpty()) {
            payload.putAll(invocation.approvalMetadata());
        }
        return payload;
    }
}
