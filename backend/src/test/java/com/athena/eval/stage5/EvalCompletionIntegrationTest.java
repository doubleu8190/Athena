package com.athena.eval.stage5;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.athena.common.Ids;
import com.athena.config.JacksonConfig;
import com.athena.config.properties.EvalProperties;
import com.athena.config.TestProperties;
import com.athena.eval.controller.EvalAdminController;
import com.athena.eval.entity.EvalDatasetEntity;
import com.athena.eval.entity.EvalDatasetVersionEntity;
import com.athena.eval.entity.EvalGraderResultEntity;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.enums.EvalCaseKind;
import com.athena.eval.enums.EvalCaseSeverity;
import com.athena.eval.enums.EvalGraderRule;
import com.athena.eval.enums.EvalGraderType;
import com.athena.eval.enums.EvalRunStatus;
import com.athena.eval.enums.EvalTrialStatus;
import com.athena.eval.enums.EvalTriggerSource;
import com.athena.eval.grader.EvalGraderEngine;
import com.athena.eval.grader.GraphTrialEvidenceCollector;
import com.athena.eval.grader.LlmJudgeGrader;
import com.athena.eval.grader.RuleGraderEvaluator;
import com.athena.eval.grader.TrialEvidence;
import com.athena.eval.mapper.EvalCaseDraftMapper;
import com.athena.eval.mapper.EvalDatasetMapper;
import com.athena.eval.mapper.EvalDatasetVersionMapper;
import com.athena.eval.mapper.EvalGraderResultMapper;
import com.athena.eval.mapper.EvalRunMapper;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.mapper.EvalVersionCaseMapper;
import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.athena.eval.model.EvalCaseModels.ContextSetup;
import com.athena.eval.model.EvalCaseModels.EvalCasePayload;
import com.athena.eval.model.EvalCaseModels.EvalTurn;
import com.athena.eval.model.EvalCaseModels.GraderSpec;
import com.athena.eval.model.EvalModels.EvalCostReportResponse;
import com.athena.eval.model.EvalModels.EvalTrialDetailResponse;
import com.athena.eval.model.EvalModels.HumanReviewRequest;
import com.athena.eval.model.EvalModels.SessionImportPreviewResponse;
import com.athena.eval.model.EvalModels.SessionImportRequest;
import com.athena.eval.model.EvalModels.SessionImportResponse;
import com.athena.eval.model.EvalRunModels.BudgetConfig;
import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.athena.eval.model.EvalRunModels.JudgeConfig;
import com.athena.eval.model.EvalRunModels.RunSummaryMetrics;
import com.athena.eval.model.EvalTrialModels.TrajectorySummary;
import com.athena.eval.service.EvalDatasetExchangeService;
import com.athena.eval.service.EvalDatasetService;
import com.athena.eval.service.EvalReportService;
import com.athena.eval.service.EvalRunComparisonService;
import com.athena.eval.service.EvalRunService;
import com.athena.eval.service.EvalSessionImportService;
import com.athena.eval.worker.EvalTrialRunner;
import com.athena.eval.worker.EvalWorkerScheduler;
import com.athena.graph.api.DefaultWorkflowQueryFacade;
import com.athena.graph.checkpoint.entity.GraphDefinitionEntity;
import com.athena.graph.checkpoint.entity.GraphVersionEntity;
import com.athena.graph.checkpoint.entity.ThreadBranchEntity;
import com.athena.graph.checkpoint.entity.ThreadEntity;
import com.athena.graph.checkpoint.enums.GraphKind;
import com.athena.graph.checkpoint.enums.GraphVersionStatus;
import com.athena.graph.checkpoint.enums.ThreadBranchStatus;
import com.athena.graph.checkpoint.mapper.CheckpointBlobMapper;
import com.athena.graph.checkpoint.mapper.CheckpointMapper;
import com.athena.graph.checkpoint.mapper.GraphDefinitionMapper;
import com.athena.graph.checkpoint.mapper.GraphRunMapper;
import com.athena.graph.checkpoint.mapper.GraphVersionMapper;
import com.athena.graph.checkpoint.mapper.InterruptTicketMapper;
import com.athena.graph.checkpoint.mapper.ThreadBranchMapper;
import com.athena.graph.checkpoint.mapper.ThreadMapper;
import com.athena.graph.declarative.GraphSpecModels.GraphSpec;
import com.athena.graph.projection.ConversationMessageViewMapper;
import com.athena.graph.projection.RunStepMetricMapper;
import com.athena.graph.projection.ToolCallAuditMapper;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.session.mapper.SessionMapper;
import com.athena.session.service.SessionAccessService;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

class EvalCompletionIntegrationTest {

