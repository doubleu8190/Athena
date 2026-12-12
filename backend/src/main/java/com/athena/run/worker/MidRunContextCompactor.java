package com.athena.run.worker;

import com.athena.common.PromptBoundarySanitizer;
import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.llm.client.TokenCounter;
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.run.entity.RunEntity;
import com.athena.run.service.RunMidCompactionCheckpointStore;
import com.athena.run.service.RunMidCompactionCheckpointStore.MidCompactionCheckpoint;
import com.athena.run.worker.ContextBudgetCalculator.BudgetSpec;
import com.athena.run.worker.RunContextAssembler.CompressionEventListener;
import com.athena.run.worker.RunContextAssembler.MidRunSummaryResult;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Run 内工具循环两级上下文压缩器（主 Run 与子智能体共用）：
 * 高水位触发以保护上游 KV Cache；优先零成本 Tier 1 折叠，再按需触发 Tier 2 执行态摘要与 Redis 检查点，失败时分层确定性裁剪。
 */
public final class MidRunContextCompactor {

    static final int KEEP_RECENT_TOOL_ROUNDS = 2;
    static final int MICRO_FOLD_CHAR_THRESHOLD = 800;
    static final int MICRO_FOLD_PREVIEW_WITH_RECALL = 400;
    static final int MICRO_FOLD_PREVIEW_WITHOUT_RECALL = 600;
    static final int AGGRESSIVE_FOLD_PREVIEW_CHARS = 200;
    private static final String FOLDED_PREFIX = "[工具输出已折叠 | ";

    private MidRunContextCompactor() {}

