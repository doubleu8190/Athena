package com.athena.run.worker;


import com.athena.llm.enums.TokenizerEncoding;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.llm.client.TokenCounter;
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.run.entity.RunEntity;
import com.athena.run.service.RunMidCompactionCheckpointStore;
import com.athena.run.service.RunMidCompactionCheckpointStore.MidCompactionCheckpoint;
import com.athena.run.worker.RunContextAssembler.CompressionEventListener;
import com.athena.run.worker.RunContextAssembler.MidRunSummaryResult;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class MidRunContextCompactorTest {

    private final TokenCounter tokenCounter = new TokenCounter();
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-11T10:00:00Z"), ZoneOffset.UTC);

    private static RuntimeModelProfile runtime(int window, int maxOut) {
        return new RuntimeModelProfile(
                "llmprof_1",
                "Test",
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
                0.2,
                false,
                1);
    }

    private static LlmCompressionPolicyVersionEntity policy(long triggerTokens) {
        LlmCompressionPolicyVersionEntity p = new LlmCompressionPolicyVersionEntity();
        p.setId("cmpol_1");
        p.setCompressionModelProfileId("llmprof_comp");
        p.setTriggerTokens(triggerTokens);
        p.setTriggerRatio(0.75);
        p.setRecentRatio(0.25);
        p.setRecentTokenCap(5_000L);
        p.setSummaryRatio(0.15);
        p.setSummaryTokenCap(1_000L);
        return p;
    }

    private static RunEntity sampleRun() {
        RunEntity run = new RunEntity();
        run.setId("run_1");
        run.setSessionId("ses_1");
        run.setDepth(0);
        run.setExecutionEpoch(2L);
        return run;
    }

    private static void appendToolRound(List<ChatMessage> messages, String callId, String resultText) {
        messages.add(new ChatMessage(
                "assistant",
                "",
                null,
                List.of(Map.of("id", callId, "type", "function", "function", Map.of("name", "fetch_data", "arguments", "{}")))));
        messages.add(ChatMessage.ofToolResult(callId, resultText));
    }

    @Test
    void doesNotMutateMessagesBelowEffectiveTriggerForKvCachePreservation() {
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.ofText("system", "sys"));
        messages.add(ChatMessage.ofText("user", "hi"));
        appendToolRound(messages, "call_1", "short result");

        String originalToolContent = (String) messages.get(3).content();
        RunContextAssembler assembler = mock(RunContextAssembler.class);
        RunMidCompactionCheckpointStore store = mock(RunMidCompactionCheckpointStore.class);

        MidRunContextCompactor.compactIfNeeded(
                sampleRun(),
                runtime(128_000, 4_000),
                policy(48_000L),
                messages,
                2,
                List.of(),
                0,
                tokenCounter,
                assembler,
                store,
                clock,
                CompressionEventListener.NOOP);

        assertEquals(originalToolContent, messages.get(3).content());
        verify(assembler, never()).summarizeMidRunTrajectory(any(), any(), any(), any(), anyInt());
        verify(store, never()).saveIfNewer(any());
    }

    @Test
    void tier1MicroFoldsOlderLargeToolOutputsAndAdaptsRecallHint() {
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.ofText("system", "sys"));
        messages.add(ChatMessage.ofText("user", "analyze"));
        String bigPayload = "DATA_ROW_12345 ".repeat(120);
        appendToolRound(messages, "call_old", bigPayload);
        appendToolRound(messages, "call_recent_1", "recent_1");
        appendToolRound(messages, "call_recent_2", "recent_2");

        List<Map<String, Object>> toolsWithRecall = List.of(
                Map.of("type", "function", "function", Map.of("name", "get_tool_call_result")));
        RunContextAssembler assembler = mock(RunContextAssembler.class);

        MidRunContextCompactor.compactIfNeeded(
                sampleRun(),
                runtime(2_000, 200),
                policy(450L),
                messages,
                2,
                toolsWithRecall,
                0,
                tokenCounter,
                assembler,
                null,
                clock,
                CompressionEventListener.NOOP);

        String foldedOld = (String) messages.get(3).content();
        assertTrue(foldedOld.contains("工具输出已折叠"));
        assertTrue(foldedOld.contains("get_tool_call_result(tool_call_id=\"call_old\")"));
        assertEquals("recent_1", messages.get(5).content());
        assertEquals("recent_2", messages.get(7).content());
        verify(assembler, never()).summarizeMidRunTrajectory(any(), any(), any(), any(), anyInt());
    }

    @Test
    void tier1OmitsRecallHintWhenRecallToolNotMounted() {
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.ofText("system", "sys"));
        messages.add(ChatMessage.ofText("user", "analyze"));
        appendToolRound(messages, "call_old", "X".repeat(1200));
        appendToolRound(messages, "call_recent_1", "r1");
        appendToolRound(messages, "call_recent_2", "r2");

        MidRunContextCompactor.compactIfNeeded(
                sampleRun(),
                runtime(2_000, 200),
                policy(180L),
                messages,
                2,
                List.of(),
                0,
                tokenCounter,
                null,
                null,
                clock,
                CompressionEventListener.NOOP);

        String foldedOld = (String) messages.get(3).content();
        assertTrue(foldedOld.contains("工具输出已折叠"));
        assertFalse(foldedOld.contains("get_tool_call_result"));
    }

    @Test
    void tier2SummarizesOlderRoundsAndPersistsRedisCheckpoint() {
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.ofText("system", "sys"));
        messages.add(ChatMessage.ofText("user", "analyze"));
        appendToolRound(messages, "call_1", "A".repeat(400));
        appendToolRound(messages, "call_2", "B".repeat(400));
        appendToolRound(messages, "call_3", "C".repeat(400));
        appendToolRound(messages, "call_4", "recent_4");
        appendToolRound(messages, "call_5", "recent_5");

        RunContextAssembler assembler = mock(RunContextAssembler.class);
        when(assembler.summarizeMidRunTrajectory(any(), any(), any(), any(), anyInt()))
                .thenReturn(Optional.of(new MidRunSummaryResult("## 当前任务目标\n完成分析", 120, 30)));
        when(assembler.resolveCoveredExecSeqBeforeToolCall("run_1", "call_4")).thenReturn(6L);

        RunMidCompactionCheckpointStore store = mock(RunMidCompactionCheckpointStore.class);
        List<String> events = new ArrayList<>();
        CompressionEventListener listener = new CompressionEventListener() {
            @Override
            public void onCompressionStarted(String scope, String tier, int tokensBefore, int effectiveTrigger) {
                events.add("started:" + scope + ":" + tier);
            }

            @Override
            public void onCompressionCompleted(
                    String scope, String tier, int tokensBefore, int tokensAfter, long durationMs, boolean fallbackUsed) {
                events.add("completed:" + scope + ":" + tier + ":" + fallbackUsed);
            }
        };

        MidRunContextCompactor.compactIfNeeded(
                sampleRun(),
                runtime(2_000, 200),
                policy(120L),
                messages,
                2,
                List.of(),
                0,
                tokenCounter,
                assembler,
                store,
                clock,
                listener);

        // prefix(2) + summary_user(1) + summary_ack(1) + recent_4(2) + recent_5(2) = 8
        assertEquals(8, messages.size());
        assertTrue(((String) messages.get(2).content()).contains("<run_execution_summary>"));
        assertEquals("recent_4", messages.get(5).content());
        assertEquals("recent_5", messages.get(7).content());

        ArgumentCaptor<MidCompactionCheckpoint> cpCaptor = ArgumentCaptor.forClass(MidCompactionCheckpoint.class);
        verify(store).saveIfNewer(cpCaptor.capture());
        assertEquals(6L, cpCaptor.getValue().coveredThroughExecSeq());
        assertEquals(List.of("started:mid_run:llm_summary", "completed:mid_run:llm_summary:false"), events);
    }

    @Test
    void deterministicFallbackDropsOldestWholeRoundsWithoutOrphaningToolResults() {
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.ofText("system", "sys"));
        messages.add(ChatMessage.ofText("user", "analyze"));
        appendToolRound(messages, "call_1", "Z".repeat(500));
        appendToolRound(messages, "call_2", "Y".repeat(500));
        appendToolRound(messages, "call_3", "recent_3");

        RunContextAssembler assembler = mock(RunContextAssembler.class);
        when(assembler.summarizeMidRunTrajectory(any(), any(), any(), any(), anyInt()))
                .thenReturn(Optional.empty());

        MidRunContextCompactor.compactIfNeeded(
                sampleRun(),
                runtime(400, 100), // usable=300, hardLimit=285
                policy(100L),
                messages,
                2,
                List.of(),
                0,
                tokenCounter,
                assembler,
                null,
                clock,
                CompressionEventListener.NOOP);

        // 验证至少保留了最后一轮工具调用且 assistant/tool 成对完整
        List<MidRunContextCompactor.ToolRoundSpan> remainingRounds =
                MidRunContextCompactor.findToolRounds(messages, 2);
        assertFalse(remainingRounds.isEmpty());
        assertTrue(messages.stream().anyMatch(m -> "tool".equals(m.role()) && "recent_3".equals(m.content())));
    }
}
