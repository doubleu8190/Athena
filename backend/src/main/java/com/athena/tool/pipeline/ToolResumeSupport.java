package com.athena.tool.pipeline;

import com.athena.graph.core.NodeContext;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

public final class ToolResumeSupport {

    public enum TerminalDecision {
        NONE,
        REJECTED,
        EXPIRED
    }

    public record ResolvedToolResume(
            ToolInvocation invocation,
            Object effectiveResumeRaw,
            TerminalDecision terminalDecision) {}

    private ToolResumeSupport() {}

    public static Object findPrimaryResumePayload(
            NodeContext ctx, int toolCallSeq, String functionName, String protocolCallId) {
        if (ctx == null) {
            return null;
        }
        String interruptId = ToolApprovalGate.interruptIdFor(ctx, toolCallSeq, functionName);
        Object resumeRaw = ctx.resumePayloadFor(interruptId);
        if (resumeRaw == null && protocolCallId != null && !protocolCallId.isBlank()) {
            resumeRaw = ctx.resumePayloadFor(protocolCallId);
        }
        return resumeRaw;
    }

    public static ResolvedToolResume resolve(
            ToolInvocation base,
            NodeContext ctx,
            int toolCallSeq,
            String functionName,
            String protocolCallId) {
        Object primaryResume =
                findPrimaryResumePayload(ctx, toolCallSeq, functionName, protocolCallId);
        TerminalDecision primaryTerminal = terminalDecisionOf(primaryResume);
        if (primaryTerminal != TerminalDecision.NONE) {
            return new ResolvedToolResume(base, primaryResume, primaryTerminal);
        }
        ToolInvocation current = applyResumeDecision(base, primaryResume);
        Object effectiveResume = primaryResume;

        if (current.resumedAfterEdit() && ctx != null) {
            String escId =
                    ToolPostEditValidator.escalationInterruptIdFor(ctx, toolCallSeq, functionName);
            Object escResume = ctx.resumePayloadFor(escId);
            if (escResume != null) {
                TerminalDecision escTerminal = terminalDecisionOf(escResume);
                if (escTerminal != TerminalDecision.NONE) {
                    return new ResolvedToolResume(current, escResume, escTerminal);
                }
                current = applyResumeDecision(current, escResume);
                effectiveResume = escResume;
            }
        }
        return new ResolvedToolResume(current, effectiveResume, TerminalDecision.NONE);
    }

    public static ToolInvocation applyResumeDecision(ToolInvocation base, Object resumeRaw) {
        if (!(resumeRaw instanceof Map<?, ?> map)) {
            return base;
        }
        String decision = extractDecision(map);
        boolean approved = "approved".equals(decision) || "edited_approved".equals(decision);
        if (!approved) {
            return base;
        }
        boolean edited =
                "edited_approved".equals(decision)
                        && map.get("edited_arguments") instanceof Map<?, ?>;
        Map<String, Object> effectiveArgs = base.arguments();
        if (edited) {
            Map<String, Object> editedMap = new LinkedHashMap<>();
            ((Map<?, ?>) map.get("edited_arguments"))
                    .forEach((k, v) -> editedMap.put(String.valueOf(k), v));
            effectiveArgs = editedMap;
        }
        String approvedBy = map.get("approved_by") instanceof String s ? s : base.approvedBy();
        Instant approvedAt = parseInstant(map.get("resolved_at"), base.approvedAt());
        Map<String, Object> mergedMeta = new LinkedHashMap<>(base.approvalMetadata());
        if (map.get("ticket_id") instanceof String ticketId && !ticketId.isBlank()) {
            mergedMeta.put("ticket_id", ticketId);
        }
        return new ToolInvocation(
                base.toolId(),
                base.functionName(),
                base.protocolToolCallId(),
                base.toolKind(),
                base.ordinal(),
                base.serverId(),
                base.tags(),
                base.sideEffectLevel(),
                base.requiresApproval(),
                base.approvalWorkflowAccess(),
                base.inputSchema(),
                effectiveArgs,
                base.proposedArguments(),
                mergedMeta,
                base.lockedFields(),
                true,
                edited || base.resumedAfterEdit(),
                approvedBy,
                approvedAt,
                base.effectivePolicy(),
                base.nodeContext(),
                base.toolCallSeq(),
                base.circuitBreakerState(),
                base.supportsIdempotencyKey(),
                base.idempotencyKey());
    }

    public static boolean isRejectedDecision(Object resumeRaw) {
        return "rejected".equals(extractDecision(resumeRaw));
    }

    public static boolean isExpiredDecision(Object resumeRaw) {
        return "expired".equals(extractDecision(resumeRaw));
    }

    public static TerminalDecision terminalDecisionOf(Object resumeRaw) {
        if (isRejectedDecision(resumeRaw)) {
            return TerminalDecision.REJECTED;
        }
        if (isExpiredDecision(resumeRaw)) {
            return TerminalDecision.EXPIRED;
        }
        return TerminalDecision.NONE;
    }

    private static String extractDecision(Object resumeRaw) {
        if (resumeRaw instanceof Map<?, ?> map && map.get("decision") instanceof String s) {
            return s.trim().toLowerCase(Locale.ROOT);
        }
        return "";
    }

    private static Instant parseInstant(Object raw, Instant fallback) {
        if (raw instanceof Instant instant) {
            return instant;
        }
        if (raw instanceof String s && !s.isBlank()) {
            try {
                return Instant.parse(s.trim());
            } catch (Exception ignored) {
                return fallback;
            }
        }
        return fallback;
    }
}
