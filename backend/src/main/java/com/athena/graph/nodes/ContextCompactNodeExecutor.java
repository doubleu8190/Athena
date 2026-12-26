package com.athena.graph.nodes;

import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.graph.context.CanonicalHistoryEntry;
import com.athena.graph.context.CompactionPolicy;
import com.athena.graph.context.ContextCompactionNode;
import com.athena.graph.context.ContextProjector;
import com.athena.graph.context.EpisodeSummarizer;
import com.athena.graph.core.NodeAction;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeOutcome;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.declarative.GraphSpecModels.NodeSpec;
import com.athena.graph.runtime.StreamMode;
import com.athena.llm.client.TokenCounter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class ContextCompactNodeExecutor {

    private ContextCompactNodeExecutor() {
    }

    public static NodeAction create(NodeSpec spec) {
        Map<String, Object> cfg = spec.config() == null ? Map.of() : spec.config();
        String outputChannel = cfg.get("output_channel") instanceof String s && !s.isBlank()
                ? s.trim()
                : ContextCompactionNode.WORKING_CONTEXT_CHANNEL;
        double triggerRatio = clampRatio(cfg.get("trigger_ratio"), 0.75, 0.1, 0.99);
        double targetRatio = clampRatio(cfg.get("target_ratio"), 0.50, 0.05, triggerRatio - 0.01);
        int minRecent = cfg.get("preserve_recent_turns") instanceof Number n ? Math.max(1, n.intValue()) : 4;
        int windowTokens = cfg.get("context_window_tokens") instanceof Number n ? Math.max(1024, n.intValue()) : 32768;
        CompactionPolicy policy = new CompactionPolicy(
                windowTokens, triggerRatio, targetRatio, GraphArtifactStore.DEFAULT_OFFLOAD_THRESHOLD_BYTES, minRecent);
        return (state, ctx) -> execute(spec.id(), outputChannel, policy, state, ctx);
    }

    private static NodeOutcome execute(
            String nodeId,
            String outputChannel,
            CompactionPolicy policy,
            NodeStateView state,
            NodeContext ctx) {
        Object rawHistory = state.get(ContextCompactionNode.CANONICAL_HISTORY_CHANNEL);
        boolean hasTypedHistory = rawHistory instanceof List<?> list
                && !list.isEmpty()
                && list.getFirst() instanceof CanonicalHistoryEntry;
        if (hasTypedHistory) {
            ContextCompactionNode delegate = new ContextCompactionNode(
                    policy,
                    new TokenCounter(),
                    new ContextProjector(),
                    ctx.artifactStore(),
                    EpisodeSummarizer.DETERMINISTIC,
                    "",
                    "");
            NodeOutcome outcome = delegate.execute(state, ctx);
            if (outcome instanceof StateUpdate update && !update.writes().isEmpty()) {
                Map<String, Object> writes = new LinkedHashMap<>(update.writes());
                if (!ContextCompactionNode.WORKING_CONTEXT_CHANNEL.equals(outputChannel)
                        && writes.containsKey(ContextCompactionNode.WORKING_CONTEXT_CHANNEL)) {
                    writes.put(outputChannel, writes.get(ContextCompactionNode.WORKING_CONTEXT_CHANNEL));
                }
                emitCompactionTrace(ctx, nodeId, "delegated", policy);
                return new StateUpdate(writes);
            }
            emitCompactionTrace(ctx, nodeId, "noop", policy);
            return StateUpdate.empty();
        }
        emitCompactionTrace(ctx, nodeId, "noop", policy);
        Object current = state.get(outputChannel);
        if (current == null) {
            return new StateUpdate(Map.of(outputChannel, Map.of("compacted", false, "stage", "noop")));
        }
        return StateUpdate.empty();
    }

    private static void emitCompactionTrace(
            NodeContext ctx, String nodeId, String stage, CompactionPolicy policy) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("stage", stage);
        payload.put("trigger_ratio", policy.triggerRatio());
        payload.put("target_ratio", policy.targetRatio());
        payload.put("min_recent_entries", policy.minRecentEntries());
        ctx.streamSink().emit(
                StreamMode.TRACE, "compaction_applied", ctx.checkpointNs(), ctx.superstep(), nodeId, payload);
    }

    private static double clampRatio(Object raw, double fallback, double min, double max) {
        double value = raw instanceof Number n ? n.doubleValue() : fallback;
        return Math.max(min, Math.min(max, value));
    }
}
