package com.athena.run.worker;

import com.athena.common.PromptBoundarySanitizer;
import com.athena.config.properties.LlmProperties;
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

    private MidRunContextCompactor() {
    }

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
        compactIfNeeded(
                run,
                runtime,
                policy,
                null,
                messages,
                prefixEndIndex,
                tools,
                toolsTokens,
                tokenCounter,
                contextAssembler,
                eventListener);
    }

    /**
     * 在每轮 LLM 请求前评估并按需执行 Run 内 Microcompact -> Autocompact -> 统一兜底裁剪（支持注入
     * LlmProperties 预算默认参数）。
     */
    public static void compactIfNeeded(
            RunEntity run,
            RuntimeModelProfile runtime,
            LlmCompressionPolicyVersionEntity policy,
            LlmProperties llmProperties,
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
        BudgetSpec budget = ContextBudgetCalculator.computeBudget(runtime, policy, llmProperties);
        int totalTokens = countTotalTokens(messages, toolsTokens, tokenCounter, encoding);
        if (totalTokens <= budget.effectiveTriggerTokens()) {
            return;
        }

        CompactionContext ctx = new CompactionContext(
                run,
                policy,
                budget,
                messages,
                Math.max(0, Math.min(prefixEndIndex, messages.size())),
                hasGetToolCallResultTool(tools),
                toolsTokens,
                tokenCounter,
                encoding,
                contextAssembler,
                eventListener != null ? eventListener : CompressionEventListener.NOOP);

        totalTokens = runMicrocompactStep(ctx, totalTokens);
        if (totalTokens <= budget.effectiveTriggerTokens()) {
            return;
        }

        AutocompactOutcome outcome = runAutocompactStep(ctx, totalTokens);
        if (outcome.succeeded() && outcome.totalTokens() <= budget.effectiveTriggerTokens()) {
            return;
        }

        if (!outcome.succeeded() && outcome.totalTokens() > budget.hardInputLimitTokens()) {
            runDeterministicFallbackStep(ctx, outcome.totalTokens());
        }
    }

    private static int runMicrocompactStep(CompactionContext ctx, int totalTokens) {
        long startMs = System.currentTimeMillis();
        boolean cleared = clearOldToolResults(
                ctx.messages(), ctx.safePrefixEnd(), KEEP_RECENT_TOOL_ROUNDS, ctx.hasRecallTool());
        if (!cleared) {
            return totalTokens;
        }
        int afterTokens = countTotalTokens(ctx.messages(), ctx.toolsTokens(), ctx.tokenCounter(), ctx.encoding());
        RunContextAssembler.logCompressionEvent(
                ctx.run(),
                "mid_run",
                "micro_fold",
                totalTokens,
                afterTokens,
                ctx.budget(),
                Math.max(0L, System.currentTimeMillis() - startMs),
                false,
                0,
                0);
        return afterTokens;
    }

    private static AutocompactOutcome runAutocompactStep(CompactionContext ctx, int totalTokens) {
        if (ctx.policy() == null || ctx.contextAssembler() == null) {
            return new AutocompactOutcome(false, totalTokens);
        }
        List<ToolRoundSpan> rounds = findToolRounds(ctx.messages(), ctx.safePrefixEnd());
        if (rounds.size() <= KEEP_RECENT_TOOL_ROUNDS) {
            return new AutocompactOutcome(false, totalTokens);
        }
        int keepStartIdx = rounds.get(rounds.size() - KEEP_RECENT_TOOL_ROUNDS).startIdx();
        if (keepStartIdx <= ctx.safePrefixEnd()) {
            return new AutocompactOutcome(false, totalTokens);
        }

        long startMs = System.currentTimeMillis();
        ctx.listener()
                .onCompressionStarted(
                        "mid_run", "llm_summary", totalTokens, ctx.budget().effectiveTriggerTokens());

        List<ChatMessage> olderExec = new ArrayList<>(ctx.messages().subList(ctx.safePrefixEnd(), keepStartIdx));
        String previousSummary = extractExistingRunSummary(olderExec);
        Optional<MidRunSummaryResult> summaryOpt = ctx.contextAssembler()
                .summarizeMidRunTrajectory(
                        ctx.run(),
                        ctx.policy(),
                        previousSummary,
                        olderExec,
                        ctx.budget().summaryBudgetTokens());
        if (summaryOpt.isEmpty()) {
            return new AutocompactOutcome(false, totalTokens);
        }

        MidRunSummaryResult res = summaryOpt.get();
        replaceRangeWithExecutionSummary(ctx.messages(), ctx.safePrefixEnd(), keepStartIdx, res.summaryText());
        int afterTokens = countTotalTokens(ctx.messages(), ctx.toolsTokens(), ctx.tokenCounter(), ctx.encoding());
        long durationMs = Math.max(0L, System.currentTimeMillis() - startMs);
        RunContextAssembler.logCompressionEvent(
                ctx.run(),
                "mid_run",
                "llm_summary",
                totalTokens,
                afterTokens,
                ctx.budget(),
                durationMs,
                false,
                res.promptTokens(),
                res.completionTokens());
        ctx.listener()
                .onCompressionCompleted(
                        "mid_run", "llm_summary", totalTokens, afterTokens, durationMs, false);
        return new AutocompactOutcome(true, afterTokens);
    }

    private static void runDeterministicFallbackStep(CompactionContext ctx, int tokensBeforeFb) {
        long startMs = System.currentTimeMillis();
        int totalTokens = tokensBeforeFb;
        boolean droppedAny = false;
        while (totalTokens > ctx.budget().hardInputLimitTokens()) {
            List<ToolRoundSpan> rounds = findToolRounds(ctx.messages(), ctx.safePrefixEnd());
            if (rounds.size() <= 1) {
                break;
            }
            ToolRoundSpan oldest = rounds.get(0);
            ctx.messages().subList(oldest.startIdx(), oldest.endExclusive()).clear();
            droppedAny = true;
            totalTokens = countTotalTokens(ctx.messages(), ctx.toolsTokens(), ctx.tokenCounter(), ctx.encoding());
        }
        if (!droppedAny) {
            return;
        }
        injectMidRunOmissionNotice(ctx.messages(), ctx.safePrefixEnd(), ctx.hasRecallTool());
        totalTokens = countTotalTokens(ctx.messages(), ctx.toolsTokens(), ctx.tokenCounter(), ctx.encoding());
        long durationMs = Math.max(0L, System.currentTimeMillis() - startMs);
        RunContextAssembler.logCompressionEvent(
                ctx.run(),
                "mid_run",
                "deterministic_fallback",
                tokensBeforeFb,
                totalTokens,
                ctx.budget(),
                durationMs,
                true,
                0,
                0);
        ctx.listener()
                .onCompressionCompleted(
                        "mid_run", "deterministic_fallback", tokensBeforeFb, totalTokens, durationMs, true);
    }

    private static int countTotalTokens(
            List<ChatMessage> messages,
            int toolsTokens,
            TokenCounter tokenCounter,
            String encoding) {
        return toolsTokens + ContextBudgetCalculator.countChatMessagesTokens(messages, tokenCounter, encoding);
    }

    private record CompactionContext(
            RunEntity run,
            LlmCompressionPolicyVersionEntity policy,
            BudgetSpec budget,
            List<ChatMessage> messages,
            int safePrefixEnd,
            boolean hasRecallTool,
            int toolsTokens,
            TokenCounter tokenCounter,
            String encoding,
            RunContextAssembler contextAssembler,
            CompressionEventListener listener) {
    }

    private record AutocompactOutcome(boolean succeeded, int totalTokens) {
    }

    static boolean hasGetToolCallResultTool(List<Map<String, Object>> tools) {
        if (tools == null || tools.isEmpty()) {
            return false;
        }
        for (Map<String, Object> tool : tools) {
            if (isRecallToolDefinition(tool)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isRecallToolDefinition(Map<String, Object> tool) {
        if (tool == null || !(tool.get("function") instanceof Map<?, ?> fn)) {
            return false;
        }
        if (!(fn.get("name") instanceof String name)) {
            return false;
        }
        String trimmed = name.trim();
        return "get_tool_call_result".equals(trimmed)
                || "builtin_tool_call_result_get".equals(trimmed);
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

    record ToolRoundSpan(int startIdx, int endExclusive) {
    }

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
