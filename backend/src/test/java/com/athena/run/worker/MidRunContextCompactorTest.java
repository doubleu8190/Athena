package com.athena.run.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.config.TestProperties;
import com.athena.config.properties.LlmProperties;
import com.athena.llm.client.LlmMessage;
import com.athena.llm.client.LlmRole;
import com.athena.llm.client.LlmToolCall;
import com.athena.llm.client.LlmToolDefinition;
import com.athena.llm.client.TokenCounter;
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.model.LlmModels.ModelProfileResponse;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.run.RunIntegrationTestSupport;
import com.athena.run.entity.RunEntity;
import com.athena.run.enums.RunStatus;
import com.athena.run.worker.RunContextAssembler.CompressionEventListener;
import com.athena.run.worker.compression.CompressionModels.EpisodeFact;
import com.athena.run.worker.compression.CompressionModels.EpisodePayload;
import com.athena.run.worker.compression.CompressionModels.MidRunCompressionState;
import com.athena.run.worker.compression.CompressionModels.MidRunEpisode;
import com.athena.run.worker.compression.CompressionModels.WorkingStateLedger;
import com.athena.run.worker.compression.ToolOutputIngressSupport;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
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
                "llmprov_1",
                "openai_compatible",
                LlmProtocol.CHAT_COMPLETIONS,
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
                null,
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
            List<LlmMessage> messages, String callId, String resultText) {
        appendToolRound(messages, callId, "fetch_data", resultText);
    }

    private static void appendToolRound(
            List<LlmMessage> messages, String callId, String toolName, String resultText) {
        messages.add(
                LlmMessage.ofAssistantToolCalls(
                        "", List.of(new LlmToolCall(callId, toolName, "{}"))));
        messages.add(LlmMessage.ofToolResult(callId, resultText));
    }

    @Test
    void ingressTruncationPreservesShortOutputAndTruncatesHeadTailForLargeOutput() {
        assertEquals(
                "short",
                ToolOutputIngressSupport.truncateForContext(
                        "call_1", "short", MidRunContextCompactor.MAX_TOOL_RESULT_CONTEXT_CHARS, true));

        String large = "HEAD_PART_".repeat(300) + "MIDDLE_".repeat(300) + "TAIL_PART_".repeat(150);
        String withRecall = ToolOutputIngressSupport.truncateForContext(
                "call_big", large, MidRunContextCompactor.MAX_TOOL_RESULT_CONTEXT_CHARS, true);
        assertTrue(withRecall.length() < large.length());
        assertTrue(withRecall.startsWith("HEAD_PART_"));
        assertTrue(withRecall.contains("TAIL_PART_"));
        assertTrue(withRecall.contains("get_tool_call_result(tool_call_id=\"call_big\")"));

        String withoutRecall = ToolOutputIngressSupport.truncateForContext(
                "call_big", large, MidRunContextCompactor.MAX_TOOL_RESULT_CONTEXT_CHARS, false);
        assertTrue(withoutRecall.contains("已省略"));
        assertFalse(withoutRecall.contains("get_tool_call_result"));
    }

    @Test
    void doesNotMutateMessagesBelowEffectiveTriggerForKvCachePreservation() {
        List<LlmMessage> messages = new ArrayList<>();
        messages.add(LlmMessage.ofText(LlmRole.SYSTEM, "sys"));
        messages.add(LlmMessage.ofText(LlmRole.USER, "hi"));
        appendToolRound(messages, "call_1", "short result");

        String originalToolContent = messages.get(3).plainText();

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

        assertEquals(originalToolContent, messages.get(3).plainText());
    }

    @Test
    void microcompactClearsOlderToolOutputsAndAdaptsRecallHint() {
        List<LlmMessage> messages = new ArrayList<>();
        messages.add(LlmMessage.ofText(LlmRole.SYSTEM, "sys"));
        messages.add(LlmMessage.ofText(LlmRole.USER, "analyze"));
        String bigPayload = "DATA_ROW_12345 ".repeat(120);
        appendToolRound(messages, "call_old", bigPayload);
        appendToolRound(messages, "call_recent_1", "recent_1");
        appendToolRound(messages, "call_recent_2", "recent_2");

        List<LlmToolDefinition> toolsWithRecall =
                List.of(new LlmToolDefinition("get_tool_call_result", "", Map.of("type", "object")));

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

        String clearedOld = messages.get(3).plainText();
        assertTrue(clearedOld.contains("旧工具输出已清理"));
        assertTrue(clearedOld.contains("get_tool_call_result(tool_call_id=\"call_old\")"));
        assertEquals("recent_1", messages.get(5).plainText());
        assertEquals("recent_2", messages.get(7).plainText());
    }

    @Test
    void microcompactOmitsRecallHintWhenRecallToolNotMounted() {
        List<LlmMessage> messages = new ArrayList<>();
        messages.add(LlmMessage.ofText(LlmRole.SYSTEM, "sys"));
        messages.add(LlmMessage.ofText(LlmRole.USER, "analyze"));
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

        String clearedOld = messages.get(3).plainText();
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

                    List<LlmMessage> messages = new ArrayList<>();
                    messages.add(LlmMessage.ofText(LlmRole.SYSTEM, "sys"));
                    messages.add(LlmMessage.ofText(LlmRole.USER, "analyze"));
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
                    String summaryContent = messages.get(2).plainText();
                    assertTrue(summaryContent.contains("<run_execution_summary>"));
                    assertTrue(summaryContent.contains("<working_state_ledger"));
                    assertTrue(summaryContent.contains("<context_episodes>"));
                    assertEquals("recent_4", messages.get(5).plainText());
                    assertEquals("recent_5", messages.get(7).plainText());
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

                    List<LlmMessage> messages = new ArrayList<>();
                    messages.add(LlmMessage.ofText(LlmRole.SYSTEM, "sys"));
                    messages.add(LlmMessage.ofText(LlmRole.USER, "analyze"));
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
                                                    m.role() == LlmRole.TOOL
                                                            && "recent_3".equals(m.plainText())));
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

                    List<LlmMessage> messages = new ArrayList<>();
                    messages.add(LlmMessage.ofText(LlmRole.SYSTEM, "sys"));
                    messages.add(LlmMessage.ofText(LlmRole.USER, "analyze"));
                    messages.add(LlmMessage.ofText(LlmRole.USER, "<reference_context><run_execution_summary>"
                            + "L0".repeat(300) + "</run_execution_summary></reference_context>"));
                    messages.add(LlmMessage.ofText(LlmRole.ASSISTANT, RunContextAssembler.REFERENCE_CONTEXT_ACK));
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
        List<LlmMessage> messages = new ArrayList<>();
        messages.add(LlmMessage.ofText(LlmRole.SYSTEM, "sys"));
        messages.add(LlmMessage.ofText(LlmRole.USER, "analyze"));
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
                ContextBudgetCalculator.countMessagesTokens(messages, tokenCounter, "o200k_base"),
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

    @Test
    void microcompactPreservesDefaultExcludedToolsWhileClearingRegularToolsInSameRound() {
        List<LlmMessage> messages = new ArrayList<>();
        messages.add(LlmMessage.ofText(LlmRole.SYSTEM, "sys"));
        messages.add(LlmMessage.ofText(LlmRole.USER, "analyze"));
        String memoryPayload = "MEMORY_ITEM_ALPHA ".repeat(60);
        String recallPayload = "RECALL_RESULT_BETA ".repeat(60);
        String regularPayload = "DATA_ROW_GAMMA ".repeat(80);
        messages.add(
                LlmMessage.ofAssistantToolCalls(
                        "",
                        List.of(
                                new LlmToolCall("call_mem", "memory_search", "{}"),
                                new LlmToolCall("call_recall", "get_tool_call_result", "{}"),
                                new LlmToolCall("call_regular", "fetch_data", "{}"))));
        messages.add(LlmMessage.ofToolResult("call_mem", memoryPayload));
        messages.add(LlmMessage.ofToolResult("call_recall", recallPayload));
        messages.add(LlmMessage.ofToolResult("call_regular", regularPayload));
        appendToolRound(messages, "call_recent_1", "recent_1");
        appendToolRound(messages, "call_recent_2", "recent_2");

        MidRunContextCompactor.compactIfNeeded(
                sampleRun(),
                runtime(4_000, 200),
                policy("llmprof_comp", 450L),
                LlmProperties.defaults(),
                messages,
                2,
                List.of(new LlmToolDefinition("get_tool_call_result", "", Map.of("type", "object"))),
                0,
                tokenCounter,
                null,
                CompressionEventListener.NOOP,
                null,
                null);

        assertEquals(memoryPayload, messages.get(3).plainText());
        assertEquals(recallPayload, messages.get(4).plainText());
        assertTrue(messages.get(5).plainText().contains("旧工具输出已清理"));
    }

    @Test
    void microcompactMatchesDualNamesAndSupportsCustomOrEmptyExcludeList() {
        LlmProperties dualNameProps = TestProperties.llm()
                .toolClearingExcludeTools(List.of("builtin_memory_search", "custom_mcp_tool"))
                .build();
        List<LlmMessage> messages = new ArrayList<>();
        messages.add(LlmMessage.ofText(LlmRole.SYSTEM, "sys"));
        messages.add(LlmMessage.ofText(LlmRole.USER, "analyze"));
        String memoryPayload = "MEM_DUAL_PAYLOAD ".repeat(60);
        String customPayload = "CUSTOM_MCP_PAYLOAD ".repeat(60);
        String searchHistoryPayload = "HISTORY_PAYLOAD ".repeat(60);
        appendToolRound(messages, "call_mem", "memory_search", memoryPayload);
        appendToolRound(messages, "call_custom", "CUSTOM_MCP_TOOL", customPayload);
        appendToolRound(messages, "call_hist", "search_session_history", searchHistoryPayload);
        appendToolRound(messages, "call_recent_1", "recent_1");
        appendToolRound(messages, "call_recent_2", "recent_2");

        MidRunContextCompactor.compactIfNeeded(
                sampleRun(),
                runtime(4_000, 200),
                policy("llmprof_comp", 450L),
                dualNameProps,
                messages,
                2,
                List.of(),
                0,
                tokenCounter,
                null,
                CompressionEventListener.NOOP,
                null,
                null);

        assertEquals(memoryPayload, messages.get(3).plainText());
        assertEquals(customPayload, messages.get(5).plainText());
        assertTrue(messages.get(7).plainText().contains("旧工具输出已清理"));

        LlmProperties emptyExcludeProps = TestProperties.llm()
                .toolClearingExcludeTools(List.of())
                .build();
        List<LlmMessage> emptyListMessages = new ArrayList<>();
        emptyListMessages.add(LlmMessage.ofText(LlmRole.SYSTEM, "sys"));
        emptyListMessages.add(LlmMessage.ofText(LlmRole.USER, "analyze"));
        appendToolRound(emptyListMessages, "call_mem", "memory_search", memoryPayload);
        appendToolRound(emptyListMessages, "call_recent_1", "recent_1");
        appendToolRound(emptyListMessages, "call_recent_2", "recent_2");

        MidRunContextCompactor.compactIfNeeded(
                sampleRun(),
                runtime(4_000, 200),
                policy("llmprof_comp", 200L),
                emptyExcludeProps,
                emptyListMessages,
                2,
                List.of(),
                0,
                tokenCounter,
                null,
                CompressionEventListener.NOOP,
                null,
                null);

        assertTrue(emptyListMessages.get(3).plainText().contains("旧工具输出已清理"));
    }

    @Test
    void microcompactSkipsShortToolResultShorterThanPlaceholder() {
        List<LlmMessage> messages = new ArrayList<>();
        messages.add(LlmMessage.ofText(LlmRole.SYSTEM, "sys"));
        messages.add(LlmMessage.ofText(LlmRole.USER, "analyze"));
        messages.add(LlmMessage.ofAssistantToolCalls(
                "",
                List.of(
                        new LlmToolCall("call_short", "fetch_data", "{}"),
                        new LlmToolCall("call_long", "fetch_data", "{}"))));
        messages.add(LlmMessage.ofToolResult("call_short", "ok"));
        messages.add(LlmMessage.ofToolResult("call_long", "DATA_".repeat(150)));
        appendToolRound(messages, "call_recent_1", "r1");
        appendToolRound(messages, "call_recent_2", "r2");

        MidRunContextCompactor.compactIfNeeded(
                sampleRun(),
                runtime(4_000, 200),
                policy("llmprof_comp", 200L),
                messages,
                2,
                List.of(),
                0,
                tokenCounter,
                null,
                CompressionEventListener.NOOP);

        assertEquals("ok", messages.get(3).plainText());
        assertTrue(messages.get(4).plainText().contains("旧工具输出已清理"));
    }

    @Test
    void autocompactReadsOriginalToolOutputFromDatabaseWhenMemoryMapEmpty() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_mid_db_raw",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.SUPER_ADMIN, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", "测试", now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(), ctx.jdbc(), "run_1", "ses_1", "usr_1",
                            RunStatus.RUNNING, now);
                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(),
                            "emsg_tool_1",
                            "ses_1",
                            "run_1",
                            1L,
                            "tool",
                            "call_1",
                            "[{\"type\":\"text\",\"text\":\"DB_RAW_MARKER_9981 " + "Z".repeat(300) + "\"}]",
                            now);

                    ModelProfileResponse prof =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "Comp");
                    ctx.openAiServer().enqueueEpisodeJson(
                            "{\"summary\":\"已读取DB原始结果\","
                                    + "\"facts\":[{\"fact\":\"包含DB标记\",\"subject\":null,\"scope_hint\":null,"
                                    + "\"evidence_ref\":\"tool_call_id:call_1\",\"verbatim_spans\":[\"DB_RAW_MARKER_9981\"]}],"
                                    + "\"ledger_patches\":[],"
                                    + "\"evidence_refs\":[\"tool_call_id:call_1\"]}");

                    List<LlmMessage> messages = new ArrayList<>();
                    messages.add(LlmMessage.ofText(LlmRole.SYSTEM, "sys"));
                    messages.add(LlmMessage.ofText(LlmRole.USER, "analyze"));
                    appendToolRound(messages, "call_1", "[旧工具输出已清理 | tool_call_id=call_1]");
                    appendToolRound(messages, "call_2", "recent_2");
                    appendToolRound(messages, "call_3", "recent_3");

                    MidRunContextCompactor.compactIfNeeded(
                            sampleRun(),
                            runtime(2_000, 200),
                            policy(prof.id(), 50L),
                            null,
                            messages,
                            2,
                            List.of(),
                            0,
                            ctx.tokenCounter(),
                            ctx.contextAssembler(),
                            CompressionEventListener.NOOP,
                            MidRunCompressionState.empty(),
                            new HashMap<>());

                    String reqBody = ctx.openAiServer().lastRequestBody();
                    assertTrue(reqBody.contains("DB_RAW_MARKER_9981"));
                    assertFalse(reqBody.contains("旧工具输出已清理"));
                });
    }

    @Test
    void hardLimitGuardLevel3OffloadsEpisodeAndLevel4TruncatesLargestMessage() {
        MidRunEpisode singleL1 = new MidRunEpisode(
                1, 1, 3,
                new EpisodePayload(
                        "不可继续合并的超长摘要 " + "S".repeat(800),
                        List.of(new EpisodeFact("记录A", null, null, "tool_call_id:c1", List.of("SPAN_A"))),
                        List.of(),
                        List.of("tool_call_id:c1")),
                "verified");
        MidRunCompressionState l3State = new MidRunCompressionState(
                3, WorkingStateLedger.empty(), List.of(singleL1));
        List<LlmMessage> l3Messages = new ArrayList<>();
        l3Messages.add(LlmMessage.ofText(LlmRole.SYSTEM, "sys"));
        l3Messages.add(LlmMessage.ofText(LlmRole.USER, "analyze"));
        l3Messages.add(LlmMessage.ofText(
                LlmRole.USER,
                "<reference_context><run_execution_summary>"
                        + "S".repeat(800)
                        + "</run_execution_summary></reference_context>"));
        l3Messages.add(LlmMessage.ofText(LlmRole.ASSISTANT, RunContextAssembler.REFERENCE_CONTEXT_ACK));
        appendToolRound(l3Messages, "call_recent", "ok");

        MidRunCompressionState afterL3 = MidRunContextCompactor.compactIfNeeded(
                sampleRun(),
                runtime(300, 100),
                null,
                null,
                l3Messages,
                2,
                List.of(),
                0,
                tokenCounter,
                null,
                CompressionEventListener.NOOP,
                l3State,
                null);

        assertTrue(afterL3.activeEpisodes().get(0).payload().summary().contains("[已卸载执行分块正文 | round:"));

        List<LlmMessage> l4Messages = new ArrayList<>();
        l4Messages.add(LlmMessage.ofText(LlmRole.SYSTEM, "sys"));
        l4Messages.add(LlmMessage.ofText(LlmRole.USER, "analyze"));
        String hugeToolOutput = "PAYLOAD_LINE_".repeat(320);
        appendToolRound(l4Messages, "call_huge", hugeToolOutput);

        RuntimeModelProfile l4Runtime = runtime(400, 100);
        LlmProperties props = LlmProperties.defaults();
        var budget = ContextBudgetCalculator.computeBudget(l4Runtime, null, props);

        MidRunContextCompactor.compactIfNeeded(
                sampleRun(),
                l4Runtime,
                null,
                props,
                l4Messages,
                2,
                List.of(),
                0,
                tokenCounter,
                null,
                CompressionEventListener.NOOP,
                MidRunCompressionState.empty(),
                null);

        String afterL4Text = l4Messages.get(3).plainText();
        assertTrue(afterL4Text.length() < hugeToolOutput.length());
        MessageTokenCache checkCache =
                new MessageTokenCache(tokenCounter, ContextBudgetCalculator.resolveEncoding(l4Runtime));
        int finalTokens = checkCache.countMessages(l4Messages);
        assertTrue(finalTokens <= budget.hardInputLimitTokens());
    }
}
