package com.athena.eval.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.eval.EvalIntegrationTestSupport;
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
import com.athena.eval.model.EvalCaseModels.EvalCasePayload;
import com.athena.eval.model.EvalModels.EvalCostReportResponse;
import com.athena.eval.model.EvalRunModels.BudgetConfig;
import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.athena.eval.model.EvalRunModels.JudgeConfig;
import com.athena.eval.model.EvalRunModels.RunSummaryMetrics;
import com.athena.eval.model.GraderEvidence;
import com.athena.security.model.AuthContext;
import java.io.StringReader;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;

class EvalReportServiceTest {

    private static final Instant NOW = EvalIntegrationTestSupport.DEFAULT_NOW;

    @Test
    void generatesValidEscapedJUnitXmlAndMarkdownSummary() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_report_export",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(ctx.jdbc(), "usr_rep_1", NOW);

                    EvalDatasetEntity dataset = new EvalDatasetEntity();
                    dataset.setId("eds_1");
                    dataset.setSlug("core_qa");
                    dataset.setName("Core QA");
                    dataset.setLatestVersionNo(2);
                    dataset.setDraftDirty(false);
                    dataset.setTags(List.of());
                    dataset.setCreatedBy(admin.user().id());
                    dataset.setCreatedAt(NOW);
                    dataset.setUpdatedAt(NOW);
                    ctx.datasetMapper().insert(dataset);

                    EvalDatasetVersionEntity version = new EvalDatasetVersionEntity();
                    version.setId("edv_2");
                    version.setDatasetId("eds_1");
                    version.setVersionNo(2);
                    version.setSnapshotSha256("sha256_edv_2");
                    version.setCaseCount(3);
                    version.setCreatedBy(admin.user().id());
                    version.setCreatedAt(NOW);
                    ctx.versionMapper().insert(version);

                    insertVersionCase(ctx.versionCaseMapper(), "evc_1", "edv_2", "case_pass", "Pass Case", 1);
                    insertVersionCase(ctx.versionCaseMapper(), "evc_2", "edv_2", "case_fail", "Fail Case", 2);
                    insertVersionCase(ctx.versionCaseMapper(), "evc_3", "edv_2", "case_err", "Error Case", 3);

                    EvalRunEntity run = new EvalRunEntity();
                    run.setId("erun_1");
                    run.setName("PR #42 Regression");
                    run.setDatasetId("eds_1");
                    run.setDatasetVersionId("edv_2");
                    run.setBaseline(false);
                    run.setExecutionOverrides(ExecutionOverrides.EMPTY);
                    run.setJudgeConfig(JudgeConfig.EMPTY);
                    run.setTrialsPerCase(1);
                    run.setBudgetConfig(BudgetConfig.EMPTY);
                    run.setStatus(EvalRunStatus.COMPLETED);
                    run.setSummaryMetrics(
                            new RunSummaryMetrics(
                                    3,
                                    3,
                                    1,
                                    1,
                                    1,
                                    0.3333,
                                    3,
                                    0.3333,
                                    0.3333,
                                    0.3333,
                                    1200L,
                                    1500L,
                                    500L,
                                    250L,
                                    new BigDecimal("0.012300")));
                    run.setTriggerSource(EvalTriggerSource.CI);
                    run.setTriggeredBy(admin.user().id());
                    run.setCreatedAt(NOW);
                    run.setUpdatedAt(NOW);
                    ctx.evalRunMapper().insert(run);

                    EvalTrialEntity t1 = new EvalTrialEntity();
                    t1.setId("et_1");
                    t1.setEvalRunId("erun_1");
                    t1.setDraftCaseId("dc_evc_1");
                    t1.setVersionCaseId("evc_1");
                    t1.setTrialIndex(1);
                    t1.setStatus(EvalTrialStatus.COMPLETED);
                    t1.setAutoScore(BigDecimal.ONE);
                    t1.setAutoPassed(true);
                    t1.setFinalPassed(true);
                    t1.setLatencyMs(500L);
                    t1.setRunIds(List.of());
                    t1.setCreatedAt(NOW);
                    ctx.evalTrialMapper().insert(t1);