    /**
     * 在每轮 LLM 请求前评估并按需执行 Run 内两级压缩。
     *
     * @param prefixEndIndex 本次 Run 执行轨迹在 messages 中的起始下标（小于该下标的基线前缀不可变）
     * @param maxCoveredExecSeq 当前执行轨迹在 execution_messages 中的最大已落库 sequence（用于 Redis 检查点）
     */
    public static void compactIfNeeded(
            RunEntity run,
            RuntimeModelProfile runtime,
            LlmCompressionPolicyVersionEntity policy,
            List<ChatMessage> messages,
            int prefixEndIndex,
            List<Map<String, Object>> tools,
            int toolsTokens,
            TokenCounter tokenCounter,
            RunContextAssembler contextAssembler,
            RunMidCompactionCheckpointStore checkpointStore,
            Clock clock,
            CompressionEventListener eventListener) {
        if (run == null || runtime == null || messages == null || tokenCounter == null) {
            return;
        }
        String encoding = runtime.tokenizerEncoding().value();
        BudgetSpec budget = ContextBudgetCalculator.computeBudget(runtime, policy);
        int totalTokens = toolsTokens
                + ContextBudgetCalculator.countChatMessagesTokens(messages, tokenCounter, encoding);
        if (totalTokens <= budget.effectiveTriggerTokens()) {
            return;
        }

        int safePrefixEnd = Math.max(0, Math.min(prefixEndIndex, messages.size()));
        boolean hasRecallTool = hasGetToolCallResultTool(tools);
        CompressionEventListener listener =
                eventListener != null ? eventListener : CompressionEventListener.NOOP;

        // Tier 1: 零 LLM 成本折叠（仅作用于保护窗口之前的大体积 tool 消息）
        long t1Start = System.currentTimeMillis();
        boolean foldedAny = microFoldOldToolResults(
                messages, safePrefixEnd, KEEP_RECENT_TOOL_ROUNDS, hasRecallTool, MICRO_FOLD_CHAR_THRESHOLD,
                hasRecallTool ? MICRO_FOLD_PREVIEW_WITH_RECALL : MICRO_FOLD_PREVIEW_WITHOUT_RECALL);
        if (foldedAny) {
            int afterT1 = toolsTokens
                    + ContextBudgetCalculator.countChatMessagesTokens(messages, tokenCounter, encoding);
            RunContextAssembler.logCompressionEvent(
                    run,
                    "mid_run",
                    "micro_fold",
                    totalTokens,
                    afterT1,
                    budget,
                    Math.max(0L, System.currentTimeMillis() - t1Start),
                    false,
                    false,
                    0,
                    0);
            totalTokens = afterT1;
            if (totalTokens <= budget.effectiveTriggerTokens()) {
                return;
            }
        }

        // Tier 2: Run 内 LLM 执行态摘要
        boolean tier2Succeeded = false;
        if (policy != null && contextAssembler != null) {
            List<ToolRoundSpan> rounds = findToolRounds(messages, safePrefixEnd);
            if (rounds.size() > KEEP_RECENT_TOOL_ROUNDS) {
                int keepStartIdx = rounds.get(rounds.size() - KEEP_RECENT_TOOL_ROUNDS).startIdx();
                if (keepStartIdx > safePrefixEnd) {
                    int tokensBeforeT2 = totalTokens;
                    long t2Start = System.currentTimeMillis();
                    listener.onCompressionStarted(
                            "mid_run", "llm_summary", tokensBeforeT2, budget.effectiveTriggerTokens());

                    List<ChatMessage> olderExec = new ArrayList<>(messages.subList(safePrefixEnd, keepStartIdx));
                    String firstKeptToolCallId = extractFirstToolCallId(messages.get(keepStartIdx));
                    String previousSummary = extractExistingRunSummary(olderExec);
                    Optional<MidRunSummaryResult> summaryOpt = contextAssembler.summarizeMidRunTrajectory(
                            run, policy, previousSummary, olderExec, budget.summaryBudgetTokens());
                    if (summaryOpt.isPresent()) {
                        MidRunSummaryResult res = summaryOpt.get();
                        replaceRangeWithExecutionSummary(messages, safePrefixEnd, keepStartIdx, res.summaryText());
                        tier2Succeeded = true;

                        long coveredExecSeq = contextAssembler.resolveCoveredExecSeqBeforeToolCall(
                                run.getId(), firstKeptToolCallId);
                        if (checkpointStore != null && coveredExecSeq > 0L) {
                            long epoch = run.getExecutionEpoch() != null ? run.getExecutionEpoch() : 1L;
                            checkpointStore.saveIfNewer(new MidCompactionCheckpoint(
                                    run.getId(),
                                    epoch,
                                    coveredExecSeq,
                                    res.summaryText(),
                                    policy.getId(),
                                    clock != null ? clock.instant() : null));
                        }

                        totalTokens = toolsTokens
                                + ContextBudgetCalculator.countChatMessagesTokens(messages, tokenCounter, encoding);
                        long durationMs = Math.max(0L, System.currentTimeMillis() - t2Start);
                        RunContextAssembler.logCompressionEvent(
                                run,
                                "mid_run",
                                "llm_summary",
                                tokensBeforeT2,
                                totalTokens,
                                budget,
                                durationMs,
                                false,
                                false,
                                res.promptTokens(),
                                res.completionTokens());
                        listener.onCompressionCompleted(
                                "mid_run", "llm_summary", tokensBeforeT2, totalTokens, durationMs, false);
                        if (totalTokens <= budget.effectiveTriggerTokens()) {
                            return;
                        }
                    }
                }
            }
        }

        // 分层确定性失败降级（仅当仍逼近或超出主模型硬上限时执行）
        if (!tier2Succeeded && totalTokens > budget.hardInputLimitTokens()) {
            long fbStart = System.currentTimeMillis();
            int tokensBeforeFb = totalTokens;
            boolean changed = microFoldOldToolResults(
                    messages, safePrefixEnd, 1, hasRecallTool, 300, AGGRESSIVE_FOLD_PREVIEW_CHARS);
            totalTokens = toolsTokens
                    + ContextBudgetCalculator.countChatMessagesTokens(messages, tokenCounter, encoding);

            while (totalTokens > budget.hardInputLimitTokens()) {
                List<ToolRoundSpan> rounds = findToolRounds(messages, safePrefixEnd);
                if (rounds.size() <= 1) {
                    break;
                }
                ToolRoundSpan oldest = rounds.get(0);
                messages.subList(oldest.startIdx(), oldest.endExclusive()).clear();
                changed = true;
                totalTokens = toolsTokens
                        + ContextBudgetCalculator.countChatMessagesTokens(messages, tokenCounter, encoding);
            }

            if (changed) {
                injectMidRunOmissionNotice(messages, safePrefixEnd, hasRecallTool);
                totalTokens = toolsTokens
                        + ContextBudgetCalculator.countChatMessagesTokens(messages, tokenCounter, encoding);
                long durationMs = Math.max(0L, System.currentTimeMillis() - fbStart);
                RunContextAssembler.logCompressionEvent(
                        run,
                        "mid_run",
                        "deterministic_fallback",
                        tokensBeforeFb,
                        totalTokens,
                        budget,
                        durationMs,
                        true,
                        false,
                        0,
                        0);
                listener.onCompressionCompleted(
                        "mid_run", "deterministic_fallback", tokensBeforeFb, totalTokens, durationMs, true);
            }
        }
    }

