package com.athena.eval.worker;


import com.athena.config.TestProperties;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.config.properties.EvalProperties;
import com.athena.eval.EvalIntegrationTestSupport;
import com.athena.eval.EvalIntegrationTestSupport.EvalContext;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.enums.EvalCaseSeverity;
import com.athena.eval.enums.EvalRunStatus;
import com.athena.eval.enums.EvalTrialStatus;
import com.athena.eval.enums.EvalTriggerSource;
import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.athena.eval.model.EvalCaseModels.ContextSetup;
import com.athena.eval.model.EvalCaseModels.EvalTurn;
import com.athena.eval.model.EvalModels.CaseCreateRequest;
import com.athena.eval.model.EvalModels.DatasetCreateRequest;
import com.athena.eval.model.EvalModels.DatasetResponse;
import com.athena.eval.model.EvalModels.DatasetVersionResponse;
import com.athena.eval.model.EvalRunModels.BudgetConfig;
import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.athena.eval.model.EvalRunModels.JudgeConfig;
import com.athena.eval.model.EvalRunModels.RunSummaryMetrics;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.enums.ConversationMessageRole;
import com.athena.message.enums.ConversationMessageStatus;
import com.athena.message.model.MessagePart;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunInputRequestEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunInputRequestStatus;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.enums.ToolKind;
import com.athena.security.model.AuthContext;
import com.athena.session.entity.SessionEntity;
import com.athena.session.enums.SessionOrigin;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class EvalWorkerSchedulerTest {

    private static final Instant NOW = EvalIntegrationTestSupport.DEFAULT_NOW;

    @Test
    void releasesSemaphorePermitAfterExecutionFailureAndDispatchesNextTrial() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_sched_permit",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(ctx.jdbc(), "usr_sch_1", NOW);
                    EvalIntegrationTestSupport.ensureSystemPrompts(ctx.jdbc(), NOW);
                    EvalIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "Sched Model");
                    SeededEnv env = seedRunAndVersionCase(ctx, admin, "sched_permit_ds", 2);

                    insertTrial(ctx, "et_fail", env.runId(), env.versionCaseId(), 1, EvalTrialStatus.PENDING, null);
                    insertTrial(ctx, "et_ok", env.runId(), env.versionCaseId(), 2, EvalTrialStatus.PENDING, null);

                    AtomicInteger callCount = new AtomicInteger(0);
                    EvalTrialRunner runner =
                            EvalWorkerTestHelper.newTrialRunner(
                                    ctx,
                                    (claimed, stream, options) -> {
                                        if (callCount.incrementAndGet() == 1) {
                                            throw new IllegalStateException("simulated_exec_failure");
                                        }
                                        markRunCompleted(ctx, claimed.getId());
                                    },
                                    schedulerProps(1, 1),
                                    ctx.clock());

                    EvalWorkerScheduler scheduler =
                            new EvalWorkerScheduler(
                                    ctx.evalTrialMapper(), runner, schedulerProps(1, 1), ctx.clock());
                    scheduler.start();
                    try {
                        scheduler.pollAndDispatch();
                        awaitTrialStatus(ctx, "et_fail", EvalTrialStatus.FAILED);

                        scheduler.pollAndDispatch();
                        awaitTrialStatus(ctx, "et_ok", EvalTrialStatus.AWAITING_GRADING);
                    } finally {
                        scheduler.stop();
                    }
                    assertEquals(2, callCount.get());
                });
    }

    @Test
    void reclaimsOrphanedEvalArtifactsOnReclaimCycleWithoutBlockingOnPoll() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_sched_reclaim",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(ctx.jdbc(), "usr_sch_2", NOW);
                    String profileId =
                            EvalIntegrationTestSupport.seedDefaultModelProfile(
                                            ctx, admin, "Reclaim Model")
                                    .id();
                    String userId = admin.user().id();
                    SeededEnv env = seedRunAndVersionCase(ctx, admin, "sched_reclaim_ds", 1);

                    SessionEntity session = new SessionEntity();
                    session.setId("sess_orphan");
                    session.setOwnerId(userId);
                    session.setTitle("Orphan Eval Session");
                    session.setLastMessageSequence(1L);
                    session.setOrigin(SessionOrigin.EVAL);
                    session.setEvalTrialId("et_terminal");
                    session.setCreatedAt(NOW);
                    session.setUpdatedAt(NOW);
                    ctx.sessionMapper().insert(session);

                    insertTrial(
                            ctx,
                            "et_terminal",
                            env.runId(),
                            env.versionCaseId(),
                            1,
                            EvalTrialStatus.FAILED,
                            "sess_orphan");

                    ctx.transactionTemplate()
                            .executeWithoutResult(
                                    status -> {
                                        RunEntity orphanRun = new RunEntity();
                                        orphanRun.setId("run_orphan");
                                        orphanRun.setSessionId("sess_orphan");
                                        orphanRun.setOwnerId(userId);
                                        orphanRun.setStatus(RunStatus.RUNNING);
                                        orphanRun.setTriggerMessageId("msg_orphan_q");
                                        orphanRun.setModelProfileId(profileId);
                                        orphanRun.setMainPromptVersionId("sysprompt_main_initial");
                                        orphanRun.setCompressionPromptVersionId(
                                                "sysprompt_compression_initial");
                                        orphanRun.setOrigin(SessionOrigin.EVAL);
                                        orphanRun.setEvalTrialId("et_terminal");
                                        orphanRun.setDepth(0);
                                        orphanRun.setRootRunId("run_orphan");
                                        orphanRun.setContextCutoffSequence(0L);
                                        orphanRun.setEventSequence(0L);
                                        orphanRun.setExecutionEpoch(1L);
                                        orphanRun.setLlmRequestCount(0L);
                                        orphanRun.setQueuedAt(NOW);
                                        orphanRun.setCreatedAt(NOW);
                                        orphanRun.setUpdatedAt(NOW);
                                        ctx.runMapper().insert(orphanRun);

                                        ConversationMessageEntity qMsg =
                                                new ConversationMessageEntity();
                                        qMsg.setId("msg_orphan_q");
                                        qMsg.setSessionId("sess_orphan");
                                        qMsg.setRunId("run_orphan");
                                        qMsg.setContextTurnId("turn_orphan");
                                        qMsg.setRole(ConversationMessageRole.ASSISTANT);
                                        qMsg.setStatus(ConversationMessageStatus.COMPLETED);
                                        qMsg.setSequence(1L);
                                        qMsg.setParts(MessagePart.textParts("Need input?"));
                                        qMsg.setMetadata(Map.of());
                                        qMsg.setCreatedAt(NOW);
                                        qMsg.setCompletedAt(NOW);
                                        ctx.messageMapper().insert(qMsg);
                                    });

                    EvalIntegrationTestSupport.seedCallExecutionMessage(
                            ctx.jdbc(), "emsg_orphan", "sess_orphan", "run_orphan", 1L, NOW);
                    RunToolCallEntity orphanTool = new RunToolCallEntity();
                    orphanTool.setId("rtcall_orphan");
                    orphanTool.setRunId("run_orphan");
                    orphanTool.setSessionId("sess_orphan");
                    orphanTool.setProtocolToolCallId("call_orphan");
                    orphanTool.setToolKind(ToolKind.BUILTIN);
                    orphanTool.setToolId("knowledge_search");
                    orphanTool.setFunctionName("knowledge_search");
                    orphanTool.setOrdinal(1L);
                    orphanTool.setRoundNo(1L);
                    orphanTool.setExecutionEpoch(1L);
                    orphanTool.setCallMessageId("emsg_orphan");
                    orphanTool.setRequiresApproval(false);
                    orphanTool.setStatus(RunToolCallStatus.EXECUTING);
                    orphanTool.setStartedAt(NOW);
                    ctx.toolCallMapper().insert(orphanTool);

                    RunInputRequestEntity orphanInput = new RunInputRequestEntity();
                    orphanInput.setId("rin_orphan");
                    orphanInput.setRunId("run_orphan");
                    orphanInput.setSessionId("sess_orphan");
                    orphanInput.setQuestionMessageId("msg_orphan_q");
                    orphanInput.setStatus(RunInputRequestStatus.PENDING);
                    orphanInput.setCreatedAt(NOW);
                    ctx.runInputRequestMapper().insert(orphanInput);

                    EvalTrialRunner runner =
                            EvalWorkerTestHelper.newTrialRunner(
                                    ctx, (c, s, o) -> {}, schedulerProps(1, 1), ctx.clock());
                    EvalWorkerScheduler scheduler =
                            new EvalWorkerScheduler(
                                    ctx.evalTrialMapper(),
                                    runner,
                                    schedulerProps(1, 1, 1000L),
                                    ctx.clock());
                    scheduler.start();
                    try {
                        scheduler.pollAndDispatch();
                        assertEquals(
                                RunStatus.RUNNING,
                                ctx.runMapper().selectById("run_orphan").getStatus());
                        assertEquals(
                                RunToolCallStatus.EXECUTING,
                                ctx.toolCallMapper().selectById("rtcall_orphan").getStatus());
                        assertEquals(
                                RunInputRequestStatus.PENDING,
                                ctx.runInputRequestMapper().selectById("rin_orphan").getStatus());
                        awaitOrphanedEvalArtifactsReclaimed(ctx);
                    } finally {
                        scheduler.stop();
                    }

                    RunEntity reclaimedRun = ctx.runMapper().selectById("run_orphan");
                    assertEquals(RunStatus.FAILED, reclaimedRun.getStatus());
                    assertEquals("eval_trial_terminated", reclaimedRun.getErrorCode());

                    RunToolCallEntity reclaimedTool = ctx.toolCallMapper().selectById("rtcall_orphan");
                    assertEquals(RunToolCallStatus.FAILED, reclaimedTool.getStatus());
                    assertEquals("eval_trial_terminated", reclaimedTool.getErrorCode());

                    RunInputRequestEntity reclaimedInput =
                            ctx.runInputRequestMapper().selectById("rin_orphan");
                    assertNotEquals(RunInputRequestStatus.PENDING, reclaimedInput.getStatus());
                });
    }

    @Test
    void dispatchesGradingIndependentlyWhenExecutionPoolIsFull() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_sched_pool",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(ctx.jdbc(), "usr_sch_3", NOW);
                    EvalIntegrationTestSupport.ensureSystemPrompts(ctx.jdbc(), NOW);
                    String poolProfileId =
                            EvalIntegrationTestSupport.seedDefaultModelProfile(
                                            ctx, admin, "Pool Model")
                                    .id();
                    SeededEnv env = seedRunAndVersionCase(ctx, admin, "sched_pool_ds", 2);

                    // 1. Seed a PENDING trial that will occupy the sole execution permit
                    insertTrial(
                            ctx,
                            "et_exec_slow",
                            env.runId(),
                            env.versionCaseId(),
                            1,
                            EvalTrialStatus.PENDING,
                            null);

                    // 2. Seed an AWAITING_GRADING trial with an assistant reply ready to grade
                    SessionEntity gradeSession = new SessionEntity();
                    gradeSession.setId("sess_grade_ready");
                    gradeSession.setOwnerId(admin.user().id());
                    gradeSession.setTitle("[Eval] grade");
                    gradeSession.setLastMessageSequence(1L);
                    gradeSession.setOrigin(SessionOrigin.EVAL);
                    gradeSession.setEvalTrialId("et_grade_fast");
                    gradeSession.setCreatedAt(NOW);
                    gradeSession.setUpdatedAt(NOW);
                    ctx.sessionMapper().insert(gradeSession);

                    ctx.transactionTemplate()
                            .executeWithoutResult(
                                    status -> {
                                        RunEntity gradeRun = new RunEntity();
                                        gradeRun.setId("run_grade_ready");
                                        gradeRun.setSessionId("sess_grade_ready");
                                        gradeRun.setOwnerId(admin.user().id());
                                        gradeRun.setStatus(RunStatus.COMPLETED);
                                        gradeRun.setTriggerMessageId("msg_grade_reply");
                                        gradeRun.setModelProfileId(poolProfileId);
                                        gradeRun.setMainPromptVersionId("sysprompt_main_initial");
                                        gradeRun.setCompressionPromptVersionId(
                                                "sysprompt_compression_initial");
                                        gradeRun.setOrigin(SessionOrigin.EVAL);
                                        gradeRun.setEvalTrialId("et_grade_fast");
                                        gradeRun.setDepth(0);
                                        gradeRun.setRootRunId("run_grade_ready");
                                        gradeRun.setContextCutoffSequence(0L);
                                        gradeRun.setEventSequence(0L);
                                        gradeRun.setExecutionEpoch(1L);
                                        gradeRun.setLlmRequestCount(1L);
                                        gradeRun.setQueuedAt(NOW);
                                        gradeRun.setCreatedAt(NOW);
                                        gradeRun.setUpdatedAt(NOW);
                                        ctx.runMapper().insert(gradeRun);

                                        ConversationMessageEntity reply =
                                                new ConversationMessageEntity();
                                        reply.setId("msg_grade_reply");
                                        reply.setSessionId("sess_grade_ready");
                                        reply.setRunId("run_grade_ready");
                                        reply.setContextTurnId("turn_grade_ready");
                                        reply.setRole(ConversationMessageRole.ASSISTANT);
                                        reply.setStatus(ConversationMessageStatus.COMPLETED);
                                        reply.setSequence(1L);
                                        reply.setParts(MessagePart.textParts("ready answer"));
                                        reply.setMetadata(Map.of());
                                        reply.setCreatedAt(NOW);
                                        reply.setCompletedAt(NOW);
                                        ctx.messageMapper().insert(reply);
                                    });

                    insertTrial(
                            ctx,
                            "et_grade_fast",
                            env.runId(),
                            env.versionCaseId(),
                            2,
                            EvalTrialStatus.AWAITING_GRADING,
                            "sess_grade_ready");

                    CountDownLatch execStarted = new CountDownLatch(1);
                    CountDownLatch releaseExec = new CountDownLatch(1);

                    EvalTrialRunner runner =
                            EvalWorkerTestHelper.newTrialRunner(
                                    ctx,
                                    (claimed, stream, options) -> {
                                        execStarted.countDown();
                                        try {
                                            releaseExec.await(10, TimeUnit.SECONDS);
                                        } catch (InterruptedException ie) {
                                            Thread.currentThread().interrupt();
                                        }
                                        markRunCompleted(ctx, claimed.getId());
                                    },
                                    schedulerProps(1, 1),
                                    ctx.clock());

                    EvalWorkerScheduler scheduler =
                            new EvalWorkerScheduler(
                                    ctx.evalTrialMapper(), runner, schedulerProps(1, 1), ctx.clock());
                    scheduler.start();
                    try {
                        scheduler.pollAndDispatch();
                        assertTrue(execStarted.await(5, TimeUnit.SECONDS));
                        // While execution pool is 100% blocked, grading pool still completes et_grade_fast
                        awaitTrialStatus(ctx, "et_grade_fast", EvalTrialStatus.COMPLETED);
                    } finally {
                        releaseExec.countDown();
                        scheduler.stop();
                    }
                    awaitTrialStatus(ctx, "et_exec_slow", EvalTrialStatus.AWAITING_GRADING);
                });
    }

    @Test
    void releasesExecutionPermitWhenClaimThrowsDatabaseError() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_sched_claim_err",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(ctx.jdbc(), "usr_sch_4", NOW);
                    EvalIntegrationTestSupport.ensureSystemPrompts(ctx.jdbc(), NOW);
                    EvalIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "ClaimErr Model");
                    SeededEnv env = seedRunAndVersionCase(ctx, admin, "sched_claim_err_ds", 1);
                    insertTrial(
                            ctx, "et_claim_err", env.runId(), env.versionCaseId(),
                            1, EvalTrialStatus.PENDING, null);

                    ctx.jdbc().execute(
                            "CREATE OR REPLACE FUNCTION fail_claim_trial() RETURNS trigger AS $$"
                                    + " BEGIN RAISE EXCEPTION 'simulated_claim_db_error'; END; $$"
                                    + " LANGUAGE plpgsql");
                    ctx.jdbc().execute(
                            "CREATE TRIGGER trg_fail_claim_trial BEFORE UPDATE ON eval_trials"
                                    + " FOR EACH ROW EXECUTE FUNCTION fail_claim_trial()");

                    EvalTrialRunner runner =
                            EvalWorkerTestHelper.newTrialRunner(
                                    ctx, (c, s, o) -> markRunCompleted(ctx, c.getId()),
                                    schedulerProps(1, 1), ctx.clock());
                    EvalWorkerScheduler scheduler =
                            new EvalWorkerScheduler(
                                    ctx.evalTrialMapper(), runner, schedulerProps(1, 1), ctx.clock());
                    scheduler.start();
                    try {
                        scheduler.pollAndDispatch();
                        assertEquals(
                                EvalTrialStatus.PENDING,
                                ctx.evalTrialMapper().selectById("et_claim_err").getStatus());

                        ctx.jdbc().execute("DROP TRIGGER trg_fail_claim_trial ON eval_trials");
                        scheduler.pollAndDispatch();
                        awaitTrialStatus(ctx, "et_claim_err", EvalTrialStatus.AWAITING_GRADING);
                    } finally {
                        scheduler.stop();
                    }
                });
    }

    @Test
    void retriesOrphanReclaimAfterTransientDatabaseError() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_sched_reclaim_err",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(ctx.jdbc(), "usr_sch_5", NOW);
                    String profileId =
                            EvalIntegrationTestSupport.seedDefaultModelProfile(
                                            ctx, admin, "ReclaimErr Model")
                                    .id();
                    String userId = admin.user().id();
                    SeededEnv env = seedRunAndVersionCase(ctx, admin, "sched_reclaim_err_ds", 1);

                    SessionEntity session = new SessionEntity();
                    session.setId("sess_orphan_err");
                    session.setOwnerId(userId);
                    session.setTitle("Orphan Retry Session");
                    session.setLastMessageSequence(1L);
                    session.setOrigin(SessionOrigin.EVAL);
                    session.setEvalTrialId("et_terminal_err");
                    session.setCreatedAt(NOW);
                    session.setUpdatedAt(NOW);
                    ctx.sessionMapper().insert(session);
                    insertTrial(
                            ctx, "et_terminal_err", env.runId(), env.versionCaseId(),
                            1, EvalTrialStatus.FAILED, "sess_orphan_err");

                    ctx.transactionTemplate().executeWithoutResult(status -> {
                        RunEntity orphanRun = new RunEntity();
                        orphanRun.setId("run_orphan_err");
                        orphanRun.setSessionId("sess_orphan_err");
                        orphanRun.setOwnerId(userId);
                        orphanRun.setStatus(RunStatus.RUNNING);
                        orphanRun.setTriggerMessageId("msg_orphan_err");
                        orphanRun.setModelProfileId(profileId);
                        orphanRun.setMainPromptVersionId("sysprompt_main_initial");
                        orphanRun.setCompressionPromptVersionId("sysprompt_compression_initial");
                        orphanRun.setOrigin(SessionOrigin.EVAL);
                        orphanRun.setEvalTrialId("et_terminal_err");
                        orphanRun.setDepth(0);
                        orphanRun.setRootRunId("run_orphan_err");
                        orphanRun.setContextCutoffSequence(0L);
                        orphanRun.setEventSequence(0L);
                        orphanRun.setExecutionEpoch(1L);
                        orphanRun.setLlmRequestCount(0L);
                        orphanRun.setQueuedAt(NOW);
                        orphanRun.setCreatedAt(NOW);
                        orphanRun.setUpdatedAt(NOW);
                        ctx.runMapper().insert(orphanRun);

                        ConversationMessageEntity msg = new ConversationMessageEntity();
                        msg.setId("msg_orphan_err");
                        msg.setSessionId("sess_orphan_err");
                        msg.setRunId("run_orphan_err");
                        msg.setContextTurnId("turn_orphan_err");
                        msg.setRole(ConversationMessageRole.ASSISTANT);
                        msg.setStatus(ConversationMessageStatus.COMPLETED);
                        msg.setSequence(1L);
                        msg.setParts(MessagePart.textParts("pending"));
                        msg.setMetadata(Map.of());
                        msg.setCreatedAt(NOW);
                        msg.setCompletedAt(NOW);
                        ctx.messageMapper().insert(msg);
                    });

                    ctx.jdbc().execute(
                            "CREATE OR REPLACE FUNCTION fail_reclaim_runs() RETURNS trigger AS $$"
                                    + " BEGIN RAISE EXCEPTION 'simulated_reclaim_db_error'; END; $$"
                                    + " LANGUAGE plpgsql");
                    ctx.jdbc().execute(
                            "CREATE TRIGGER trg_fail_reclaim_runs BEFORE UPDATE ON runs"
                                    + " FOR EACH ROW EXECUTE FUNCTION fail_reclaim_runs()");

                    EvalTrialRunner runner =
                            EvalWorkerTestHelper.newTrialRunner(
                                    ctx, (c, s, o) -> {}, schedulerProps(1, 1), ctx.clock());
                    EvalWorkerScheduler scheduler =
                            new EvalWorkerScheduler(
                                    ctx.evalTrialMapper(), runner, schedulerProps(1, 1), ctx.clock());
                    scheduler.start();
                    try {
                        scheduler.reclaimOrphanedEvalArtifacts();
                        assertEquals(
                                RunStatus.RUNNING,
                                ctx.runMapper().selectById("run_orphan_err").getStatus());

                        ctx.jdbc().execute("DROP TRIGGER trg_fail_reclaim_runs ON runs");
                        scheduler.reclaimOrphanedEvalArtifacts();
                    } finally {
                        scheduler.stop();
                    }

                    RunEntity reclaimed = ctx.runMapper().selectById("run_orphan_err");
                    assertEquals(RunStatus.FAILED, reclaimed.getStatus());
                    assertEquals("eval_trial_terminated", reclaimed.getErrorCode());
                });
    }

    private static EvalProperties schedulerProps(int maxConc, int gradeConc) {
        return schedulerProps(maxConc, gradeConc, 60_000L);
    }

    private static EvalProperties schedulerProps(
            int maxConc, int gradeConc, long reclaimIntervalMs) {
        EvalProperties props =
                TestProperties.eval()
                        .maxConcurrency(maxConc)
                        .gradingMaxConcurrency(gradeConc)
                        .pollIntervalMs(60_000L)
                        .reclaimIntervalMs(reclaimIntervalMs)
                        .build();
        return props;
    }

    private record SeededEnv(String runId, String versionCaseId) {}

    private static SeededEnv seedRunAndVersionCase(
            EvalContext ctx, AuthContext admin, String slug, int totalTrials) {
        DatasetResponse ds =
                ctx.datasetService()
                        .createDataset(
                                admin, new DatasetCreateRequest(slug, "Sched DS", null, List.of()));
        ctx.datasetService()
                .createCase(
                        admin,
                        ds.id(),
                        new CaseCreateRequest(
                                "c_sched",
                                "Sched Case",
                                "cat",
                                EvalCaseSeverity.NORMAL,
                                true,
                                ContextSetup.EMPTY,
                                List.of(EvalTurn.user("hello")),
                                List.of(),
                                ApprovalPolicy.EMPTY,
                                List.of(),
                                0));
        DatasetVersionResponse ver = ctx.datasetService().publishVersion(admin, ds.id(), null);
        String vcId =
                ctx.jdbc()
                        .queryForObject(
                                "SELECT id FROM eval_version_cases WHERE dataset_version_id = ?",
                                String.class,
                                ver.id());
        EvalRunEntity run = new EvalRunEntity();
        run.setId("erun_" + slug);
        run.setName("Sched Run");
        run.setDatasetId(ds.id());
        run.setDatasetVersionId(ver.id());
        run.setBaseline(false);
        run.setExecutionOverrides(ExecutionOverrides.EMPTY);
        run.setJudgeConfig(JudgeConfig.EMPTY);
        run.setTrialsPerCase(totalTrials);
        run.setBudgetConfig(BudgetConfig.EMPTY);
        run.setStatus(EvalRunStatus.RUNNING);
        run.setSummaryMetrics(RunSummaryMetrics.initial(totalTrials));
        run.setTriggerSource(EvalTriggerSource.WEB);
        run.setTriggeredBy(admin.user().id());
        run.setCreatedAt(NOW);
        run.setUpdatedAt(NOW);
        ctx.evalRunMapper().insert(run);
        return new SeededEnv(run.getId(), vcId);
    }

    private static void insertTrial(
            EvalContext ctx,
            String id,
            String runId,
            String versionCaseId,
            int index,
            EvalTrialStatus status,
            String sessionId) {
        EvalTrialEntity t = new EvalTrialEntity();
        t.setId(id);
        t.setEvalRunId(runId);
        t.setDraftCaseId("dc_sched");
        t.setVersionCaseId(versionCaseId);
        t.setTrialIndex(index);
        t.setStatus(status);
        t.setSessionId(sessionId);
        t.setRunIds(List.of());
        t.setCreatedAt(NOW);
        ctx.evalTrialMapper().insert(t);
    }

    private static void markRunCompleted(EvalContext ctx, String runId) {
        ctx.runMapper()
                .update(
                        null,
                        new UpdateWrapper<RunEntity>()
                                .eq("id", runId)
                                .set("status", RunStatus.COMPLETED.value())
                                .set("finished_at", NOW)
                                .set("updated_at", NOW));
    }

    private static void awaitTrialStatus(
            EvalContext ctx, String trialId, EvalTrialStatus expected)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        EvalTrialStatus last = null;
        while (System.nanoTime() < deadline) {
            EvalTrialEntity current = ctx.evalTrialMapper().selectById(trialId);
            if (current != null) {
                last = current.getStatus();
                if (expected == last) {
                    return;
                }
            }
            Thread.sleep(30);
        }
        throw new AssertionError(
                "Timed out waiting for trial " + trialId + " -> " + expected + ", last=" + last);
    }

    private static void awaitOrphanedEvalArtifactsReclaimed(EvalContext ctx)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            RunEntity run = ctx.runMapper().selectById("run_orphan");
            RunToolCallEntity toolCall = ctx.toolCallMapper().selectById("rtcall_orphan");
            RunInputRequestEntity inputRequest = ctx.runInputRequestMapper().selectById("rin_orphan");
            if (run.getStatus() == RunStatus.FAILED
                    && toolCall.getStatus() == RunToolCallStatus.FAILED
                    && inputRequest.getStatus() == RunInputRequestStatus.CLOSED) {
                return;
            }
            Thread.sleep(30);
        }
        throw new AssertionError("Timed out waiting for orphaned eval artifacts to be reclaimed");
    }
}