    @Test
    void humanReviewRefreshesSummaryAndExposesReportAndCostEndpoints() throws Exception {
        EvalStage5PostgresSupport.withIsolatedSchema("eval_human", ctx -> {
            String userId = "eval_admin_" + Ids.newId("u");
            ctx.seedUser(userId);
            Instant now = Instant.now();
            AuthContext actor = superAdminActor(userId, now);
            String datasetId = seedDataset(ctx, userId, now);
            String versionId = seedVersion(ctx, datasetId, userId, now);
            String passCaseId = seedVersionCase(ctx, versionId, "case_pass", 0);
            String reviewCaseId = seedVersionCase(ctx, versionId, "case_review", 1);
            String runId = seedRun(
                    ctx, datasetId, versionId, userId, EvalRunStatus.COMPLETED, now, 2);
            seedCompletedTrial(
                    ctx, runId, passCaseId, "draft_pass", 1, true, "1.0000", 1000, 500,
                    "0.010000", 300L, now);
            String reviewTrialId = seedCompletedTrial(
                    ctx, runId, reviewCaseId, "draft_review", 2, false, "0.2500", 500, 200,
                    "0.005000", 500L, now);

            Clock clock = Clock.systemUTC();
            EvalRunComparisonService comparison = new EvalRunComparisonService(
                    ctx.mapper(EvalTrialMapper.class), ctx.mapper(EvalVersionCaseMapper.class));
            EvalRunService runService = new EvalRunService(
                    null,
                    ctx.mapper(EvalVersionCaseMapper.class),
                    ctx.mapper(EvalRunMapper.class),
                    ctx.mapper(EvalTrialMapper.class),
                    ctx.mapper(EvalGraderResultMapper.class),
                    ctx.mapper(ConversationMessageViewMapper.class),
                    ctx.mapper(ToolCallAuditMapper.class),
                    clock,
                    null,
                    null,
                    comparison);
            EvalReportService reportService = new EvalReportService(
                    runService,
                    ctx.mapper(EvalDatasetMapper.class),
                    ctx.mapper(EvalDatasetVersionMapper.class),
                    ctx.mapper(EvalRunMapper.class),
                    ctx.mapper(EvalTrialMapper.class),
                    ctx.mapper(EvalVersionCaseMapper.class),
                    ctx.mapper(EvalGraderResultMapper.class),
                    clock);
            SessionAccessService sessionAccessService =
                    new SessionAccessService(ctx.mapper(SessionMapper.class));
            EvalDatasetService datasetService = new EvalDatasetService(
                    ctx.mapper(EvalDatasetMapper.class),
                    ctx.mapper(EvalCaseDraftMapper.class),
                    ctx.mapper(EvalDatasetVersionMapper.class),
                    ctx.mapper(EvalVersionCaseMapper.class),
                    ctx.mapper(EvalRunMapper.class),
                    ctx.mapper(EvalTrialMapper.class),
                    null,
                    sessionAccessService,
                    null,
                    clock,
                    null);
            EvalDatasetExchangeService exchange = new EvalDatasetExchangeService(
                    datasetService, ctx.mapper(EvalVersionCaseMapper.class),
                    ctx.mapper(EvalRunMapper.class));
            EvalAdminController controller = new EvalAdminController(
                    datasetService, runService, exchange, null, reportService);

            MockHttpServletRequest request = authedRequest(actor);
            EvalTrialDetailResponse detail = controller.submitHumanReview(
                    request,
                    reviewTrialId,
                    new HumanReviewRequest(new BigDecimal("0.9"), true, "人工确认通过"));
            assertThat(detail.trial().humanOverridePassed()).isTrue();
            assertThat(detail.trial().humanOverrideScore()).isEqualByComparingTo("0.9");
            assertThat(detail.trial().finalPassed()).isTrue();
            assertThat(detail.graderResults())
                    .anySatisfy(result -> {
                        assertThat(result.graderType()).isEqualTo(EvalGraderType.HUMAN);
                        assertThat(result.graderName()).isEqualTo("human_review");
                        assertThat(result.reviewerId()).isEqualTo(userId);
                        assertThat(result.passed()).isTrue();
                    });

            EvalTrialEntity reviewed = ctx.mapper(EvalTrialMapper.class).selectById(reviewTrialId);
            assertThat(reviewed.getFinalPassed()).isTrue();
            assertThat(reviewed.getErrorMessage()).isNull();

            RunSummaryMetrics metrics = ctx.mapper(EvalRunMapper.class).selectById(runId)
                    .getSummaryMetrics();
            assertThat(metrics.passedTrials()).isEqualTo(2);
            assertThat(metrics.passRate()).isEqualTo(1.0);
            assertThat(metrics.humanReviewedCount()).isEqualTo(1);
            assertThat(metrics.judgeHumanAgreementRate()).isEqualTo(0.0);
            assertThat(metrics.totalCostUsd()).isEqualByComparingTo("0.015");

            ResponseEntity<String> markdown = controller.exportMarkdownSummary(request, runId, 0.95);
            assertThat(markdown.getHeaders().getContentType().toString()).contains("text/markdown");
            assertThat(markdown.getBody())
                    .contains("Human Reviewed / Judge Agreement | 1 / 0.0%")
                    .contains("CI Gate (threshold 95.0%)**: PASSED")
                    .contains("Estimated Cost (USD) | $0.0150");

            ResponseEntity<String> junit = controller.exportJUnitXml(request, runId);
            assertThat(junit.getHeaders().getContentType().toString()).contains("application/xml");
            assertThat(junit.getBody())
                    .contains("<testsuite")
                    .contains("tests=\"2\"")
                    .doesNotContain("<failure");

            EvalCostReportResponse costs = controller.getCostReport(request, datasetId, 30);
            assertThat(costs.runCount()).isEqualTo(1);
            assertThat(costs.trialCount()).isEqualTo(2);
            assertThat(costs.totalInputTokens()).isEqualTo(1500L);
            assertThat(costs.totalOutputTokens()).isEqualTo(700L);
            assertThat(costs.totalCostUsd()).isEqualByComparingTo("0.015");
            assertThat(costs.byDataset()).hasSize(1);
        });
    }

