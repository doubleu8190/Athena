package com.athena.run.worker.compression;


import com.athena.config.TestProperties;
import static org.assertj.core.api.Assertions.assertThat;

import com.athena.config.properties.LlmProperties;
import com.athena.llm.LlmGatewayTestFactory;
import com.athena.llm.client.LlmClient;
import com.athena.llm.client.TokenCounter;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.run.RunIntegrationTestSupport.LocalStreamingOpenAiServer;
import com.athena.run.entity.SessionContextEpisodeEntity;
import com.athena.run.worker.compression.CompressionModels.EpisodeFact;
import com.athena.run.worker.compression.CompressionModels.EpisodePayload;
import com.athena.run.worker.compression.CompressionModels.ProtocolToolRecord;
import com.athena.run.worker.compression.CompressionModels.VerificationStatus;
import com.athena.run.worker.compression.CompressionModels.WorkingStateLedger;
import com.athena.run.worker.compression.ContextEpisodeEngine.CompressionBatchResult;
import com.athena.run.worker.compression.ContextEpisodeEngine.FoldOutcome;
import com.athena.run.worker.compression.ContextEpisodeEngine.SourceItem;
import com.athena.run.worker.compression.ContextEpisodeEngine.TurnSlice;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;

class ContextEpisodeEngineIntegrationTest {

    private static final Instant NOW = Instant.parse("2026-12-12T00:00:00Z");

    private static RuntimeModelProfile localProfile(String baseUrl, int contextWindow) {
        return new RuntimeModelProfile(
                "llmprof_comp",
                "llmprov_comp",
                "openai_compatible",
                LlmProtocol.CHAT_COMPLETIONS,
                "Comp",
                baseUrl,
                "gpt-4o-mini",
                "sk-test",
                contextWindow,
                TokenizerEncoding.O200K_BASE,
                true,
                true,
                true,
                1024,
                30,
                120,
                4,
                null,
                0.0,
                false,
                1);
    }

