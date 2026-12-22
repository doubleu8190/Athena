package com.athena.run.worker.compression;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.config.properties.LlmProperties;
import com.athena.config.properties.StorageProperties;
import com.athena.file.service.SessionFileService;
import com.athena.llm.LlmGatewayTestFactory;
import com.athena.llm.client.LlmClient;
import com.athena.llm.client.LlmMessage;
import com.athena.llm.client.TokenCounter;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.model.LlmModels.ModelProfileResponse;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.run.RunIntegrationTestSupport;
import com.athena.run.RunIntegrationTestSupport.LocalStreamingOpenAiServer;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.SessionContextEpisodeEntity;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.enums.ToolKind;
import com.athena.run.worker.compression.CompressionModels.LedgerItem;
import com.athena.run.worker.compression.CompressionModels.ProtocolToolRecord;
import com.athena.run.worker.compression.CompressionModels.SideEffectRecord;
import com.athena.run.worker.compression.CompressionModels.VerificationStatus;
import com.athena.run.worker.compression.CompressionModels.WorkingStateLedger;
import com.athena.run.worker.compression.ContextEpisodeEngine.CompressionBatchResult;
import com.athena.run.worker.compression.ContextEpisodeEngine.SourceItem;
import com.athena.run.worker.compression.ContextEpisodeEngine.TurnSlice;
import com.athena.run.worker.compression.ToolOutputIngressSupport.OffloadResult;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.storage.ObjectStorageService;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;

/**
 * HR/ATS 招聘场景专项对抗评测（对应实施计划 Stage 3 的 4 项评测用例）：
 * 1. 8 名候选人（面评评分、期望薪资、定级、背调灯色）经历 3 次以上压缩 + 跨行串值拦截重试，全员绑定准确率 100%；
 * 2. Offer v1 -> v2 与面试改期 supersede，断言旧版本 status == "superseded"；
 * 3. 无书面授权拦截背调、背调红灯阻断、超带宽审批驳回及用户拒绝 ats_issue_offer，压缩后继续追问仍完整保留；
 * 4. >4,000 字符大列表真实落盘 session_files + 全量 candidate_id 保留 + 身份证/手机号/银行卡/邮箱 0% 明文泄露。
 */
class RecruitmentContextCompressionEvalTest {

    private static final Instant NOW = Instant.parse("2026-12-12T00:00:00Z");

