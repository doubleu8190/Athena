package com.athena.run.worker;

import com.athena.common.PromptBoundarySanitizer;
import com.athena.config.properties.LlmProperties;
import com.athena.llm.client.LlmContentPart;
import com.athena.llm.client.LlmMessage;
import com.athena.llm.client.LlmRole;
import com.athena.llm.client.LlmToolCall;
import com.athena.llm.client.LlmToolDefinition;
import com.athena.llm.client.TokenCounter;
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.run.entity.RunEntity;
import com.athena.run.worker.ContextBudgetCalculator.BudgetSpec;
import com.athena.run.worker.RunContextAssembler.CompressionEventListener;
import com.athena.run.worker.compression.CompressionModels;
import com.athena.run.worker.compression.CompressionModels.MidRunCompressionState;
import com.athena.run.worker.compression.CompressionModels.MidRunEpisode;
import com.athena.run.worker.compression.CompressionModels.ProtocolToolRecord;
import com.athena.run.worker.compression.ContextEpisodeEngine;
import com.athena.run.worker.compression.ContextEpisodeEngine.CompressionStats;
import com.athena.run.worker.compression.ContextEpisodeEngine.MidRunChunkResult;
import com.athena.run.worker.compression.ContextEpisodeEngine.MidRunFoldOutcome;
import com.athena.run.worker.compression.ContextEpisodeEngine.SourceItem;
import com.athena.run.worker.compression.ContextEpisodeEngine.TurnSlice;
import com.athena.run.worker.compression.ToolOutputIngressSupport;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Run 内上下文压缩器 v2（主 Run 与受限子智能体隔离共用）：
 * 1. 保留最近 2 轮完整工具轨迹；
 * 2. Microcompact 先清理更早工具输出占位符，并在内存保留原始映射；
 * 3. Autocompact 直读内存原始映射或 execution_messages 原始工具结果（跳过占位符），
 * 经 ContextEpisodeEngine 维护内存态 MidRunCompressionState；
 * 4. 统一执行 4 级后置硬上限守卫，保证提交主模型前 totalTokens <= hardInputLimitTokens。
 */
public final class MidRunContextCompactor {

    public static final int MAX_TOOL_RESULT_CONTEXT_CHARS = 4_000;
    static final int KEEP_RECENT_TOOL_ROUNDS = 2;
    private static final String CLEARED_PREFIX = "[旧工具输出已清理 | ";

    private MidRunContextCompactor() {
    }

    /** 入口截断兼容代理方法：统一委托至 ToolOutputIngressSupport 结构感知截断。 */
    public static String truncateToolResultForContext(
            String toolCallId, String rawOutput, boolean hasRecallTool) {
        return ToolOutputIngressSupport.truncateForContext(
                toolCallId, rawOutput, MAX_TOOL_RESULT_CONTEXT_CHARS, hasRecallTool);
    }

    public static void compactIfNeeded(
            RunEntity run,
            RuntimeModelProfile runtime,
            LlmCompressionPolicyVersionEntity policy,
            List<LlmMessage> messages,
            int prefixEndIndex,
            List<LlmToolDefinition> tools,
            int toolsTokens,
            TokenCounter tokenCounter,
            RunContextAssembler contextAssembler,
            CompressionEventListener eventListener) {
        compactIfNeeded(
                run, runtime, policy, null, messages, prefixEndIndex,
                tools, toolsTokens, tokenCounter, contextAssembler, eventListener, null, null);
    }

    /**
     * 每轮 LLM 请求前评估并执行 Run 内压缩，返回更新后的内存态 MidRunCompressionState（支持写入 Redis v2 快照）。
     */
    public static MidRunCompressionState compactIfNeeded(
            RunEntity run,
            RuntimeModelProfile runtime,
            LlmCompressionPolicyVersionEntity policy,
            LlmProperties llmProperties,
            List<LlmMessage> messages,
            int prefixEndIndex,
            List<LlmToolDefinition> tools,
            int toolsTokens,
            TokenCounter tokenCounter,
            RunContextAssembler contextAssembler,
            CompressionEventListener eventListener,
            MidRunCompressionState initialState,
            Map<String, String> rawToolOutputsMemory) {
        return compactIfNeeded(
                run, runtime, policy, llmProperties, messages, prefixEndIndex, tools, toolsTokens,
                tokenCounter, contextAssembler, eventListener, initialState, rawToolOutputsMemory,
                new MessageTokenCache(tokenCounter, ContextBudgetCalculator.resolveEncoding(runtime)));
    }

