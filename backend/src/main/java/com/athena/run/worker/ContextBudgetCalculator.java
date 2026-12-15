package com.athena.run.worker;

import com.athena.config.JacksonConfig;
import com.athena.config.properties.LlmProperties;
import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.llm.client.TokenCounter;
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;

/**
 * 上下文窗口与压缩预算计算器：结合模型输入窗口、全局策略上限与比例，以及工具 Schema 开销计算精确预算。
 */
public final class ContextBudgetCalculator {

    private static final double HARD_INPUT_LIMIT_RATIO = 0.95;
    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();

    private ContextBudgetCalculator() {
    }

    /**
     * 针对当前模型与压缩策略计算出的完整 Token 预算规格。
     */
    public record BudgetSpec(
            int usableInputWindow,
            int effectiveTriggerTokens,
            int effectiveTargetTokens,
            int hardInputLimitTokens,
            int recentBudgetTokens,
            int summaryBudgetTokens) {
    }

    /**
     * 计算当前模型的可用输入窗口。
     */
    public static int computeUsableInputWindow(RuntimeModelProfile runtime) {
        if (runtime == null) {
            return 1;
        }
        return computeUsableInputWindow(
                runtime.contextWindowTokens(), runtime.maxOutputTokens());
    }

    /**
     * 根据总上下文窗口与最大输出上限计算可用输入窗口，并对异常配置做半窗封顶保护。
     */
    public static int computeUsableInputWindow(int contextWindowTokens, int maxOutputTokens) {
        int safeWindow = Math.max(1, contextWindowTokens);
        int safeOutput = Math.max(0, maxOutputTokens);
        int reservedOutput = Math.min(safeOutput, safeWindow / 2);
        return Math.max(1, safeWindow - reservedOutput);
    }

    /**
     * 计算有效触发阈值、目标回落水位、硬上限与近期原文/摘要预算。
     */
    public static BudgetSpec computeBudget(
            RuntimeModelProfile runtime, LlmCompressionPolicyVersionEntity policy) {
        return computeBudget(runtime, policy, new LlmProperties());
    }

    public static BudgetSpec computeBudget(
            RuntimeModelProfile runtime,
            LlmCompressionPolicyVersionEntity policy,
            LlmProperties defaults) {
        int usableInputWindow = computeUsableInputWindow(runtime);
        int hardInputLimitTokens = Math.max(1, (int) Math.floor(usableInputWindow * HARD_INPUT_LIMIT_RATIO));
        if (policy == null) {
            return new BudgetSpec(
                    usableInputWindow,
                    hardInputLimitTokens,
                    hardInputLimitTokens,
                    hardInputLimitTokens,
                    0,
                    0);
        }
        LlmProperties effectiveDefaults = defaults != null ? defaults : new LlmProperties();

        double triggerRatio = policy.getTriggerRatio() != null
                ? policy.getTriggerRatio()
                : effectiveDefaults.getDefaultTriggerRatio();
        long policyTrigger = policy.getTriggerTokens() != null
                ? policy.getTriggerTokens()
                : effectiveDefaults.getDefaultTriggerTokens();
        int ratioTrigger = Math.max(1, (int) Math.floor(usableInputWindow * triggerRatio));
        int effectiveTriggerTokens = (int) Math.min(policyTrigger, ratioTrigger);

        double targetRatio = policy.getTargetRatio() != null
                ? policy.getTargetRatio()
                : Math.min(effectiveDefaults.getDefaultTargetRatio(), triggerRatio * 0.75);
        int scaledTriggerTarget = (int) Math.floor(effectiveTriggerTokens * (targetRatio / triggerRatio));
        int ratioWindowTarget = (int) Math.floor(usableInputWindow * targetRatio);
        int effectiveTargetTokens = Math.max(
                1,
                Math.min(
                        Math.min(scaledTriggerTarget, ratioWindowTarget),
                        Math.max(1, effectiveTriggerTokens - 1)));

        double recentRatio = policy.getRecentRatio() != null
                ? policy.getRecentRatio()
                : effectiveDefaults.getDefaultRecentRatio();
        long recentCap = policy.getRecentTokenCap() != null
                ? policy.getRecentTokenCap()
                : effectiveDefaults.getDefaultRecentTokenCap();
        int recentBudgetTokens = Math.max(
                1,
                (int) Math.min(
                        Math.floor(effectiveTriggerTokens * recentRatio),
                        recentCap));

        double summaryRatio = policy.getSummaryRatio() != null
                ? policy.getSummaryRatio()
                : effectiveDefaults.getDefaultSummaryRatio();
        long summaryCap = policy.getSummaryTokenCap() != null
                ? policy.getSummaryTokenCap()
                : effectiveDefaults.getDefaultSummaryTokenCap();
        int summaryBudgetTokens = Math.max(
                1,
                (int) Math.min(
                        Math.floor(effectiveTriggerTokens * summaryRatio),
                        summaryCap));

        return new BudgetSpec(
                usableInputWindow,
                effectiveTriggerTokens,
                effectiveTargetTokens,
                hardInputLimitTokens,
                recentBudgetTokens,
                summaryBudgetTokens);
    }

    /**
     * 计算本次请求挂载的工具 Schema 序列占用的 Token 数。
     */
    public static int countToolsTokens(
            List<Map<String, Object>> tools, TokenCounter tokenCounter, String encoding) {
        if (tools == null || tools.isEmpty() || tokenCounter == null) {
            return 0;
        }
        try {
            String json = JSON_MAPPER.writeValueAsString(tools);
            return tokenCounter.countTokens(json, encoding);
        } catch (JsonProcessingException e) {
            return tokenCounter.countTokens(tools.toString(), encoding);
        }
    }

    /**
     * 安全提取 ChatMessage.content() 的文本表示（兼容纯文本与多模态 parts 列表）。
     */
    public static String extractContentText(Object content) {
        if (content == null) {
            return "";
        }
        if (content instanceof String s) {
            return s;
        }
        try {
            return JSON_MAPPER.writeValueAsString(content);
        } catch (JsonProcessingException e) {
            return String.valueOf(content);
        }
    }

    /**
     * 计算单条 ChatMessage 的 Token 数（含角色、文本内容及 assistant tool_calls JSON 序列化开销）。
     */
    public static int countChatMessageTokens(
            ChatMessage message, TokenCounter tokenCounter, String encoding) {
        if (message == null || tokenCounter == null) {
            return 0;
        }
        String contentText = extractContentText(message.content());
        int tokens = tokenCounter.countMessageTokens(message.role(), contentText, encoding);
        if (message.toolCalls() != null && !message.toolCalls().isEmpty()) {
            try {
                tokens += tokenCounter.countTokens(
                        JSON_MAPPER.writeValueAsString(message.toolCalls()), encoding);
            } catch (JsonProcessingException e) {
                tokens += tokenCounter.countTokens(message.toolCalls().toString(), encoding);
            }
        }
        return tokens;
    }

    /**
     * 计算完整 ChatMessage 列表的总 Token 数。
     */
    public static int countChatMessagesTokens(
            List<ChatMessage> messages, TokenCounter tokenCounter, String encoding) {
        if (messages == null || messages.isEmpty() || tokenCounter == null) {
            return 0;
        }
        int total = 0;
        for (ChatMessage msg : messages) {
            total += countChatMessageTokens(msg, tokenCounter, encoding);
        }
        return total;
    }
}
