package com.athena.run.worker;

import com.athena.common.PromptBoundarySanitizer;
import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.llm.client.TokenCounter;
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.run.entity.RunEntity;
import com.athena.run.worker.ContextBudgetCalculator.BudgetSpec;
import com.athena.run.worker.RunContextAssembler.CompressionEventListener;
import com.athena.run.worker.RunContextAssembler.MidRunSummaryResult;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 参照 Claude Code / Codex 的极简 Run 内上下文压缩器（主 Run 与子智能体共用）：
 * 1. 入口限流：工具返回进入模型上下文前按 4000 字符做头尾截断（原值完整保留于 execution_messages）；
 * 2. Microcompact：高水位触发后先将早于最近 2 轮的旧工具输出清理为极短占位符（零 LLM 成本）；
 * 3. Autocompact：仍超阈值时将早期执行轨迹整段替换为纯内存态结构化摘要，失败或无策略时按轮次安全裁剪。
 */
public final class MidRunContextCompactor {

    public static final int MAX_TOOL_RESULT_CONTEXT_CHARS = 4_000;
    private static final int INGRESS_HEAD_CHARS = 2_500;
    private static final int INGRESS_TAIL_CHARS = 1_000;

    static final int KEEP_RECENT_TOOL_ROUNDS = 2;
    private static final String CLEARED_PREFIX = "[旧工具输出已清理 | ";

    private MidRunContextCompactor() {}

    /**
     * 工具返回入上下文前截断（Codex 风格）：超 4000 字符保留首 2500 + 尾 1000，附带 tool_call_id 供按需回查。
     */
    public static String truncateToolResultForContext(
            String toolCallId, String rawOutput, boolean hasRecallTool) {
        if (rawOutput == null) {
            return "";
        }
        if (rawOutput.length() <= MAX_TOOL_RESULT_CONTEXT_CHARS) {
            return rawOutput;
        }
        String head = rawOutput.substring(0, INGRESS_HEAD_CHARS);
        String tail = rawOutput.substring(rawOutput.length() - INGRESS_TAIL_CHARS);
        String safeCallId = toolCallId != null ? toolCallId : "";
        String notice = hasRecallTool && !safeCallId.isEmpty()
                ? "\n...[已截断，原长 " + rawOutput.length()
                        + " 字符；如需完整原值请调用 get_tool_call_result(tool_call_id=\"" + safeCallId + "\")]...\n"
                : "\n...[已截断，原长 " + rawOutput.length() + " 字符]...\n";
        return head + notice + tail;
    }

    /**
     * 在每轮 LLM 请求前评估并按需执行 Run 内 Microcompact -> Autocompact -> 统一兜底裁剪。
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
            CompressionEventListener eventListener) {
        if (run == null || runtime == null || messages == null || tokenCounter == null) {
            return;
        }
        String encoding = runtime.tokenizerEncoding() != null ? runtime.tokenizerEncoding().value() : "o200k_base";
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

        // Step 1: Microcompact（零 LLM 成本清理早于最近 2 轮的旧工具输出）
        long t1Start = System.currentTimeMillis();
        if (clearOldToolResults(messages, safePrefixEnd, KEEP_RECENT_TOOL_ROUNDS, hasRecallTool)) {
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
                    0,
                    0);
            totalTokens = afterT1;
            if (totalTokens <= budget.effectiveTriggerTokens()) {
                return;
            }
        }

        // Step 2: Autocompact（整段替换为纯内存态结构化执行摘要）
        boolean autocompactSucceeded = false;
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
                    String previousSummary = extractExistingRunSummary(olderExec);
                    Optional<MidRunSummaryResult> summaryOpt = contextAssembler.summarizeMidRunTrajectory(
                            run, policy, previousSummary, olderExec, budget.summaryBudgetTokens());
                    if (summaryOpt.isPresent()) {
                        MidRunSummaryResult res = summaryOpt.get();
                        replaceRangeWithExecutionSummary(messages, safePrefixEnd, keepStartIdx, res.summaryText());
                        autocompactSucceeded = true;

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

        // Step 3: 统一兜底（未配置策略或压缩失败且超 95% 硬上限时，按完整工具轮次丢弃最老执行轮次）
        if (!autocompactSucceeded && totalTokens > budget.hardInputLimitTokens()) {
            long fbStart = System.currentTimeMillis();
            int tokensBeforeFb = totalTokens;
            boolean droppedAny = false;
            while (totalTokens > budget.hardInputLimitTokens()) {
                List<ToolRoundSpan> rounds = findToolRounds(messages, safePrefixEnd);
                if (rounds.size() <= 1) {
                    break;
                }
                ToolRoundSpan oldest = rounds.get(0);
                messages.subList(oldest.startIdx(), oldest.endExclusive()).clear();
                droppedAny = true;
                totalTokens = toolsTokens
                        + ContextBudgetCalculator.countChatMessagesTokens(messages, tokenCounter, encoding);
            }
            if (droppedAny) {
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

    private static boolean clearOldToolResults(
            List<ChatMessage> messages,
            int prefixEndIndex,
            int keepRecentRounds,
            boolean hasRecallTool) {
        List<ToolRoundSpan> rounds = findToolRounds(messages, prefixEndIndex);
        if (rounds.size() <= keepRecentRounds) {
            return false;
        }
        int clearEndRound = rounds.size() - keepRecentRounds;
        boolean clearedAny = false;
        for (int r = 0; r < clearEndRound; r++) {
            ToolRoundSpan span = rounds.get(r);
            for (int idx = span.startIdx(); idx < span.endExclusive(); idx++) {
                ChatMessage msg = messages.get(idx);
                if (!"tool".equals(msg.role()) || !(msg.content() instanceof String raw)) {
                    continue;
                }
                if (raw.startsWith(CLEARED_PREFIX)) {
                    continue;
                }
                String placeholder = buildClearedPlaceholder(msg.toolCallId(), hasRecallTool);
                if (raw.length() <= placeholder.length()) {
                    continue;
                }
                messages.set(idx, ChatMessage.ofToolResult(msg.toolCallId(), placeholder));
                clearedAny = true;
            }
        }
        return clearedAny;
    }

    private static String buildClearedPlaceholder(String toolCallId, boolean hasRecallTool) {
        String safeCallId = toolCallId != null ? toolCallId : "";
        if (hasRecallTool && !safeCallId.isEmpty()) {
            return CLEARED_PREFIX + "tool_call_id=" + safeCallId
                    + " | 如需原值请调用 get_tool_call_result(tool_call_id=\"" + safeCallId + "\")]";
        }
        return CLEARED_PREFIX + "tool_call_id=" + safeCallId + "]";
    }

    record ToolRoundSpan(int startIdx, int endExclusive) {}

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