    public static MidRunCompressionState compactIfNeeded(
            RunEntity run,
            RuntimeModelProfile runtime,
            LlmCompressionPolicyVersionEntity policy,
            LlmProperties llmProperties,
            List<LlmMessage> messages,
            int prefixEndIndex,
            List<LlmToolDefinition> tools,
            int toolsTokens,
            TokenCounter tokenCounter,
            RunContextAssembler contextAssembler,
            CompressionEventListener eventListener,
            MidRunCompressionState initialState,
            Map<String, String> rawToolOutputsMemory,
            MessageTokenCache messageTokenCache) {
        MidRunCompressionState currentState = initialState != null ? initialState : MidRunCompressionState.empty();
        if (run == null || runtime == null || messages == null || tokenCounter == null) {
            return currentState;
        }
        LlmProperties props = llmProperties != null ? llmProperties : LlmProperties.defaults();
        String encoding = ContextBudgetCalculator.resolveEncoding(runtime);
        BudgetSpec budget = ContextBudgetCalculator.computeBudget(runtime, policy, props);
        MessageTokenCache tokenCache = messageTokenCache != null
                ? messageTokenCache
                : new MessageTokenCache(tokenCounter, encoding);
        int totalTokens = countTotalTokens(messages, toolsTokens, tokenCache);
        if (totalTokens <= budget.effectiveTriggerTokens()) {
            return currentState;
        }

        Map<String, String> rawOutputs = rawToolOutputsMemory != null ? rawToolOutputsMemory : new HashMap<>();
        CompactionContext ctx = new CompactionContext(
                run, policy, props, budget, messages,
                Math.max(0, Math.min(prefixEndIndex, messages.size())),
                hasGetToolCallResultTool(tools), toolsTokens, tokenCounter, encoding,
                contextAssembler, eventListener != null ? eventListener : CompressionEventListener.NOOP,
                rawOutputs, tokenCache);

        totalTokens = runMicrocompactStep(ctx, totalTokens);
        if (totalTokens <= budget.effectiveTargetTokens()) {
            return currentState;
        }

        AutocompactOutcome outcome = runAutocompactStep(ctx, totalTokens, currentState);
        currentState = outcome.state();
        totalTokens = outcome.totalTokens();

        if (totalTokens > budget.hardInputLimitTokens()) {
            currentState = runHardLimitGuardStep(ctx, totalTokens, currentState);
        }
        return currentState;
    }

    private static int runMicrocompactStep(CompactionContext ctx, int totalTokens) {
        long startMs = System.currentTimeMillis();
        Set<String> excludeTools = ctx.props().expandedToolClearingExcludeTools();
        boolean cleared = clearOldToolResults(
                ctx.messages(), ctx.safePrefixEnd(), KEEP_RECENT_TOOL_ROUNDS,
                ctx.hasRecallTool(), ctx.rawOutputs(), excludeTools);
        if (!cleared) {
            return totalTokens;
        }
        int afterTokens = countTotalTokens(ctx.messages(), ctx.toolsTokens(), ctx.tokenCache());
        RunContextAssembler.logCompressionEvent(
                ctx.run(), "mid_run", "micro_fold", totalTokens, afterTokens,
                ctx.budget(), Math.max(0L, System.currentTimeMillis() - startMs), false, 0, 0, null, 0);
        return afterTokens;
    }

