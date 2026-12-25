package com.athena.graph.middleware.tool;

import com.athena.common.Hashes;
import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.graph.checkpoint.entity.ToolEffectLedgerEntity;
import com.athena.graph.checkpoint.enums.ToolEffectStatus;
import com.athena.graph.checkpoint.mapper.ToolEffectLedgerMapper;
import com.athena.graph.core.InterruptSpec;
import com.athena.graph.core.InterruptType;
import com.athena.graph.core.NodeContext;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public final class ToolEffectLedgerSupport {

    private static final Set<String> HIGH_RISK_LEVELS = Set.of("write", "high", "external_write");

    private final ToolEffectLedgerMapper mapper;
    private final GraphArtifactStore artifactStore;

    public ToolEffectLedgerSupport(
            ToolEffectLedgerMapper mapper, GraphArtifactStore artifactStore) {
        this.mapper = Objects.requireNonNull(mapper, "mapper");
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

    public ToolInvocationResult executeWithLedger(
            ToolInvocation invocation, ToolExecutionPort port) {
        NodeContext ctx = invocation.nodeContext();
        String key = idempotencyKey(ctx, invocation.toolCallSeq());
        ToolEffectLedgerEntity existing = mapper.selectById(key);
        if (existing != null) {
            return handleExistingEntry(existing, invocation, key);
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

        ToolInvocationResult result = port.execute(invocation);
        entry.setStatus(result.success() ? ToolEffectStatus.COMMITTED : ToolEffectStatus.FAILED);
        entry.setResultRef(result.artifactRef() == null ? null : result.artifactRef().artifactId());
        entry.setUpdatedAt(Instant.now());
        mapper.updateById(entry);
        return result;
    }

    private ToolInvocationResult handleExistingEntry(
            ToolEffectLedgerEntity existing, ToolInvocation invocation, String key) {
        NodeContext ctx = invocation.nodeContext();
        if (existing.getStatus() == ToolEffectStatus.COMMITTED) {
            String content = existing.getResultRef() != null && artifactStore != null
                    ? artifactStore.readText(ctx.threadId(), existing.getResultRef()).orElse("")
                    : "";
            return ToolInvocationResult.ok(
                    content,
                    Map.of("status", "ok", "replayed_from_ledger", true, "idempotency_key", key));
        }
        if (existing.getStatus() == ToolEffectStatus.IN_FLIGHT && isHighRisk(invocation.sideEffectLevel())) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("idempotency_key", key);
            payload.put("tool_id", invocation.toolId() == null ? "" : invocation.toolId());
            payload.put("function_name", invocation.functionName());
            payload.put("reason", "Previous execution remained IN_FLIGHT during recovery");
            throw new ToolApprovalInterruptException(
                    new InterruptSpec(
                            "tkt_unk_" + key.substring(0, 20),
                            InterruptType.UNKNOWN_SIDE_EFFECT_CONFIRM,
                            payload,
                            Map.of(),
                            Map.of("mode", "SESSION_OWNER")));
        }
        return ToolInvocationResult.error(
                "tool_effect_ledger_state_conflict",
                "Tool effect already recorded with status: " + existing.getStatus());
    }

    private static boolean isHighRisk(String sideEffectLevel) {
        return sideEffectLevel != null && HIGH_RISK_LEVELS.contains(sideEffectLevel.trim().toLowerCase());
    }
}