                    EvalTrialEntity t2 = new EvalTrialEntity();
                    t2.setId("et_2");
                    t2.setEvalRunId("erun_1");
                    t2.setDraftCaseId("dc_evc_2");
                    t2.setVersionCaseId("evc_2");
                    t2.setTrialIndex(1);
                    t2.setStatus(EvalTrialStatus.COMPLETED);
                    t2.setAutoScore(BigDecimal.ZERO);
                    t2.setAutoPassed(false);
                    t2.setFinalPassed(false);
                    t2.setLatencyMs(800L);
                    t2.setRunIds(List.of());
                    t2.setCreatedAt(NOW.plusSeconds(1));
                    ctx.evalTrialMapper().insert(t2);

                    EvalTrialEntity t3 = new EvalTrialEntity();
                    t3.setId("et_3");
                    t3.setEvalRunId("erun_1");
                    t3.setDraftCaseId("dc_evc_3");
                    t3.setVersionCaseId("evc_3");
                    t3.setTrialIndex(1);
                    t3.setStatus(EvalTrialStatus.FAILED);
                    t3.setAutoScore(BigDecimal.ZERO);
                    t3.setAutoPassed(false);
                    t3.setFinalPassed(false);
                    t3.setErrorMessage("Err <xml> & \"quote\"");
                    t3.setLatencyMs(1200L);
                    t3.setRunIds(List.of());
                    t3.setCreatedAt(NOW.plusSeconds(2));
                    ctx.evalTrialMapper().insert(t3);

                    EvalGraderResultEntity failedGrader = new EvalGraderResultEntity();
                    failedGrader.setId("escore_fail");
                    failedGrader.setTrialId("et_2");
                    failedGrader.setGraderName("contains_check");
                    failedGrader.setGraderType(EvalGraderType.RULE);
                    failedGrader.setScore(BigDecimal.ZERO);
                    failedGrader.setMaxScore(BigDecimal.ONE);
                    failedGrader.setPassed(false);
                    failedGrader.setReasoning("Missing <keyword> & 'tag'");
                    failedGrader.setEvidence(GraderEvidence.EMPTY);
                    failedGrader.setCreatedAt(NOW);
                    ctx.graderResultMapper().insert(failedGrader);

                    String xml = ctx.reportService().generateJUnitXml(admin, "erun_1");
                    Document doc =
                            DocumentBuilderFactory.newInstance()
                                    .newDocumentBuilder()
                                    .parse(new InputSource(new StringReader(xml)));
                    Element suite = doc.getDocumentElement();
                    assertEquals("testsuites", suite.getTagName());
                    assertEquals("3", suite.getAttribute("tests"));
                    assertEquals("1", suite.getAttribute("failures"));
                    assertEquals("1", suite.getAttribute("errors"));

