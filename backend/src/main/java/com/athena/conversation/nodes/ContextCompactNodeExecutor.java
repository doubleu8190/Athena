package com.athena.conversation.nodes;

import com.athena.config.JacksonConfig;
import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.conversation.context.CanonicalHistoryEntry;
import com.athena.conversation.context.CompactionPolicy;
import com.athena.conversation.context.ContextCompactionNode;
import com.athena.conversation.context.ContextProjector;
import com.athena.conversation.context.EpisodeSummarizer;
import com.athena.conversation.context.LlmEpisodeSummarizer;
import com.athena.conversation.context.WorkingContextView;
import com.athena.graph.core.DefaultNodeStateView;
import com.athena.graph.core.NodeAction;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeOutcome;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.declarative.GraphSpecModels.NodeSpec;
import com.athena.graph.runtime.StreamMode;
import com.athena.llm.client.TokenCounter;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class ContextCompactNodeExecutor {

    private ContextCompactNodeExecutor() {
    }

    public static NodeAction create(NodeSpec spec) {
        Map<String, Object> cfg = spec.config() == null ? Map.of() : spec.config();
        String outputChannel = cfg.get("output_channel") instanceof String s && !s.isBlank()
                ? s.trim()
                : ContextCompactionNode.WORKING_CONTEXT_CHANNEL;
        String policyId = cfg.get("compression_policy_id") instanceof String s ? s.trim() : "";
        CompactionPolicy policy = resolvePolicy(policyId, cfg);
        boolean useLlmSummarizer = Boolean.TRUE.equals(cfg.get("use_llm_summarizer"));
        String summarizerProfileId = cfg.get("summarizer_model_profile_id") instanceof String s
                ? s.trim()
                : "";
        return (state, ctx) -> execute(
                spec.id(), outputChannel, policy, useLlmSummarizer, summarizerProfileId, state, ctx);
    }

    private static CompactionPolicy resolvePolicy(String policyId, Map<String, Object> cfg) {
        CompactionPolicy base = switch (policyId.toLowerCase(Locale.ROOT)) {
            case "aggressive" -> new CompactionPolicy(
                    16384, 0.60, 0.35, GraphArtifactStore.DEFAULT_OFFLOAD_THRESHOLD_BYTES, 2);
            case "conservative" -> new CompactionPolicy(
                    65536, 0.85, 0.65, GraphArtifactStore.DEFAULT_OFFLOAD_THRESHOLD_BYTES, 6);
            default -> new CompactionPolicy(
                    32768, 0.75, 0.50, GraphArtifactStore.DEFAULT_OFFLOAD_THRESHOLD_BYTES, 4);
        };
        double triggerRatio = clampRatio(cfg.get("trigger_ratio"), base.triggerRatio(), 0.1, 0.99);
        double targetRatio = clampRatio(
                cfg.get("target_ratio"), base.targetRatio(), 0.05, triggerRatio - 0.01);
        int minRecent = cfg.get("preserve_recent_turns") instanceof Number n
                ? Math.max(1, n.intValue())
                : base.minRecentEntries();
        int windowTokens = cfg.get("context_window_tokens") instanceof Number n
                ? Math.max(1024, n.intValue())
                : base.contextWindowTokens();
        return new CompactionPolicy(
                windowTokens, triggerRatio, targetRatio, base.microOffloadThresholdBytes(), minRecent);
    }

    private static NodeOutcome execute(
            String nodeId,
            String outputChannel,
            CompactionPolicy policy,
            boolean useLlmSummarizer,
            String summarizerProfileId,
            NodeStateView state,
            NodeContext ctx) {
        List<CanonicalHistoryEntry> history = coerceHistory(
                state.get(ContextCompactionNode.CANONICAL_HISTORY_CHANNEL));
        if (!history.isEmpty()) {
            WorkingContextView working = coerceWorkingContext(
                    state.get(ContextCompactionNode.WORKING_CONTEXT_CHANNEL));
            Map<String, Object> typedValues = new LinkedHashMap<>(state.snapshot());
            typedValues.put(ContextCompactionNode.CANONICAL_HISTORY_CHANNEL, history);
            typedValues.put(ContextCompactionNode.WORKING_CONTEXT_CHANNEL, working);
            NodeStateView typedState = new DefaultNodeStateView(
                    typedValues, Map.of(), state.inputPayload());

            EpisodeSummarizer summarizer = resolveSummarizer(useLlmSummarizer, summarizerProfileId, ctx);
            ContextCompactionNode delegate = new ContextCompactionNode(
                    policy,
                    new TokenCounter(),
                    new ContextProjector(),
                    ctx.artifactStore(),
                    summarizer,
                    "",
                    "");
            NodeOutcome outcome = delegate.execute(typedState, ctx);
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

    private static EpisodeSummarizer resolveSummarizer(
            boolean useLlmSummarizer, String summarizerProfileId, NodeContext ctx) {
        if (!useLlmSummarizer && (summarizerProfileId == null || summarizerProfileId.isBlank())) {
            return EpisodeSummarizer.DETERMINISTIC;
        }
        LlmNodeRuntime runtime = ctx.extension(LlmNodeRuntime.class).orElse(null);
        if (runtime == null || runtime.llmClient() == null || runtime.modelProfileService() == null) {
            return EpisodeSummarizer.DETERMINISTIC;
        }
        String profileId = !summarizerProfileId.isBlank()
                ? summarizerProfileId
                : runtime.defaultModelProfileId();
        if (profileId == null || profileId.isBlank()) {
            return EpisodeSummarizer.DETERMINISTIC;
        }
        try {
            RuntimeModelProfile profile = runtime.modelProfileService().resolveRuntimeCredentials(profileId);
            return new LlmEpisodeSummarizer(runtime.llmClient(), profile);
        } catch (RuntimeException ignored) {
            return EpisodeSummarizer.DETERMINISTIC;
        }
    }

    private static List<CanonicalHistoryEntry> coerceHistory(Object rawHistory) {
        if (!(rawHistory instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        List<CanonicalHistoryEntry> entries = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item instanceof CanonicalHistoryEntry entry) {
                entries.add(entry);
            } else if (item instanceof Map<?, ?>) {
                entries.add(JacksonConfig.sharedJsonMapper().convertValue(item, CanonicalHistoryEntry.class));
            }
        }
        return entries;
    }

    private static WorkingContextView coerceWorkingContext(Object rawWorking) {
        if (rawWorking instanceof WorkingContextView view) {
            return view;
        }
        if (rawWorking instanceof Map<?, ?>) {
            return JacksonConfig.sharedJsonMapper().convertValue(rawWorking, WorkingContextView.class);
        }
        return WorkingContextView.empty();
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