    static boolean hasGetToolCallResultTool(List<Map<String, Object>> tools) {
        if (tools == null || tools.isEmpty()) {
            return false;
        }
        for (Map<String, Object> tool : tools) {
            if (tool == null) {
                continue;
            }
            Object fnObj = tool.get("function");
            if (fnObj instanceof Map<?, ?> fn) {
                Object nameObj = fn.get("name");
                if (nameObj instanceof String name) {
                    String trimmed = name.trim();
                    if ("get_tool_call_result".equals(trimmed)
                            || "builtin_tool_call_result_get".equals(trimmed)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean microFoldOldToolResults(
            List<ChatMessage> messages,
            int prefixEndIndex,
            int keepRecentRounds,
            boolean hasRecallTool,
            int charThreshold,
            int previewChars) {
        List<ToolRoundSpan> rounds = findToolRounds(messages, prefixEndIndex);
        if (rounds.size() <= keepRecentRounds) {
            return false;
        }
        int foldEndRound = rounds.size() - keepRecentRounds;
        boolean foldedAny = false;
        for (int r = 0; r < foldEndRound; r++) {
            ToolRoundSpan span = rounds.get(r);
            for (int idx = span.startIdx(); idx < span.endExclusive(); idx++) {
                ChatMessage msg = messages.get(idx);
                if (!"tool".equals(msg.role()) || !(msg.content() instanceof String raw)) {
                    continue;
                }
                if (raw.startsWith(FOLDED_PREFIX) || raw.length() <= charThreshold) {
                    continue;
                }
                String folded = buildFoldedToolContent(msg.toolCallId(), raw, previewChars, hasRecallTool);
                messages.set(idx, ChatMessage.ofToolResult(msg.toolCallId(), folded));
                foldedAny = true;
            }
        }
        return foldedAny;
    }

    private static String buildFoldedToolContent(
            String toolCallId, String raw, int previewChars, boolean hasRecallTool) {
        String compact = raw.replace('\r', ' ').replace('\n', ' ').trim();
        String preview = compact.length() <= previewChars
                ? compact
                : compact.substring(0, previewChars) + "...";
        String safeCallId = toolCallId != null ? toolCallId : "";
        StringBuilder sb = new StringBuilder();
        sb.append(FOLDED_PREFIX)
                .append("tool_call_id=").append(safeCallId)
                .append(" | 原长=").append(raw.length()).append("字符]\n")
                .append("摘要预览: ").append(preview);
        if (hasRecallTool && !safeCallId.isEmpty()) {
            sb.append("\n如需查看完整原值，请调用 get_tool_call_result(tool_call_id=\"")
                    .append(safeCallId)
                    .append("\")。");
        }
        return sb.toString();
    }

    record ToolRoundSpan(int startIdx, int endExclusive) {}

    /**
     * 识别 prefixEndIndex 之后的完整工具调用轮次（每个轮次 = assistant(tool_calls) + 紧随其后的 tool 结果）。
     */
    static List<ToolRoundSpan> findToolRounds(List<ChatMessage> messages, int prefixEndIndex) {
        List<ToolRoundSpan> spans = new ArrayList<>();
        int i = Math.max(0, prefixEndIndex);
        while (i < messages.size()) {
            ChatMessage msg = messages.get(i);
            if ("assistant".equals(msg.role()) && msg.toolCalls() != null && !msg.toolCalls().isEmpty()) {
                int j = i + 1;
                while (j < messages.size() && "tool".equals(messages.get(j).role())) {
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

    private static String extractFirstToolCallId(ChatMessage msg) {
        if (msg == null || msg.toolCalls() == null || msg.toolCalls().isEmpty()) {
            return null;
        }
        Object id = msg.toolCalls().get(0).get("id");
        return id instanceof String s && !s.isBlank() ? s : null;
    }

    private static String extractExistingRunSummary(List<ChatMessage> messages) {
        for (ChatMessage m : messages) {
            if (m != null && "user".equals(m.role()) && m.content() instanceof String text
                    && text.contains("<" + PromptBoundarySanitizer.RUN_EXECUTION_SUMMARY_TAG + ">")) {
                return text;
            }
        }
        return null;
    }

    private static void replaceRangeWithExecutionSummary(
            List<ChatMessage> messages, int startIdx, int endExclusive, String summaryText) {
        String wrapped = PromptBoundarySanitizer.wrapTag(
                PromptBoundarySanitizer.RUN_EXECUTION_SUMMARY_TAG,
                summaryText);
        if (wrapped.isEmpty()) {
            return;
        }
        messages.subList(startIdx, endExclusive).clear();
        messages.add(startIdx, ChatMessage.ofText(
                "user",
                RunContextAssembler.REFERENCE_CONTEXT_PREFIX
                        + "<"
                        + PromptBoundarySanitizer.REFERENCE_CONTEXT_TAG
                        + ">\n"
                        + wrapped
                        + "\n</"
                        + PromptBoundarySanitizer.REFERENCE_CONTEXT_TAG
                        + ">"));
        messages.add(startIdx + 1, ChatMessage.ofText("assistant", RunContextAssembler.REFERENCE_CONTEXT_ACK));
    }

    private static void injectMidRunOmissionNotice(
            List<ChatMessage> messages, int safePrefixEnd, boolean hasRecallTool) {
        String notice = hasRecallTool
                ? "部分更早执行轮次因上下文窗口限制已临时省略，如需核实细节请调用 get_tool_call_result。"
                : "部分更早执行轮次因上下文窗口限制已临时省略。";
        String wrapped = PromptBoundarySanitizer.wrapTag(
                PromptBoundarySanitizer.RUN_EXECUTION_SUMMARY_TAG,
                notice);
        messages.add(safePrefixEnd, ChatMessage.ofText(
                "user",
                RunContextAssembler.REFERENCE_CONTEXT_PREFIX
                        + "<"
                        + PromptBoundarySanitizer.REFERENCE_CONTEXT_TAG
                        + ">\n"
                        + wrapped
                        + "\n</"
                        + PromptBoundarySanitizer.REFERENCE_CONTEXT_TAG
                        + ">"));
        messages.add(safePrefixEnd + 1, ChatMessage.ofText("assistant", RunContextAssembler.REFERENCE_CONTEXT_ACK));
    }
}