    private static AutocompactOutcome runAutocompactStep(
            CompactionContext ctx, int totalTokens, MidRunCompressionState currentState) {
        if (ctx.policy() == null || ctx.contextAssembler() == null
                || ctx.contextAssembler().getModelProfileService() == null) {
            return new AutocompactOutcome(false, totalTokens, currentState);
        }
        List<ToolRoundSpan> rounds = findToolRounds(ctx.messages(), ctx.safePrefixEnd());
        if (rounds.size() <= KEEP_RECENT_TOOL_ROUNDS) {
            return new AutocompactOutcome(false, totalTokens, currentState);
        }
        int keepStartIdx = rounds.get(rounds.size() - KEEP_RECENT_TOOL_ROUNDS).startIdx();
        if (keepStartIdx <= ctx.safePrefixEnd()) {
            return new AutocompactOutcome(false, totalTokens, currentState);
        }

        long startMs = System.currentTimeMillis();
        ctx.listener().onCompressionStarted("mid_run", "episode_v2", totalTokens,
                ctx.budget().effectiveTriggerTokens());

        List<ToolRoundSpan> olderRounds = rounds.subList(0, rounds.size() - KEEP_RECENT_TOOL_ROUNDS);
        List<TurnSlice> slices = buildMidRunTurnSlices(ctx, olderRounds, currentState.compactedThroughRound());
        int startRound = currentState.compactedThroughRound() + 1;
        int endRound = currentState.compactedThroughRound() + olderRounds.size();

        RuntimeModelProfile compProfile = ctx.contextAssembler().getModelProfileService()
                .resolveRuntimeCredentials(ctx.policy().getCompressionModelProfileId());
        MidRunChunkResult chunkRes = ContextEpisodeEngine.compressMidRunChunk(
                startRound, endRound, currentState.ledger(), slices,
                compProfile, ctx.props(), ctx.contextAssembler().getLlmClient(), ctx.run().getSessionId());

        List<MidRunEpisode> nextEpisodes = new ArrayList<>(currentState.activeEpisodes());
        nextEpisodes.add(chunkRes.episode());
        MidRunCompressionState nextState = new MidRunCompressionState(endRound, chunkRes.updatedLedger(), nextEpisodes);

        String rendered = CompressionModels.renderMidRunEpisodes(nextState.ledger(), nextState.activeEpisodes());
        replaceRangeWithExecutionSummary(ctx.messages(), ctx.safePrefixEnd(), keepStartIdx, rendered);

        int afterTokens = countTotalTokens(ctx.messages(), ctx.toolsTokens(), ctx.tokenCache());
        boolean fallbackUsed = chunkRes.stats().extractiveFallbackCount() > 0;
        RunContextAssembler.completeCompressionEvent(
                ctx.run(), "mid_run", "episode_v2", totalTokens, afterTokens,
                ctx.budget(), startMs, fallbackUsed, chunkRes.stats(), 0, ctx.listener());
        return new AutocompactOutcome(true, afterTokens, nextState);
    }

    private static MidRunCompressionState runHardLimitGuardStep(
            CompactionContext ctx, int tokensBefore, MidRunCompressionState state) {
        long startMs = System.currentTimeMillis();
        List<MidRunEpisode> mutableEpisodes = new ArrayList<>(state.activeEpisodes());
        RuntimeModelProfile compProfile = ctx.policy() != null
                && ctx.contextAssembler() != null
                && ctx.contextAssembler().getModelProfileService() != null
                        ? ctx.contextAssembler().getModelProfileService()
                                .resolveRuntimeCredentials(ctx.policy().getCompressionModelProfileId())
                        : null;
        CompressionStats[] guardStats = { CompressionStats.empty() };

        int guardLevel = ContextEpisodeEngine.enforceHardLimitGuard(
                () -> countTotalTokens(ctx.messages(), ctx.toolsTokens(), ctx.tokenCache()),
                ctx.budget().hardInputLimitTokens(),
                () -> forceFoldMidRunEpisodes(ctx, state, mutableEpisodes, compProfile, guardStats),
                () -> {
                    List<ToolRoundSpan> rounds = findToolRounds(ctx.messages(), ctx.safePrefixEnd());
                    if (rounds.size() <= 1) {
                        return false;
                    }
                    ToolRoundSpan oldest = rounds.get(0);
                    ctx.messages().subList(oldest.startIdx(), oldest.endExclusive()).clear();
                    return true;
                },
                () -> offloadOldestMidRunEpisode(ctx, state, mutableEpisodes),
                () -> truncateLargestMidRunMessage(ctx));

        MidRunCompressionState updatedState = new MidRunCompressionState(
                state.compactedThroughRound(), state.ledger(), mutableEpisodes);
        int afterTokens = countTotalTokens(ctx.messages(), ctx.toolsTokens(), ctx.tokenCache());
        RunContextAssembler.completeCompressionEvent(
                ctx.run(), "mid_run", "hard_limit_guard", tokensBefore, afterTokens,
                ctx.budget(), startMs, true, guardStats[0], guardLevel, ctx.listener());
        return updatedState;
    }

    private static boolean forceFoldMidRunEpisodes(
            CompactionContext ctx,
            MidRunCompressionState state,
            List<MidRunEpisode> mutableEpisodes,
            RuntimeModelProfile compProfile,
            CompressionStats[] guardStats) {
        if (compProfile == null || ctx.contextAssembler() == null) {
            return false;
        }
        Optional<MidRunFoldOutcome> foldRes = ContextEpisodeEngine.foldMidRunEpisodesIfPossible(
                mutableEpisodes, ctx.props(), compProfile,
                ctx.contextAssembler().getLlmClient(), ctx.run().getSessionId());
        if (foldRes.isEmpty()) {
            return false;
        }
        guardStats[0] = guardStats[0].merge(foldRes.get().stats());
        refreshExecutionSummaryMessage(ctx, CompressionModels.renderMidRunEpisodes(state.ledger(), mutableEpisodes));
        return true;
    }

