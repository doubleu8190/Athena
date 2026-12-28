package com.athena.conversation.context;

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
            if (entry.seq() < view.activeWindowStartSeq()) {
                continue;
            }
            CanonicalHistoryEntry updated = tryOffloadEntry(threadId, entry);
            if (updated != null) {
                history.set(i, updated);
                changed.add(updated);
            }
        }
        return changed;
    }

    private CanonicalHistoryEntry tryOffloadEntry(String threadId, CanonicalHistoryEntry entry) {
        String role = entry.role() == null ? "" : entry.role().toLowerCase();
        if ("tool".equals(role)) {
            return offloadContentIfOversized(threadId, entry, "text/plain");
        }
        if ("user".equals(role)) {
            return offloadUserAttachmentsOrContent(threadId, entry);
        }
        if ("assistant".equals(role)) {
            return offloadAssistantReasoning(threadId, entry);
        }
        return null;
    }

    private CanonicalHistoryEntry offloadContentIfOversized(
            String threadId, CanonicalHistoryEntry entry, String mimeType) {
        if (entry.isOffloaded() || entry.content() == null) {
            return null;
        }
        int byteSize = entry.content().getBytes(StandardCharsets.UTF_8).length;
        if (byteSize < policy.microOffloadThresholdBytes()) {
            return null;
        }
        ArtifactRef ref = artifactStore.storeText(
                threadId,
                entry.content(),
                mimeType,
                GraphArtifactStore.DEFAULT_SUMMARY_MAX_CHARS);
        return entry.withArtifactRef(ref, ref.summary());
    }

    private CanonicalHistoryEntry offloadUserAttachmentsOrContent(
            String threadId, CanonicalHistoryEntry entry) {
        Map<String, Object> meta = entry.metadata();
        Object rawAttachment = meta.get("attachment_text");
        if (rawAttachment instanceof String attachmentText
                && attachmentText.getBytes(StandardCharsets.UTF_8).length >= policy.microOffloadThresholdBytes()
                && !meta.containsKey("attachment_artifact_ref")) {
            ArtifactRef ref = artifactStore.storeText(
                    threadId, attachmentText, "text/plain", GraphArtifactStore.DEFAULT_SUMMARY_MAX_CHARS);
            Map<String, Object> nextMeta = new LinkedHashMap<>(meta);
            nextMeta.put("attachment_text", ref.summary());
            nextMeta.put("attachment_artifact_ref", ref.artifactId());
            return new CanonicalHistoryEntry(
                    entry.seq(),
                    entry.role(),
                    entry.content(),
                    entry.toolCallId(),
                    entry.toolName(),
                    entry.artifactRef() != null ? entry.artifactRef() : ref,
                    nextMeta);
        }
        boolean hasAttachmentFlag = meta.containsKey("attachments")
                || meta.containsKey("input_file_ids")
                || Boolean.TRUE.equals(meta.get("has_attachments"));
        if (hasAttachmentFlag) {
            return offloadContentIfOversized(threadId, entry, "text/plain");
        }
        return null;
    }

    private CanonicalHistoryEntry offloadAssistantReasoning(
            String threadId, CanonicalHistoryEntry entry) {
        Map<String, Object> meta = entry.metadata();
        Object rawReasoning = meta.get("reasoning_content");
        if (!(rawReasoning instanceof String reasoning)
                || meta.containsKey("reasoning_artifact_ref")) {
            return null;
        }
        if (reasoning.getBytes(StandardCharsets.UTF_8).length < policy.microOffloadThresholdBytes()) {
            return null;
        }
        ArtifactRef ref = artifactStore.storeText(
                threadId, reasoning, "text/plain", GraphArtifactStore.DEFAULT_SUMMARY_MAX_CHARS);
        Map<String, Object> nextMeta = new LinkedHashMap<>(meta);
        nextMeta.put("reasoning_content", ref.summary());
        nextMeta.put("reasoning_artifact_ref", ref.artifactId());
        return new CanonicalHistoryEntry(
                entry.seq(),
                entry.role(),
                entry.content(),
                entry.toolCallId(),
                entry.toolName(),
                entry.artifactRef(),
                nextMeta);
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

        WorkingStateLedger prevLedger = WorkingStateLedger.fromMap(view.workingLedger());
        String goal = prevLedger.goal().isEmpty() ? extractFirstUserGoal(toFold) : prevLedger.goal();
        List<String> completed = new ArrayList<>(prevLedger.completedSteps());
        completed.add("folded_seq_" + startSeq + "_" + endSeq);
        WorkingStateLedger nextLedger = new WorkingStateLedger(
                goal,
                completed,
                prevLedger.activeConstraints(),
                prevLedger.openQuestions(),
                prevLedger.keyEntities(),
                endSeq,
                episodes.size(),
                prevLedger.trimmedToSeq());
        Map<String, Object> ledger = new LinkedHashMap<>(view.workingLedger());
        ledger.putAll(nextLedger.toMap());

        long nextWindowStart = endSeq + 1L;
        return new WorkingContextView(
                ledger,
                episodes,
                nextWindowStart,
                nextWindowStart,
                view.compactionCount(),
                "auto");
    }

    private String extractFirstUserGoal(List<CanonicalHistoryEntry> entries) {
        for (CanonicalHistoryEntry entry : entries) {
            if ("user".equalsIgnoreCase(entry.role()) && entry.content() != null && !entry.content().isBlank()) {
                String text = entry.content().trim();
                return text.length() <= 200 ? text : text.substring(0, 200) + "...";
            }
        }
        return "";
    }

    private WorkingContextView applyFallbackTrim(
            WorkingContextView view, List<CanonicalHistoryEntry> history) {
        long newStartSeq = view.activeWindowStartSeq();
        if (history.size() > policy.minRecentEntries()) {
            int keepFromIdx = history.size() - policy.minRecentEntries();
            long candidateSeq = history.get(keepFromIdx).seq();
            if (candidateSeq > newStartSeq) {
                newStartSeq = candidateSeq;
            }
        }
        List<ContextEpisode> trimmedEpisodes = new ArrayList<>(view.episodes());
        int droppedEpisodes = 0;
        WorkingContextView candidate = new WorkingContextView(
                view.workingLedger(),
                trimmedEpisodes,
                newStartSeq,
                newStartSeq,
                view.compactionCount(),
                "fallback");
        while (trimmedEpisodes.size() > 1 && estimateTokens(candidate, history) > policy.targetTokens()) {
            trimmedEpisodes.removeFirst();
            droppedEpisodes++;
            candidate = new WorkingContextView(
                    view.workingLedger(),
                    trimmedEpisodes,
                    newStartSeq,
                    newStartSeq,
                    view.compactionCount(),
                    "fallback");
        }
        if (newStartSeq <= view.activeWindowStartSeq() && droppedEpisodes == 0) {
            return null;
        }
        Map<String, Object> ledger = new LinkedHashMap<>(view.workingLedger());
        ledger.put("trimmed_to_seq", newStartSeq);
        ledger.put("episode_count", trimmedEpisodes.size());
        if (droppedEpisodes > 0) {
            ledger.put("dropped_episodes", droppedEpisodes);
        }
        return new WorkingContextView(
                ledger,
                trimmedEpisodes,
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