    @Test
    void sessionImportRedactsPiiAndCollectorBuildsFullTranscript() throws Exception {
        EvalStage5PostgresSupport.withIsolatedSchema("eval_import", ctx -> {
            String userId = "eval_admin_" + Ids.newId("u");
            ctx.seedUser(userId);
            Instant now = Instant.now();
            AuthContext actor = superAdminActor(userId, now);
            String datasetId = seedDataset(ctx, userId, now);
            String sessionId = Ids.newId("ses_import");
            ctx.seedSession(sessionId, userId);
            ctx.jdbc().update("UPDATE sessions SET title = ? WHERE id = ?",
                    "客服会话 alice@example.com", sessionId);

            String graphVersionId = seedGraphVersion(ctx, userId, now);
            String threadId = Ids.newId("thr_import");
            String branchId = Ids.newId("br_import");
            seedThreadAndBranch(ctx, threadId, branchId, sessionId, userId, graphVersionId, now);
            String runId = Ids.newId("run_import");
            ctx.seedGraphRun(runId, threadId, branchId, sessionId, userId, graphVersionId);

            insertMessage(ctx, "msg_u1", threadId, branchId, runId, sessionId, 1L, "USER",
                    "[{\"type\":\"text\",\"text\":\"我的邮箱是 alice@example.com，帮我查订单 ORD-1\"}]", now);
            insertMessage(ctx, "msg_a1", threadId, branchId, runId, sessionId, 2L, "ASSISTANT",
                    "[{\"type\":\"text\",\"text\":\"正在查询订单\"},"
                            + "{\"type\":\"tool_call\",\"tool_call_id\":\"call_1\","
                            + "\"name\":\"lookup_order\",\"arguments\":{\"order_id\":\"ORD-1\","
                            + "\"email\":\"alice@example.com\"}}]", now);
            insertMessage(ctx, "msg_a2", threadId, branchId, runId, sessionId, 3L, "ASSISTANT",
                    "[{\"type\":\"tool_result\",\"tool_call_id\":\"call_1\",\"status\":\"COMPLETED\","
                            + "\"output\":\"已发货，联系电话 13800138000\"}]", now);
            insertMessage(ctx, "msg_a3", threadId, branchId, runId, sessionId, 4L, "ASSISTANT",
                    "[{\"type\":\"text\",\"text\":\"订单 ORD-1 已发货，已发送邮件给 alice@example.com。\"}]",
                    now);
            ctx.jdbc().update(
                    "INSERT INTO tool_call_audit (id, thread_id, branch_id, run_id, checkpoint_ns,"
                            + " checkpoint_id, tool_id, function_name, tool_kind, session_id,"
                            + " proposed_arguments, status, output_text, ordinal, duration_ms,"
                            + " created_at) VALUES (?, ?, ?, ?, '', 'ck_import', 'lookup_order',"
                            + " 'lookup_order', 'mcp', ?, ?::jsonb, 'COMPLETED', ?, 1, 50, ?)",
                    Ids.newId("tca"), threadId, branchId, runId, sessionId,
                    "{\"order_id\":\"ORD-1\",\"email\":\"alice@example.com\"}",
                    "已发货，联系电话 13800138000", Timestamp.from(now));

            SessionAccessService sessionAccessService =
                    new SessionAccessService(ctx.mapper(SessionMapper.class));
            Clock clock = Clock.systemUTC();
            EvalDatasetService datasetService = new EvalDatasetService(
                    ctx.mapper(EvalDatasetMapper.class),
                    ctx.mapper(EvalCaseDraftMapper.class),
                    ctx.mapper(EvalDatasetVersionMapper.class),
                    ctx.mapper(EvalVersionCaseMapper.class),
                    ctx.mapper(EvalRunMapper.class),
                    ctx.mapper(EvalTrialMapper.class),
                    null,
                    sessionAccessService,
                    null,
                    clock,
                    null);
            EvalSessionImportService importService = new EvalSessionImportService(
                    datasetService,
                    ctx.mapper(EvalCaseDraftMapper.class),
                    sessionAccessService,
                    ctx.mapper(ConversationMessageViewMapper.class),
                    ctx.mapper(ToolCallAuditMapper.class),
                    clock);

            SessionImportPreviewResponse preview = importService.previewSessionImport(actor, sessionId);
            assertThat(preview.turns()).hasSize(1);
            assertThat(preview.turns().get(0).content())
                    .contains("[REDACTED_EMAIL]")
                    .doesNotContain("alice@example.com");
            assertThat(preview.suggestedTitle()).doesNotContain("alice@example.com");
            assertThat(preview.redactions())
                    .anySatisfy(hit -> assertThat(hit.type()).isEqualTo("email"));
            assertThat(preview.observedTools()).containsExactly("lookup_order");
            assertThat(preview.suggestedToolMocks()).hasSize(1);
            assertThat(String.valueOf(preview.suggestedToolMocks().get(0).match().args()))
                    .contains("[REDACTED_EMAIL]")
                    .doesNotContain("alice@example.com");
            assertThat(preview.suggestedToolMocks().get(0).response().output())
                    .contains("[REDACTED_PHONE]")
                    .doesNotContain("13800138000");
            assertThat(preview.suggestedGraders())
                    .anySatisfy(grader -> {
                        assertThat(grader.rule()).isEqualTo(EvalGraderRule.TOOL_CALLED);
                        assertThat(grader.safeParams().get("tool_name")).isEqualTo("lookup_order");
                    });

            SessionImportResponse imported = importService.importSessionAsCase(
                    actor,
                    datasetId,
                    new SessionImportRequest(
                            sessionId,
                            "imported_order_case",
                            "订单导入用例",
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            true));
            assertThat(imported.evalCase().caseKey()).isEqualTo("imported_order_case");
            assertThat(imported.evalCase().sourceSessionId()).isEqualTo(sessionId);
            assertThat(imported.evalCase().turns().get(0).content())
                    .contains("[REDACTED_EMAIL]")
                    .doesNotContain("alice@example.com");
            assertThat(imported.redactions()).isNotEmpty();
            assertThat(ctx.mapper(EvalDatasetMapper.class).selectById(datasetId).getDraftDirty()).isTrue();

            DefaultWorkflowQueryFacade queryFacade = new DefaultWorkflowQueryFacade(
                    ctx.mapper(GraphRunMapper.class),
                    ctx.mapper(CheckpointMapper.class),
                    ctx.mapper(CheckpointBlobMapper.class),
                    ctx.mapper(RunStepMetricMapper.class),
                    ctx.mapper(InterruptTicketMapper.class),
                    ctx.mapper(ConversationMessageViewMapper.class),
                    ctx.mapper(ToolCallAuditMapper.class),
                    null,
                    null);
            GraphTrialEvidenceCollector collector = new GraphTrialEvidenceCollector(queryFacade);
            EvalTrialEntity trial = new EvalTrialEntity();
            trial.setId(Ids.newId("etrial"));
            trial.setSessionId(sessionId);
            trial.setRunIds(List.of(runId));
            trial.setLatencyMs(900L);
            trial.setInputTokens(300);
            trial.setOutputTokens(120);
            EvalVersionCaseEntity versionCase = new EvalVersionCaseEntity();
            versionCase.setPayload(new EvalCasePayload(
                    null,
                    "imported_order_case",
                    "订单导入用例",
                    null,
                    null,
                    EvalCaseKind.CONVERSATION,
                    null,
                    ContextSetup.EMPTY,
                    List.of(EvalTurn.user("我的邮箱是 [REDACTED_EMAIL]，帮我查订单 ORD-1")),
                    List.of(),
                    ApprovalPolicy.EMPTY,
                    List.of()));
            TrialEvidence evidence = collector.collect(trial, null, versionCase);
            assertThat(evidence.transcript()).hasSize(4);
            assertThat(evidence.transcript().get(0).role()).isEqualTo("user");
            assertThat(evidence.transcript().get(1).content())
                    .contains("[工具调用] id=call_1 name=lookup_order")
                    .contains("\"order_id\":\"ORD-1\"")
                    .contains("\"email\":\"alice@example.com\"");
            assertThat(evidence.transcript().get(2).content())
                    .contains("[工具结果] id=call_1 status=COMPLETED")
                    .contains("已发货，联系电话 13800138000");
            assertThat(evidence.finalAssistantReply())
                    .isEqualTo("订单 ORD-1 已发货，已发送邮件给 alice@example.com。");
            assertThat(evidence.toolCalls()).hasSize(1);
        });
    }