    private static boolean offloadOldestMidRunEpisode(
            CompactionContext ctx, MidRunCompressionState state, List<MidRunEpisode> mutableEpisodes) {
        for (int i = 0; i < mutableEpisodes.size(); i++) {
            MidRunEpisode ep = mutableEpisodes.get(i);
            if (ep.payload().isOffloadable()) {
                String stubText = "[已卸载执行分块正文 | round:" + ep.startRound() + ".." + ep.endRound() + "]";
                mutableEpisodes.set(i, new MidRunEpisode(
                        ep.level(), ep.startRound(), ep.endRound(),
                        ep.payload().withOffloadedSummary(stubText), ep.verificationStatus()));
                refreshExecutionSummaryMessage(ctx,
                        CompressionModels.renderMidRunEpisodes(state.ledger(), mutableEpisodes));
                return true;
            }
        }
        return false;
    }

    private static boolean truncateLargestMidRunMessage(CompactionContext ctx) {
        int targetIdx = -1;
        int maxLen = 400;
        for (int i = ctx.safePrefixEnd(); i < ctx.messages().size(); i++) {
            LlmMessage msg = ctx.messages().get(i);
            if (msg != null) {
                String text = msg.plainText();
                if (text.length() > maxLen) {
                    maxLen = text.length();
                    targetIdx = i;
                }
            }
        }
        if (targetIdx < 0) {
            return false;
        }
        LlmMessage msg = ctx.messages().get(targetIdx);
        String text = msg.plainText();
        int nextLimit = Math.max(200, text.length() / 2);
        String truncated = ToolOutputIngressSupport.truncateForContext(msg.toolCallId(), text, nextLimit,
                ctx.hasRecallTool());
        ctx.messages().set(targetIdx, new LlmMessage(
                msg.role(),
                List.of(new LlmContentPart.TextPart(truncated)),
                msg.toolCallId(),
                msg.toolCalls()));
        return true;
    }

    /** 直读内存原始映射或 execution_messages 原始工具结果（跳过 Microcompact 占位符）构建 TurnSlice。 */
    private static List<TurnSlice> buildMidRunTurnSlices(
            CompactionContext ctx, List<ToolRoundSpan> olderRounds, int baseRound) {
        Set<String> missingFromMemory = new LinkedHashSet<>();
        for (ToolRoundSpan span : olderRounds) {
            for (int i = span.startIdx(); i < span.endExclusive(); i++) {
                LlmMessage msg = ctx.messages().get(i);
                if (msg.role() == LlmRole.TOOL && msg.toolCallId() != null
                        && !ctx.rawOutputs().containsKey(msg.toolCallId())) {
                    missingFromMemory.add(msg.toolCallId());
                }
            }
        }
        Map<String, String> dbRaw = missingFromMemory.isEmpty() || ctx.contextAssembler() == null
                ? Map.of()
                : ctx.contextAssembler().loadRawToolOutputsByCallIds(ctx.run().getId(), missingFromMemory);

        int maxToolChars = ctx.props().maxToolResultContextChars();
        List<TurnSlice> slices = new ArrayList<>(olderRounds.size());
        for (int r = 0; r < olderRounds.size(); r++) {
            ToolRoundSpan span = olderRounds.get(r);
            int roundNo = baseRound + r + 1;
            slices.add(buildSingleRoundSlice(ctx, span, roundNo, dbRaw, maxToolChars));
        }
        return slices;
    }