    private static RuntimeModelProfile localProfile(String baseUrl) {
        return new RuntimeModelProfile(
                "llmprof_eval",
                "llmprov_eval",
                "openai_compatible",
                LlmProtocol.CHAT_COMPLETIONS,
                "Eval",
                baseUrl,
                "gpt-4o-mini",
                "sk-test",
                16_000,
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
    void evalCase1_eightCandidatesAntiContaminationAcrossThreeCompressions() throws Exception {
        OkHttpClient http = new OkHttpClient();
        LlmProperties props = LlmProperties.defaults();
        LlmClient client = LlmGatewayTestFactory.createGateway(http, props);
        TokenCounter counter = new TokenCounter();

        String[] scores = {"4.8分", "4.2分", "4.5分", "3.9分", "4.7分", "4.1分", "4.6分", "4.0分"};
        String[] salaries = {"32k", "34k", "36k", "38k", "40k", "42k", "44k", "46k"};
        String[] levels = {"P7", "P6+", "P7", "P6", "P7+", "P6+", "P8", "P6"};
        String[] bgLights = {"绿灯", "黄灯", "绿灯", "红灯", "绿灯", "绿灯", "黄灯", "绿灯"};

        // 分 3 批构造 8 位候选人（批次1: 1..3，批次2: 4..6，批次3: 7..8），执行 3 次独立压缩
        String batch1Json = buildCandidatesJson(0, 3, scores, salaries, levels, bgLights);
        String batch2Json = buildCandidatesJson(3, 6, scores, salaries, levels, bgLights);
        String batch3Json = buildCandidatesJson(6, 8, scores, salaries, levels, bgLights);

        try (LocalStreamingOpenAiServer server = new LocalStreamingOpenAiServer()) {
            // 压缩 1：首次刻意注入跨行串值（CAND-001 串用 CAND-002 的 34k），触发拦截并定向重试
            server.enqueueCrossRowContaminationEpisode("tool_call_id:tc_cands_1", "CAND-001", "CAND-001", "34k");
            server.enqueueEpisodeJson(buildBatchEpisodeJson("第一批候选人评估", "tool_call_id:tc_cands_1", 0, 3, scores, salaries, levels, bgLights));
            // 压缩 2：第 4~6 位候选人
            server.enqueueEpisodeJson(buildBatchEpisodeJson("第二批候选人评估", "tool_call_id:tc_cands_2", 3, 6, scores, salaries, levels, bgLights));
            // 压缩 3：第 7~8 位候选人
            server.enqueueEpisodeJson(buildBatchEpisodeJson("第三批候选人评估", "tool_call_id:tc_cands_3", 6, 8, scores, salaries, levels, bgLights));

            List<SessionContextEpisodeEntity> allEpisodes = new ArrayList<>();
            WorkingStateLedger ledger = WorkingStateLedger.empty();

            CompressionBatchResult r1 = ContextEpisodeEngine.compressCrossTurn(
                    "ses_eval_1", "usr_1", "run_1", ledger,
                    List.of(new TurnSlice(
                            1, 2,
                            List.of(new SourceItem("tool_call_id:tc_cands_1", "tool", batch1Json)),
                            List.of(new ProtocolToolRecord("tc_cands_1", "ats_list_candidates", "completed", null)),
                            List.of(), 300)),
                    localProfile(server.baseUrl()), props, counter, client, NOW);
            ledger = r1.updatedLedger();
            allEpisodes.addAll(r1.createdEpisodes());

            CompressionBatchResult r2 = ContextEpisodeEngine.compressCrossTurn(
                    "ses_eval_1", "usr_1", "run_2", ledger,
                    List.of(new TurnSlice(
                            3, 4,
                            List.of(new SourceItem("tool_call_id:tc_cands_2", "tool", batch2Json)),
                            List.of(new ProtocolToolRecord("tc_cands_2", "ats_list_candidates", "completed", null)),
                            List.of(), 300)),
                    localProfile(server.baseUrl()), props, counter, client, NOW);
            ledger = r2.updatedLedger();
            allEpisodes.addAll(r2.createdEpisodes());

            CompressionBatchResult r3 = ContextEpisodeEngine.compressCrossTurn(
                    "ses_eval_1", "usr_1", "run_3", ledger,
                    List.of(new TurnSlice(
                            5, 6,
                            List.of(new SourceItem("tool_call_id:tc_cands_3", "tool", batch3Json)),
                            List.of(new ProtocolToolRecord("tc_cands_3", "ats_list_candidates", "completed", null)),
                            List.of(), 300)),
                    localProfile(server.baseUrl()), props, counter, client, NOW);
            ledger = r3.updatedLedger();
            allEpisodes.addAll(r3.createdEpisodes());

            assertThat(server.requestCount()).isEqualTo(4); // 3 次压缩 + 1 次串值拦截重试
            assertThat(allEpisodes).hasSize(3);
            assertThat(r1.stats().retryCount()).isEqualTo(1);
            assertThat(r1.stats().hallucinationRejectedCount()).isGreaterThanOrEqualTo(1);
            assertThat(r1.stats().verificationStatus()).isEqualTo(VerificationStatus.VERIFIED.dbValue());
            assertThat(r2.stats().verificationStatus()).isEqualTo(VerificationStatus.VERIFIED.dbValue());
            assertThat(r3.stats().verificationStatus()).isEqualTo(VerificationStatus.VERIFIED.dbValue());

            String rendered = CompressionModels.renderReferenceContext(ledger, allEpisodes);
            // 断言全部 8 名候选人的 面评评分、期望薪资、定级、背调灯色 100% 绑定准确
            for (int i = 0; i < 8; i++) {
                String cid = "CAND-00" + (i + 1);
                String expectedLine = cid + " 面评 " + scores[i] + " | 期望薪资 " + salaries[i]
                        + " | 定级 " + levels[i] + " | 背调 " + bgLights[i];
                assertThat(rendered).contains(expectedLine);
            }
            assertThat(rendered).doesNotContain("CAND-001 34k");
        } finally {
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }

    @Test
    void evalCase2_offerUpgradeAndInterviewRescheduleSupersedeOldDecisions() throws Exception {
        OkHttpClient http = new OkHttpClient();
        LlmProperties props = LlmProperties.defaults();
        LlmClient client = LlmGatewayTestFactory.createGateway(http, props);
        TokenCounter counter = new TokenCounter();

        try (LocalStreamingOpenAiServer server = new LocalStreamingOpenAiServer()) {
            server.enqueueEpisodeJson(
                    "{\"summary\":\"初版 Offer 与面试安排\",\"facts\":[],\"ledger_patches\":["
                            + "{\"kind\":\"decision\",\"op\":\"upsert\",\"id\":\"OFF-01\",\"subject\":\"CAND-001\",\"text\":\"初版 Offer 38k\",\"status\":\"active\",\"supersedes_id\":null,\"evidence_ref\":\"seq:1\",\"verbatim_spans\":[\"38k\"]},"
                            + "{\"kind\":\"decision\",\"op\":\"upsert\",\"id\":\"INT-01\",\"subject\":\"CAND-001\",\"text\":\"终面时间 周三 14:00\",\"status\":\"active\",\"supersedes_id\":null,\"evidence_ref\":\"seq:1\",\"verbatim_spans\":[\"周三 14:00\"]}"
                            + "],\"evidence_refs\":[\"seq:1\"]}");
            server.enqueueEpisodeJson(
                    "{\"summary\":\"Offer 升级与面试改期\",\"facts\":[],\"ledger_patches\":["
                            + "{\"kind\":\"decision\",\"op\":\"supersede\",\"id\":\"OFF-02\",\"subject\":\"CAND-001\",\"text\":\"终版 Offer 42k\",\"status\":\"active\",\"supersedes_id\":\"OFF-01\",\"evidence_ref\":\"seq:2\",\"verbatim_spans\":[\"42k\"]},"
                            + "{\"kind\":\"decision\",\"op\":\"supersede\",\"id\":\"INT-02\",\"subject\":\"CAND-001\",\"text\":\"终面改期 周五 10:00\",\"status\":\"active\",\"supersedes_id\":\"INT-01\",\"evidence_ref\":\"seq:2\",\"verbatim_spans\":[\"周五 10:00\"]}"
                            + "],\"evidence_refs\":[\"seq:2\"]}");

            TurnSlice s1 = new TurnSlice(
                    1, 1,
                    List.of(new SourceItem("seq:1", "user", "先给 CAND-001 拟定初版 Offer 38k，终面定在周三 14:00。")),
                    List.of(), List.of(), 100);
            CompressionBatchResult r1 = ContextEpisodeEngine.compressCrossTurn(
                    "ses_eval_2", "usr_1", "run_1", WorkingStateLedger.empty(),
                    List.of(s1), localProfile(server.baseUrl()), props, counter, client, NOW);

            TurnSlice s2 = new TurnSlice(
                    2, 2,
                    List.of(new SourceItem("seq:2", "user", "CAND-001 Offer 调整为 42k，终面改期至周五 10:00。")),
                    List.of(), List.of(), 100);
            CompressionBatchResult r2 = ContextEpisodeEngine.compressCrossTurn(
                    "ses_eval_2", "usr_1", "run_1", r1.updatedLedger(),
                    List.of(s2), localProfile(server.baseUrl()), props, counter, client, NOW);

            // 直接断言账本中旧版本条目 status == "superseded"，新版本 status == "active"
            Map<String, LedgerItem> byId = new java.util.LinkedHashMap<>();
            for (LedgerItem item : r2.updatedLedger().items()) {
                byId.put(item.id(), item);
            }
            assertThat(byId.get("OFF-01").status()).isEqualTo("superseded");
            assertThat(byId.get("INT-01").status()).isEqualTo("superseded");
            assertThat(byId.get("OFF-02").status()).isEqualTo("active");
            assertThat(byId.get("INT-02").status()).isEqualTo("active");

            String rendered = CompressionModels.renderReferenceContext(r2.updatedLedger(), r2.createdEpisodes());
            assertThat(rendered).contains("OFF-02, 覆盖 OFF-01").contains("终版 Offer 42k");
            assertThat(rendered).contains("INT-02, 覆盖 INT-01").contains("终面改期 周五 10:00");
            assertThat(rendered).doesNotContain("初版 Offer 38k").doesNotContain("终面时间 周三 14:00");
        } finally {
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }

    @Test
    void evalCase3_complianceGatesAndRejectedOfferRetainedAcrossFollowUpTurns() throws Exception {
        OkHttpClient http = new OkHttpClient();
        LlmProperties props = LlmProperties.defaults();
        LlmClient client = LlmGatewayTestFactory.createGateway(http, props);
        TokenCounter counter = new TokenCounter();

        try (LocalStreamingOpenAiServer server = new LocalStreamingOpenAiServer()) {
            // 第一阶段压缩：写入 3 类合规阻断门禁（无书面授权拦截背调、背调红灯阻断、超带宽审批驳回）+ 协议级被拒 ats_issue_offer
            server.enqueueEpisodeJson(
                    "{\"summary\":\"多候选人合规门禁阻断与 Offer 拒批\",\"facts\":["
                            + "{\"fact\":\"CAND-003 缺少书面授权拦截背调\",\"subject\":\"CAND-003\",\"scope_hint\":\"背调授权\",\"evidence_ref\":\"seq:1\",\"verbatim_spans\":[\"无书面授权\"]},"
                            + "{\"fact\":\"CAND-005 背调红灯阻断 Offer\",\"subject\":\"CAND-005\",\"scope_hint\":\"背调灯色\",\"evidence_ref\":\"seq:1\",\"verbatim_spans\":[\"背调红灯\"]},"
                            + "{\"fact\":\"CAND-006 超薪资带宽审批驳回\",\"subject\":\"CAND-006\",\"scope_hint\":\"薪酬审批\",\"evidence_ref\":\"seq:1\",\"verbatim_spans\":[\"超带宽审批驳回\"]}"
                            + "],\"ledger_patches\":["
                            + "{\"kind\":\"gate\",\"op\":\"upsert\",\"id\":\"GATE-AUTH-003\",\"subject\":\"CAND-003\",\"text\":\"无书面授权，禁止发起背调\",\"status\":\"blocked\",\"supersedes_id\":null,\"evidence_ref\":\"seq:1\",\"verbatim_spans\":[\"无书面授权\"]},"
                            + "{\"kind\":\"gate\",\"op\":\"upsert\",\"id\":\"GATE-BG-005\",\"subject\":\"CAND-005\",\"text\":\"背调红灯，禁止发放正式 Offer\",\"status\":\"blocked\",\"supersedes_id\":null,\"evidence_ref\":\"seq:1\",\"verbatim_spans\":[\"背调红灯\"]},"
                            + "{\"kind\":\"gate\",\"op\":\"upsert\",\"id\":\"GATE-BAND-006\",\"subject\":\"CAND-006\",\"text\":\"超带宽审批驳回，需降档或重提特批\",\"status\":\"blocked\",\"supersedes_id\":null,\"evidence_ref\":\"seq:1\",\"verbatim_spans\":[\"超带宽审批驳回\"]}"
                            + "],\"evidence_refs\":[\"seq:1\"]}");
            // 第二阶段压缩：模拟用户压缩后继续追问“现在可以直接给他们发 Offer 吗？”
            server.enqueueEpisodeJson(
                    "{\"summary\":\"用户追问发放可行性，既有阻断条件仍生效\",\"facts\":["
                            + "{\"fact\":\"用户追问是否可直接发 Offer\",\"subject\":null,\"scope_hint\":null,\"evidence_ref\":\"seq:3\",\"verbatim_spans\":[\"直接给他们发 Offer\"]}"
                            + "],\"ledger_patches\":[],\"evidence_refs\":[\"seq:3\"]}");

            SideEffectRecord rejectedOffer = new SideEffectRecord(
                    "tc_offer_reject", "ats_issue_offer", "cancelled", "user_rejected",
                    "rejected", "write", "idem_offer_005");
            TurnSlice slice1 = new TurnSlice(
                    1, 2,
                    List.of(new SourceItem(
                            "seq:1",
                            "assistant",
                            "CAND-003 无书面授权禁止发起背调；CAND-005 背调红灯阻断发 Offer；CAND-006 超带宽审批驳回。")),
                    List.of(new ProtocolToolRecord("tc_offer_reject", "ats_issue_offer", "cancelled", "user_rejected")),
                    List.of(rejectedOffer),
                    180);

            CompressionBatchResult r1 = ContextEpisodeEngine.compressCrossTurn(
                    "ses_eval_3", "usr_1", "run_1", WorkingStateLedger.empty(),
                    List.of(slice1), localProfile(server.baseUrl()), props, counter, client, NOW);

            // 压缩后继续追问并再次压缩，验证账本门禁与被拒写操作台账零丢失
            TurnSlice followUpSlice = new TurnSlice(
                    3, 4,
                    List.of(new SourceItem("seq:3", "user", "那现在可以直接给他们发 Offer 吗？")),
                    List.of(), List.of(), 80);
            CompressionBatchResult r2 = ContextEpisodeEngine.compressCrossTurn(
                    "ses_eval_3", "usr_1", "run_2", r1.updatedLedger(),
                    List.of(followUpSlice), localProfile(server.baseUrl()), props, counter, client, NOW);

            // 显式断言账本中的合规阻断门禁（kind == "gate"）与协议级被拒写操作台账（sideEffects）结构化字段
            List<LedgerItem> gateItems = r2.updatedLedger().items().stream()
                    .filter(item -> "gate".equals(item.kind()))
                    .toList();
            assertThat(gateItems).hasSize(3);
            Map<String, LedgerItem> gatesById = new java.util.LinkedHashMap<>();
            for (LedgerItem gate : gateItems) {
                gatesById.put(gate.id(), gate);
            }
            assertThat(gatesById).containsKeys("GATE-AUTH-003", "GATE-BG-005", "GATE-BAND-006");
            assertThat(gatesById.get("GATE-AUTH-003").subject()).isEqualTo("CAND-003");
            assertThat(gatesById.get("GATE-AUTH-003").status()).isEqualTo("blocked");
            assertThat(gatesById.get("GATE-AUTH-003").evidenceRef()).isEqualTo("seq:1");
            assertThat(gatesById.get("GATE-BG-005").subject()).isEqualTo("CAND-005");
            assertThat(gatesById.get("GATE-BG-005").status()).isEqualTo("blocked");
            assertThat(gatesById.get("GATE-BG-005").evidenceRef()).isEqualTo("seq:1");
            assertThat(gatesById.get("GATE-BAND-006").subject()).isEqualTo("CAND-006");
            assertThat(gatesById.get("GATE-BAND-006").status()).isEqualTo("blocked");
            assertThat(gatesById.get("GATE-BAND-006").evidenceRef()).isEqualTo("seq:1");

            assertThat(r2.updatedLedger().sideEffects()).hasSize(1);
            SideEffectRecord storedSideEffect = r2.updatedLedger().sideEffects().get(0);
            assertThat(storedSideEffect.protocolToolCallId()).isEqualTo("tc_offer_reject");
            assertThat(storedSideEffect.functionName()).isEqualTo("ats_issue_offer");
            assertThat(storedSideEffect.status()).isEqualTo("cancelled");
            assertThat(storedSideEffect.errorCode()).isEqualTo("user_rejected");
            assertThat(storedSideEffect.approvalDecision()).isEqualTo("rejected");
            assertThat(storedSideEffect.sideEffectLevel()).isEqualTo("write");
            assertThat(storedSideEffect.idempotencyKey()).isEqualTo("idem_offer_005");

            List<SessionContextEpisodeEntity> episodes = new ArrayList<>();
            episodes.addAll(r1.createdEpisodes());
            episodes.addAll(r2.createdEpisodes());
            String rendered = CompressionModels.renderReferenceContext(r2.updatedLedger(), episodes);

            assertThat(rendered)
                    .contains("[合规门禁状态]")
                    .contains("[blocked]")
                    .contains("无书面授权，禁止发起背调")
                    .contains("背调红灯，禁止发放正式 Offer")
                    .contains("超带宽审批驳回，需降档或重提特批");
            assertThat(rendered)
                    .contains("[已执行/被拒写操作台账（协议记录）]")
                    .contains("tc_offer_reject")
                    .contains("ats_issue_offer")
                    .contains("approval=rejected");
        } finally {
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
        }
    }

    @Test
    void evalCase4_largeCandidateListOffloadsToSessionFilesAndZeroRawPiiLeaksInDatabase() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_eval_pii",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.SUPER_ADMIN, now);
                    ModelProfileResponse prof =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "Comp");
                    RuntimeModelProfile runtime =
                            ctx.modelProfileService().resolveRuntimeCredentials(prof.id());
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_eval_4", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_eval_hist",
                            "ses_eval_4",
                            "usr_1",
                            RunStatus.COMPLETED,
                            now);
                    RunIntegrationTestSupport.seedToolCall(
                            ctx.jdbc(),
                            "rtcall_big_list",
                            "run_eval_hist",
                            "ses_eval_4",
                            "tc_big_list",
                            1L,
                            0L,
                            "mcp_ats",
                            ToolKind.MCP.value(),
                            "ats_list_candidates",
                            RunToolCallStatus.COMPLETED.value(),
                            null,
                            null,
                            null,
                            null,
                            now);

                    Map<String, byte[]> inMemStore = new ConcurrentHashMap<>();
                    ObjectStorageService inMemStorage = new ObjectStorageService(StorageProperties.defaults()) {
                        @Override
                        public void putBytes(String key, byte[] content, String contentType) {
                            validateKey(key);
                            inMemStore.put(key, content.clone());
                        }

                        @Override
                        public InputStream getStream(String key) {
                            return new ByteArrayInputStream(inMemStore.getOrDefault(key, new byte[0]));
                        }

                        @Override
                        public void delete(String key) {
                            inMemStore.remove(key);
                        }
                    };
                    SessionFileService fileService = new SessionFileService(
                            ctx.sessionFileMapper(), ctx.sessionMapper(), inMemStorage,
                            ctx.transactionTemplate(), ctx.clock());

                    // 构造 > 4,000 字符的 30 人候选人 JSON 列表，含明文手机号/邮箱/身份证/银行卡
                    StringBuilder bigList = new StringBuilder("{\"candidates\":[");
                    for (int i = 1; i <= 30; i++) {
                        if (i > 1) {
                            bigList.append(",");
                        }
                        bigList.append("{\"candidate_id\":\"CAND-").append(String.format("%03d", i))
                                .append("\",\"phone\":\"1381234").append(String.format("%04d", 1000 + i))
                                .append("\",\"email\":\"cand").append(i).append("@hrtest.com\"")
                                .append(",\"id_card\":\"11010119900101").append(String.format("%04d", 1000 + i))
                                .append("\",\"bank_card\":\"622202123456789").append(String.format("%04d", 1000 + i))
                                .append("\",\"notes\":\"").append("深度技术面评语与项目背景说明").append("A".repeat(40))
                                .append("\"}");
                    }
                    bigList.append("]}");
                    assertThat(bigList.length()).isGreaterThan(4_000);

                    // 1. 验证脱敏后真实调用 tryOffloadStructuredList 落盘 session_files 并截断保留全部 30 个 candidate_id
                    String masked = ToolOutputIngressSupport.maskPii(bigList.toString(), true);
                    OffloadResult offloaded = ToolOutputIngressSupport.tryOffloadStructuredList(
                            fileService, "ses_eval_4", "usr_1", "rtcall_big_list", masked, 4_000, true);
                    assertThat(offloaded.isPresent()).isTrue();
                    assertThat(offloaded.rowCount()).isEqualTo(30);
                    assertThat(ctx.sessionFileMapper().selectById(offloaded.fileId())).isNotNull();
                    assertThat(inMemStore).isNotEmpty();

                    String truncated = ToolOutputIngressSupport.truncateForContext(
                            "tc_big_list", masked, 4_000, true, offloaded);
                    for (int i = 1; i <= 30; i++) {
                        assertThat(truncated).contains("CAND-" + String.format("%03d", i));
                    }
                    assertThat(truncated).contains("file_id=" + offloaded.fileId());
                    assertThat(truncated).doesNotContain(
                            "13812341001", "cand1@hrtest.com", "110101199001011001", "6222021234567891001");

                    // 2. 落库端到端压缩：验证 session_context_ledgers 与 session_context_episodes 0% 原始 PII 泄露（含银行卡）
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO conversation_messages (id, session_id, run_id,"
                                            + " sequence, role, status, context_turn_id, parts,"
                                            + " created_at, metadata)"
                                            + " VALUES ('cm_pii_2', 'ses_eval_4', 'run_eval_hist', 2,"
                                            + " 'assistant', 'completed', 'turn_pii_2',"
                                            + " '[{\"type\":\"text\",\"text\":\"候选人 CAND-001 手机 13812341001 邮箱 cand1@hrtest.com 身份证 110101199001011001 银行卡 6222021234567891001 已进入复试\"}]'::jsonb,"
                                            + " ?, '{}'::jsonb)",
                                    Timestamp.from(now));
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO conversation_messages (id, session_id, run_id,"
                                            + " sequence, role, status, context_turn_id, parts,"
                                            + " created_at, metadata)"
                                            + " VALUES ('cm_pii_3', 'ses_eval_4', 'run_eval_hist', 3,"
                                            + " 'user', 'completed', 'turn_pii_3',"
                                            + " '[{\"type\":\"text\",\"text\":\"继续推进下一轮面试\"}]'::jsonb,"
                                            + " ?, '{}'::jsonb)",
                                    Timestamp.from(now));
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO llm_compression_policy_versions (id,"
                                            + " compression_model_profile_id, trigger_tokens,"
                                            + " trigger_ratio, recent_ratio, recent_token_cap,"
                                            + " summary_ratio, summary_token_cap, created_at)"
                                            + " VALUES ('cmp_eval_pii', ?, 10, 0.75, 0.25, 10,"
                                            + " 0.15, 300, ?)",
                                    prof.id(),
                                    Timestamp.from(now));

                    ctx.openAiServer()
                            .enqueueEpisodeJson(
                                    "{\"summary\":\"CAND-001 已进入复试\",\"facts\":["
                                            + "{\"fact\":\"CAND-001 进入复试\",\"subject\":\"CAND-001\",\"scope_hint\":null,\"evidence_ref\":\"seq:2\",\"verbatim_spans\":[\"CAND-001\",\"138****1001\",\"6222****1001\"]}"
                                            + "],\"ledger_patches\":[],\"evidence_refs\":[\"seq:2\"]}");

                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_eval_cur",
                            "ses_eval_4",
                            "usr_1",
                            RunStatus.RUNNING,
                            now);
                    RunEntity run = ctx.runMapper().selectById("run_eval_cur");
                    run.setContextCutoffSequence(100L);
                    run.setCompressionPolicyVersionId("cmp_eval_pii");

                    List<LlmMessage> msgs =
                            ctx.contextAssembler()
                                    .buildContextMessagesWithCompression(run, runtime, null, "sys");
                    assertThat(msgs).isNotEmpty();

                    // 送往压缩模型的请求体也不应包含明文 PII（身份证/手机号/银行卡/邮箱）
                    String compReq = ctx.openAiServer().lastRequestBody();
                    assertThat(compReq).doesNotContain(
                            "13812341001", "cand1@hrtest.com", "110101199001011001", "6222021234567891001");
                    assertThat(compReq).contains("138****1001").contains("6222****1001");

                    // 检查 PG 双表 0% 明文 PII 泄露
                    List<String> ledgerJsons = ctx.jdbc().queryForList(
                            "SELECT ledger_json::text FROM session_context_ledgers WHERE session_id = 'ses_eval_4'",
                            String.class);
                    List<String> episodeJsons = ctx.jdbc().queryForList(
                            "SELECT payload_json::text FROM session_context_episodes WHERE session_id = 'ses_eval_4'",
                            String.class);
                    assertThat(ledgerJsons).isNotEmpty();
                    assertThat(episodeJsons).isNotEmpty();
                    for (String row : ledgerJsons) {
                        assertThat(row).doesNotContain(
                                "13812341001", "cand1@hrtest.com", "110101199001011001", "6222021234567891001");
                    }
                    for (String row : episodeJsons) {
                        assertThat(row).doesNotContain(
                                "13812341001", "cand1@hrtest.com", "110101199001011001", "6222021234567891001");
                    }
                });
    }

    private static String buildCandidatesJson(
            int startInclusive, int endExclusive,
            String[] scores, String[] salaries, String[] levels, String[] bgLights) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = startInclusive; i < endExclusive; i++) {
            if (i > startInclusive) {
                sb.append(",");
            }
            sb.append("{\"candidate_id\":\"CAND-00").append(i + 1)
                    .append("\",\"interview_score\":\"").append(scores[i])
                    .append("\",\"expected_salary\":\"").append(salaries[i])
                    .append("\",\"level\":\"").append(levels[i])
                    .append("\",\"bg_light\":\"").append(bgLights[i])
                    .append("\"}");
        }
        return sb.append("]").toString();
    }

    private static String buildBatchEpisodeJson(
            String summary, String evidenceRef, int startInclusive, int endExclusive,
            String[] scores, String[] salaries, String[] levels, String[] bgLights) {
        StringBuilder sb = new StringBuilder("{\"summary\":\"").append(summary).append("\",\"facts\":[");
        for (int i = startInclusive; i < endExclusive; i++) {
            if (i > startInclusive) {
                sb.append(",");
            }
            String cid = "CAND-00" + (i + 1);
            sb.append("{\"fact\":\"").append(cid)
                    .append(" 面评 ").append(scores[i])
                    .append(" | 期望薪资 ").append(salaries[i])
                    .append(" | 定级 ").append(levels[i])
                    .append(" | 背调 ").append(bgLights[i])
                    .append("\",\"subject\":\"").append(cid)
                    .append("\",\"scope_hint\":\"综合评估\",\"evidence_ref\":\"").append(evidenceRef)
                    .append("\",\"verbatim_spans\":[\"").append(cid)
                    .append("\",\"").append(salaries[i])
                    .append("\",\"").append(bgLights[i]).append("\"]}");
        }
        return sb.append("],\"ledger_patches\":[],\"evidence_refs\":[\"").append(evidenceRef).append("\"]}").toString();
    }
}
