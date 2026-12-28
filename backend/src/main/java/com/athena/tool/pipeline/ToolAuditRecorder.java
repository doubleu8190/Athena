package com.athena.tool.pipeline;

import com.athena.common.Ids;
import com.athena.graph.core.NodeContext;
import com.athena.graph.middleware.StepTelemetryCollector;
import com.athena.graph.middleware.ToolAuditRecord;
import org.springframework.lang.Nullable;

/**
 * 工具调用审计记录器，负责向节点遥测收集器写入待审批与已完成审计记录。
 */
public final class ToolAuditRecorder {

    private static final String AUDIT_ID_PREFIX = "aud";
    private static final String STATUS_PENDING_APPROVAL = "PENDING_APPROVAL";
    private static final String STATUS_COMPLETED = "COMPLETED";
    private static final String STATUS_FAILED = "FAILED";
    private static final String META_KEY_TICKET_ID = "ticket_id";
    private static final String OUTCOME_KEY_SUMMARY = "summary";
    private static final int MAX_OUTPUT_CHARS = 4000;
    private static final int MAX_SUMMARY_CHARS = 500;
    private static final int MAX_FALLBACK_SUMMARY_CHARS = 300;

    /**
     * 记录工具进入人工审批挂起状态的审计条目。
     *
     * @param invocation 触发审批的工具调用上下文
     */
    public void recordPendingApproval(ToolInvocation invocation) {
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
                        Ids.newId(AUDIT_ID_PREFIX),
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
                        STATUS_PENDING_APPROVAL,
                        null,
                        null));
    }

    /**
     * 记录工具执行完成（成功或失败）后的审计条目。
     *
     * @param invocation 工具调用上下文
     * @param result     工具执行结果
     */
    public void recordCompleted(ToolInvocation invocation, ToolInvocationResult result) {
        NodeContext ctx = invocation.nodeContext();
        if (ctx == null) {
            return;
        }
        StepTelemetryCollector collector = ctx.telemetryCollector();
        if (collector == null) {
            return;
        }
        String summaryText = extractSummary(result);
        String outputText = truncateText(result.outputText(), MAX_OUTPUT_CHARS);
        String ticketId = invocation.approvalMetadata().get(META_KEY_TICKET_ID) instanceof String s && !s.isBlank()
                ? s
                : null;
        collector.recordToolAudit(
                new ToolAuditRecord(
                        Ids.newId(AUDIT_ID_PREFIX),
                        ctx.checkpointNs(),
                        invocation.toolId() == null ? invocation.functionName() : invocation.toolId(),
                        invocation.protocolToolCallId(),
                        invocation.functionName(),
                        invocation.toolKind(),
                        invocation.ordinal(),
                        invocation.proposedArguments(),
                        invocation.approved() ? invocation.arguments() : null,
                        invocation.approvedBy(),
                        invocation.approvedAt(),
                        ticketId,
                        result.artifactRef() == null ? null : result.artifactRef().artifactId(),
                        summaryText,
                        outputText,
                        result.success() ? STATUS_COMPLETED : STATUS_FAILED,
                        result.durationMs(),
                        result.errorCode()));
    }

    @Nullable
    private static String extractSummary(ToolInvocationResult result) {
        if (result.outcome() != null && result.outcome().get(OUTCOME_KEY_SUMMARY) instanceof String s && !s.isBlank()) {
            return truncateText(s, MAX_SUMMARY_CHARS);
        }
        if (result.artifactRef() != null && result.artifactRef().summary() != null) {
            return truncateText(result.artifactRef().summary(), MAX_SUMMARY_CHARS);
        }
        return truncateText(result.outputText(), MAX_FALLBACK_SUMMARY_CHARS);
    }

    @Nullable
    private static String truncateText(@Nullable String text, int maxChars) {
        if (text == null || text.length() <= maxChars) {
            return text;
        }
        return text.substring(0, maxChars);
    }
}
