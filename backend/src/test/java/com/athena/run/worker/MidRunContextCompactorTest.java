package com.athena.run.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.llm.client.TokenCounter;
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.model.LlmModels.ModelProfileResponse;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.run.RunIntegrationTestSupport;
import com.athena.run.entity.RunEntity;
import com.athena.run.worker.RunContextAssembler.CompressionEventListener;
import com.athena.run.worker.compression.CompressionModels.EpisodeFact;
import com.athena.run.worker.compression.CompressionModels.EpisodePayload;
import com.athena.run.worker.compression.CompressionModels.MidRunCompressionState;
import com.athena.run.worker.compression.CompressionModels.MidRunEpisode;
import com.athena.run.worker.compression.CompressionModels.WorkingStateLedger;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MidRunContextCompactorTest {

    private final TokenCounter tokenCounter = new TokenCounter();

    private static final class CountingTokenCounter extends TokenCounter {
        private int countCalls;

        @Override
        public int countTokens(String text, String tokenizerEncoding) {
            countCalls++;
            return super.countTokens(text, tokenizerEncoding);
        }
    }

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

    private static LlmCompressionPolicyVersionEntity policy(
            String compProfileId, long triggerTokens) {
        LlmCompressionPolicyVersionEntity p = new LlmCompressionPolicyVersionEntity();
        p.setId("cmpol_1");
        p.setCompressionModelProfileId(compProfileId);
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

    private static void appendToolRound(
            List<ChatMessage> messages, String callId, String resultText) {
        messages.add(
                new ChatMessage(
                        "assistant",
                        "",
                        null,
                        List.of(
                                Map.of(
                                        "id",
                                        callId,
                                        "type",
                                        "function",
                                        "function",
                                        Map.of("name", "fetch_data", "arguments", "{}")))));
        messages.add(ChatMessage.ofToolResult(callId, resultText));
    }

    @Test
    void ingressTruncationPreservesShortOutputAndTruncatesHeadTailForLargeOutput() {
        assertEquals(
                "short",
                MidRunContextCompactor.truncateToolResultForContext("call_1", "short", true));

        String large = "HEAD_PART_".repeat(300) + "MIDDLE_".repeat(300) + "TAIL_PART_".repeat(150);
        String withRecall =
                MidRunContextCompactor.truncateToolResultForContext("call_big", large, true);
        assertTrue(withRecall.length() < large.length());
        assertTrue(withRecall.startsWith("HEAD_PART_"));
        assertTrue(withRecall.contains("TAIL_PART_"));
        assertTrue(withRecall.contains("get_tool_call_result(tool_call_id=\"call_big\")"));

        String withoutRecall =
                MidRunContextCompactor.truncateToolResultForContext("call_big", large, false);
        assertTrue(withoutRecall.contains("已省略"));
        assertFalse(withoutRecall.contains("get_tool_call_result"));
    }

    @Test
    void doesNotMutateMessagesBelowEffectiveTriggerForKvCachePreservation() {
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.ofText("system", "sys"));
        messages.add(ChatMessage.ofText("user", "hi"));
        appendToolRound(messages, "call_1", "short result");

        String originalToolContent = (String) messages.get(3).content();

        MidRunContextCompactor.compactIfNeeded(
                sampleRun(),
                runtime(128_000, 4_000),
                policy("llmprof_comp", 48_000L),
                messages,
                2,
                List.of(),
                0,
                tokenCounter,
                null,
                CompressionEventListener.NOOP);

        assertEquals(originalToolContent, messages.get(3).content());
    }

    @Test
    void microcompactClearsOlderToolOutputsAndAdaptsRecallHint() {
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.ofText("system", "sys"));
        messages.add(ChatMessage.ofText("user", "analyze"));
        String bigPayload = "DATA_ROW_12345 ".repeat(120);
        appendToolRound(messages, "call_old", bigPayload);
        appendToolRound(messages, "call_recent_1", "recent_1");
        appendToolRound(messages, "call_recent_2", "recent_2");

        List<Map<String, Object>> toolsWithRecall =
                List.of(
                        Map.of(
                                "type",
                                "function",
                                "function",
                                Map.of("name", "get_tool_call_result")));

        MidRunContextCompactor.compactIfNeeded(
                sampleRun(),
                runtime(2_000, 200),
                policy("llmprof_comp", 450L),
                messages,
                2,
                toolsWithRecall,
                0,
                tokenCounter,
                null,
                CompressionEventListener.NOOP);

        String clearedOld = (String) messages.get(3).content();
        assertTrue(clearedOld.contains("旧工具输出已清理"));
        assertTrue(clearedOld.contains("get_tool_call_result(tool_call_id=\"call_old\")"));
        assertEquals("recent_1", messages.get(5).content());
        assertEquals("recent_2", messages.get(7).content());
    }

    @Test
    void microcompactOmitsRecallHintWhenRecallToolNotMounted() {
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.ofText("system", "sys"));
        messages.add(ChatMessage.ofText("user", "analyze"));
        appendToolRound(messages, "call_old", "DATA_ROW_98765 ".repeat(120));
        appendToolRound(messages, "call_recent_1", "r1");
        appendToolRound(messages, "call_recent_2", "r2");

        MidRunContextCompactor.compactIfNeeded(
                sampleRun(),
                runtime(2_000, 200),
                policy("llmprof_comp", 300L),
                messages,
                2,
                List.of(),
                0,
                tokenCounter,
                null,
                CompressionEventListener.NOOP);

        String clearedOld = (String) messages.get(3).content();
        assertTrue(clearedOld.contains("旧工具输出已清理"));
        assertFalse(clearedOld.contains("get_tool_call_result"));
    }

    @Test
    void autocompactReplacesOlderRoundsWithInMemoryExecutionSummary() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_mid_compact",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_1", UserRole.SUPER_ADMIN, now);
                    ModelProfileResponse prof =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "Comp");
                    ctx.openAiServer()
                            .enqueueEpisodeJson(
                                    "{\"summary\":\"完成前3轮数据抓取\","
                                            + "\"facts\":[{\"fact\":\"抓取批次A/B/C完成\",\"subject\":null,\"scope_hint\":null,\"evidence_ref\":\"tool_call_id:call_1\",\"verbatim_spans\":[\"AAAA\"]}],"
                                            + "\"ledger_patches\":[{\"kind\":\"goal\",\"op\":\"upsert\",\"id\":\"G1\",\"subject\":null,\"text\":\"完成分析\",\"status\":\"active\",\"supersedes_id\":null,\"evidence_ref\":\"tool_call_id:call_1\",\"verbatim_spans\":[\"AAAA\"]}],"
                                            + "\"evidence_refs\":[\"tool_call_id:call_1\"]}");

                    List<ChatMessage> messages = new ArrayList<>();
                    messages.add(ChatMessage.ofText("system", "sys"));
                    messages.add(ChatMessage.ofText("user", "analyze"));
                    appendToolRound(messages, "call_1", "A".repeat(400));
                    appendToolRound(messages, "call_2", "B".repeat(400));
                    appendToolRound(messages, "call_3", "C".repeat(400));
                    appendToolRound(messages, "call_4", "recent_4");
                    appendToolRound(messages, "call_5", "recent_5");

                    List<String> events = new ArrayList<>();
                    CompressionEventListener listener =
                            new CompressionEventListener() {
                                @Override
                                public void onCompressionStarted(
                                        String scope,
                                        String tier,
                                        int tokensBefore,
                                        int effectiveTrigger) {
                                    events.add("started:" + scope + ":" + tier);
                                }

                                @Override
                                public void onCompressionCompleted(
                                        String scope,
                                        String tier,
                                        int tokensBefore,
                                        int tokensAfter,
                                        long durationMs,
                                        boolean fallbackUsed) {
                                    events.add(
                                            "completed:" + scope + ":" + tier + ":" + fallbackUsed);
                                }
                            };

                    var midState = MidRunContextCompactor.compactIfNeeded(
                            sampleRun(),
                            runtime(2_000, 200),
                            policy(prof.id(), 120L),
                            null,
                            messages,
                            2,
                            List.of(),
                            0,
                            ctx.tokenCounter(),
                            ctx.contextAssembler(),
                            listener,
                            null,
                            null);

                    assertEquals(8, messages.size());
                    String summaryContent = (String) messages.get(2).content();
                    assertTrue(summaryContent.contains("<run_execution_summary>"));
                    assertTrue(summaryContent.contains("<working_state_ledger"));
                    assertTrue(summaryContent.contains("<context_episodes>"));
                    assertEquals("recent_4", messages.get(5).content());
                    assertEquals("recent_5", messages.get(7).content());
                    assertEquals(3, midState.compactedThroughRound());
                    assertFalse(midState.activeEpisodes().isEmpty());
                    assertEquals(
                            List.of(
                                    "started:mid_run:episode_v2",
                                    "completed:mid_run:episode_v2:false"),
                            events);
                    // Run 内压缩仅维护内存态，不写跨轮次双表
                    assertEquals(
                            0,
                            ctx.jdbc()
                                    .queryForObject(
                                            "SELECT COUNT(*) FROM session_context_episodes"
                                                    + " WHERE session_id = 'ses_1'",
                                            Integer.class));
                });
    }

    @Test
    void deterministicFallbackDropsOldestWholeRoundsWithoutOrphaningToolResults() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_mid_fallback",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_1", UserRole.SUPER_ADMIN, now);
                    ModelProfileResponse prof =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "Comp");
                    // 上游返回错误，触发确定性兜底
                    ctx.openAiServer().enqueueError(500, "{\"error\":\"boom\"}");

                    List<ChatMessage> messages = new ArrayList<>();
                    messages.add(ChatMessage.ofText("system", "sys"));
                    messages.add(ChatMessage.ofText("user", "analyze"));
                    appendToolRound(messages, "call_1", "Z".repeat(500));
                    appendToolRound(messages, "call_2", "Y".repeat(500));
                    appendToolRound(messages, "call_3", "recent_3");

                    MidRunContextCompactor.compactIfNeeded(
                            sampleRun(),
                            runtime(400, 100),
                            policy(prof.id(), 100L),
                            messages,
                            2,
                            List.of(),
                            0,
                            ctx.tokenCounter(),
                            ctx.contextAssembler(),
                            CompressionEventListener.NOOP);

                    List<MidRunContextCompactor.ToolRoundSpan> remainingRounds =
                            MidRunContextCompactor.findToolRounds(messages, 2);
                    assertFalse(remainingRounds.isEmpty());
                    assertTrue(
                            messages.stream()
                                    .anyMatch(
                                            m ->
                                                    "tool".equals(m.role())
                                                            && "recent_3".equals(m.content())));
                });
    }

    @Test
    void hardLimitGuardLevel1ForceFoldsMidRunL0EpisodesIntoL1() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_mid_l1_fold",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.SUPER_ADMIN, now);
                    ModelProfileResponse prof =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "Comp");
                    ctx.openAiServer().enqueueEpisodeJson(
                            "{\"summary\":\"L1合并摘要\",\"facts\":[{\"fact\":\"合并记录\",\"subject\":null,\"scope_hint\":null,\"evidence_ref\":\"tool_call_id:c1\",\"verbatim_spans\":[\"SPAN_A\"]}],\"ledger_patches\":[],\"evidence_refs\":[\"tool_call_id:c1\"]}",
                            120, 40);

                    MidRunEpisode ep1 = new MidRunEpisode(
                            0, 1, 2,
                            new EpisodePayload(
                                    "第一批超长摘要 " + "X".repeat(300),
                                    List.of(new EpisodeFact("记录A", null, null, "tool_call_id:c1", List.of("SPAN_A"))),
                                    List.of(), List.of("tool_call_id:c1")),
                            "verified");
                    MidRunEpisode ep2 = new MidRunEpisode(
                            0, 3, 4,
                            new EpisodePayload(
                                    "第二批超长摘要 " + "Y".repeat(300),
                                    List.of(new EpisodeFact("记录B", null, null, "tool_call_id:c2", List.of("SPAN_B"))),
                                    List.of(), List.of("tool_call_id:c2")),
                            "verified");
                    MidRunCompressionState initialState = new MidRunCompressionState(
                            4, WorkingStateLedger.empty(), List.of(ep1, ep2));

                    List<ChatMessage> messages = new ArrayList<>();
                    messages.add(ChatMessage.ofText("system", "sys"));
                    messages.add(ChatMessage.ofText("user", "analyze"));
                    messages.add(ChatMessage.ofText("user", "<reference_context><run_execution_summary>"
                            + "L0".repeat(300) + "</run_execution_summary></reference_context>"));
                    messages.add(ChatMessage.ofText("assistant", RunContextAssembler.REFERENCE_CONTEXT_ACK));
                    appendToolRound(messages, "call_recent", "ok");

                    MidRunCompressionState updated = MidRunContextCompactor.compactIfNeeded(
                            sampleRun(),
                            runtime(350, 100),
                            policy(prof.id(), 50L),
                            null,
                            messages,
                            2,
                            List.of(),
                            0,
                            ctx.tokenCounter(),
                            ctx.contextAssembler(),
                            CompressionEventListener.NOOP,
                            initialState,
                            null);

                    assertEquals(1, updated.activeEpisodes().size());
                    assertEquals(1, updated.activeEpisodes().get(0).level());
                    assertEquals(1, updated.activeEpisodes().get(0).startRound());
                    assertEquals(4, updated.activeEpisodes().get(0).endRound());
                    ctx.openAiServer().assertLastRequestStrictJsonSchema();
                });
    }

    @Test
    void reusesMessageTokenCacheAcrossRoundsAndCountsOnlyChangedMessages() {
        CountingTokenCounter counting = new CountingTokenCounter();
        MessageTokenCache cache = new MessageTokenCache(counting, TokenizerEncoding.O200K_BASE.value());
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.ofText("system", "sys"));
        messages.add(ChatMessage.ofText("user", "analyze"));
        appendToolRound(messages, "call_1", "short result");

        MidRunContextCompactor.compactIfNeeded(
                sampleRun(),
                runtime(128_000, 4_000),
                policy("llmprof_comp", 48_000L),
                null,
                messages,
                2,
                List.of(),
                0,
                counting,
                null,
                CompressionEventListener.NOOP,
                null,
                null,
                cache);
        int callsAfterFirstCheck = counting.countCalls;
        assertEquals(
                ContextBudgetCalculator.countChatMessagesTokens(messages, tokenCounter, "o200k_base"),
                cache.totalTokens());

        MidRunContextCompactor.compactIfNeeded(
                sampleRun(),
                runtime(128_000, 4_000),
                policy("llmprof_comp", 48_000L),
                null,
                messages,
                2,
                List.of(),
                0,
                counting,
                null,
                CompressionEventListener.NOOP,
                null,
                null,
                cache);
        assertEquals(callsAfterFirstCheck, counting.countCalls);

        appendToolRound(messages, "call_2", "second result");
        MidRunContextCompactor.compactIfNeeded(
                sampleRun(),
                runtime(128_000, 4_000),
                policy("llmprof_comp", 48_000L),
                null,
                messages,
                2,
                List.of(),
                0,
                counting,
                null,
                CompressionEventListener.NOOP,
                null,
                null,
                cache);
        assertEquals(callsAfterFirstCheck + 5, counting.countCalls);
    }
}