    private static TurnSlice buildSingleRoundSlice(
            CompactionContext ctx, ToolRoundSpan span, int roundNo, Map<String, String> dbRaw, int maxToolChars) {
        List<SourceItem> items = new ArrayList<>();
        List<ProtocolToolRecord> toolRecords = new ArrayList<>();
        int tokens = 0;

        for (int i = span.startIdx(); i < span.endExclusive(); i++) {
            LlmMessage msg = ctx.messages().get(i);
            if (msg.role() == LlmRole.ASSISTANT) {
                String text = msg.plainText();
                if (!text.isBlank()) {
                    items.add(new SourceItem("round:" + roundNo, "assistant", text));
                    tokens += ctx.tokenCounter().countTokens(text, ctx.encoding());
                }
                collectProtocolToolsFromAssistant(msg, toolRecords);
            } else if (msg.role() == LlmRole.TOOL && msg.toolCallId() != null) {
                String raw = resolveRawToolOutput(msg, ctx.rawOutputs(), dbRaw, maxToolChars, ctx.hasRecallTool());
                items.add(new SourceItem("tool_call_id:" + msg.toolCallId(), "tool", raw));
                tokens += ctx.tokenCounter().countTokens(raw, ctx.encoding());
            }
        }
        return new TurnSlice(roundNo, roundNo, items, toolRecords, List.of(), Math.max(1, tokens));
    }

    private static String resolveRawToolOutput(
            LlmMessage msg, Map<String, String> memRaw, Map<String, String> dbRaw,
            int maxToolChars, boolean hasRecallTool) {
        String tcId = msg.toolCallId();
        String raw = memRaw.get(tcId);
        if (raw == null || raw.isBlank()) {
            raw = dbRaw.get(tcId);
        }
        if (raw == null || raw.isBlank()) {
            String current = msg.plainText();
            return current.startsWith(CLEARED_PREFIX) ? "" : current;
        }
        return ToolOutputIngressSupport.truncateForContext(tcId, raw, maxToolChars, hasRecallTool);
    }

    private static void collectProtocolToolsFromAssistant(LlmMessage msg, List<ProtocolToolRecord> out) {
        if (msg.toolCalls() == null || msg.toolCalls().isEmpty()) {
            return;
        }
        for (LlmToolCall tc : msg.toolCalls()) {
            String id = tc.id();
            String fnName = tc.name() != null ? tc.name() : "";
            if (id != null && !id.isBlank()) {
                out.add(new ProtocolToolRecord(id, fnName, "completed", null));
            }
        }
    }

    private static boolean clearOldToolResults(
            List<LlmMessage> messages,
            int prefixEndIndex,
            int keepRecentRounds,
            boolean hasRecallTool,
            Map<String, String> rawOutputs,
            Set<String> excludeTools) {
        List<ToolRoundSpan> rounds = findToolRounds(messages, prefixEndIndex);
        if (rounds.size() <= keepRecentRounds) {
            return false;
        }
        int clearEndRound = rounds.size() - keepRecentRounds;
        boolean clearedAny = false;
        for (int r = 0; r < clearEndRound; r++) {
            ToolRoundSpan span = rounds.get(r);
            Map<String, String> toolNamesByCallId = indexRoundToolNames(messages.get(span.startIdx()));
            for (int idx = span.startIdx() + 1; idx < span.endExclusive(); idx++) {
                LlmMessage msg = messages.get(idx);
                if (shouldSkipToolClearing(msg, toolNamesByCallId, excludeTools)) {
                    continue;
                }
                String raw = msg.plainText();
                if (msg.toolCallId() != null) {
                    rawOutputs.putIfAbsent(msg.toolCallId(), raw);
                }
                String placeholder = buildClearedPlaceholder(msg.toolCallId(), hasRecallTool);
                if (raw.length() <= placeholder.length()) {
                    continue;
                }
                messages.set(idx, LlmMessage.ofToolResult(msg.toolCallId(), placeholder));
                clearedAny = true;
            }
        }
        return clearedAny;
    }

    private static boolean shouldSkipToolClearing(
            LlmMessage msg, Map<String, String> toolNamesByCallId, Set<String> excludeTools) {
        if (msg.role() != LlmRole.TOOL || msg.plainText().startsWith(CLEARED_PREFIX)) {
            return true;
        }
        String toolName = msg.toolCallId() != null ? toolNamesByCallId.get(msg.toolCallId()) : null;
        return toolName != null && excludeTools != null && excludeTools.contains(toolName);
    }

    private static Map<String, String> indexRoundToolNames(LlmMessage assistantMsg) {
        if (assistantMsg == null || assistantMsg.toolCalls() == null || assistantMsg.toolCalls().isEmpty()) {
            return Map.of();
        }
        Map<String, String> index = new HashMap<>(assistantMsg.toolCalls().size());
        for (LlmToolCall tc : assistantMsg.toolCalls()) {
            if (tc != null && tc.id() != null && !tc.id().isBlank() && tc.name() != null && !tc.name().isBlank()) {
                index.put(tc.id(), tc.name().trim().toLowerCase(Locale.ROOT));
            }
        }
        return index;
    }

