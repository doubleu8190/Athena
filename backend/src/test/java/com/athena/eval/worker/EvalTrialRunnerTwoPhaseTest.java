package com.athena.eval.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.eval.EvalIntegrationTestSupport;
import com.athena.eval.EvalIntegrationTestSupport.EvalContext;
import com.athena.eval.entity.EvalDatasetEntity;
import com.athena.eval.entity.EvalDatasetVersionEntity;
import com.athena.eval.entity.EvalGraderResultEntity;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.enums.EvalCaseSeverity;
import com.athena.eval.enums.EvalGraderType;
import com.athena.eval.enums.EvalRunStatus;
import com.athena.eval.enums.EvalTrialStatus;
import com.athena.eval.enums.EvalTriggerSource;
import com.athena.eval.grader.TrialEvidence;
import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.athena.eval.model.EvalCaseModels.ContextSetup;
import com.athena.eval.model.EvalCaseModels.EvalCasePayload;
import com.athena.eval.model.EvalCaseModels.EvalTurn;
import com.athena.eval.model.EvalCaseModels.GraderSpec;
import com.athena.eval.model.EvalCaseModels.InitialMemory;
import com.athena.eval.model.EvalRunModels.BudgetConfig;
import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.athena.eval.model.EvalRunModels.JudgeConfig;
import com.athena.eval.model.EvalRunModels.RunSummaryMetrics;
import com.athena.llm.model.LlmModels.ModelProfileResponse;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.enums.ConversationMessageRole;
import com.athena.message.enums.ConversationMessageStatus;
import com.athena.message.model.MessagePart;
import com.athena.preference.entity.UserMemoryEntity;
import com.athena.preference.enums.MemoryScope;
import com.athena.run.entity.RunEntity;
import com.athena.run.enums.RunStatus;
import com.athena.run.model.RunSnapshotModels.RunUsage;
import com.athena.run.service.RunEventPublisher;
import com.athena.security.model.AuthContext;
import com.athena.session.entity.SessionEntity;
import com.athena.session.enums.SessionOrigin;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class EvalTrialRunnerTwoPhaseTest {

    private static final Instant NOW = EvalIntegrationTestSupport.DEFAULT_NOW;

    @Test
    void phaseOneSuccessTransitionsToAwaitingGradingWithoutInvokingGrader() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_phase1",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(ctx.jdbc(), "usr_p1", NOW);
                    EvalIntegrationTestSupport.ensureSystemPrompts(ctx.jdbc(), NOW);
                    ModelProfileResponse profile =
                            EvalIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "P1 Model");

                    EvalCasePayload payload =
                            new EvalCasePayload(
                                    null,
                                    "case_p1",
                                    "Phase 1 Case",
                                    "cat",
                                    EvalCaseSeverity.NORMAL,
                                    new ContextSetup(
                                            null,
                                            List.of(),
                                            List.of(),
                                            List.of(),
                                            List.of(
                                                    new InitialMemory(
                                                            "临时评测记忆",
                                                            MemoryScope.PERSONAL,
                                                            "fact",
                                                            false))),
                                    List.of(EvalTurn.user("hello")),
                                    List.of(),
                                    ApprovalPolicy.EMPTY,
                                    List.of(
                                            new GraderSpec(
                                                    EvalGraderType.LLM_JUDGE,
                                                    "judge_1",
                                                    1.0,
                                                    null,
                                                    null,
                                                    profile.id(),
                                                    "rubric",
                                                    null,
                                                    0.7)));
                    EvalTrialEntity trial =
                            seedTrial(
                                    ctx,
                                    admin.user().id(),
                                    "p1",
                                    payload,
                                    new JudgeConfig(profile.id()),
                                    BudgetConfig.EMPTY,
                                    EvalTrialStatus.RUNNING);

                    EvalTrialRunner runner =
                            EvalWorkerTestHelper.newTrialRunner(
                                    ctx,
                                    (claimed, stream, options) -> {
                                        RunEntity update = ctx.runMapper().selectById(claimed.getId());
                                        update.setStatus(RunStatus.COMPLETED);
                                        update.setUsage(RunUsage.of(120, 45, true));
                                        update.setFinishedAt(NOW);
                                        update.setUpdatedAt(NOW);
                                        ctx.runMapper().updateById(update);
                                    },
                                    null,
                                    ctx.clock());

                    runner.executeTrialPhase(trial);

                    EvalTrialEntity reloaded = ctx.evalTrialMapper().selectById(trial.getId());
                    assertEquals(EvalTrialStatus.AWAITING_GRADING, reloaded.getStatus());
                    assertNull(reloaded.getFinishedAt());
                    assertEquals(120, reloaded.getInputTokens());
                    assertEquals(45, reloaded.getOutputTokens());
                    assertFalse(RunEventPublisher.isRealtimeSuppressed());
                    assertEquals(0, ctx.openAiServer().requestCount());
                    long remainingEvalMemories =
                            ctx.userMemoryMapper()
                                    .selectCount(
                                            new LambdaQueryWrapper<UserMemoryEntity>()
                                                    .eq(
                                                            UserMemoryEntity::getEvalTrialId,
                                                            trial.getId()));
                    assertEquals(0L, remainingEvalMemories);
                });
    }

    @Test
    void phaseOneMarksTimeoutWhenToolCallQueryCrossesDeadline() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_phase1_dl",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(ctx.jdbc(), "usr_p1dl", NOW);
                    EvalCasePayload payload =
                            new EvalCasePayload(
                                    null,
                                    "case_p1dl",
                                    "Phase 1 Deadline Case",
                                    "cat",
                                    EvalCaseSeverity.NORMAL,
                                    ContextSetup.EMPTY,
                                    List.of(EvalTurn.user("hello")),
                                    List.of(),
                                    ApprovalPolicy.EMPTY,
                                    List.of());
                    EvalTrialEntity trial =
                            seedTrial(
                                    ctx,
                                    admin.user().id(),
                                    "p1dl",
                                    payload,
                                    JudgeConfig.EMPTY,
                                    BudgetConfig.EMPTY,
                                    EvalTrialStatus.RUNNING);
                    SessionEntity session = new SessionEntity();
                    session.setId("sess_p1dl");
                    session.setOwnerId(admin.user().id());
                    session.setTitle("[Eval] p1dl");
                    session.setLastMessageSequence(0L);
                    session.setOrigin(SessionOrigin.EVAL);
                    session.setEvalTrialId(trial.getId());
                    session.setCreatedAt(NOW);
                    session.setUpdatedAt(NOW);
                    ctx.sessionMapper().insert(session);
                    trial.setSessionId(session.getId());
                    ctx.evalTrialMapper().updateById(trial);

                    CountDownLatch lockAcquired = new CountDownLatch(1);
                    Thread locker =
                            new Thread(
                                    () ->
                                            ctx.transactionTemplate()
                                                    .executeWithoutResult(
                                                            status -> {
                                                                ctx.jdbc()
                                                                        .execute(
                                                                                "LOCK TABLE"
                                                                                        + " run_tool_calls"
                                                                                        + " IN ACCESS"
                                                                                        + " EXCLUSIVE"
                                                                                        + " MODE");
                                                                lockAcquired.countDown();
                                                                try {
                                                                    Thread.sleep(350L);
                                                                } catch (InterruptedException ie) {
                                                                    Thread.currentThread()
                                                                            .interrupt();
                                                                }
                                                            }));
                    locker.start();
                    assertTrue(lockAcquired.await(5, TimeUnit.SECONDS));
                    try {
                        Instant deadline = Instant.now().plusMillis(120L);
                        EvalTrialContextSupport.finalizeExecutionPhase(
                                ctx.evalTrialMapper(),
                                ctx.toolCallMapper(),
                                trial,
                                session.getId(),
                                BudgetConfig.EMPTY,
                                List.of(),
                                10,
                                5,
                                List.of(),
                                null,
                                deadline,
                                Clock.systemUTC(),
                                System.nanoTime());
                    } finally {
                        locker.join(5000L);
                    }

                    EvalTrialEntity reloaded = ctx.evalTrialMapper().selectById(trial.getId());
                    assertEquals(EvalTrialStatus.TIMEOUT, reloaded.getStatus());
                    assertEquals("eval_trial_timeout", reloaded.getErrorMessage());
                    assertEquals(0, BigDecimal.ZERO.compareTo(reloaded.getAutoScore()));
                    assertFalse(Boolean.TRUE.equals(reloaded.getFinalPassed()));
                    assertNotNull(reloaded.getFinishedAt());
                });
    }

    @Test
    void phaseTwoUsesIndependentGradingTimeoutAndRecordsGradingLatency() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_phase2_ok",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(ctx.jdbc(), "usr_p2", NOW);
                    ModelProfileResponse profile =
                            EvalIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "P2 Judge");
                    ctx.openAiServer()
                            .enqueueJson(
                                    "{\"score\":1.0,\"passed\":true,\"reasoning\":\"ok\"}",
                                    30,
                                    10,
                                    40);

                    EvalCasePayload payload =
                            new EvalCasePayload(
                                    null,
                                    "case_p2",
                                    "Phase 2 Case",
                                    "cat",
                                    EvalCaseSeverity.NORMAL,
                                    ContextSetup.EMPTY,
                                    List.of(EvalTurn.user("hello")),
                                    List.of(),
                                    ApprovalPolicy.EMPTY,
                                    List.of(
                                            new GraderSpec(
                                                    EvalGraderType.LLM_JUDGE,
                                                    "judge_ok",
                                                    1.0,
                                                    null,
                                                    null,
                                                    profile.id(),
                                                    "检查质量",
                                                    null,
                                                    0.7)));
                    EvalTrialEntity trial =
                            seedAwaitingGradingTrial(
                                    ctx,
                                    admin.user().id(),
                                    "p2",
                                    payload,
                                    new JudgeConfig(profile.id()),
                                    new BudgetConfig(null, null, 60, null, null, null, null, 120));

                    EvalTrialRunner runner =
                            EvalWorkerTestHelper.newTrialRunner(
                                    ctx, (c, s, o) -> {}, null, ctx.clock());

                    runner.gradeTrialPhase(trial);

                    EvalTrialEntity reloaded = ctx.evalTrialMapper().selectById(trial.getId());
                    assertEquals(EvalTrialStatus.COMPLETED, reloaded.getStatus());
                    assertEquals(250L, reloaded.getLatencyMs());
                    assertNotNull(reloaded.getGradingLatencyMs());
                    assertTrue(reloaded.getGradingLatencyMs() >= 0L);
                    assertEquals(130, reloaded.getInputTokens());
                    assertEquals(60, reloaded.getOutputTokens());
                    assertTrue(Boolean.TRUE.equals(reloaded.getFinalPassed()));
                    assertNotNull(reloaded.getFinishedAt());
                });
    }

    @Test
    void phaseTwoTimeoutMarksTimeoutWithEvalGradingTimeoutCode() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_phase2_timeout",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(ctx.jdbc(), "usr_p2t", NOW);
                    ModelProfileResponse profile =
                            EvalIntegrationTestSupport.seedDefaultModelProfile(
                                    ctx, admin, "P2 Timeout Judge");
                    ctx.openAiServer()
                            .enqueueJson(
                                    "{\"score\":1.0,\"passed\":true,\"reasoning\":\"late\"}",
                                    5,
                                    5,
                                    10);

                    EvalCasePayload payload =
                            new EvalCasePayload(
                                    null,
                                    "case_p2t",
                                    "Phase 2 Timeout Case",
                                    "cat",
                                    EvalCaseSeverity.NORMAL,
                                    ContextSetup.EMPTY,
                                    List.of(EvalTurn.user("hello")),
                                    List.of(),
                                    ApprovalPolicy.EMPTY,
                                    List.of(
                                            new GraderSpec(
                                                    EvalGraderType.LLM_JUDGE,
                                                    "judge_timeout",
                                                    1.0,
                                                    null,
                                                    null,
                                                    profile.id(),
                                                    "检查质量",
                                                    null,
                                                    0.7)));
                    EvalTrialEntity trial =
                            seedAwaitingGradingTrial(
                                    ctx,
                                    admin.user().id(),
                                    "p2t",
                                    payload,
                                    new JudgeConfig(profile.id()),
                                    new BudgetConfig(null, null, 60, null, null, null, null, 60));

                    Clock advancingClock = new SteppingClock(NOW, NOW.plusSeconds(200));
                    EvalTrialRunner runner =
                            EvalWorkerTestHelper.newTrialRunner(
                                    ctx, (c, s, o) -> {}, null, advancingClock);

                    runner.gradeTrialPhase(trial);

                    EvalTrialEntity reloaded = ctx.evalTrialMapper().selectById(trial.getId());
                    assertEquals(EvalTrialStatus.TIMEOUT, reloaded.getStatus());
                    assertEquals("eval_grading_timeout", reloaded.getErrorMessage());
                    assertEquals(0, BigDecimal.ZERO.compareTo(reloaded.getAutoScore()));
                    assertFalse(Boolean.TRUE.equals(reloaded.getFinalPassed()));
                    assertEquals(250L, reloaded.getLatencyMs());
                });
    }

    @Test
    void llmJudgeGraderAllowsTimeoutAbove60SecondsAndThrowsGradingTimeoutWhenExpired()
            throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_judge_timeout",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(ctx.jdbc(), "usr_jt", NOW);
                    ModelProfileResponse profile =
                            EvalIntegrationTestSupport.seedDefaultModelProfile(
                                    ctx, admin, "Long Timeout Judge");
                    ctx.openAiServer()
                            .enqueueJson(
                                    "{\"score\":0.9,\"passed\":true,\"reasoning\":\"good\"}",
                                    12,
                                    8,
                                    20);

                    GraderSpec spec =
                            new GraderSpec(
                                    EvalGraderType.LLM_JUDGE,
                                    "judge_long",
                                    1.0,
                                    null,
                                    null,
                                    profile.id(),
                                    "检查完整性",
                                    null,
                                    0.7);
                    TrialEvidence validEvidence =
                            new TrialEvidence(
                                    "et_valid",
                                    List.of("hi"),
                                    "detailed answer",
                                    List.of(),
                                    100L,
                                    10,
                                    5,
                                    EvalCasePayload.EMPTY,
                                    new JudgeConfig(profile.id()),
                                    NOW.plusSeconds(110));

                    EvalGraderResultEntity validResult =
                            ctx.llmJudgeGrader()
                                    .evaluate("et_valid", "judge_long", spec, validEvidence, NOW);
                    assertEquals(new BigDecimal("0.9000"), validResult.getScore());
                    assertTrue(Boolean.TRUE.equals(validResult.getPassed()));
                    assertFalse(validResult.getEvidence().hasGraderError());

                    TrialEvidence expiredEvidence =
                            new TrialEvidence(
                                    "et_expired",
                                    List.of("hi"),
                                    "detailed answer",
                                    List.of(),
                                    100L,
                                    10,
                                    5,
                                    EvalCasePayload.EMPTY,
                                    new JudgeConfig(profile.id()),
                                    NOW.minusSeconds(1));

                    EvalGraderResultEntity expiredResult =
                            ctx.llmJudgeGrader()
                                    .evaluate("et_expired", "judge_long", spec, expiredEvidence, NOW);
                    assertTrue(expiredResult.getEvidence().hasGraderError());
                    assertFalse(Boolean.TRUE.equals(expiredResult.getPassed()));
                    assertTrue(expiredResult.getReasoning().contains("eval_grading_timeout"));
                });
    }

    private static EvalTrialEntity seedTrial(
            EvalContext ctx,
            String userId,
            String suffix,
            EvalCasePayload payload,
            JudgeConfig judgeConfig,
            BudgetConfig budgetConfig,
            EvalTrialStatus status) {
        EvalDatasetEntity ds = new EvalDatasetEntity();
        ds.setId("eds_" + suffix);
        ds.setSlug("slug_" + suffix);
        ds.setName("TwoPhase DS " + suffix);
        ds.setLatestVersionNo(1);
        ds.setDraftDirty(false);
        ds.setTags(List.of());
        ds.setCreatedBy(userId);
        ds.setCreatedAt(NOW);
        ds.setUpdatedAt(NOW);
        ctx.datasetMapper().insert(ds);

        EvalDatasetVersionEntity ver = new EvalDatasetVersionEntity();
        ver.setId("edv_" + suffix);
        ver.setDatasetId(ds.getId());
        ver.setVersionNo(1);
        ver.setSnapshotSha256("sha_" + suffix);
        ver.setCaseCount(1);
        ver.setCreatedBy(userId);
        ver.setCreatedAt(NOW);
        ctx.versionMapper().insert(ver);

        EvalVersionCaseEntity vc = new EvalVersionCaseEntity();
        vc.setId("evc_" + suffix);
        vc.setDatasetVersionId(ver.getId());
        vc.setDraftCaseId("dc_" + suffix);
        vc.setCaseKey(payload.caseKey());
        vc.setTitle(payload.title());
        vc.setCategory("cat");
        vc.setSeverity(EvalCaseSeverity.NORMAL);
        vc.setSortOrder(0);
        vc.setPayload(payload);
        ctx.versionCaseMapper().insert(vc);

        EvalRunEntity run = new EvalRunEntity();
        run.setId("erun_" + suffix);
        run.setName("TwoPhase Run " + suffix);
        run.setDatasetId(ds.getId());
        run.setDatasetVersionId(ver.getId());
        run.setBaseline(false);
        run.setExecutionOverrides(ExecutionOverrides.EMPTY);
        run.setJudgeConfig(judgeConfig);
        run.setTrialsPerCase(1);
        run.setBudgetConfig(budgetConfig);
        run.setStatus(EvalRunStatus.RUNNING);
        run.setSummaryMetrics(RunSummaryMetrics.initial(1));
        run.setTriggerSource(EvalTriggerSource.WEB);
        run.setTriggeredBy(userId);
        run.setCreatedAt(NOW);
        run.setUpdatedAt(NOW);
        ctx.evalRunMapper().insert(run);

        EvalTrialEntity trial = new EvalTrialEntity();
        trial.setId("etrial_" + suffix);
        trial.setEvalRunId(run.getId());
        trial.setDraftCaseId("dc_" + suffix);
        trial.setVersionCaseId(vc.getId());
        trial.setTrialIndex(1);
        trial.setStatus(status);
        trial.setRunIds(List.of());
        trial.setCreatedAt(NOW);
        ctx.evalTrialMapper().insert(trial);
        return trial;
    }

    private static EvalTrialEntity seedAwaitingGradingTrial(
            EvalContext ctx,
            String userId,
            String suffix,
            EvalCasePayload payload,
            JudgeConfig judgeConfig,
            BudgetConfig budgetConfig) {
        EvalTrialEntity trial =
                seedTrial(
                        ctx,
                        userId,
                        suffix,
                        payload,
                        judgeConfig,
                        budgetConfig,
                        EvalTrialStatus.AWAITING_GRADING);

        SessionEntity session = new SessionEntity();
        session.setId("sess_" + suffix);
        session.setOwnerId(userId);
        session.setTitle("[Eval] " + suffix);
        session.setLastMessageSequence(1L);
        session.setOrigin(SessionOrigin.EVAL);
        session.setEvalTrialId(trial.getId());
        session.setCreatedAt(NOW);
        session.setUpdatedAt(NOW);
        ctx.sessionMapper().insert(session);

        String runId = "run_" + suffix;
        String msgId = "msg_" + suffix;
        ctx.transactionTemplate()
                .executeWithoutResult(
                        status -> {
                            RunEntity run = new RunEntity();
                            run.setId(runId);
                            run.setSessionId(session.getId());
                            run.setOwnerId(userId);
                            run.setStatus(RunStatus.COMPLETED);
                            run.setTriggerMessageId(msgId);
                            run.setModelProfileId(judgeConfig.modelProfileId());
                            run.setMainPromptVersionId("sysprompt_main_initial");
                            run.setCompressionPromptVersionId("sysprompt_compression_initial");
                            run.setOrigin(SessionOrigin.EVAL);
                            run.setEvalTrialId(trial.getId());
                            run.setDepth(0);
                            run.setRootRunId(runId);
                            run.setContextCutoffSequence(0L);
                            run.setEventSequence(0L);
                            run.setExecutionEpoch(1L);
                            run.setLlmRequestCount(1L);
                            run.setQueuedAt(NOW);
                            run.setCreatedAt(NOW);
                            run.setUpdatedAt(NOW);
                            ctx.runMapper().insert(run);

                            ConversationMessageEntity msg = new ConversationMessageEntity();
                            msg.setId(msgId);
                            msg.setSessionId(session.getId());
                            msg.setRunId(runId);
                            msg.setContextTurnId("turn_" + suffix);
                            msg.setRole(ConversationMessageRole.ASSISTANT);
                            msg.setStatus(ConversationMessageStatus.COMPLETED);
                            msg.setSequence(1L);
                            msg.setParts(MessagePart.textParts("assistant reply"));
                            msg.setMetadata(Map.of());
                            msg.setCreatedAt(NOW);
                            msg.setCompletedAt(NOW);
                            ctx.messageMapper().insert(msg);
                        });

        trial.setSessionId(session.getId());
        trial.setLatencyMs(250L);
        trial.setInputTokens(100);
        trial.setOutputTokens(50);
        ctx.evalTrialMapper().updateById(trial);
        return trial;
    }

    private static final class SteppingClock extends Clock {

        private final Instant first;
        private final Instant later;
        private final AtomicInteger calls = new AtomicInteger(0);

        private SteppingClock(Instant first, Instant later) {
            this.first = first;
            this.later = later;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return calls.getAndIncrement() == 0 ? first : later;
        }
    }
}