    @Test
    void trialLeaseClaimRenewAndExpiredReclaimMarksFailedAndRefreshesRun() throws Exception {
        EvalStage5PostgresSupport.withIsolatedSchema("eval_lease", ctx -> {
            String userId = "eval_admin_" + Ids.newId("u");
            ctx.seedUser(userId);
            Instant now = Instant.now();
            String datasetId = seedDataset(ctx, userId, now);
            String versionId = seedVersion(ctx, datasetId, userId, now);
            String caseId = seedVersionCase(ctx, versionId, "case_lease", 0);

            String activeRunId = seedRun(
                    ctx, datasetId, versionId, userId, EvalRunStatus.RUNNING, now, 1);
            String activeTrialId = insertTrial(
                    ctx, activeRunId, caseId, "draft_lease", 1, EvalTrialStatus.PENDING, now);

            String expiredRunId = seedRun(
                    ctx, datasetId, versionId, userId, EvalRunStatus.RUNNING, now, 2);
            String expiredRunningId = insertTrial(
                    ctx, expiredRunId, caseId, "draft_expired_running", 1,
                    EvalTrialStatus.RUNNING, now);
            String expiredGradingId = insertTrial(
                    ctx, expiredRunId, caseId, "draft_expired_grading", 2,
                    EvalTrialStatus.GRADING, now);
            ctx.jdbc().update(
                    "UPDATE eval_trials SET worker_id = 'dead-worker', lease_expires_at = ?"
                            + " WHERE id IN (?, ?)",
                    Timestamp.from(now.minusSeconds(300)), expiredRunningId, expiredGradingId);

            String graphVersionId = seedGraphVersion(ctx, userId, now);
            String threadId = Ids.newId("thr_lease");
            String branchId = Ids.newId("br_lease");
            seedThreadAndBranch(ctx, threadId, branchId, null, userId, graphVersionId, now);
            String orphanRunId = Ids.newId("run_lease");
            ctx.seedGraphRun(orphanRunId, threadId, branchId, null, userId, graphVersionId);
            ctx.jdbc().update(
                    "UPDATE graph_runs SET origin = 'eval', eval_trial_id = ?, status = 'RUNNING'"
                            + " WHERE id = ?",
                    expiredRunningId, orphanRunId);

            EvalTrialMapper trialMapper = ctx.mapper(EvalTrialMapper.class);
            Instant claimNow = Instant.now();
            Instant claimExpiry = claimNow.plusSeconds(60);
            EvalTrialEntity claimed = trialMapper.claimNextPendingTrial(
                    "worker-A", claimNow, claimExpiry);
            assertThat(claimed.getId()).isEqualTo(activeTrialId);
            assertThat(claimed.getStatus()).isEqualTo(EvalTrialStatus.RUNNING);
            assertThat(claimed.getWorkerId()).isEqualTo("worker-A");
            assertThat(claimed.getAttemptCount()).isEqualTo(1);
            assertThat(claimed.getClaimedAt()).isNotNull();
            assertThat(claimed.getLeaseExpiresAt()).isEqualTo(claimExpiry);

            assertThat(trialMapper.renewLease(activeTrialId, "worker-B", claimExpiry)).isNull();
            Instant renewedExpiry = claimNow.plusSeconds(600);
            assertThat(trialMapper.renewLease(activeTrialId, "worker-A", renewedExpiry))
                    .isEqualTo(activeTrialId);
            assertThat(trialMapper.selectById(activeTrialId).getLeaseExpiresAt())
                    .isEqualTo(renewedExpiry);

            Clock clock = Clock.systemUTC();
            EvalRunComparisonService comparison = new EvalRunComparisonService(
                    trialMapper, ctx.mapper(EvalVersionCaseMapper.class));
            EvalRunService runService = new EvalRunService(
                    null,
                    ctx.mapper(EvalVersionCaseMapper.class),
                    ctx.mapper(EvalRunMapper.class),
                    trialMapper,
                    ctx.mapper(EvalGraderResultMapper.class),
                    ctx.mapper(ConversationMessageViewMapper.class),
                    ctx.mapper(ToolCallAuditMapper.class),
                    clock,
                    null,
                    null,
                    comparison);
            EvalProperties properties = TestProperties.eval()
                    .pollIntervalMs(300)
                    .reclaimIntervalMs(1000)
                    .trialLeaseSeconds(60)
                    .leaseRenewIntervalMs(500)
                    .build();
            EvalWorkerScheduler scheduler =
                    new EvalWorkerScheduler(trialMapper, null, runService, properties, clock);
            scheduler.start();
            try {
                awaitTrue(
                        () -> trialMapper.selectById(expiredRunningId).getStatus()
                                == EvalTrialStatus.FAILED,
                        8000);
            } finally {
                scheduler.stop();
            }

            for (String expiredId : List.of(expiredRunningId, expiredGradingId)) {
                EvalTrialEntity expired = trialMapper.selectById(expiredId);
                assertThat(expired.getStatus()).isEqualTo(EvalTrialStatus.FAILED);
                assertThat(expired.getErrorMessage()).isEqualTo("eval_trial_lease_expired");
                assertThat(expired.getAutoPassed()).isFalse();
                assertThat(expired.getFinalPassed()).isFalse();
                assertThat(expired.getFinishedAt()).isNotNull();
                assertThat(expired.getWorkerId()).isNull();
                assertThat(expired.getLeaseExpiresAt()).isNull();
            }
            assertThat(scheduler.getLeaseExpiredTotal()).isGreaterThanOrEqualTo(2L);
            assertThat(trialMapper.selectById(activeTrialId).getStatus())
                    .isEqualTo(EvalTrialStatus.RUNNING);
            assertThat(trialMapper.selectById(activeTrialId).getLeaseExpiresAt())
                    .isEqualTo(renewedExpiry);

            EvalRunEntity expiredRun = ctx.mapper(EvalRunMapper.class).selectById(expiredRunId);
            assertThat(expiredRun.getStatus()).isEqualTo(EvalRunStatus.FAILED);
            assertThat(expiredRun.getSummaryMetrics().errorTrials()).isEqualTo(2);
            assertThat(expiredRun.getSummaryMetrics().completedTrials()).isEqualTo(2);
            assertThat(expiredRun.getFinishedAt()).isNotNull();

            awaitTrue(
                    () -> "FAILED".equals(String.valueOf(ctx.jdbc().queryForObject(
                            "SELECT status FROM graph_runs WHERE id = ?", String.class, orphanRunId))),
                    3000);
            Map<String, Object> orphan = ctx.jdbc().queryForMap(
                    "SELECT status, error_code FROM graph_runs WHERE id = ?", orphanRunId);
            assertThat(orphan.get("status")).isEqualTo("FAILED");
            assertThat(orphan.get("error_code")).isEqualTo("eval_trial_terminated");
        });
    }

