package com.athena.eval.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.athena.eval.entity.EvalDatasetEntity;
import com.athena.eval.entity.EvalDatasetVersionEntity;
import com.athena.eval.entity.EvalGraderResultEntity;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.mapper.EvalDatasetMapper;
import com.athena.eval.mapper.EvalDatasetVersionMapper;
import com.athena.eval.mapper.EvalGraderResultMapper;
import com.athena.eval.mapper.EvalRunMapper;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.mapper.EvalVersionCaseMapper;
import com.athena.eval.model.EvalModels.EvalCostReportResponse;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.security.model.UserRole;
import java.io.StringReader;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.xml.sax.InputSource;

class EvalReportServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-11T05:00:00Z");

    private EvalRunService runService;
    private EvalDatasetMapper datasetMapper;
    private EvalDatasetVersionMapper versionMapper;
    private EvalRunMapper evalRunMapper;
    private EvalTrialMapper evalTrialMapper;
    private EvalVersionCaseMapper versionCaseMapper;
    private EvalGraderResultMapper graderResultMapper;
    private EvalReportService reportService;
    private AuthContext admin;

    @BeforeEach
    void setUp() {
        runService = mock(EvalRunService.class);
        datasetMapper = mock(EvalDatasetMapper.class);
        versionMapper = mock(EvalDatasetVersionMapper.class);
        evalRunMapper = mock(EvalRunMapper.class);
        evalTrialMapper = mock(EvalTrialMapper.class);
        versionCaseMapper = mock(EvalVersionCaseMapper.class);
        graderResultMapper = mock(EvalGraderResultMapper.class);
        reportService =
                new EvalReportService(
                        runService,
                        datasetMapper,
                        versionMapper,
                        evalRunMapper,
                        evalTrialMapper,
                        versionCaseMapper,
                        graderResultMapper,
                        Clock.fixed(NOW, ZoneOffset.UTC));
        admin =
                new AuthContext(
                        new AuthUser(
                                "usr_admin",
                                "admin@athena.local",
                                "Admin",
                                "active",
                                UserRole.SUPER_ADMIN,
                                "local",
                                null,
                                null,
                                NOW,
                                NOW),
                        "sess_auth");
    }

    @Test
    void generatesValidEscapedJUnitXmlAndMarkdownSummary() throws Exception {
        EvalRunEntity run = new EvalRunEntity();
        run.setId("erun_1");
        run.setName("PR #42 Regression");
        run.setDatasetId("eds_1");
        run.setDatasetVersionId("edv_1");
        run.setStatus("COMPLETED");
        run.setGitCommit("abc1234");
        run.setCreatedAt(NOW);
        run.setSummaryMetricsJson(
                Map.ofEntries(
                        Map.entry("total_trials", 3),
                        Map.entry("passed_trials", 1),
                        Map.entry("error_trials", 1),
                        Map.entry("pass_rate", 0.3333),
                        Map.entry("case_pass_at_k", 0.3333),
                        Map.entry("case_pass_pow_k", 0.3333),
                        Map.entry("mean_score", 0.5),
                        Map.entry("p50_latency_ms", 500),
                        Map.entry("p95_latency_ms", 1200),
                        Map.entry("total_input_tokens", 300),
                        Map.entry("total_output_tokens", 150),
                        Map.entry("total_cost_usd", new BigDecimal("0.0125"))));

        EvalDatasetEntity ds = new EvalDatasetEntity();
        ds.setId("eds_1");
        ds.setName("Core Suite");
        EvalDatasetVersionEntity ver = new EvalDatasetVersionEntity();
        ver.setId("edv_1");
        ver.setVersionNo(2);

        EvalTrialEntity t1 = trial("et1", "evc_1", 1, "COMPLETED", true, 500L, null);
        EvalTrialEntity t2 = trial("et2", "evc_2", 1, "COMPLETED", false, 800L, null);
        EvalTrialEntity t3 = trial("et3", "evc_3", 1, "FAILED", false, 1200L, "Err <xml> & \"quote\"");

        EvalVersionCaseEntity vc1 = vc("evc_1", "case_ok");
        EvalVersionCaseEntity vc2 = vc("evc_2", "case_fail");
        EvalVersionCaseEntity vc3 = vc("evc_3", "case_err");

        EvalGraderResultEntity gr = new EvalGraderResultEntity();
        gr.setId("es1");
        gr.setTrialId("et2");
        gr.setGraderType("rule");
        gr.setGraderName("contains_kw");
        gr.setScore(BigDecimal.ZERO);
        gr.setMaxScore(BigDecimal.ONE);
        gr.setPassed(false);
        gr.setReasoning("Missing <keyword> & 'tag'");

        when(runService.requireRun("erun_1")).thenReturn(run);
        when(datasetMapper.selectById("eds_1")).thenReturn(ds);
        when(versionMapper.selectById("edv_1")).thenReturn(ver);
        when(evalTrialMapper.selectList(any())).thenReturn(List.of(t1, t2, t3));
        when(versionCaseMapper.selectBatchIds(any())).thenReturn(List.of(vc1, vc2, vc3));
        when(graderResultMapper.selectList(any())).thenReturn(List.of(gr));

        String xml = reportService.generateJUnitXml(admin, "erun_1");
        Document doc =
                DocumentBuilderFactory.newInstance()
                        .newDocumentBuilder()
                        .parse(new InputSource(new StringReader(xml)));
        assertEquals(
                "3",
                doc.getDocumentElement().getAttribute("tests"));
        assertEquals(
                "1",
                doc.getDocumentElement().getAttribute("failures"));
        assertEquals(
                "1",
                doc.getDocumentElement().getAttribute("errors"));

        String md = reportService.generateMarkdownSummary(admin, "erun_1", 0.8);
        assertTrue(md.contains("PR #42 Regression"));
        assertTrue(md.contains("CI Gate (threshold 80.0%)**: FAILED"));
        assertTrue(md.contains("`case_fail`"));
        assertTrue(md.contains("`case_err`"));
    }

    @Test
    void aggregatesCostReportAcrossDaysAndDatasets() {
        EvalRunEntity r1 = new EvalRunEntity();
        r1.setId("erun_1");
        r1.setDatasetId("eds_1");
        r1.setCreatedAt(Instant.parse("2026-12-10T10:00:00Z"));
        r1.setSummaryMetricsJson(
                Map.of(
                        "total_trials", 4,
                        "completed_trials", 4,
                        "passed_trials", 3,
                        "total_input_tokens", 1000,
                        "total_output_tokens", 500,
                        "total_cost_usd", new BigDecimal("0.050000")));

        EvalRunEntity r2 = new EvalRunEntity();
        r2.setId("erun_2");
        r2.setDatasetId("eds_2");
        r2.setCreatedAt(Instant.parse("2026-12-11T02:00:00Z"));
        r2.setSummaryMetricsJson(
                Map.of(
                        "total_trials", 2,
                        "completed_trials", 2,
                        "passed_trials", 2,
                        "total_input_tokens", 400,
                        "total_output_tokens", 100,
                        "total_cost_usd", new BigDecimal("0.020000")));

        EvalDatasetEntity d1 = new EvalDatasetEntity();
        d1.setId("eds_1");
        d1.setName("Dataset A");
        EvalDatasetEntity d2 = new EvalDatasetEntity();
        d2.setId("eds_2");
        d2.setName("Dataset B");

        when(evalRunMapper.selectList(any())).thenReturn(List.of(r1, r2));
        when(datasetMapper.selectBatchIds(any())).thenReturn(List.of(d1, d2));

        EvalCostReportResponse report = reportService.getCostReport(admin, null, 30);
        assertEquals(2, report.runCount());
        assertEquals(6, report.trialCount());
        assertEquals(2000L, report.totalTokens());
        assertEquals(new BigDecimal("0.070000"), report.totalCostUsd());
        assertEquals(2, report.daily().size());
        assertEquals("2026-12-10", report.daily().get(0).date());
        assertEquals("eds_1", report.byDataset().get(0).datasetId());
    }

    private static EvalTrialEntity trial(
            String id,
            String vcId,
            int idx,
            String status,
            boolean passed,
            long latencyMs,
            String err) {
        EvalTrialEntity t = new EvalTrialEntity();
        t.setId(id);
        t.setEvalRunId("erun_1");
        t.setCaseId(vcId);
        t.setVersionCaseId(vcId);
        t.setTrialIndex(idx);
        t.setStatus(status);
        t.setFinalPassed(passed);
        t.setAutoScore(passed ? BigDecimal.ONE : BigDecimal.ZERO);
        t.setLatencyMs(latencyMs);
        t.setErrorMessage(err);
        return t;
    }

    private static EvalVersionCaseEntity vc(String id, String key) {
        EvalVersionCaseEntity vc = new EvalVersionCaseEntity();
        vc.setId(id);
        vc.setCaseKey(key);
        return vc;
    }
}