                    String md = ctx.reportService().generateMarkdownSummary(admin, "erun_1", 0.8);
                    assertTrue(md.contains("PR #42 Regression"));
                    assertTrue(md.contains("CI Gate (threshold 80.0%)**: FAILED"));
                    assertTrue(md.contains("`case_fail`"));
                    assertTrue(md.contains("`case_err`"));
                });
    }

    @Test
    void aggregatesCostReportAcrossDaysAndDatasets() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_report_cost",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(ctx.jdbc(), "usr_rep_2", NOW);

                    insertDatasetAndVersion(ctx, admin.user().id(), "eds_1", "ds_one", "Dataset One", "edv_1");
                    insertDatasetAndVersion(ctx, admin.user().id(), "eds_2", "ds_two", "Dataset Two", "edv_2");

                    EvalRunEntity run1 = new EvalRunEntity();
                    run1.setId("erun_1");
                    run1.setName("Run 1");
                    run1.setDatasetId("eds_1");
                    run1.setDatasetVersionId("edv_1");
                    run1.setBaseline(false);
                    run1.setExecutionOverrides(ExecutionOverrides.EMPTY);
                    run1.setJudgeConfig(JudgeConfig.EMPTY);
                    run1.setTrialsPerCase(1);
                    run1.setBudgetConfig(BudgetConfig.EMPTY);
                    run1.setStatus(EvalRunStatus.COMPLETED);
                    run1.setSummaryMetrics(
                            new RunSummaryMetrics(
                                    4,
                                    4,
                                    3,
                                    1,
                                    0,
                                    0.75,
                                    4,
                                    0.75,
                                    0.75,
                                    0.75,
                                    1000L,
                                    1200L,
                                    1000L,
                                    500L,
                                    new BigDecimal("0.050000")));
                    run1.setTriggerSource(EvalTriggerSource.WEB);
                    run1.setTriggeredBy(admin.user().id());
                    run1.setCreatedAt(Instant.parse("2026-12-10T10:00:00Z"));
                    run1.setUpdatedAt(Instant.parse("2026-12-10T10:00:00Z"));
                    ctx.evalRunMapper().insert(run1);

                    EvalRunEntity run2 = new EvalRunEntity();
                    run2.setId("erun_2");
                    run2.setName("Run 2");
                    run2.setDatasetId("eds_2");
                    run2.setDatasetVersionId("edv_2");
                    run2.setBaseline(false);
                    run2.setExecutionOverrides(ExecutionOverrides.EMPTY);
                    run2.setJudgeConfig(JudgeConfig.EMPTY);
                    run2.setTrialsPerCase(1);
                    run2.setBudgetConfig(BudgetConfig.EMPTY);
                    run2.setStatus(EvalRunStatus.COMPLETED);
                    run2.setSummaryMetrics(
                            new RunSummaryMetrics(
                                    2,
                                    2,
                                    2,
                                    0,
                                    0,
                                    1.0,
                                    2,
                                    1.0,
                                    1.0,
                                    1.0,
                                    500L,
                                    600L,
                                    300L,
                                    200L,
                                    new BigDecimal("0.020000")));
                    run2.setTriggerSource(EvalTriggerSource.WEB);
                    run2.setTriggeredBy(admin.user().id());
                    run2.setCreatedAt(Instant.parse("2026-12-11T10:00:00Z"));
                    run2.setUpdatedAt(Instant.parse("2026-12-11T10:00:00Z"));
                    ctx.evalRunMapper().insert(run2);

                    EvalCostReportResponse report = ctx.reportService().getCostReport(admin, null, 7);

                    assertEquals(2, report.runCount());
                    assertEquals(6, report.trialCount());
                    assertEquals(2000L, report.totalTokens());
                    assertEquals(new BigDecimal("0.070000"), report.totalCostUsd());
                    assertEquals(2, report.daily().size());
                    assertEquals("2026-12-10", report.daily().get(0).date());
                    assertEquals("2026-12-11", report.daily().get(1).date());
                    assertEquals(0.75, report.daily().get(0).passRate());
                    assertEquals(1.0, report.daily().get(1).passRate());
                    assertEquals(2, report.byDataset().size());
                    assertEquals("eds_1", report.byDataset().get(0).datasetId());
                    assertEquals("Dataset One", report.byDataset().get(0).datasetName());

                    EvalCostReportResponse filtered = ctx.reportService().getCostReport(admin, "eds_1", 7);
                    assertEquals(1, filtered.runCount());
                    assertEquals(4, filtered.trialCount());
                    assertEquals(new BigDecimal("0.050000"), filtered.totalCostUsd());
                    assertEquals(1, filtered.daily().size());
                });
    }

    private static void insertVersionCase(
            com.athena.eval.mapper.EvalVersionCaseMapper mapper,
            String id,
            String versionId,
            String caseKey,
            String title,
            int sortOrder) {
        EvalVersionCaseEntity vc = new EvalVersionCaseEntity();
        vc.setId(id);
        vc.setDatasetVersionId(versionId);
        vc.setDraftCaseId("dc_" + id);
        vc.setCaseKey(caseKey);
        vc.setTitle(title);
        vc.setCategory("qa");
        vc.setSeverity(EvalCaseSeverity.NORMAL);
        vc.setSortOrder(sortOrder);
        vc.setPayload(EvalCasePayload.EMPTY);
        mapper.insert(vc);
    }

    private static void insertDatasetAndVersion(
            EvalIntegrationTestSupport.EvalContext ctx,
            String userId,
            String dsId,
            String slug,
            String name,
            String versionId) {
        EvalDatasetEntity ds = new EvalDatasetEntity();
        ds.setId(dsId);
        ds.setSlug(slug);
        ds.setName(name);
        ds.setLatestVersionNo(1);
        ds.setDraftDirty(false);
        ds.setTags(List.of());
        ds.setCreatedBy(userId);
        ds.setCreatedAt(NOW);
        ds.setUpdatedAt(NOW);
        ctx.datasetMapper().insert(ds);

        EvalDatasetVersionEntity ver = new EvalDatasetVersionEntity();
        ver.setId(versionId);
        ver.setDatasetId(dsId);
        ver.setVersionNo(1);
        ver.setSnapshotSha256("sha_" + versionId);
        ver.setCaseCount(1);
        ver.setCreatedBy(userId);
        ver.setCreatedAt(NOW);
        ctx.versionMapper().insert(ver);
    }
}
