package com.athena.run.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.llm.client.LlmMessage;
import com.athena.llm.client.LlmToolCall;
import com.athena.llm.client.LlmToolDefinition;
import com.athena.llm.client.TokenCounter;
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.run.worker.ContextBudgetCalculator.BudgetSpec;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ContextBudgetCalculatorTest {

    private static RuntimeModelProfile profile(int window, int maxOut) {
        return new RuntimeModelProfile(
                "llmprof_1",
                "llmprov_1",
                "openai_compatible",
                LlmProtocol.CHAT_COMPLETIONS,
                "Test Model",
                "https://api.example.com/v1",
                "gpt-test",
                "sk-test",
                window,
                TokenizerEncoding.O200K_BASE,
                true,
                true,
                true,
                maxOut,
                60,
                300,
                4,
                null,
                0.2,
                false,
                1);
    }

    @Test
    void computesDynamicEffectiveTriggerAsMinOfPolicyTokensAndRatioWindow() {
        LlmCompressionPolicyVersionEntity policy = new LlmCompressionPolicyVersionEntity();
        policy.setTriggerTokens(48_000L);
        policy.setTriggerRatio(0.75);
        policy.setTargetRatio(0.55);
        policy.setRecentRatio(0.25);
        policy.setRecentTokenCap(20_000L);
        policy.setSummaryRatio(0.08);
        policy.setSummaryTokenCap(4_000L);

        // 小窗口模型：usable = 32768 - 4096 = 28672; 28672 * 0.75 = 21504 < 48000
        BudgetSpec small = ContextBudgetCalculator.computeBudget(profile(32_768, 4_096), policy);
        assertEquals(28_672, small.usableInputWindow());
        assertEquals(21_504, small.effectiveTriggerTokens());
        assertEquals((int) Math.floor(28_672 * 0.55), small.effectiveTargetTokens());
        assertEquals((int) Math.floor(28_672 * 0.95), small.hardInputLimitTokens());
        assertEquals((int) Math.floor(21_504 * 0.25), small.recentBudgetTokens());
        assertEquals((int) Math.floor(21_504 * 0.08), small.summaryBudgetTokens());

        // 大窗口模型：usable = 200000 - 8000 = 192000; 192000 * 0.75 = 144000 > 48000 -> 取 48000
        BudgetSpec large = ContextBudgetCalculator.computeBudget(profile(200_000, 8_000), policy);
        assertEquals(192_000, large.usableInputWindow());
        assertEquals(48_000, large.effectiveTriggerTokens());
        assertEquals((int) Math.floor(48_000 * (0.55 / 0.75)), large.effectiveTargetTokens());
        assertEquals(12_000, large.recentBudgetTokens());
        assertEquals(3_840, large.summaryBudgetTokens());
    }

    @Test
    void fallsBackToHardInputLimitWhenPolicyIsNull() {
        BudgetSpec spec = ContextBudgetCalculator.computeBudget(profile(10_000, 2_000), null);
        assertEquals(8_000, spec.usableInputWindow());
        assertEquals(7_600, spec.hardInputLimitTokens());
        assertEquals(7_600, spec.effectiveTriggerTokens());
        assertEquals(7_600, spec.effectiveTargetTokens());
        assertEquals(0, spec.recentBudgetTokens());
        assertEquals(0, spec.summaryBudgetTokens());
    }

    @Test
    void countsToolsSchemaAndToolCallMessages() {
        TokenCounter counter = new TokenCounter();
        List<LlmToolDefinition> tools = List.of(
                new LlmToolDefinition("search", "Search docs", Map.of("type", "object")));
        int toolsTokens = ContextBudgetCalculator.countToolsTokens(tools, counter, "o200k_base");
        assertTrue(toolsTokens > 0);
        assertEquals(0, ContextBudgetCalculator.countToolsTokens(List.of(), counter, "o200k_base"));

        LlmMessage assistantWithCalls = LlmMessage.ofAssistantToolCalls(
                "",
                List.of(new LlmToolCall("call_1", "search", "{\"q\":\"athena\"}")));
        int msgTokens = ContextBudgetCalculator.countMessageTokens(assistantWithCalls, counter, "o200k_base");
        assertTrue(msgTokens > 4);
    }
}