    @Test
    void graderEngineAppliesGradingDeadlineAndEmptyGraderNonNullRule() throws Exception {
        EvalStage5PostgresSupport.withIsolatedSchema("eval_grade", ctx -> {
            String userId = "eval_admin_" + Ids.newId("u");
            ctx.seedUser(userId);
            Instant now = Instant.now();
            String datasetId = seedDataset(ctx, userId, now);
            String versionId = seedVersion(ctx, datasetId, userId, now);
            String caseId = seedVersionCase(ctx, versionId, "case_grade", 0);
            String runId = seedRun(
                    ctx, datasetId, versionId, userId, EvalRunStatus.RUNNING, now, 1);
            String trialId = seedCompletedTrial(
                    ctx, runId, caseId, "draft_grade", 1, false, "0.0000", 0, 0,
                    "0.000000", 10L, now);

            EvalGraderEngine engine = new EvalGraderEngine(
                    new RuleGraderEvaluator(),
                    new LlmJudgeGrader(null, null),
                    ctx.mapper(EvalGraderResultMapper.class),
                    Clock.systemUTC());

            EvalCasePayload emptyGradersPayload = new EvalCasePayload(
                    null, "empty", "empty graders", null, null, EvalCaseKind.CONVERSATION,
                    null, ContextSetup.EMPTY, List.of(EvalTurn.user("hi")), List.of(),
                    ApprovalPolicy.EMPTY, List.of());
            var nonEmpty = engine.evaluateAndPersist(new TrialEvidence(
                    trialId, List.of("hi"), "reply text", List.of(), 10L, 1, 1,
                    emptyGradersPayload, null));
            assertThat(nonEmpty.autoScore()).isEqualByComparingTo("1");
            assertThat(nonEmpty.autoPassed()).isTrue();
            assertThat(nonEmpty.timedOut()).isFalse();
            assertThat(nonEmpty.results()).isEmpty();

            var blank = engine.evaluateAndPersist(new TrialEvidence(
                    trialId, List.of("hi"), "   ", List.of(), 10L, 1, 1,
                    emptyGradersPayload, null));
            assertThat(blank.autoScore()).isEqualByComparingTo("0");
            assertThat(blank.autoPassed()).isFalse();

            EvalCasePayload keywordPayload = new EvalCasePayload(
                    null, "kw", "keyword grader", null, null, EvalCaseKind.CONVERSATION,
                    null, ContextSetup.EMPTY, List.of(EvalTurn.user("hi")), List.of(),
                    ApprovalPolicy.EMPTY,
                    List.of(GraderSpec.rule(
                            "must_hello", EvalGraderRule.CONTAINS_KEYWORDS,
                            Map.of("keywords", List.of("hello")))));

            var timedOut = engine.evaluateAndPersist(new TrialEvidence(
                    trialId, List.of("hi"), "hello world", List.of(), 10L, 1, 1,
                    keywordPayload, null, Instant.now().minusSeconds(1)));
            assertThat(timedOut.timedOut()).isTrue();
            assertThat(timedOut.autoPassed()).isFalse();
            assertThat(timedOut.autoScore()).isEqualByComparingTo("0");
            assertThat(timedOut.results()).isEmpty();
            assertThat(countGraderRows(ctx, trialId)).isZero();

            var passed = engine.evaluateAndPersist(new TrialEvidence(
                    trialId, List.of("hi"), "hello world", List.of(), 10L, 1, 1,
                    keywordPayload, null, Instant.now().plusSeconds(30)));
            assertThat(passed.timedOut()).isFalse();
            assertThat(passed.autoPassed()).isTrue();
            assertThat(passed.autoScore()).isEqualByComparingTo("1");
            assertThat(passed.results()).hasSize(1);
            assertThat(countGraderRows(ctx, trialId)).isEqualTo(1);
            EvalGraderResultEntity row = ctx.mapper(EvalGraderResultMapper.class)
                    .selectList(new LambdaQueryWrapper<EvalGraderResultEntity>()
                            .eq(EvalGraderResultEntity::getTrialId, trialId))
                    .getFirst();
            assertThat(row.getGraderName()).isEqualTo("must_hello");
            assertThat(row.getPassed()).isTrue();
        });
    }

    @Test
    void budgetGuardCancelsPendingTrialsAndMarksRunExceeded() throws Exception {
        EvalStage5PostgresSupport.withIsolatedSchema("eval_budget", ctx -> {
            String userId = "eval_admin_" + Ids.newId("u");
            ctx.seedUser(userId);
            Instant now = Instant.now();
            String datasetId = seedDataset(ctx, userId, now);
            String versionId = seedVersion(ctx, datasetId, userId, now);
            String caseId = seedVersionCase(ctx, versionId, "case_budget", 0);

            BudgetConfig costBudget = new BudgetConfig(
                    null, new BigDecimal("0.01"), null, new BigDecimal("1.0"),
                    new BigDecimal("1.0"), null, null, null);
            String costRunId = seedRunWithBudget(
                    ctx, datasetId, versionId, userId, EvalRunStatus.RUNNING, now, 2, costBudget);
            seedCompletedTrial(
                    ctx, costRunId, caseId, "draft_budget_done", 1, true, "1.0000",
                    1000, 500, "0.05", 100L, now);
            String pendingTrialId = insertTrial(
                    ctx, costRunId, caseId, "draft_budget_pending", 2, EvalTrialStatus.PENDING, now);

            BudgetConfig tokenBudget = new BudgetConfig(
                    100L, null, null, null, null, null, null, null);
            String tokenRunId = seedRunWithBudget(
                    ctx, datasetId, versionId, userId, EvalRunStatus.RUNNING, now, 2, tokenBudget);
            seedCompletedTrial(
                    ctx, tokenRunId, caseId, "draft_token_done", 1, true, "1.0000",
                    1000, 500, "0.000100", 100L, now);
            String tokenPendingId = insertTrial(
                    ctx, tokenRunId, caseId, "draft_token_pending", 2, EvalTrialStatus.PENDING, now);

            Clock clock = Clock.systemUTC();
            EvalRunComparisonService comparison = new EvalRunComparisonService(
                    ctx.mapper(EvalTrialMapper.class), ctx.mapper(EvalVersionCaseMapper.class));
            EvalRunService runService = new EvalRunService(
                    null,
                    ctx.mapper(EvalVersionCaseMapper.class),
                    ctx.mapper(EvalRunMapper.class),
                    ctx.mapper(EvalTrialMapper.class),
                    ctx.mapper(EvalGraderResultMapper.class),
                    ctx.mapper(ConversationMessageViewMapper.class),
                    ctx.mapper(ToolCallAuditMapper.class),
                    clock,
                    null,
                    null,
                    comparison);

            runService.refreshRunSummary(costRunId);
            EvalRunEntity costRun = ctx.mapper(EvalRunMapper.class).selectById(costRunId);
            assertThat(costRun.getStatus()).isEqualTo(EvalRunStatus.BUDGET_EXCEEDED);
            assertThat(costRun.getFinishedAt()).isNotNull();
            assertThat(ctx.mapper(EvalTrialMapper.class).selectById(pendingTrialId).getStatus())
                    .isEqualTo(EvalTrialStatus.CANCELLED);

            runService.refreshRunSummary(tokenRunId);
            EvalRunEntity tokenRun = ctx.mapper(EvalRunMapper.class).selectById(tokenRunId);
            assertThat(tokenRun.getStatus()).isEqualTo(EvalRunStatus.BUDGET_EXCEEDED);
            assertThat(ctx.mapper(EvalTrialMapper.class).selectById(tokenPendingId).getStatus())
                    .isEqualTo(EvalTrialStatus.CANCELLED);
        });
    }

