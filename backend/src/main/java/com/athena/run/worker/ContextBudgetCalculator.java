package com.athena.run.worker;

import com.athena.config.JacksonConfig;
import com.athena.config.properties.LlmProperties;
import com.athena.llm.client.LlmContentPart;
import com.athena.llm.client.LlmContentPart.ImageDataPart;
import com.athena.llm.client.LlmContentPart.TextPart;
import com.athena.llm.client.LlmMessage;
import com.athena.llm.client.LlmToolCall;
import com.athena.llm.client.LlmToolDefinition;
import com.athena.llm.client.TokenCounter;
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;

/**
 * 上下文窗口与压缩预算计算器：结合模型输入窗口、全局策略上限与比例，以及工具 Schema 开销计算精确预算。
 */
public final class ContextBudgetCalculator {

    public static final int IMAGE_TOKEN_ESTIMATE = 1_000;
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

    public static String resolveEncoding(RuntimeModelProfile profile) {
        return profile != null && profile.tokenizerEncoding() != null
                ? profile.tokenizerEncoding().value()
                : TokenizerEncoding.O200K_BASE.value();
    }

    public static int computeUsableInputWindow(RuntimeModelProfile runtime) {
        if (runtime == null) {
            return 1;
        }
        return computeUsableInputWindow(
                runtime.contextWindowTokens(), runtime.maxOutputTokens());
    }

    public static int computeUsableInputWindow(int contextWindowTokens, int maxOutputTokens) {
        int safeWindow = Math.max(1, contextWindowTokens);
        int safeOutput = Math.max(0, maxOutputTokens);
        int reservedOutput = Math.min(safeOutput, safeWindow / 2);
        return Math.max(1, safeWindow - reservedOutput);
    }

    public static BudgetSpec computeBudget(
            RuntimeModelProfile runtime, LlmCompressionPolicyVersionEntity policy) {
        return computeBudget(runtime, policy, LlmProperties.defaults());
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
        LlmProperties effectiveDefaults = defaults != null ? defaults : LlmProperties.defaults();

        double triggerRatio = policy.getTriggerRatio() != null
                ? policy.getTriggerRatio()
                : effectiveDefaults.defaultTriggerRatio();
        long policyTrigger = policy.getTriggerTokens() != null
                ? policy.getTriggerTokens()
                : effectiveDefaults.defaultTriggerTokens();
        int ratioTrigger = Math.max(1, (int) Math.floor(usableInputWindow * triggerRatio));
        int effectiveTriggerTokens = (int) Math.min(policyTrigger, ratioTrigger);

        double targetRatio = policy.getTargetRatio() != null
                ? policy.getTargetRatio()
                : Math.min(effectiveDefaults.defaultTargetRatio(), triggerRatio * 0.75);
        int scaledTriggerTarget = (int) Math.floor(effectiveTriggerTokens * (targetRatio / triggerRatio));
        int ratioWindowTarget = (int) Math.floor(usableInputWindow * targetRatio);
        int effectiveTargetTokens = Math.max(
                1,
                Math.min(
                        Math.min(scaledTriggerTarget, ratioWindowTarget),
                        Math.max(1, effectiveTriggerTokens - 1)));

        double recentRatio = policy.getRecentRatio() != null
                ? policy.getRecentRatio()
                : effectiveDefaults.defaultRecentRatio();
        long recentCap = policy.getRecentTokenCap() != null
                ? policy.getRecentTokenCap()
                : effectiveDefaults.defaultRecentTokenCap();
        int recentBudgetTokens = Math.max(
                1,
                (int) Math.min(
                        Math.floor(effectiveTriggerTokens * recentRatio),
                        recentCap));

        double summaryRatio = policy.getSummaryRatio() != null
                ? policy.getSummaryRatio()
                : effectiveDefaults.defaultSummaryRatio();
        long summaryCap = policy.getSummaryTokenCap() != null
                ? policy.getSummaryTokenCap()
                : effectiveDefaults.defaultSummaryTokenCap();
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
            List<LlmToolDefinition> tools, TokenCounter tokenCounter, String encoding) {
        if (tools == null || tools.isEmpty() || tokenCounter == null) {
            return 0;
        }
        return tokenCounter.countTokens(toJsonString(tools), encoding);
    }

    /**
     * 提取 LlmMessage 的纯文本内容（忽略 ImageDataPart 的 Base64 数据）。
     */
    public static String extractContentText(LlmMessage message) {
        if (message == null) {
            return "";
        }
        return message.plainText();
    }

    /**
     * 计算单条 LlmMessage 的 Token 数：TextPart 按 BPE 计数、ImageDataPart 按固定图像估算值计数，
     * 并叠加 assistant toolCalls 开销。
     */
    public static int countMessageTokens(
            LlmMessage message, TokenCounter tokenCounter, String encoding) {
        if (message == null || tokenCounter == null) {
            return 0;
        }
        StringBuilder textBuilder = new StringBuilder();
        int imageCount = 0;
        for (LlmContentPart part : message.parts()) {
            if (part instanceof TextPart textPart) {
                if (textPart.text() != null && !textPart.text().isEmpty()) {
                    if (!textBuilder.isEmpty()) {
                        textBuilder.append('\n');
                    }
                    textBuilder.append(textPart.text());
                }
            } else if (part instanceof ImageDataPart) {
                imageCount++;
            }
        }
        String roleValue = message.role() != null ? message.role().value() : "user";
        int tokens = tokenCounter.countMessageTokens(roleValue, textBuilder.toString(), encoding);
        tokens += imageCount * IMAGE_TOKEN_ESTIMATE;
        if (message.toolCalls() != null && !message.toolCalls().isEmpty()) {
            tokens += countToolCallsTokens(message.toolCalls(), tokenCounter, encoding);
        }
        return tokens;
    }

    /**
     * 计算完整 LlmMessage 列表的总 Token 数。
     */
    public static int countMessagesTokens(
            List<LlmMessage> messages, TokenCounter tokenCounter, String encoding) {
        if (messages == null || messages.isEmpty() || tokenCounter == null) {
            return 0;
        }
        int total = 0;
        for (LlmMessage msg : messages) {
            total += countMessageTokens(msg, tokenCounter, encoding);
        }
        return total;
    }

    private static int countToolCallsTokens(
            List<LlmToolCall> toolCalls, TokenCounter tokenCounter, String encoding) {
        int total = 0;
        for (LlmToolCall call : toolCalls) {
            if (call == null) {
                continue;
            }
            String serialized = (call.id() != null ? call.id() : "")
                    + " " + (call.name() != null ? call.name() : "")
                    + " " + (call.argumentsJson() != null ? call.argumentsJson() : "");
            total += tokenCounter.countTokens(serialized, encoding);
        }
        return total;
    }

    private static String toJsonString(Object value) {
        try {
            return JSON_MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            return String.valueOf(value);
        }
    }
}
