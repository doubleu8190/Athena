package com.athena.eval.grader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.eval.EvalIntegrationTestSupport;
import com.athena.eval.EvalIntegrationTestSupport.EvalContext;
import com.athena.eval.entity.EvalGraderResultEntity;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.enums.EvalCaseSeverity;
import com.athena.eval.enums.EvalGraderRule;
import com.athena.eval.enums.EvalGraderType;
import com.athena.eval.enums.EvalRunStatus;
import com.athena.eval.enums.EvalTrialStatus;
import com.athena.eval.enums.EvalTriggerSource;
import com.athena.eval.grader.EvalGraderEngine.GradingOutcome;
import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.athena.eval.model.EvalCaseModels.ContextSetup;
import com.athena.eval.model.EvalCaseModels.EvalCasePayload;
import com.athena.eval.model.EvalCaseModels.EvalTurn;
import com.athena.eval.model.EvalCaseModels.GraderSpec;
import com.athena.eval.model.EvalModels.CaseCreateRequest;
import com.athena.eval.model.EvalModels.DatasetCreateRequest;
import com.athena.eval.model.EvalModels.DatasetResponse;
import com.athena.eval.model.EvalModels.DatasetVersionResponse;
import com.athena.eval.model.EvalRunModels.BudgetConfig;
import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.athena.eval.model.EvalRunModels.JudgeConfig;
import com.athena.eval.model.EvalRunModels.RunSummaryMetrics;
import com.athena.llm.model.LlmModels.ModelProfileResponse;
import com.athena.security.model.AuthContext;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class EvalGraderEngineTest {

    @Test
    void marksGraderErrorWhenLlmJudgeFails() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_grader_fail",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(
                                    ctx.jdbc(), "usr_grader_1", EvalIntegrationTestSupport.DEFAULT_NOW);
                    String trialId = seedTrialForGrading(ctx, admin, "etrial_grader_fail");

                    EvalCasePayload payload =
                            new EvalCasePayload(
                                    null,
                                    "case_judge_fail",
                                    "Judge Fail",
                                    "cat",
                                    EvalCaseSeverity.NORMAL,
                                    ContextSetup.EMPTY,
                                    List.of(EvalTurn.user("hi")),
                                    List.of(),
                                    ApprovalPolicy.EMPTY,
                                    List.of(
                                            new GraderSpec(
                                                    EvalGraderType.LLM_JUDGE,
                                                    "judge_1",
                                                    1.0,
                                                    null,
                                                    null,
                                                    "missing_profile_id",
                                                    "检查准确性",
                                                    null,
                                                    0.7)));
                    TrialEvidence evidence =
                            new TrialEvidence(
                                    trialId,
                                    List.of("hi"),
                                    "hello",
                                    List.of(),
                                    100L,
                                    10,
                                    5,
                                    payload,
                                    new JudgeConfig("missing_profile_id"),
                                    null);

                    GradingOutcome outcome = ctx.graderEngine().evaluateAndPersist(evidence);

                    assertTrue(outcome.hasGraderError());
                    assertFalse(outcome.autoPassed());
                    assertNotNull(outcome.graderErrorMessage());
                    assertTrue(outcome.graderErrorMessage().contains("llm_model_profile_not_found"));

                    List<EvalGraderResultEntity> persisted =
                            ctx.graderResultMapper()
                                    .selectList(
                                            new LambdaQueryWrapper<EvalGraderResultEntity>()
                                                    .eq(EvalGraderResultEntity::getTrialId, trialId));
                    assertEquals(1, persisted.size());
                    assertTrue(persisted.getFirst().getEvidence().hasGraderError());
                });
    }

    @Test
    void marksGraderErrorWhenLlmJudgeReturnsEmptyJsonObject() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_grader_empty",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(
                                    ctx.jdbc(), "usr_grader_2", EvalIntegrationTestSupport.DEFAULT_NOW);
                    ModelProfileResponse profile =
                            EvalIntegrationTestSupport.seedDefaultModelProfile(
                                    ctx, admin, "Judge Profile");
                    String trialId = seedTrialForGrading(ctx, admin, "etrial_grader_empty");
                    ctx.openAiServer().enqueueJson("{}", 10, 2, 12);

                    EvalCasePayload payload =
                            new EvalCasePayload(
                                    null,
                                    "case_empty_json",
                                    "Empty JSON",
                                    "cat",
                                    EvalCaseSeverity.NORMAL,
                                    ContextSetup.EMPTY,
                                    List.of(EvalTurn.user("hi")),
                                    List.of(),
                                    ApprovalPolicy.EMPTY,
                                    List.of(
                                            new GraderSpec(
                                                    EvalGraderType.LLM_JUDGE,
                                                    "judge_empty",
                                                    1.0,
                                                    null,
                                                    null,
                                                    profile.id(),
                                                    "检查准确性",
                                                    null,
                                                    0.7)));
                    TrialEvidence evidence =
                            new TrialEvidence(
                                    trialId,
                                    List.of("hi"),
                                    "hello",
                                    List.of(),
                                    100L,
                                    10,
                                    5,
                                    payload,
                                    new JudgeConfig(profile.id()),
                                    null);

                    GradingOutcome outcome = ctx.graderEngine().evaluateAndPersist(evidence);

                    assertTrue(outcome.hasGraderError());
                    assertFalse(outcome.autoPassed());
                    assertEquals(1, outcome.results().size());
                    assertTrue(outcome.graderErrorMessage().contains("llm_judge_missing_numeric_score"));
                    assertEquals(10, outcome.results().getFirst().getEvidence().safeInputTokens());
                    assertEquals(2, outcome.results().getFirst().getEvidence().safeOutputTokens());
                });
    }

    @Test
    void marksGraderErrorWhenLlmJudgeScoreIsOutOfRange() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_grader_range",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(
                                    ctx.jdbc(), "usr_grader_3", EvalIntegrationTestSupport.DEFAULT_NOW);
                    ModelProfileResponse profile =
                            EvalIntegrationTestSupport.seedDefaultModelProfile(
                                    ctx, admin, "Judge Range Profile");
                    String trialId = seedTrialForGrading(ctx, admin, "etrial_grader_range");
                    ctx.openAiServer().enqueueJson("{\"score\": 100, \"passed\": true}", 8, 4, 12);

                    EvalCasePayload payload =
                            new EvalCasePayload(
                                    null,
                                    "case_out_of_range",
                                    "Out of range",
                                    "cat",
                                    EvalCaseSeverity.NORMAL,
                                    ContextSetup.EMPTY,
                                    List.of(EvalTurn.user("hi")),
                                    List.of(),
                                    ApprovalPolicy.EMPTY,
                                    List.of(
                                            new GraderSpec(
                                                    EvalGraderType.LLM_JUDGE,
                                                    "judge_range",
                                                    1.0,
                                                    null,
                                                    null,
                                                    profile.id(),
                                                    "检查准确性",
                                                    null,
                                                    0.7)));
                    TrialEvidence evidence =
                            new TrialEvidence(
                                    trialId,
                                    List.of("hi"),
                                    "hello",
                                    List.of(),
                                    100L,
                                    10,
                                    5,
                                    payload,
                                    new JudgeConfig(profile.id()),
                                    null);

                    GradingOutcome outcome = ctx.graderEngine().evaluateAndPersist(evidence);

                    assertTrue(outcome.hasGraderError());
                    assertFalse(outcome.autoPassed());
                    assertTrue(outcome.graderErrorMessage().contains("llm_judge_score_out_of_range"));
                });
    }

    private static String seedTrialForGrading(
            EvalContext ctx, AuthContext admin, String trialId) {
        DatasetResponse ds =
                ctx.datasetService()
                        .createDataset(
                                admin,
                                new DatasetCreateRequest(
                                        "grader_ds_" + trialId, "Grader DS", null, List.of()));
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
                                List.of(
                                        GraderSpec.rule(
                                                "g1",
                                                EvalGraderRule.CONTAINS_KEYWORDS,
                                                Map.of("keywords", List.of("hello")))),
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
        run.setId("erun_" + trialId);
        run.setName("Grader Run");
        run.setDatasetId(ds.id());
        run.setDatasetVersionId(ver.id());
        run.setBaseline(false);
        run.setExecutionOverrides(ExecutionOverrides.EMPTY);
        run.setJudgeConfig(JudgeConfig.EMPTY);
        run.setTrialsPerCase(1);
        run.setBudgetConfig(BudgetConfig.EMPTY);
        run.setStatus(EvalRunStatus.RUNNING);
        run.setSummaryMetrics(RunSummaryMetrics.initial(1));
        run.setTriggerSource(EvalTriggerSource.WEB);
        run.setTriggeredBy(admin.user().id());
        run.setCreatedAt(now);
        run.setUpdatedAt(now);
        ctx.evalRunMapper().insert(run);

        EvalTrialEntity trial = new EvalTrialEntity();
        trial.setId(trialId);
        trial.setEvalRunId(run.getId());
        trial.setDraftCaseId("dc_" + trialId);
        trial.setVersionCaseId(vcId);
        trial.setTrialIndex(1);
        trial.setStatus(EvalTrialStatus.AWAITING_GRADING);
        trial.setRunIds(List.of());
        trial.setCreatedAt(now);
        ctx.evalTrialMapper().insert(trial);
        return trialId;
    }
}