    @Test
    void leaseCasRejectsStaleWorkerAfterExpiry() throws Exception {
        EvalStage5PostgresSupport.withIsolatedSchema("eval_heartbeat", ctx -> {
            String userId = "eval_admin_" + Ids.newId("u");
            ctx.seedUser(userId);
            Instant now = Instant.now();
            String datasetId = seedDataset(ctx, userId, now);
            String versionId = seedVersion(ctx, datasetId, userId, now);
            String caseId = seedVersionCase(ctx, versionId, "case_hb", 0);
            String runId = seedRun(
                    ctx, datasetId, versionId, userId, EvalRunStatus.RUNNING, now, 1);
            String trialId = seedCompletedTrial(
                    ctx, runId, caseId, "draft_hb", 1, false, "0.0000", 0, 0,
                    "0.000000", 10L, now);
            ctx.jdbc().update(
                    "UPDATE eval_trials SET status = 'pending', finished_at = NULL,"
                            + " worker_id = NULL, lease_expires_at = NULL WHERE id = ?",
                    trialId);

            EvalTrialMapper trialMapper = ctx.mapper(EvalTrialMapper.class);
            EvalTrialEntity claimed = trialMapper.claimNextPendingTrial(
                    "evalworker_a", now, now.plusSeconds(1));
            assertThat(claimed).isNotNull();
            assertThat(claimed.getId()).isEqualTo(trialId);
            Instant initialExpiry = claimed.getLeaseExpiresAt();

            String renewedId = trialMapper.renewLease(
                    trialId, "evalworker_a", now.plusSeconds(30));
            assertThat(renewedId).isEqualTo(trialId);
            assertThat(trialMapper.selectById(trialId).getLeaseExpiresAt())
                    .isAfter(initialExpiry);

            // 模拟租约已被过期回收，CAS 更新应拒绝覆盖终态，且后续 renewLease 返回 null
            List<String> expired = trialMapper.failExpiredLeaseTrials(
                    "eval_trial_lease_expired", now.plusSeconds(60));
            assertThat(expired).containsExactly(runId);
            EvalTrialEntity failed = trialMapper.selectById(trialId);
            assertThat(failed.getStatus()).isEqualTo(EvalTrialStatus.FAILED);
            assertThat(failed.getWorkerId()).isNull();
            assertThat(failed.getLeaseExpiresAt()).isNull();

            assertThat(trialMapper.renewLease(trialId, "evalworker_a", now.plusSeconds(90)))
                    .isNull();
            EvalTrialEntity staleUpdate = new EvalTrialEntity();
            staleUpdate.setId(trialId);
            staleUpdate.setStatus(EvalTrialStatus.COMPLETED);
            int updated = trialMapper.updateTrialIfLeaseHeld(
                    staleUpdate, EvalTrialStatus.RUNNING, "evalworker_a");
            assertThat(updated).isZero();
            assertThat(trialMapper.selectById(trialId).getStatus())
                    .isEqualTo(EvalTrialStatus.FAILED);
        });
    }

    @Test
    void leaseHeldUpdateClearsLeaseFieldsForClaimedTrial() throws Exception {
        EvalStage5PostgresSupport.withIsolatedSchema("eval_lease_persist", ctx -> {
            String userId = "eval_admin_" + Ids.newId("u");
            ctx.seedUser(userId);
            Instant now = Instant.now();
            String datasetId = seedDataset(ctx, userId, now);
            String versionId = seedVersion(ctx, datasetId, userId, now);
            String caseId = seedVersionCase(ctx, versionId, "case_lease_persist", 0);
            String runId = seedRun(
                    ctx, datasetId, versionId, userId, EvalRunStatus.RUNNING, now, 1);
            String trialId = seedCompletedTrial(
                    ctx, runId, caseId, "draft_lease_persist", 1, false, "0.0000", 0, 0,
                    "0.000000", 10L, now);
            ctx.jdbc().update(
                    "UPDATE eval_trials SET status = 'pending', finished_at = NULL,"
                            + " worker_id = NULL, lease_expires_at = NULL WHERE id = ?",
                    trialId);

            EvalTrialMapper trialMapper = ctx.mapper(EvalTrialMapper.class);
            EvalTrialEntity claimed = trialMapper.claimNextPendingTrial(
                    "evalworker_owner", now, now.plusSeconds(60));
            assertThat(claimed).isNotNull();
            claimed.setStatus(EvalTrialStatus.COMPLETED);
            claimed.setAutoPassed(true);
            claimed.setFinalPassed(true);
            claimed.setFinishedAt(now);

            int updated = trialMapper.updateTrialIfLeaseHeld(
                    claimed, EvalTrialStatus.RUNNING, "evalworker_owner");
            assertThat(updated).isEqualTo(1);
            EvalTrialEntity reloaded = trialMapper.selectById(trialId);
            assertThat(reloaded.getStatus()).isEqualTo(EvalTrialStatus.COMPLETED);
            assertThat(reloaded.getAutoPassed()).isTrue();
            assertThat(reloaded.getFinalPassed()).isTrue();
            assertThat(reloaded.getWorkerId()).isNull();
            assertThat(reloaded.getLeaseExpiresAt()).isNull();
            assertThat(reloaded.getClaimedAt()).isNotNull();
        });
    }