    @Test
    void adaptiveChunkingSplitsLargeHistoryIntoMultipleL0Episodes() throws Exception {
        OkHttpClient http = new OkHttpClient();
        LlmProperties props =
                TestProperties.llm()
                        .compressionChunkMaxInputTokens(600)
                        .build();
        LlmClient client = LlmGatewayTestFactory.createGateway(http, props);
        TokenCounter counter = new TokenCounter();

        try (LocalStreamingOpenAiServer server = new LocalStreamingOpenAiServer()) {
            // 3 个超预算分块 -> 3 次严格 JSON 响应
            for (int i = 1; i <= 3; i++) {
                server.enqueueEpisodeJson(
                        "{\"summary\":\"第" + i + "批历史归档\","
                                + "\"facts\":[{\"fact\":\"完成批次" + i + "\",\"subject\":\"B" + i
                                + "\",\"scope_hint\":null,\"evidence_ref\":\"seq:" + i
                                + "\",\"verbatim_spans\":[\"BATCH-" + i + "\"]}],"
                                + "\"ledger_patches\":[],"
                                + "\"evidence_refs\":[\"seq:" + i + "\"]}");
            }

            List<TurnSlice> turns = new ArrayList<>();
            for (int i = 1; i <= 3; i++) {
                turns.add(new TurnSlice(
                        i,
                        i,
                        List.of(new SourceItem("seq:" + i, "assistant", "处理批次 BATCH-" + i + " 完成。")),
                        List.of(),
                        List.of(),
                        650)); // 每轮 > chunkMaxTokens(600)，总计 > 3x
            }

            CompressionBatchResult result = ContextEpisodeEngine.compressCrossTurn(
                    "ses_chunk", "usr_1", "run_1", WorkingStateLedger.empty(),
                    turns, localProfile(server.baseUrl(), 8192), props, counter, client, NOW);

            assertThat(server.requestCount()).isEqualTo(3);
            assertThat(result.createdEpisodes()).hasSize(3);
            assertThat(result.stats().episodesCreated()).isEqualTo(3);
            assertThat(result.stats().verificationStatus()).isEqualTo(VerificationStatus.VERIFIED.dbValue());
            assertThat(result.updatedLedger().coveredThroughSequence()).isEqualTo(3L);
        } finally {
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }

    @Test
    void l0ToL1FoldingPreservesLineageAndRejectsSpansNotInChildren() throws Exception {
        OkHttpClient http = new OkHttpClient();
        LlmProperties props =
                TestProperties.llm()
                        .episodeFoldBatchSize(2)
                        .build();
        LlmClient client = LlmGatewayTestFactory.createGateway(http, props);
        TokenCounter counter = new TokenCounter();

        try (LocalStreamingOpenAiServer server = new LocalStreamingOpenAiServer()) {
            // 第一次返回臆造引文 -> 触发重试；第二次仅使用子 L0 已核验引文 -> VERIFIED
            server.enqueueEpisodeJson(
                    "{\"summary\":\"L1 阶段折叠\",\"facts\":[{\"fact\":\"臆造\",\"subject\":null,\"scope_hint\":null,\"evidence_ref\":\"seq:1\",\"verbatim_spans\":[\"FAKE_SPAN\"]}],\"ledger_patches\":[],\"evidence_refs\":[\"seq:1\"]}");
            server.enqueueEpisodeJson(
                    "{\"summary\":\"L1 阶段折叠完成\",\"facts\":[{\"fact\":\"汇总 CAND-001 与 CAND-002\",\"subject\":\"CAND-001\",\"scope_hint\":null,\"evidence_ref\":\"seq:1\",\"verbatim_spans\":[\"CAND-001\",\"CAND-002\"]}],\"ledger_patches\":[],\"evidence_refs\":[\"seq:1\",\"seq:2\"]}");

            SessionContextEpisodeEntity ep1 = buildL0("ctxep_1", 1, 2, "CAND-001", "seq:1", 200);
            SessionContextEpisodeEntity ep2 = buildL0("ctxep_2", 3, 4, "CAND-002", "seq:2", 200);

            Optional<FoldOutcome> foldedOpt = ContextEpisodeEngine.foldOldestEpisodesIfNeeded(
                    "ses_fold", "usr_1", "run_1", List.of(ep1, ep2),
                    100, false, localProfile(server.baseUrl(), 8192), props, counter, client, NOW);

            assertThat(foldedOpt).isPresent();
            FoldOutcome outcome = foldedOpt.get();
            assertThat(server.requestCount()).isEqualTo(2);
            assertThat(outcome.foldedEpisode().getLevel()).isEqualTo(1);
            assertThat(outcome.foldedEpisode().getStartSeq()).isEqualTo(1L);
            assertThat(outcome.foldedEpisode().getEndSeq()).isEqualTo(4L);
            assertThat(outcome.foldedEpisode().getChildEpisodeIds()).containsExactly("ctxep_1", "ctxep_2");
            assertThat(outcome.foldedChildIds()).containsExactly("ctxep_1", "ctxep_2");
            assertThat(outcome.stats().retryCount()).isEqualTo(1);
            assertThat(outcome.stats().episodesFolded()).isEqualTo(2);
            assertThat(outcome.foldedEpisode().getVerificationStatus())
                    .isEqualTo(VerificationStatus.VERIFIED.dbValue());
        } finally {
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }

    @Test
    void persistentHallucinationFallsBackToDeterministicExtractiveEpisodeWithoutLosingToolIndex()
            throws Exception {
        OkHttpClient http = new OkHttpClient();
        LlmProperties props = LlmProperties.defaults();
        LlmClient client = LlmGatewayTestFactory.createGateway(http, props);
        TokenCounter counter = new TokenCounter();

        try (LocalStreamingOpenAiServer server = new LocalStreamingOpenAiServer()) {
            // 首次与重试均返回伪造引文，触发确定性抽取式回退
            server.enqueueEpisodeJson(
                    "{\"summary\":\"错误\",\"facts\":[{\"fact\":\"错\",\"subject\":null,\"scope_hint\":null,\"evidence_ref\":\"tool_call_id:tc_fake\",\"verbatim_spans\":[\"NONE\"]}],\"ledger_patches\":[],\"evidence_refs\":[\"tool_call_id:tc_fake\"]}");
            server.enqueueEpisodeJson(
                    "{\"summary\":\"仍错\",\"facts\":[{\"fact\":\"错\",\"subject\":null,\"scope_hint\":null,\"evidence_ref\":\"tool_call_id:tc_fake\",\"verbatim_spans\":[\"NONE\"]}],\"ledger_patches\":[],\"evidence_refs\":[\"tool_call_id:tc_fake\"]}");

            TurnSlice slice = new TurnSlice(
                    1,
                    2,
                    List.of(new SourceItem("seq:1", "user", "核对候选人 CAND-999 的 Offer 审批单。")),
                    List.of(new ProtocolToolRecord("tc_real_999", "ats_get_offer", "completed", null)),
                    List.of(),
                    100);

            CompressionBatchResult result = ContextEpisodeEngine.compressCrossTurn(
                    "ses_fb", "usr_1", "run_1", WorkingStateLedger.empty(),
                    List.of(slice), localProfile(server.baseUrl(), 8192), props, counter, client, NOW);

            assertThat(server.requestCount()).isEqualTo(2);
            assertThat(result.stats().retryCount()).isEqualTo(1);
            assertThat(result.stats().extractiveFallbackCount()).isEqualTo(1);
            assertThat(result.createdEpisodes()).hasSize(1);
            SessionContextEpisodeEntity ep = result.createdEpisodes().get(0);
            assertThat(ep.getVerificationStatus()).isEqualTo(VerificationStatus.FALLBACK_EXTRACTIVE.dbValue());
            EpisodePayload payload = CompressionModels.fromEpisodePayloadJson(ep.getPayloadJson());
            assertThat(payload.summary()).contains("CAND-999");
            assertThat(payload.toolIndex())
                    .extracting(ProtocolToolRecord::protocolToolCallId)
                    .containsExactly("tc_real_999");
        } finally {
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }

    @Test
    void hardLimitGuardStepsThroughFourLevelsUntilBelowHardLimit() {
        AtomicInteger tokens = new AtomicInteger(5000);
        AtomicInteger l1 = new AtomicInteger(0);
        AtomicInteger l2 = new AtomicInteger(0);
        AtomicInteger l3 = new AtomicInteger(0);
        AtomicInteger l4 = new AtomicInteger(0);

        int highest = ContextEpisodeEngine.enforceHardLimitGuard(
                tokens::get,
                1000,
                () -> {
                    if (l1.get() >= 1) {
                        return false;
                    }
                    l1.incrementAndGet();
                    tokens.addAndGet(-1000); // 4000
                    return true;
                },
                () -> {
                    if (l2.get() >= 1) {
                        return false;
                    }
                    l2.incrementAndGet();
                    tokens.addAndGet(-1000); // 3000
                    return true;
                },
                () -> {
                    if (l3.get() >= 1) {
                        return false;
                    }
                    l3.incrementAndGet();
                    tokens.addAndGet(-1000); // 2000
                    return true;
                },
                () -> {
                    l4.incrementAndGet();
                    tokens.addAndGet(-1200); // 800 <= 1000
                    return true;
                });

        assertThat(highest).isEqualTo(4);
        assertThat(tokens.get()).isLessThanOrEqualTo(1000);
        assertThat(l1.get()).isEqualTo(1);
        assertThat(l2.get()).isEqualTo(1);
        assertThat(l3.get()).isEqualTo(1);
        assertThat(l4.get()).isEqualTo(1);
    }

    @Test
    void criticalViolationAfterRetryFallsBackToExtractiveAndPropagatesTokenUsage() throws Exception {
        OkHttpClient http = new OkHttpClient();
        LlmProperties props = LlmProperties.defaults();
        LlmClient client = LlmGatewayTestFactory.createGateway(http, props);
        TokenCounter counter = new TokenCounter();

        try (LocalStreamingOpenAiServer server = new LocalStreamingOpenAiServer()) {
            // 首次与重试均包含 1 条合法 fact + 1 条严重伪造引文，验证二次重试存在严重违规时不得被 canRepair 放行
            String mixedCriticalJson =
                    "{\"summary\":\"混合结果\",\"facts\":["
                            + "{\"fact\":\"CAND-777 通过\",\"subject\":\"CAND-777\",\"scope_hint\":null,\"evidence_ref\":\"seq:1\",\"verbatim_spans\":[\"CAND-777\"]},"
                            + "{\"fact\":\"伪造引用\",\"subject\":null,\"scope_hint\":null,\"evidence_ref\":\"tool_call_id:tc_forged\",\"verbatim_spans\":[\"FAKE\"]}"
                            + "],\"ledger_patches\":[],\"evidence_refs\":[\"seq:1\"]}";
            server.enqueueEpisodeJson(mixedCriticalJson, 150, 50);
            server.enqueueEpisodeJson(mixedCriticalJson, 180, 60);

            TurnSlice slice = new TurnSlice(
                    1, 1,
                    List.of(new SourceItem("seq:1", "assistant", "候选人 CAND-777 已通过终面。")),
                    List.of(new ProtocolToolRecord("tc_real_777", "ats_get_candidate", "completed", null)),
                    List.of(),
                    100);

            CompressionBatchResult result = ContextEpisodeEngine.compressCrossTurn(
                    "ses_crit", "usr_1", "run_1", WorkingStateLedger.empty(),
                    List.of(slice), localProfile(server.baseUrl(), 8192), props, counter, client, NOW);

            server.assertLastRequestStrictJsonSchema();
            assertThat(server.requestCount()).isEqualTo(2);
            assertThat(result.stats().extractiveFallbackCount()).isEqualTo(1);
            assertThat(result.stats().verificationStatus())
                    .isEqualTo(VerificationStatus.FALLBACK_EXTRACTIVE.dbValue());
            assertThat(result.stats().compPromptTokens()).isEqualTo(330);
            assertThat(result.stats().compCompletionTokens()).isEqualTo(110);
        } finally {
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }

    @Test
    void nonStreamingTimeoutTriggersExtractiveFallback() throws Exception {
        OkHttpClient http = new OkHttpClient();
        LlmProperties props = LlmProperties.defaults();
        LlmClient client = LlmGatewayTestFactory.createGateway(http, props);
        TokenCounter counter = new TokenCounter();

        RuntimeModelProfile shortTimeoutProfile = new RuntimeModelProfile(
                "llmprof_to", "llmprov_to", "openai_compatible", LlmProtocol.CHAT_COMPLETIONS,
                "Timeout", null, "gpt-4o-mini", "sk-test", 8192,
                TokenizerEncoding.O200K_BASE, true, true, true, 512, 5, 10, 4, null, 0.0, false, 1);

        try (LocalStreamingOpenAiServer server = new LocalStreamingOpenAiServer()) {
            server.enqueueTimeout(6_500L);
            RuntimeModelProfile profile = new RuntimeModelProfile(
                    shortTimeoutProfile.id(), shortTimeoutProfile.providerId(),
                    shortTimeoutProfile.driverKey(), shortTimeoutProfile.protocol(),
                    shortTimeoutProfile.name(), server.baseUrl(),
                    shortTimeoutProfile.model(), shortTimeoutProfile.apiKey(),
                    shortTimeoutProfile.contextWindowTokens(), shortTimeoutProfile.tokenizerEncoding(),
                    true, true, true, 512, 5, 10, 4, null, 0.0, false, 1);
            TurnSlice slice = new TurnSlice(
                    1, 1,
                    List.of(new SourceItem("seq:1", "user", "CAND-888 超时回退测试。")),
                    List.of(), List.of(), 80);

            CompressionBatchResult result = ContextEpisodeEngine.compressCrossTurn(
                    "ses_to", "usr_1", "run_1", WorkingStateLedger.empty(),
                    List.of(slice), profile, props, counter, client, NOW);

            assertThat(result.stats().extractiveFallbackCount()).isEqualTo(1);
            assertThat(result.stats().verificationStatus())
                    .isEqualTo(VerificationStatus.FALLBACK_EXTRACTIVE.dbValue());
        } finally {
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }

    private static SessionContextEpisodeEntity buildL0(
            String id, long startSeq, long endSeq, String span, String ref, int tokens) {
        SessionContextEpisodeEntity ep = new SessionContextEpisodeEntity();
        ep.setId(id);
        ep.setSessionId("ses_fold");
        ep.setOwnerId("usr_1");
        ep.setLevel(0);
        ep.setStartSeq(startSeq);
        ep.setEndSeq(endSeq);
        ep.setTokenCount(tokens);
        ep.setVerificationStatus(VerificationStatus.VERIFIED.dbValue());
        EpisodePayload payload = new EpisodePayload(
                "分块 " + span,
                List.of(new EpisodeFact("记录 " + span, span, null, ref, List.of(span))),
                List.of(),
                List.of(ref));
        ep.setPayloadJson(CompressionModels.toJsonNode(payload));
        ep.setCreatedAt(NOW);
        return ep;
    }
}
