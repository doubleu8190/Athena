package com.athena.eval.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.eval.EvalIntegrationTestSupport;
import com.athena.eval.EvalIntegrationTestSupport.EvalContext;
import com.athena.eval.entity.EvalGraderResultEntity;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.enums.EvalCaseSeverity;
import com.athena.eval.enums.EvalGraderType;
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
import com.athena.eval.model.EvalModels.EvalTrialDetailResponse;
import com.athena.eval.model.EvalModels.EvalTrialListResponse;
import com.athena.eval.model.EvalModels.HumanReviewRequest;
import com.athena.eval.model.EvalRunModels.BudgetConfig;
import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.athena.eval.model.EvalRunModels.JudgeConfig;
import com.athena.eval.model.EvalRunModels.RunSummaryMetrics;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class EvalHumanReviewTest {

    @Test
    void submitHumanReviewPreservesAutoScoreAndUpdatesAgreementRate() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_human_review",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(
                                    ctx.jdbc(), "usr_rev_1", EvalIntegrationTestSupport.DEFAULT_NOW);
                    SeededRun seeded = seedRunWithVersionCase(ctx, admin, "review_ds");

                    EvalTrialEntity trial1 = new EvalTrialEntity();
                    trial1.setId("etrial_1");
                    trial1.setEvalRunId(seeded.runId());
                    trial1.setDraftCaseId("dc_hr_1");
                    trial1.setVersionCaseId(seeded.versionCaseId());
                    trial1.setTrialIndex(1);
                    trial1.setStatus(EvalTrialStatus.COMPLETED);
                    trial1.setAutoScore(new BigDecimal("0.4000"));
                    trial1.setAutoPassed(false);
                    trial1.setFinalPassed(false);
                    trial1.setRunIds(List.of());
                    trial1.setCreatedAt(EvalIntegrationTestSupport.DEFAULT_NOW);
                    trial1.setFinishedAt(EvalIntegrationTestSupport.DEFAULT_NOW);
                    ctx.evalTrialMapper().insert(trial1);

                    EvalTrialEntity trial2 = new EvalTrialEntity();
                    trial2.setId("etrial_2");
                    trial2.setEvalRunId(seeded.runId());
                    trial2.setDraftCaseId("dc_hr_1");
                    trial2.setVersionCaseId(seeded.versionCaseId());
                    trial2.setTrialIndex(2);
                    trial2.setStatus(EvalTrialStatus.COMPLETED);
                    trial2.setAutoScore(new BigDecimal("1.0000"));
                    trial2.setAutoPassed(true);
                    trial2.setHumanOverridePassed(true);
                    trial2.setFinalPassed(true);
                    trial2.setRunIds(List.of());
                    trial2.setCreatedAt(EvalIntegrationTestSupport.DEFAULT_NOW);
                    trial2.setFinishedAt(EvalIntegrationTestSupport.DEFAULT_NOW);
                    ctx.evalTrialMapper().insert(trial2);

                    EvalTrialDetailResponse detail =
                            ctx.evalRunService()
                                    .submitHumanReview(
                                            admin,
                                            "etrial_1",
                                            new HumanReviewRequest(new BigDecimal("0.90"), true, "答案实质正确"));

                    assertNotNull(detail);
                    EvalTrialEntity updated1 = ctx.evalTrialMapper().selectById("etrial_1");
                    assertEquals(new BigDecimal("0.4000"), updated1.getAutoScore());
                    assertFalse(updated1.getAutoPassed());
                    assertEquals(new BigDecimal("0.9000"), updated1.getHumanOverrideScore());
                    assertTrue(updated1.getHumanOverridePassed());
                    assertTrue(updated1.getFinalPassed());

                    List<EvalGraderResultEntity> humanResults =
                            ctx.graderResultMapper()
                                    .selectList(
                                            new LambdaQueryWrapper<EvalGraderResultEntity>()
                                                    .eq(EvalGraderResultEntity::getTrialId, "etrial_1")
                                                    .eq(
                                                            EvalGraderResultEntity::getGraderType,
                                                            EvalGraderType.HUMAN));
                    assertEquals(1, humanResults.size());
                    assertEquals(admin.user().id(), humanResults.getFirst().getReviewerId());
                    assertEquals("答案实质正确", humanResults.getFirst().getReasoning());

                    EvalRunEntity refreshedRun = ctx.evalRunMapper().selectById(seeded.runId());
                    assertEquals(2, refreshedRun.getSummaryMetrics().totalTrials());
                    assertEquals(2, refreshedRun.getSummaryMetrics().passedTrials());
                    assertEquals(1.0, refreshedRun.getSummaryMetrics().passRate());
                });
    }

    @Test
    void rejectsReviewForNonTerminalTrialAndInvalidFilter() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_human_review_err",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(
                                    ctx.jdbc(), "usr_rev_2", EvalIntegrationTestSupport.DEFAULT_NOW);
                    SeededRun seeded = seedRunWithVersionCase(ctx, admin, "review_err_ds");

                    EvalTrialEntity running = new EvalTrialEntity();
                    running.setId("etrial_running");
                    running.setEvalRunId(seeded.runId());
                    running.setDraftCaseId("dc_hr_2");
                    running.setVersionCaseId(seeded.versionCaseId());
                    running.setTrialIndex(1);
                    running.setStatus(EvalTrialStatus.RUNNING);
                    running.setAutoScore(new BigDecimal("0.5500"));
                    running.setAutoPassed(false);
                    running.setRunIds(List.of());
                    running.setCreatedAt(EvalIntegrationTestSupport.DEFAULT_NOW);
                    ctx.evalTrialMapper().insert(running);

                    DomainException conflict =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.evalRunService()
                                                    .submitHumanReview(
                                                            admin,
                                                            "etrial_running",
                                                            new HumanReviewRequest(BigDecimal.ONE, true, "ok")));
                    assertEquals(HttpStatus.CONFLICT, conflict.getStatus());
                    assertEquals("eval_trial_not_terminal", conflict.getCode());

                    DomainException invalidFilter =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.evalRunService()
                                                    .listTrials(
                                                            admin,
                                                            seeded.runId(),
                                                            null,
                                                            "unknown",
                                                            null,
                                                            1,
                                                            20));
                    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, invalidFilter.getStatus());
                    assertEquals("eval_trial_filter_invalid", invalidFilter.getCode());

                    EvalTrialListResponse borderline =
                            ctx.evalRunService()
                                    .listTrials(
                                            admin,
                                            seeded.runId(),
                                            null,
                                            "borderline",
                                            false,
                                            1,
                                            20);
                    assertEquals(1, borderline.total());
                    assertEquals("etrial_running", borderline.items().getFirst().id());
                });
    }

    private record SeededRun(String runId, String versionCaseId) {}

    private static SeededRun seedRunWithVersionCase(
            EvalContext ctx, AuthContext admin, String slug) {
        DatasetResponse ds =
                ctx.datasetService()
                        .createDataset(
                                admin, new DatasetCreateRequest(slug, "Review DS", null, List.of()));
        ctx.datasetService()
                .createCase(
                        admin,
                        ds.id(),
                        new CaseCreateRequest(
                                "c1",
                                "Case 1",
                                "cat",
                                EvalCaseSeverity.NORMAL,
                                true,
                                ContextSetup.EMPTY,
                                List.of(EvalTurn.user("hi")),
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
        Instant now = EvalIntegrationTestSupport.DEFAULT_NOW;
        EvalRunEntity run = new EvalRunEntity();
        run.setId("erun_" + slug);
        run.setName("Review Run");
        run.setDatasetId(ds.id());
        run.setDatasetVersionId(ver.id());
        run.setBaseline(false);
        run.setExecutionOverrides(ExecutionOverrides.EMPTY);
        run.setJudgeConfig(JudgeConfig.EMPTY);
        run.setTrialsPerCase(2);
        run.setBudgetConfig(BudgetConfig.EMPTY);
        run.setStatus(EvalRunStatus.RUNNING);
        run.setSummaryMetrics(RunSummaryMetrics.initial(2));
        run.setTriggerSource(EvalTriggerSource.WEB);
        run.setTriggeredBy(admin.user().id());
        run.setCreatedAt(now);
        run.setUpdatedAt(now);
        ctx.evalRunMapper().insert(run);
        return new SeededRun(run.getId(), vcId);
    }
}