    private static String buildClearedPlaceholder(String toolCallId, boolean hasRecallTool) {
        String safeCallId = toolCallId != null ? toolCallId : "";
        if (hasRecallTool && !safeCallId.isEmpty()) {
            return CLEARED_PREFIX + "tool_call_id=" + safeCallId
                    + " | 如需原值请调用 get_tool_call_result(tool_call_id=\"" + safeCallId + "\")]";
        }
        return CLEARED_PREFIX + "tool_call_id=" + safeCallId + "]";
    }

    static boolean hasGetToolCallResultTool(List<LlmToolDefinition> tools) {
        if (tools == null || tools.isEmpty()) {
            return false;
        }
        for (LlmToolDefinition tool : tools) {
            if (tool != null && tool.name() != null) {
                String trimmed = tool.name().trim();
                if ("get_tool_call_result".equals(trimmed) || "builtin_tool_call_result_get".equals(trimmed)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static int countTotalTokens(
            List<LlmMessage> messages, int toolsTokens, MessageTokenCache tokenCache) {
        return toolsTokens + tokenCache.countMessages(messages);
    }

    record ToolRoundSpan(int startIdx, int endExclusive) {
    }

    static List<ToolRoundSpan> findToolRounds(List<LlmMessage> messages, int prefixEndIndex) {
        List<ToolRoundSpan> spans = new ArrayList<>();
        int i = Math.max(0, prefixEndIndex);
        while (i < messages.size()) {
            LlmMessage msg = messages.get(i);
            if (msg.role() == LlmRole.ASSISTANT && !msg.toolCalls().isEmpty()) {
                int j = i + 1;
                while (j < messages.size() && messages.get(j).role() == LlmRole.TOOL) {
                    j++;
                }
                spans.add(new ToolRoundSpan(i, j));
                i = j;
            } else {
                i++;
            }
        }
        return spans;
    }

    private static void replaceRangeWithExecutionSummary(
            List<LlmMessage> messages, int startIdx, int endExclusive, String summaryText) {
        String wrapped = buildExecutionSummaryMessageContent(summaryText);
        if (wrapped.isEmpty()) {
            return;
        }
        messages.subList(startIdx, endExclusive).clear();
        messages.add(startIdx, LlmMessage.ofText(LlmRole.USER, wrapped));
        messages.add(startIdx + 1, LlmMessage.ofText(LlmRole.ASSISTANT, RunContextAssembler.REFERENCE_CONTEXT_ACK));
    }

    private static void refreshExecutionSummaryMessage(CompactionContext ctx, String summaryText) {
        int idx = ctx.safePrefixEnd();
        if (idx < ctx.messages().size()
                && ctx.messages().get(idx).role() == LlmRole.USER
                && ctx.messages().get(idx).plainText()
                        .contains("<" + PromptBoundarySanitizer.RUN_EXECUTION_SUMMARY_TAG + ">")) {
            ctx.messages().set(idx,
                    LlmMessage.ofText(LlmRole.USER, buildExecutionSummaryMessageContent(summaryText)));
        }
    }

    private static String buildExecutionSummaryMessageContent(String summaryText) {
        if (summaryText == null || summaryText.isBlank()) {
            return "";
        }
        String sanitized = summaryText.strip();
        return RunContextAssembler.REFERENCE_CONTEXT_PREFIX
                + "<" + PromptBoundarySanitizer.REFERENCE_CONTEXT_TAG + ">\n"
                + "<" + PromptBoundarySanitizer.RUN_EXECUTION_SUMMARY_TAG + ">\n"
                + sanitized
                + "\n</" + PromptBoundarySanitizer.RUN_EXECUTION_SUMMARY_TAG + ">"
                + "\n</" + PromptBoundarySanitizer.REFERENCE_CONTEXT_TAG + ">";
    }

    private record CompactionContext(
            RunEntity run,
            LlmCompressionPolicyVersionEntity policy,
            LlmProperties props,
            BudgetSpec budget,
            List<LlmMessage> messages,
            int safePrefixEnd,
            boolean hasRecallTool,
            int toolsTokens,
            TokenCounter tokenCounter,
            String encoding,
            RunContextAssembler contextAssembler,
            CompressionEventListener listener,
            Map<String, String> rawOutputs,
            MessageTokenCache tokenCache) {
    }

    private record AutocompactOutcome(boolean succeeded, int totalTokens, MidRunCompressionState state) {
    }
}
