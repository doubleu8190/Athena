package com.athena.tool.pipeline;

import com.athena.common.Hashes;
import com.athena.graph.artifact.ArtifactRef;
import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.graph.core.GraphCancelledException;
import com.athena.graph.core.GraphLeaseLostException;
import com.athena.graph.core.GraphShutdownException;
import com.athena.graph.core.InterruptSpec;
import com.athena.graph.core.InterruptType;
import com.athena.graph.core.NodeContext;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class ToolEffectLedgerSupport {

    private static final Set<String> HIGH_RISK_LEVELS = Set.of("write", "high", "external_write");

    private final ToolEffectLedgerMapper mapper;
    private final GraphArtifactStore artifactStore;

    public ToolEffectLedgerSupport(ToolEffectLedgerMapper mapper, GraphArtifactStore artifactStore) {
        this.mapper = mapper;
        this.artifactStore = artifactStore;
    }

    public static String idempotencyKey(NodeContext ctx, int toolCallSeq) {
        String raw = ctx.threadId()
                + "|"
                + ctx.checkpointNs()
                + "|"
                + ctx.checkpointId()
                + "|"
                + ctx.taskId()
                + "|"
                + toolCallSeq;
        return Hashes.sha256Hex(raw);
    }

    public static String unknownSideEffectInterruptId(String idempotencyKey) {
        return "tkt_unk_" + idempotencyKey.substring(0, Math.min(20, idempotencyKey.length()));
    }

    public ToolExecutionOutcome executeWithLedger(ToolInvocation invocation, ToolExecutionPort port) {
        NodeContext ctx = invocation.nodeContext();
        String key = idempotencyKey(ctx, invocation.toolCallSeq());
        ToolEffectLedgerEntity existing = mapper.selectById(key);
        if (existing != null) {
            return handleExistingEntry(existing, invocation, port, key);
        }

        Instant now = Instant.now();
        ToolEffectLedgerEntity entry = new ToolEffectLedgerEntity();
        entry.setIdempotencyKey(key);
        entry.setThreadId(ctx.threadId());
        entry.setRunId(ctx.runId());
        entry.setCheckpointNs(ctx.checkpointNs());
        entry.setToolId(invocation.toolId() == null ? invocation.functionName() : invocation.toolId());
        entry.setStatus(ToolEffectStatus.IN_FLIGHT);
        entry.setCreatedAt(now);
        entry.setUpdatedAt(now);
        mapper.insert(entry);

        return executeAndRecord(entry, invocation, port, key);
    }

    private ToolExecutionOutcome executeAndRecord(
            ToolEffectLedgerEntity entry,
            ToolInvocation invocation,
            ToolExecutionPort port,
            String key) {
        NodeContext ctx = invocation.nodeContext();
        ToolInvocationResult result;
        try {
            result = port.execute(invocation);
        } catch (GraphLeaseLostException | GraphShutdownException | GraphCancelledException e) {
            throw e;
        } catch (RuntimeException e) {
            if (!isHighRisk(invocation.sideEffectLevel())) {
                entry.setStatus(ToolEffectStatus.FAILED);
                entry.setUpdatedAt(Instant.now());
                mapper.updateById(entry);
            }
            throw e;
        }
        if (result == null) {
            entry.setStatus(ToolEffectStatus.FAILED);
            entry.setUpdatedAt(Instant.now());
            mapper.updateById(entry);
            return ToolExecutionOutcome.completed(
                    ToolInvocationResult.error("tool_execution_null_result", "工具执行未返回结果。"));
        }
        entry.setStatus(result.success() ? ToolEffectStatus.COMMITTED : ToolEffectStatus.FAILED);
        if (result.success()) {
            String resultRef = persistResultRef(ctx, result, key);
            entry.setResultRef(resultRef);
        }
        entry.setUpdatedAt(Instant.now());
        mapper.updateById(entry);
        return ToolExecutionOutcome.completed(result);
    }

    private ToolExecutionOutcome handleExistingEntry(
            ToolEffectLedgerEntity existing,
            ToolInvocation invocation,
            ToolExecutionPort port,
            String key) {
        NodeContext ctx = invocation.nodeContext();
        if (existing.getStatus() == ToolEffectStatus.COMMITTED) {
            String content = existing.getResultRef() != null && artifactStore != null
                    ? artifactStore.readText(ctx.threadId(), existing.getResultRef()).orElse("")
                    : "";
            return ToolExecutionOutcome.completed(
                    ToolInvocationResult.ok(
                            content,
                            Map.of("status", "ok", "replayed_from_ledger", true, "idempotency_key", key)));
        }
        if (existing.getStatus() == ToolEffectStatus.IN_FLIGHT && isHighRisk(invocation.sideEffectLevel())) {
            String ticketId = unknownSideEffectInterruptId(key);
            Object resumeRaw = ctx == null ? null : ctx.resumePayloadFor(ticketId);
            if (resumeRaw == null) {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("idempotency_key", key);
                payload.put("tool_id", invocation.toolId() == null ? "" : invocation.toolId());
                payload.put("function_name", invocation.functionName());
                payload.put("reason", "Previous execution remained IN_FLIGHT during recovery");
                return ToolExecutionOutcome.interrupted(
                        new InterruptSpec(
                                ticketId,
                                InterruptType.UNKNOWN_SIDE_EFFECT_CONFIRM,
                                payload,
                                Map.of(),
                                Map.of("mode", "SESSION_OWNER")));
            }
            return handleUnknownSideEffectResume(existing, invocation, port, key, resumeRaw);
        }
        if (existing.getStatus() == ToolEffectStatus.IN_FLIGHT) {
            return executeAndRecord(existing, invocation, port, key);
        }
        return ToolExecutionOutcome.completed(
                ToolInvocationResult.error(
                        "tool_effect_ledger_state_conflict",
                        "Tool effect already recorded with status: " + existing.getStatus()));
    }

    private ToolExecutionOutcome handleUnknownSideEffectResume(
            ToolEffectLedgerEntity existing,
            ToolInvocation invocation,
            ToolExecutionPort port,
            String key,
            Object resumeRaw) {
        String decision = extractDecision(resumeRaw);
        if ("retry".equals(decision) || "re_execute".equals(decision)) {
            existing.setUpdatedAt(Instant.now());
            mapper.updateById(existing);
            return executeAndRecord(existing, invocation, port, key);
        }
        if ("rejected".equals(decision)
                || "reject".equals(decision)
                || "abort".equals(decision)
                || "cancel".equals(decision)
                || "expired".equals(decision)) {
            existing.setStatus(ToolEffectStatus.FAILED);
            existing.setUpdatedAt(Instant.now());
            mapper.updateById(existing);
            return ToolExecutionOutcome.completed(
                    ToolInvocationResult.error(
                            "unknown_side_effect_aborted",
                            "不确定副作用工具调用已被中止或超时放弃。"));
        }
        String confirmedText = extractConfirmedText(resumeRaw);
        String resultRef = null;
        if (artifactStore != null && invocation.nodeContext() != null) {
            ArtifactRef ref = artifactStore.storeText(
                    invocation.nodeContext().threadId(),
                    confirmedText,
                    "text/plain",
                    GraphArtifactStore.DEFAULT_SUMMARY_MAX_CHARS);
            resultRef = ref.artifactId();
        }
        existing.setStatus(ToolEffectStatus.COMMITTED);
        existing.setResultRef(resultRef);
        existing.setUpdatedAt(Instant.now());
        mapper.updateById(existing);
        return ToolExecutionOutcome.completed(
                ToolInvocationResult.ok(
                        confirmedText,
                        Map.of("status", "ok", "confirmed_side_effect", true, "idempotency_key", key)));
    }

    private String persistResultRef(NodeContext ctx, ToolInvocationResult result, String key) {
        if (result.artifactRef() != null && result.artifactRef().artifactId() != null) {
            return result.artifactRef().artifactId();
        }
        if (artifactStore == null || ctx == null) {
            return null;
        }
        String text = result.outputText() == null ? "" : result.outputText();
        ArtifactRef ref = artifactStore.storeText(
                ctx.threadId(),
                text,
                "text/plain",
                GraphArtifactStore.DEFAULT_SUMMARY_MAX_CHARS);
        return ref.artifactId();
    }

    private static String extractDecision(Object resumeRaw) {
        if (resumeRaw instanceof Map<?, ?> map) {
            for (String nestedKey : new String[] { "edited_arguments", "edited_payload" }) {
                if (map.get(nestedKey) instanceof Map<?, ?> nested) {
                    String nestedDecision = firstNonBlankLower(nested, "action", "decision");
                    if (nestedDecision != null) {
                        return nestedDecision;
                    }
                }
            }
            String topDecision = firstNonBlankLower(map, "action", "decision");
            if (topDecision != null) {
                return topDecision;
            }
        }
        if (resumeRaw instanceof String s && !s.isBlank()) {
            return s.trim().toLowerCase(Locale.ROOT);
        }
        return "approved";
    }

    private static String firstNonBlankLower(Map<?, ?> map, String... keys) {
        for (String key : keys) {
            if (map.get(key) instanceof String s && !s.isBlank()) {
                return s.trim().toLowerCase(Locale.ROOT);
            }
        }
        return null;
    }

    private static String extractConfirmedText(Object resumeRaw) {
        if (resumeRaw instanceof Map<?, ?> map) {
            for (String nestedKey : new String[] { "edited_arguments", "edited_payload" }) {
                if (map.get(nestedKey) instanceof Map<?, ?> nested) {
                    for (String field : new String[] { "result_text", "output", "comment" }) {
                        if (nested.get(field) instanceof String s && !s.isBlank()) {
                            return s;
                        }
                    }
                }
            }
            for (String field : new String[] { "result_text", "output", "comment" }) {
                if (map.get(field) instanceof String s && !s.isBlank()) {
                    return s;
                }
            }
        }
        return "操作已由用户确认完成，跳过重复执行。";
    }

    private static boolean isHighRisk(String sideEffectLevel) {
        return sideEffectLevel != null && HIGH_RISK_LEVELS.contains(sideEffectLevel.trim().toLowerCase());
    }
}
