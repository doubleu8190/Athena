package com.athena.eval.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.eval.EvalIntegrationTestSupport;
import com.athena.eval.EvalIntegrationTestSupport.EvalContext;
import com.athena.eval.entity.EvalDatasetEntity;
import com.athena.eval.entity.EvalDatasetVersionEntity;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.enums.EvalCaseSeverity;
import com.athena.eval.enums.EvalRunStatus;
import com.athena.eval.enums.EvalTrialStatus;
import com.athena.eval.enums.EvalTriggerSource;
import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.athena.eval.model.EvalCaseModels.ContextSetup;
import com.athena.eval.model.EvalCaseModels.EvalCasePayload;
import com.athena.eval.model.EvalCaseModels.EvalTurn;
import com.athena.eval.model.EvalModels.CaseCreateRequest;
import com.athena.eval.model.EvalModels.DatasetCreateRequest;
import com.athena.eval.model.EvalModels.DatasetResponse;
import com.athena.eval.model.EvalModels.EvalRunCreateRequest;
import com.athena.eval.model.EvalRunModels.BudgetConfig;
import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.athena.eval.model.EvalRunModels.JudgeConfig;
import com.athena.eval.model.EvalRunModels.RunSummaryMetrics;
import com.athena.llm.model.LlmModels.ModelProfileResponse;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.enums.ConversationMessageRole;
import com.athena.message.enums.ConversationMessageStatus;
import com.athena.message.model.MessagePart;
import com.athena.org.entity.UserEntity;
import com.athena.run.entity.RunEntity;
import com.athena.run.enums.RunStatus;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.security.model.AuthContext;
import com.athena.session.entity.SessionEntity;
import com.athena.web.DomainException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class EvalTrialRunnerRunAsUserTest {

    private static final Instant NOW = EvalIntegrationTestSupport.DEFAULT_NOW;

    @Test
    void runAsUserPrecedence_caseOverridesRunOverridesTriggeredBy() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_run_as_ok",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(ctx.jdbc(), "usr_admin", NOW);
                    EvalIntegrationTestSupport.ensureSystemPrompts(ctx.jdbc(), NOW);
                    ModelProfileResponse profile =
                            EvalIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "RunAs Model");

                    insertUser(ctx, "usr_case", "CASE001", UserStatus.ACTIVE);
                    insertUser(ctx, "usr_run", "RUN001", UserStatus.ACTIVE);

                    ExecutionOverrides runOverride =
                            new ExecutionOverrides(
                                    profile.id(),
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    "usr_run");

                    EvalTrialEntity caseLevelTrial =
                            seedTrial(
                                    ctx,
                                    admin.user().id(),
                                    "case_lvl",
                                    payloadWithRunAs("case_lvl", "usr_case"),
                                    runOverride);
                    EvalTrialEntity runLevelTrial =
                            seedTrial(
                                    ctx,
                                    admin.user().id(),
                                    "run_lvl",
                                    payloadWithRunAs("run_lvl", null),
                                    runOverride);
                    EvalTrialEntity fallbackTrial =
                            seedTrial(
                                    ctx,
                                    admin.user().id(),
                                    "fallback",
                                    payloadWithRunAs("fallback", null),
                                    new ExecutionOverrides(
                                            profile.id(),
                                            null,
                                            null,
                                            null,
                                            null,
                                            null,
                                            null,
                                            null,
                                            null,
                                            null,
                                            null,
                                            null,
                                            null,
                                            null,
                                            null));

                    EvalTrialRunner runner =
                            EvalWorkerTestHelper.newTrialRunner(
                                    ctx,
                                    (claimed, stream, options) -> completeRun(ctx, claimed),
                                    null,
                                    null);

                    runner.executeTrialPhase(caseLevelTrial);
                    runner.executeTrialPhase(runLevelTrial);
                    runner.executeTrialPhase(fallbackTrial);

                    assertTrialOwner(ctx, caseLevelTrial.getId(), "usr_case");
                    assertTrialOwner(ctx, runLevelTrial.getId(), "usr_run");
                    assertTrialOwner(ctx, fallbackTrial.getId(), admin.user().id());
                });
    }

    @Test
    void invalidOrDisabledRunAsUser_isRejectedInCaseRunAndTrialExecution() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_run_as_err",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(ctx.jdbc(), "usr_admin", NOW);
                    EvalIntegrationTestSupport.ensureSystemPrompts(ctx.jdbc(), NOW);
                    ModelProfileResponse profile =
                            EvalIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "RunAs Err Model");

                    insertUser(ctx, "usr_disabled", "DIS001", UserStatus.DISABLED);

                    DatasetResponse dataset =
                            ctx.datasetService()
                                    .createDataset(
                                            admin,
                                            new DatasetCreateRequest(
                                                    "run-as-ds", "RunAs Dataset", null, List.of()));

                    DomainException missingCaseErr =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.datasetService()
                                                    .createCase(
                                                            admin,
                                                            dataset.id(),
                                                            new CaseCreateRequest(
                                                                    "c_missing",
                                                                    "Missing user",
                                                                    "perm",
                                                                    EvalCaseSeverity.CRITICAL,
                                                                    true,
                                                                    new ContextSetup(
                                                                            null,
                                                                            List.of(),
                                                                            List.of(),
                                                                            List.of(),
                                                                            List.of(),
                                                                            "usr_nonexistent"),
                                                                    List.of(EvalTurn.user("hi")),
                                                                    List.of(),
                                                                    ApprovalPolicy.EMPTY,
                                                                    List.of(),
                                                                    1)));
                    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, missingCaseErr.getStatus());
                    assertEquals("eval_run_as_user_invalid", missingCaseErr.getCode());

                    DomainException disabledCaseErr =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.datasetService()
                                                    .createCase(
                                                            admin,
                                                            dataset.id(),
                                                            new CaseCreateRequest(
                                                                    "c_disabled",
                                                                    "Disabled user",
                                                                    "perm",
                                                                    EvalCaseSeverity.CRITICAL,
                                                                    true,
                                                                    new ContextSetup(
                                                                            null,
                                                                            List.of(),
                                                                            List.of(),
                                                                            List.of(),
                                                                            List.of(),
                                                                            "usr_disabled"),
                                                                    List.of(EvalTurn.user("hi")),
                                                                    List.of(),
                                                                    ApprovalPolicy.EMPTY,
                                                                    List.of(),
                                                                    2)));
                    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, disabledCaseErr.getStatus());
                    assertEquals("eval_run_as_user_invalid", disabledCaseErr.getCode());

                    ctx.datasetService()
                            .createCase(
                                    admin,
                                    dataset.id(),
                                    new CaseCreateRequest(
                                            "c_valid",
                                            "Valid",
                                            "perm",
                                            EvalCaseSeverity.NORMAL,
                                            true,
                                            ContextSetup.EMPTY,
                                            List.of(EvalTurn.user("hi")),
                                            List.of(),
                                            ApprovalPolicy.EMPTY,
                                            List.of(),
                                            3));

                    ctx.datasetService().publishVersion(admin, dataset.id(), null);
                    DomainException runErr =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.evalRunService()
                                                    .createRun(
                                                            admin,
                                                            new EvalRunCreateRequest(
                                                                    dataset.id(),
                                                                    null,
                                                                    "bad-run",
                                                                    null,
                                                                    new ExecutionOverrides(
                                                                            profile.id(),
                                                                            null,
                                                                            null,
                                                                            null,
                                                                            null,
                                                                            null,
                                                                            null,
                                                                            null,
                                                                            null,
                                                                            null,
                                                                            null,
                                                                            null,
                                                                            null,
                                                                            null,
                                                                            "usr_disabled"),
                                                                    JudgeConfig.EMPTY,
                                                                    1,
                                                                    BudgetConfig.EMPTY,
                                                                    null),
                                                            EvalTriggerSource.WEB));
                    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, runErr.getStatus());
                    assertEquals("eval_run_as_user_invalid", runErr.getCode());

                    EvalTrialEntity staleTrial =
                            seedTrial(
                                    ctx,
                                    admin.user().id(),
                                    "stale_dis",
                                    payloadWithRunAs("stale_dis", "usr_disabled"),
                                    ExecutionOverrides.EMPTY);
                    EvalTrialRunner runner =
                            EvalWorkerTestHelper.newTrialRunner(
                                    ctx,
                                    (claimed, stream, options) -> completeRun(ctx, claimed),
                                    null,
                                    null);
                    runner.executeTrialPhase(staleTrial);

                    EvalTrialEntity reloaded = ctx.evalTrialMapper().selectById(staleTrial.getId());
                    assertEquals(EvalTrialStatus.FAILED, reloaded.getStatus());
                    assertNotNull(reloaded.getErrorMessage());
                    assertTrue(reloaded.getErrorMessage().contains("eval_run_as_user_invalid"));
                });
    }

    private static void insertUser(
            EvalContext ctx, String userId, String employeeNo, UserStatus status) {
        UserEntity user = new UserEntity();
        user.setId(userId);
        user.setEmail(userId + "@test.local");
        user.setDisplayName(userId);
        user.setStatus(status);
        user.setRole(UserRole.MEMBER);
        user.setAuthProvider(AuthProvider.MOCK);
        user.setEmployeeNo(employeeNo);
        user.setCreatedAt(NOW);
        user.setUpdatedAt(NOW);
        ctx.userMapper().insert(user);
    }

    private static EvalCasePayload payloadWithRunAs(String key, String runAsUserId) {
        return new EvalCasePayload(
                null,
                key,
                "Case " + key,
                "perm",
                EvalCaseSeverity.NORMAL,
                new ContextSetup(null, List.of(), List.of(), List.of(), List.of(), runAsUserId),
                List.of(EvalTurn.user("hello")),
                List.of(),
                ApprovalPolicy.EMPTY,
                List.of());
    }

    private static EvalTrialEntity seedTrial(
            EvalContext ctx,
            String adminId,
            String suffix,
            EvalCasePayload payload,
            ExecutionOverrides overrides) {
        EvalDatasetEntity ds = new EvalDatasetEntity();
        ds.setId("eds_" + suffix);
        ds.setSlug("ds-" + suffix);
        ds.setName("DS " + suffix);
        ds.setTags(List.of());
        ds.setLatestVersionNo(1);
        ds.setDraftDirty(false);
        ds.setCreatedBy(adminId);
        ds.setCreatedAt(NOW);
        ds.setUpdatedAt(NOW);
        ctx.datasetMapper().insert(ds);

        EvalDatasetVersionEntity ver = new EvalDatasetVersionEntity();
        ver.setId("edv_" + suffix);
        ver.setDatasetId(ds.getId());
        ver.setVersionNo(1);
        ver.setSnapshotSha256("sha_" + suffix);
        ver.setCaseCount(1);
        ver.setCreatedBy(adminId);
        ver.setCreatedAt(NOW);
        ctx.versionMapper().insert(ver);

        EvalVersionCaseEntity vc = new EvalVersionCaseEntity();
        vc.setId("evc_" + suffix);
        vc.setDatasetVersionId(ver.getId());
        vc.setDraftCaseId("dc_" + suffix);
        vc.setCaseKey(payload.caseKey());
        vc.setTitle(payload.title());
        vc.setCategory("perm");
        vc.setSeverity(payload.severity());
        vc.setPayload(payload);
        vc.setSortOrder(0);
        ctx.versionCaseMapper().insert(vc);

        EvalRunEntity run = new EvalRunEntity();
        run.setId("erun_" + suffix);
        run.setName("Run " + suffix);
        run.setDatasetId(ds.getId());
        run.setDatasetVersionId(ver.getId());
        run.setBaseline(false);
        run.setExecutionOverrides(overrides);
        run.setJudgeConfig(JudgeConfig.EMPTY);
        run.setTrialsPerCase(1);
        run.setBudgetConfig(BudgetConfig.EMPTY);
        run.setStatus(EvalRunStatus.RUNNING);
        run.setSummaryMetrics(RunSummaryMetrics.initial(1));
        run.setTriggerSource(EvalTriggerSource.WEB);
        run.setTriggeredBy(adminId);
        run.setCreatedAt(NOW);
        run.setUpdatedAt(NOW);
        ctx.evalRunMapper().insert(run);

        EvalTrialEntity trial = new EvalTrialEntity();
        trial.setId("etrial_" + suffix);
        trial.setEvalRunId(run.getId());
        trial.setDraftCaseId("dc_" + suffix);
        trial.setVersionCaseId(vc.getId());
        trial.setTrialIndex(1);
        trial.setStatus(EvalTrialStatus.RUNNING);
        trial.setRunIds(List.of());
        trial.setCreatedAt(NOW);
        ctx.evalTrialMapper().insert(trial);
        return trial;
    }

    private static void completeRun(EvalContext ctx, RunEntity claimed) {
        ConversationMessageEntity reply = new ConversationMessageEntity();
        reply.setId("cmsg_reply_" + claimed.getId());
        reply.setSessionId(claimed.getSessionId());
        reply.setRunId(claimed.getId());
        reply.setContextTurnId("turn_" + claimed.getId());
        reply.setRole(ConversationMessageRole.ASSISTANT);
        reply.setStatus(ConversationMessageStatus.COMPLETED);
        reply.setSequence(2L);
        reply.setParts(MessagePart.textParts("done"));
        reply.setMetadata(Map.of());
        reply.setCreatedAt(NOW);
        reply.setCompletedAt(NOW);
        ctx.messageMapper().insert(reply);

        claimed.setStatus(RunStatus.COMPLETED);
        claimed.setResponseMessageId(reply.getId());
        claimed.setUpdatedAt(NOW);
        ctx.runMapper().updateById(claimed);
    }

    private static void assertTrialOwner(EvalContext ctx, String trialId, String expectedOwnerId) {
        EvalTrialEntity reloaded = ctx.evalTrialMapper().selectById(trialId);
        assertEquals(EvalTrialStatus.AWAITING_GRADING, reloaded.getStatus());
        SessionEntity session = ctx.sessionMapper().selectById(reloaded.getSessionId());
        assertNotNull(session);
        assertEquals(expectedOwnerId, session.getOwnerId());
        assertEquals(1, reloaded.getRunIds().size());
        RunEntity run = ctx.runMapper().selectById(reloaded.getRunIds().get(0));
        assertNotNull(run);
        assertEquals(expectedOwnerId, run.getOwnerId());
    }
}
