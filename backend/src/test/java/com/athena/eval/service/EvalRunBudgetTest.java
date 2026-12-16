package com.athena.eval.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.athena.eval.EvalIntegrationTestSupport;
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
import com.athena.eval.model.EvalModels.EvalRunListResponse;
import com.athena.eval.model.EvalRunModels.BudgetConfig;
import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.athena.eval.model.EvalRunModels.JudgeConfig;
import com.athena.eval.model.EvalRunModels.RunSummaryMetrics;
import com.athena.security.model.AuthContext;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class EvalRunBudgetTest {

    private static final Instant NOW = EvalIntegrationTestSupport.DEFAULT_NOW;

    @Test
    void combinedUsageTripsBudgetAndCountsCancelledPendingTrial() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_budget_trip",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(ctx.jdbc(), "usr_bud_1", NOW);
                    DatasetResponse ds =
                            ctx.datasetService()
                                    .createDataset(
                                            admin,
                                            new DatasetCreateRequest(
                                                    "budget_ds", "Budget DS", null, List.of()));
                    ctx.datasetService()
                            .createCase(
                                    admin,
                                    ds.id(),
                                    new CaseCreateRequest(
                                            "c_budget",
                                            "Budget Case",
                                            "cat",
                                            EvalCaseSeverity.NORMAL,
                                            true,
                                            ContextSetup.EMPTY,
                                            List.of(EvalTurn.user("hi")),
                                            List.of(),
                                            ApprovalPolicy.EMPTY,
                                            List.of(),
                                            0));
                    DatasetVersionResponse ver =
                            ctx.datasetService().publishVersion(admin, ds.id(), null);
                    String vcId =
                            ctx.jdbc()
                                    .queryForObject(
                                            "SELECT id FROM eval_version_cases WHERE dataset_version_id = ?",
                                            String.class,
                                            ver.id());

                    EvalRunEntity run = new EvalRunEntity();
                    run.setId("erun_budget");
                    run.setName("Budget Run");
                    run.setDatasetId(ds.id());
                    run.setDatasetVersionId(ver.id());
                    run.setBaseline(false);
                    run.setExecutionOverrides(ExecutionOverrides.EMPTY);
                    run.setJudgeConfig(JudgeConfig.EMPTY);
                    run.setTrialsPerCase(2);
                    run.setBudgetConfig(
                            new BudgetConfig(100L, null, null, null, null, null, null, null));
                    run.setStatus(EvalRunStatus.RUNNING);
                    run.setSummaryMetrics(RunSummaryMetrics.initial(2));
                    run.setTriggerSource(EvalTriggerSource.WEB);
                    run.setTriggeredBy(admin.user().id());
                    run.setCreatedAt(NOW);
                    run.setUpdatedAt(NOW);
                    ctx.evalRunMapper().insert(run);

                    EvalTrialEntity completed = new EvalTrialEntity();
                    completed.setId("etrial_1");
                    completed.setEvalRunId("erun_budget");
                    completed.setDraftCaseId("dc_budget_1");
                    completed.setVersionCaseId(vcId);
                    completed.setTrialIndex(1);
                    completed.setStatus(EvalTrialStatus.COMPLETED);
                    completed.setAutoScore(BigDecimal.ONE);
                    completed.setAutoPassed(true);
                    completed.setFinalPassed(true);
                    completed.setInputTokens(80);
                    completed.setOutputTokens(21);
                    completed.setRunIds(List.of());
                    completed.setCreatedAt(NOW);
                    completed.setFinishedAt(NOW);
                    ctx.evalTrialMapper().insert(completed);

                    EvalTrialEntity pending = new EvalTrialEntity();
                    pending.setId("etrial_2");
                    pending.setEvalRunId("erun_budget");
                    pending.setDraftCaseId("dc_budget_1");
                    pending.setVersionCaseId(vcId);
                    pending.setTrialIndex(2);
                    pending.setStatus(EvalTrialStatus.PENDING);
                    pending.setRunIds(List.of());
                    pending.setCreatedAt(NOW);
                    ctx.evalTrialMapper().insert(pending);

                    ctx.evalRunService().refreshRunSummary("erun_budget");

                    EvalTrialEntity reloadedPending = ctx.evalTrialMapper().selectById("etrial_2");
                    assertEquals(EvalTrialStatus.CANCELLED, reloadedPending.getStatus());

                    EvalRunEntity refreshed = ctx.evalRunMapper().selectById("erun_budget");
                    assertEquals(EvalRunStatus.BUDGET_EXCEEDED, refreshed.getStatus());
                    assertEquals(2, refreshed.getSummaryMetrics().completedTrials());
                    assertEquals(1.0, refreshed.getSummaryMetrics().casePassAtK());
                    assertEquals(0.0, refreshed.getSummaryMetrics().casePassPowK());
                });
    }

    @Test
    void listRunsReturnsDatasetRecommendedBaselineEvenOutsideCurrentPage() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_budget_baseline",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(ctx.jdbc(), "usr_bud_2", NOW);
                    DatasetResponse ds =
                            ctx.datasetService()
                                    .createDataset(
                                            admin,
                                            new DatasetCreateRequest(
                                                    "baseline_ds", "Baseline DS", null, List.of()));
                    ctx.datasetService()
                            .createCase(
                                    admin,
                                    ds.id(),
                                    new CaseCreateRequest(
                                            "c_base",
                                            "Base Case",
                                            "cat",
                                            EvalCaseSeverity.NORMAL,
                                            true,
                                            ContextSetup.EMPTY,
                                            List.of(EvalTurn.user("hi")),
                                            List.of(),
                                            ApprovalPolicy.EMPTY,
                                            List.of(),
                                            0));
                    DatasetVersionResponse ver =
                            ctx.datasetService().publishVersion(admin, ds.id(), null);

                    EvalRunEntity baseline = new EvalRunEntity();
                    baseline.setId("erun_baseline_old");
                    baseline.setName("Old Baseline");
                    baseline.setDatasetId(ds.id());
                    baseline.setDatasetVersionId(ver.id());
                    baseline.setBaseline(true);
                    baseline.setExecutionOverrides(ExecutionOverrides.EMPTY);
                    baseline.setJudgeConfig(JudgeConfig.EMPTY);
                    baseline.setTrialsPerCase(1);
                    baseline.setBudgetConfig(BudgetConfig.EMPTY);
                    baseline.setStatus(EvalRunStatus.COMPLETED);
                    baseline.setSummaryMetrics(RunSummaryMetrics.initial(1));
                    baseline.setTriggerSource(EvalTriggerSource.WEB);
                    baseline.setTriggeredBy(admin.user().id());
                    baseline.setCreatedAt(NOW.minusSeconds(3600));
                    baseline.setUpdatedAt(NOW.minusSeconds(3600));
                    ctx.evalRunMapper().insert(baseline);

                    EvalRunEntity latest = new EvalRunEntity();
                    latest.setId("erun_latest");
                    latest.setName("Latest Run");
                    latest.setDatasetId(ds.id());
                    latest.setDatasetVersionId(ver.id());
                    latest.setBaseline(false);
                    latest.setExecutionOverrides(ExecutionOverrides.EMPTY);
                    latest.setJudgeConfig(JudgeConfig.EMPTY);
                    latest.setTrialsPerCase(1);
                    latest.setBudgetConfig(BudgetConfig.EMPTY);
                    latest.setStatus(EvalRunStatus.COMPLETED);
                    latest.setSummaryMetrics(RunSummaryMetrics.initial(1));
                    latest.setTriggerSource(EvalTriggerSource.WEB);
                    latest.setTriggeredBy(admin.user().id());
                    latest.setCreatedAt(NOW);
                    latest.setUpdatedAt(NOW);
                    ctx.evalRunMapper().insert(latest);

                    EvalRunListResponse page1 =
                            ctx.evalRunService().listRuns(admin, ds.id(), 1, 1);

                    assertEquals(2, page1.total());
                    assertEquals(1, page1.items().size());
                    assertEquals("erun_latest", page1.items().getFirst().id());
                    assertNotNull(page1.recommendedBaseline());
                    assertEquals("erun_baseline_old", page1.recommendedBaseline().id());
                });
    }
}
