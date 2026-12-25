package com.athena.graph.context;

import com.athena.common.Ids;
import com.athena.graph.artifact.ArtifactRef;
import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.graph.core.NodeAction;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeOutcome;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.core.StateUpdate;
import com.athena.llm.client.LlmMessage;
import com.athena.llm.client.TokenCounter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class ContextCompactionNode implements NodeAction {

    public static final String CANONICAL_HISTORY_CHANNEL = "canonical_history";
    public static final String WORKING_CONTEXT_CHANNEL = "working_context";

    private final CompactionPolicy policy;
    private final TokenCounter tokenCounter;
    private final ContextProjector projector;
    private final GraphArtifactStore artifactStore;
    private final EpisodeSummarizer summarizer;
    private final String systemPrompt;
    private final String frozenReference;

    public ContextCompactionNode(
            CompactionPolicy policy,
            TokenCounter tokenCounter,
            ContextProjector projector,
            GraphArtifactStore artifactStore,
            EpisodeSummarizer summarizer,
            String systemPrompt,
            String frozenReference) {
        this.policy = policy != null ? policy : CompactionPolicy.defaults();
        this.tokenCounter = tokenCounter != null ? tokenCounter : new TokenCounter();
        this.projector = projector != null ? projector : new ContextProjector();
        this.artifactStore = artifactStore;
        this.summarizer = summarizer != null ? summarizer : EpisodeSummarizer.DETERMINISTIC;
        this.systemPrompt = systemPrompt == null ? "" : systemPrompt;
        this.frozenReference = frozenReference == null ? "" : frozenReference;
    }

    @Override
    @SuppressWarnings("unchecked")
    public NodeOutcome execute(NodeStateView state, NodeContext context) {
        List<CanonicalHistoryEntry> history = state.get(CANONICAL_HISTORY_CHANNEL) instanceof List<?> list
                ? new ArrayList<>((List<CanonicalHistoryEntry>) list)
                : List.of();
        WorkingContextView view = state.get(WORKING_CONTEXT_CHANNEL) instanceof WorkingContextView existing
                ? existing
                : WorkingContextView.empty();

        if (history.isEmpty()) {
            return StateUpdate.empty();
        }
        int initialTokens = estimateTokens(view, history);
        if (initialTokens <= policy.triggerTokens()) {
            return StateUpdate.empty();
        }

        // 1. micro：卸载旧轮次大工具正文到 graph_artifacts，不推进 prompt_cache_anchor。
        List<CanonicalHistoryEntry> offloadedEntries = applyMicroOffload(context.threadId(), history, view);
        boolean microChanged = !offloadedEntries.isEmpty();
        WorkingContextView nextView = view;
        String stage = microChanged ? "micro" : null;
        int currentTokens = estimateTokens(nextView, history);

        // 2. auto：将最旧活跃区间折叠为不可变 Episode，推进 activeWindowStartSeq 与 promptCacheAnchorSeq。
        if (currentTokens > policy.targetTokens()) {
            WorkingContextView autoView = applyAutoFold(nextView, history);
            if (autoView != null) {
                nextView = autoView;
                stage = "auto";
                currentTokens = estimateTokens(nextView, history);
            }
        }

        // 3. fallback：仍超标时安全裁剪仅保留最新 minRecentEntries 条。
        if (currentTokens > policy.targetTokens()) {
            WorkingContextView fallbackView = applyFallbackTrim(nextView, history);
            if (fallbackView != null) {
                nextView = fallbackView;
                stage = "fallback";
            }
        }

        if (stage == null) {
            return StateUpdate.empty();
        }
        Map<String, Object> updates = new LinkedHashMap<>();
        if (microChanged) {
            updates.put(CANONICAL_HISTORY_CHANNEL, List.copyOf(offloadedEntries));
        }
        updates.put(
                WORKING_CONTEXT_CHANNEL,
                new WorkingContextView(
                        nextView.workingLedger(),
                        nextView.episodes(),
                        nextView.activeWindowStartSeq(),
                        nextView.promptCacheAnchorSeq(),
                        nextView.compactionCount() + 1,
                        stage));
        return StateUpdate.of(updates);
    }

    private List<CanonicalHistoryEntry> applyMicroOffload(
            String threadId, List<CanonicalHistoryEntry> history, WorkingContextView view) {
        if (artifactStore == null) {
            return List.of();
        }
        int cutoffIdx = Math.max(0, history.size() - policy.minRecentEntries());
        List<CanonicalHistoryEntry> changed = new ArrayList<>();
        for (int i = 0; i < cutoffIdx; i++) {
            CanonicalHistoryEntry entry = history.get(i);
            if (entry.seq() < view.activeWindowStartSeq() || entry.isOffloaded()) {
                continue;
            }
            if (!"tool".equalsIgnoreCase(entry.role()) || entry.content() == null) {
                continue;
            }
            int byteSize = entry.content().getBytes(StandardCharsets.UTF_8).length;
            if (byteSize < policy.microOffloadThresholdBytes()) {
                continue;
            }
            ArtifactRef ref = artifactStore.storeText(
                    threadId,
                    entry.content(),
                    "text/plain",
                    GraphArtifactStore.DEFAULT_SUMMARY_MAX_CHARS);
            CanonicalHistoryEntry updated = entry.withArtifactRef(ref, ref.summary());
            history.set(i, updated);
            changed.add(updated);
        }
        return changed;
    }

    private WorkingContextView applyAutoFold(
            WorkingContextView view, List<CanonicalHistoryEntry> history) {
        List<CanonicalHistoryEntry> active = history.stream().filter(e -> e.seq() >= view.activeWindowStartSeq())
                .toList();
        if (active.size() <= policy.minRecentEntries()) {
            return null;
        }
        int foldCount = active.size() - policy.minRecentEntries();
        List<CanonicalHistoryEntry> toFold = active.subList(0, foldCount);
        String summary = summarizer.summarize(toFold);
        long startSeq = toFold.getFirst().seq();
        long endSeq = toFold.getLast().seq();
        int summaryTokens = tokenCounter.countTokens(summary);

        List<ContextEpisode> episodes = new ArrayList<>(view.episodes());
        episodes.add(new ContextEpisode(Ids.newId("ep"), startSeq, endSeq, summary, summaryTokens));

        Map<String, Object> ledger = new LinkedHashMap<>(view.workingLedger());
        ledger.put("covered_through_seq", endSeq);
        ledger.put("episode_count", episodes.size());

        long nextWindowStart = endSeq + 1L;
        return new WorkingContextView(
                ledger,
                episodes,
                nextWindowStart,
                nextWindowStart,
                view.compactionCount(),
                "auto");
    }

    private WorkingContextView applyFallbackTrim(
            WorkingContextView view, List<CanonicalHistoryEntry> history) {
        if (history.size() <= policy.minRecentEntries()) {
            return null;
        }
        int keepFromIdx = history.size() - policy.minRecentEntries();
        long newStartSeq = history.get(keepFromIdx).seq();
        if (newStartSeq <= view.activeWindowStartSeq()) {
            return null;
        }
        Map<String, Object> ledger = new LinkedHashMap<>(view.workingLedger());
        ledger.put("trimmed_to_seq", newStartSeq);
        return new WorkingContextView(
                ledger,
                view.episodes(),
                newStartSeq,
                newStartSeq,
                view.compactionCount(),
                "fallback");
    }

    private int estimateTokens(WorkingContextView view, List<CanonicalHistoryEntry> history) {
        List<LlmMessage> messages = projector.project(systemPrompt, frozenReference, view, history);
        int total = 0;
        for (LlmMessage msg : messages) {
            total += tokenCounter.countMessageTokens(msg.role().name(), msg.plainText(), "o200k_base");
        }
        return total;
    }
}