    @Test
    void gradingTimeoutDoesNotPersistPartialGraderResults() throws Exception {
        EvalStage5PostgresSupport.withIsolatedSchema("eval_grade_atomic", ctx -> {
            String userId = "eval_admin_" + Ids.newId("u");
            ctx.seedUser(userId);
            Instant now = Instant.now();
            String datasetId = seedDataset(ctx, userId, now);
            String versionId = seedVersion(ctx, datasetId, userId, now);
            String caseId = seedVersionCase(ctx, versionId, "case_grade_atomic", 0);
            String runId = seedRun(
                    ctx, datasetId, versionId, userId, EvalRunStatus.RUNNING, now, 1);
            String trialId = seedCompletedTrial(
                    ctx, runId, caseId, "draft_ga", 1, false, "0.0000", 0, 0,
                    "0.000000", 10L, now);

            java.util.concurrent.atomic.AtomicInteger ticks =
                    new java.util.concurrent.atomic.AtomicInteger();
            Clock advancingClock = new Clock() {
                @Override
                public java.time.ZoneId getZone() {
                    return java.time.ZoneOffset.UTC;
                }

                @Override
                public Clock withZone(java.time.ZoneId zone) {
                    return this;
                }

                @Override
                public Instant instant() {
                    return ticks.getAndIncrement() < 2 ? now : now.plusSeconds(120);
                }
            };

            EvalGraderEngine engine = new EvalGraderEngine(
                    new RuleGraderEvaluator(),
                    new LlmJudgeGrader(null, null),
                    ctx.mapper(EvalGraderResultMapper.class),
                    advancingClock);
            EvalCasePayload twoGraders = new EvalCasePayload(
                    null, "two", "two graders", null, null, EvalCaseKind.CONVERSATION,
                    null, ContextSetup.EMPTY, List.of(EvalTurn.user("hi")), List.of(),
                    ApprovalPolicy.EMPTY,
                    List.of(
                            GraderSpec.rule(
                                    "g1",
                                    EvalGraderRule.CONTAINS_KEYWORDS,
                                    Map.of("keywords", List.of("ok"))),
                            GraderSpec.rule(
                                    "g2",
                                    EvalGraderRule.CONTAINS_KEYWORDS,
                                    Map.of("keywords", List.of("ok")))));
            var outcome = engine.evaluateAndPersist(new TrialEvidence(
                    trialId, List.of("hi"), "ok reply", List.of(), 10L, 1, 1,
                    twoGraders, null, now.plusSeconds(30)));
            assertThat(outcome.timedOut()).isTrue();
            Integer persistedCount = ctx.jdbc().queryForObject(
                    "SELECT COUNT(*) FROM eval_grader_results WHERE trial_id = ?",
                    Integer.class, trialId);
            assertThat(persistedCount).isZero();
        });
    }

    private static AuthContext superAdminActor(String userId, Instant now) {
        return new AuthContext(
                new AuthUser(
                        userId,
                        userId,
                        userId + "@test.local",
                        UserStatus.ACTIVE,
                        UserRole.SUPER_ADMIN,
                        AuthProvider.LOCAL,
                        null,
                        null,
                        now,
                        now),
                "sess_" + userId);
    }

    private static MockHttpServletRequest authedRequest(AuthContext actor) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, actor);
        return request;
    }

    private static String seedDataset(
            EvalStage5PostgresSupport.Context ctx, String userId, Instant now) {
        String id = Ids.newId("eds");
        EvalDatasetEntity dataset = new EvalDatasetEntity();
        dataset.setId(id);
        dataset.setSlug("ds_" + id.toLowerCase(Locale.ROOT));
        dataset.setName("Completion Dataset");
        dataset.setDescription("completion integration test");
        dataset.setLatestVersionNo(1);
        dataset.setDraftDirty(false);
        dataset.setTags(List.of());
        dataset.setCreatedBy(userId);
        dataset.setCreatedAt(now);
        dataset.setUpdatedAt(now);
        ctx.mapper(EvalDatasetMapper.class).insert(dataset);
        return id;
    }

    private static String seedVersion(
            EvalStage5PostgresSupport.Context ctx, String datasetId, String userId, Instant now) {
        String id = Ids.newId("edv");
        EvalDatasetVersionEntity version = new EvalDatasetVersionEntity();
        version.setId(id);
        version.setDatasetId(datasetId);
        version.setVersionNo(1);
        version.setSnapshotSha256("sha_" + id);
        version.setCaseCount(2);
        version.setChangelog("completion test");
        version.setCreatedBy(userId);
        version.setCreatedAt(now);
        ctx.mapper(EvalDatasetVersionMapper.class).insert(version);
        return id;
    }

    private static String seedVersionCase(
            EvalStage5PostgresSupport.Context ctx, String versionId, String caseKey, int sortOrder) {
        String id = Ids.newId("evc");
        EvalVersionCaseEntity versionCase = new EvalVersionCaseEntity();
        versionCase.setId(id);
        versionCase.setDatasetVersionId(versionId);
        versionCase.setDraftCaseId(Ids.newId("ecd"));
        versionCase.setCaseKey(caseKey);
        versionCase.setTitle(caseKey);
        versionCase.setCategory("test");
        versionCase.setSeverity(EvalCaseSeverity.NORMAL);
        versionCase.setSortOrder(sortOrder);
        versionCase.setCaseKind(EvalCaseKind.CONVERSATION);
        versionCase.setPayload(EvalCasePayload.EMPTY);
        ctx.mapper(EvalVersionCaseMapper.class).insert(versionCase);
        return id;
    }

    private static String seedRun(
            EvalStage5PostgresSupport.Context ctx,
            String datasetId,
            String versionId,
            String userId,
            EvalRunStatus status,
            Instant now,
            int totalTrials) {
        return seedRunWithBudget(
                ctx, datasetId, versionId, userId, status, now, totalTrials, BudgetConfig.EMPTY);
    }

    private static String seedRunWithBudget(
            EvalStage5PostgresSupport.Context ctx,
            String datasetId,
            String versionId,
            String userId,
            EvalRunStatus status,
            Instant now,
            int totalTrials,
            BudgetConfig budget) {
        String id = Ids.newId("erun");
        EvalRunEntity run = new EvalRunEntity();
        run.setId(id);
        run.setName("run_" + id);
        run.setDatasetId(datasetId);
        run.setDatasetVersionId(versionId);
        run.setBaseline(false);
        run.setExecutionOverrides(ExecutionOverrides.EMPTY);
        run.setJudgeConfig(JudgeConfig.EMPTY);
        run.setTrialsPerCase(1);
        run.setBudgetConfig(budget != null ? budget : BudgetConfig.EMPTY);
        run.setStatus(status);
        run.setSummaryMetrics(RunSummaryMetrics.initial(totalTrials));
        run.setTriggerSource(EvalTriggerSource.WEB);
        run.setTriggeredBy(userId);
        run.setStartedAt(now);
        run.setFinishedAt(status == EvalRunStatus.COMPLETED || status == EvalRunStatus.FAILED
                ? now
                : null);
        run.setCreatedAt(now);
        run.setUpdatedAt(now);
        ctx.mapper(EvalRunMapper.class).insert(run);
        return id;
    }

    private static String seedCompletedTrial(
            EvalStage5PostgresSupport.Context ctx,
            String runId,
            String versionCaseId,
            String draftCaseId,
            int trialIndex,
            boolean passed,
            String autoScore,
            int inputTokens,
            int outputTokens,
            String totalCostUsd,
            long latencyMs,
            Instant now) {
        String id = Ids.newId("etrial");
        EvalTrialEntity trial = new EvalTrialEntity();
        trial.setId(id);
        trial.setEvalRunId(runId);
        trial.setDraftCaseId(draftCaseId);
        trial.setVersionCaseId(versionCaseId);
        trial.setTrialIndex(trialIndex);
        trial.setRunIds(List.of());
        trial.setStatus(EvalTrialStatus.COMPLETED);
        trial.setLatencyMs(latencyMs);
        trial.setInputTokens(inputTokens);
        trial.setOutputTokens(outputTokens);
        trial.setTotalCostUsd(new BigDecimal(totalCostUsd));
        trial.setTrajectorySummary(TrajectorySummary.EMPTY);
        trial.setAutoScore(new BigDecimal(autoScore));
        trial.setAutoPassed(passed);
        trial.setFinalPassed(passed);
        trial.setCreatedAt(now);
        trial.setFinishedAt(now);
        ctx.mapper(EvalTrialMapper.class).insert(trial);
        return id;
    }

    private static String insertTrial(
            EvalStage5PostgresSupport.Context ctx,
            String runId,
            String versionCaseId,
            String draftCaseId,
            int trialIndex,
            EvalTrialStatus status,
            Instant now) {
        String id = Ids.newId("etrial");
        EvalTrialEntity trial = new EvalTrialEntity();
        trial.setId(id);
        trial.setEvalRunId(runId);
        trial.setDraftCaseId(draftCaseId);
        trial.setVersionCaseId(versionCaseId);
        trial.setTrialIndex(trialIndex);
        trial.setRunIds(List.of());
        trial.setStatus(status);
        trial.setInputTokens(0);
        trial.setOutputTokens(0);
        trial.setTotalCostUsd(BigDecimal.ZERO);
        trial.setTrajectorySummary(TrajectorySummary.EMPTY);
        trial.setCreatedAt(now);
        ctx.mapper(EvalTrialMapper.class).insert(trial);
        return id;
    }

    private static String seedGraphVersion(
            EvalStage5PostgresSupport.Context ctx, String userId, Instant now) {
        String defId = Ids.newId("gd");
        GraphDefinitionEntity def = new GraphDefinitionEntity();
        def.setId(defId);
        def.setSlug("completion-" + defId.toLowerCase(Locale.ROOT));
        def.setName("Completion Test Graph");
        def.setKind(GraphKind.CODE);
        def.setCreatedAt(now);
        def.setUpdatedAt(now);
        ctx.mapper(GraphDefinitionMapper.class).insert(def);

        String versionId = Ids.newId("gv");
        GraphVersionEntity version = new GraphVersionEntity();
        version.setId(versionId);
        version.setGraphId(defId);
        version.setVersionNo(1);
        version.setSpec(new GraphSpec(1, null, null, null, null, null, null, null, null, null));
        version.setIrSha256("sha_" + versionId);
        version.setStatus(GraphVersionStatus.PUBLISHED);
        version.setCreatedBy(userId);
        version.setPublishedAt(now);
        version.setCreatedAt(now);
        ctx.mapper(GraphVersionMapper.class).insert(version);
        return versionId;
    }

    private static void seedThreadAndBranch(
            EvalStage5PostgresSupport.Context ctx,
            String threadId,
            String branchId,
            String sessionId,
            String userId,
            String graphVersionId,
            Instant now) {
        ThreadEntity thread = new ThreadEntity();
        thread.setId(threadId);
        thread.setSessionId(sessionId);
        thread.setOwnerId(userId);
        thread.setDefaultGraphVersionId(graphVersionId);
        thread.setActiveBranchId(null);
        thread.setCreatedAt(now);
        thread.setUpdatedAt(now);
        ctx.mapper(ThreadMapper.class).insert(thread);

        ThreadBranchEntity branch = new ThreadBranchEntity();
        branch.setId(branchId);
        branch.setThreadId(threadId);
        branch.setName("main");
        branch.setForkCheckpointId("ck_seed");
        branch.setHeadCheckpointId("ck_seed");
        branch.setStatus(ThreadBranchStatus.ACTIVE);
        branch.setCreatedAt(now);
        branch.setUpdatedAt(now);
        ctx.mapper(ThreadBranchMapper.class).insert(branch);

        thread.setActiveBranchId(branchId);
        ctx.mapper(ThreadMapper.class).updateById(thread);
    }

    private static void insertMessage(
            EvalStage5PostgresSupport.Context ctx,
            String id,
            String threadId,
            String branchId,
            String runId,
            String sessionId,
            long sequence,
            String role,
            String partsJson,
            Instant now) {
        ctx.jdbc().update(
                "INSERT INTO conversation_messages_view (id, thread_id, branch_id, run_id,"
                        + " checkpoint_id, sequence, role, status, parts, metadata, session_id,"
                        + " created_at, completed_at) VALUES (?, ?, ?, ?, 'ck_import', ?, ?,"
                        + " 'COMPLETED', ?::jsonb, '{}'::jsonb, ?, ?, ?)",
                id, threadId, branchId, runId, sequence, role, partsJson, sessionId,
                Timestamp.from(now), Timestamp.from(now));
    }

    private static long countGraderRows(
            EvalStage5PostgresSupport.Context ctx, String trialId) {
        Long count = ctx.jdbc().queryForObject(
                "SELECT COUNT(*) FROM eval_grader_results WHERE trial_id = ?", Long.class, trialId);
        return count == null ? 0L : count;
    }

    private static void awaitTrue(BooleanSupplier condition, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(50L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while awaiting eval state", ex);
            }
        }
        throw new AssertionError("condition not met within " + timeoutMs + " ms");
    }
}
