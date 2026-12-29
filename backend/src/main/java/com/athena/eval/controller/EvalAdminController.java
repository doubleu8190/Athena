package com.athena.eval.controller;

import com.athena.eval.enums.EvalTrialStatus;
import com.athena.eval.enums.EvalTriggerSource;
import com.athena.eval.model.EvalModels.BaselineRequest;
import com.athena.eval.model.EvalModels.CaseCreateRequest;
import com.athena.eval.model.EvalModels.CaseListResponse;
import com.athena.eval.model.EvalModels.CaseResponse;
import com.athena.eval.model.EvalModels.DatasetCreateRequest;
import com.athena.eval.model.EvalModels.DatasetListResponse;
import com.athena.eval.model.EvalModels.DatasetPublishRequest;
import com.athena.eval.model.EvalModels.DatasetResponse;
import com.athena.eval.model.EvalModels.DatasetUpdateRequest;
import com.athena.eval.model.EvalModels.DatasetVersionResponse;
import com.athena.eval.model.EvalModels.EvalCostReportResponse;
import com.athena.eval.model.EvalModels.EvalRunCreateRequest;
import com.athena.eval.model.EvalModels.EvalRunListResponse;
import com.athena.eval.model.EvalModels.EvalRunResponse;
import com.athena.eval.model.EvalModels.EvalTrialDetailResponse;
import com.athena.eval.model.EvalModels.EvalTrialListResponse;
import com.athena.eval.model.EvalModels.HumanReviewRequest;
import com.athena.eval.model.EvalModels.RunComparison;
import com.athena.eval.model.EvalModels.SessionImportPreviewResponse;
import com.athena.eval.model.EvalModels.SessionImportRequest;
import com.athena.eval.model.EvalModels.SessionImportResponse;
import com.athena.eval.service.EvalDatasetExchangeService;
import com.athena.eval.service.EvalDatasetService;
import com.athena.eval.service.EvalReportService;
import com.athena.eval.service.EvalRunService;
import com.athena.eval.service.EvalSessionImportService;
import com.athena.security.filter.AuthPrecheckFilter;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Locale;

/** 评测系统管理后台 REST 控制器（仅超级管理员可访问）。 */
@RestController
@RequestMapping("/api/v1/admin/evals")
public class EvalAdminController {

    private final EvalDatasetService datasetService;
    private final EvalRunService runService;
    private final EvalDatasetExchangeService exchange;
    private final EvalSessionImportService sessionImportService;
    private final EvalReportService reportService;

    @Autowired
    public EvalAdminController(
            EvalDatasetService datasetService,
            EvalRunService runService,
            EvalDatasetExchangeService exchange,
            EvalSessionImportService sessionImportService,
            EvalReportService reportService) {
        this.datasetService = datasetService;
        this.runService = runService;
        this.exchange = exchange;
        this.sessionImportService = sessionImportService;
        this.reportService = reportService;
    }

    @GetMapping("/datasets")
    public DatasetListResponse listDatasets(
            HttpServletRequest request,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "page_size", defaultValue = "20") int pageSize,
            @RequestParam(name = "q", required = false) String q) {
        return datasetService.listDatasets(
                AuthPrecheckFilter.requireAuth(request), page, pageSize, q);
    }

    @PostMapping("/datasets")
    public ResponseEntity<DatasetResponse> createDataset(
            HttpServletRequest request, @RequestBody DatasetCreateRequest body) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(datasetService.createDataset(AuthPrecheckFilter.requireAuth(request), body));
    }

    @PostMapping("/datasets/import")
    public DatasetResponse importDataset(HttpServletRequest request, @RequestBody String document) {
        String contentType = request.getContentType();
        boolean isJson =
                contentType != null
                        && contentType.toLowerCase(Locale.ROOT).contains("application/json");
        return exchange.importDataset(AuthPrecheckFilter.requireAuth(request), document, isJson);
    }

    @GetMapping("/datasets/{dataset_id}/export")
    public ResponseEntity<String> exportDataset(
            HttpServletRequest request,
            @PathVariable("dataset_id") String datasetId,
            @RequestParam(name = "version_id", required = false) String versionId,
            @RequestParam(defaultValue = "json") String format) {
        String content =
                exchange.exportDataset(
                        AuthPrecheckFilter.requireAuth(request), datasetId, versionId, format);
        return ResponseEntity.ok()
                .contentType(
                        MediaType.parseMediaType(
                                ("yaml".equals(format) ? "application/yaml" : "application/json")
                                        + ";charset=UTF-8"))
                .body(content);
    }

    @GetMapping("/datasets/{dataset_id}")
    public DatasetResponse getDataset(
            HttpServletRequest request, @PathVariable("dataset_id") String datasetId) {
        return datasetService.getDataset(AuthPrecheckFilter.requireAuth(request), datasetId);
    }

    @PatchMapping("/datasets/{dataset_id}")
    public DatasetResponse updateDataset(
            HttpServletRequest request,
            @PathVariable("dataset_id") String datasetId,
            @RequestBody DatasetUpdateRequest body) {
        return datasetService.updateDataset(
                AuthPrecheckFilter.requireAuth(request), datasetId, body);
    }

    @DeleteMapping("/datasets/{dataset_id}")
    public ResponseEntity<Void> deleteDataset(
            HttpServletRequest request, @PathVariable("dataset_id") String datasetId) {
        datasetService.deleteDataset(AuthPrecheckFilter.requireAuth(request), datasetId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/datasets/{dataset_id}/publish")
    public ResponseEntity<DatasetVersionResponse> publishVersion(
            HttpServletRequest request,
            @PathVariable("dataset_id") String datasetId,
            @RequestBody(required = false) DatasetPublishRequest body) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(
                        datasetService.publishVersion(
                                AuthPrecheckFilter.requireAuth(request), datasetId, body));
    }

    @GetMapping("/datasets/{dataset_id}/cases")
    public CaseListResponse listCases(
            HttpServletRequest request, @PathVariable("dataset_id") String datasetId) {
        return datasetService.listCases(AuthPrecheckFilter.requireAuth(request), datasetId);
    }

    @PostMapping("/datasets/{dataset_id}/cases")
    public ResponseEntity<CaseResponse> createCase(
            HttpServletRequest request,
            @PathVariable("dataset_id") String datasetId,
            @Valid @RequestBody CaseCreateRequest body) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(
                        datasetService.createCase(
                                AuthPrecheckFilter.requireAuth(request), datasetId, body));
    }

    @PatchMapping("/cases/{case_id}")
    public CaseResponse updateCase(
            HttpServletRequest request,
            @PathVariable("case_id") String caseId,
            @Valid @RequestBody CaseCreateRequest body) {
        return datasetService.updateCase(AuthPrecheckFilter.requireAuth(request), caseId, body);
    }

    @DeleteMapping("/cases/{case_id}")
    public ResponseEntity<Void> deleteCase(
            HttpServletRequest request, @PathVariable("case_id") String caseId) {
        datasetService.deleteCase(AuthPrecheckFilter.requireAuth(request), caseId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/runs")
    public EvalRunListResponse listRuns(
            HttpServletRequest request,
            @RequestParam(name = "dataset_id", required = false) String datasetId,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "page_size", defaultValue = "20") int pageSize) {
        return runService.listRuns(
                AuthPrecheckFilter.requireAuth(request), datasetId, page, pageSize);
    }

    @PostMapping("/runs")
    public ResponseEntity<EvalRunResponse> createRun(
            HttpServletRequest request, @Valid @RequestBody EvalRunCreateRequest body) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(
                        runService.createRun(
                                AuthPrecheckFilter.requireAuth(request),
                                body,
                                EvalTriggerSource.WEB));
    }

    @GetMapping("/runs/{run_id}")
    public EvalRunResponse getRun(
            HttpServletRequest request, @PathVariable("run_id") String runId) {
        return runService.getRun(AuthPrecheckFilter.requireAuth(request), runId);
    }

    @PostMapping("/runs/{run_id}/cancel")
    public EvalRunResponse cancelRun(
            HttpServletRequest request, @PathVariable("run_id") String runId) {
        return runService.cancelRun(AuthPrecheckFilter.requireAuth(request), runId);
    }

    @PostMapping("/runs/{run_id}/baseline")
    public EvalRunResponse setBaseline(
            HttpServletRequest request,
            @PathVariable("run_id") String runId,
            @RequestBody BaselineRequest body) {
        return runService.setBaseline(
                AuthPrecheckFilter.requireAuth(request), runId, body.enabled());
    }

    @GetMapping("/runs/{run_id}/diff")
    public RunComparison compareRuns(
            HttpServletRequest request,
            @PathVariable("run_id") String runId,
            @RequestParam(name = "baseline", required = false) String baselineId) {
        return runService.compareRuns(AuthPrecheckFilter.requireAuth(request), runId, baselineId);
    }

    @GetMapping("/runs/{run_id}/trials")
    public EvalTrialListResponse listTrials(
            HttpServletRequest request,
            @PathVariable("run_id") String runId,
            @RequestParam(name = "status", required = false) EvalTrialStatus status,
            @RequestParam(name = "review_status", required = false) String reviewStatus,
            @RequestParam(name = "auto_passed", required = false) Boolean autoPassed,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "page_size", defaultValue = "50") int pageSize) {
        return runService.listTrials(
                AuthPrecheckFilter.requireAuth(request),
                runId,
                status,
                reviewStatus,
                autoPassed,
                page,
                pageSize);
    }

    @GetMapping("/trials/{trial_id}")
    public EvalTrialDetailResponse getTrialDetail(
            HttpServletRequest request, @PathVariable("trial_id") String trialId) {
        return runService.getTrialDetail(AuthPrecheckFilter.requireAuth(request), trialId);
    }

    /** 提交单条已完成 Trial 的人工复核结果并返回更新后的 Trial 详情。 */
    @PostMapping("/trials/{trial_id}/review")
    public EvalTrialDetailResponse submitHumanReview(
            HttpServletRequest request,
            @PathVariable("trial_id") String trialId,
            @Valid @RequestBody HumanReviewRequest body) {
        return runService.submitHumanReview(AuthPrecheckFilter.requireAuth(request), trialId, body);
    }

    /** 预览指定线上会话脱敏后转为用例草稿的内容、建议评分器与脱敏命中统计。 */
    @GetMapping("/sessions/{session_id}/import-preview")
    public SessionImportPreviewResponse previewSessionImport(
            HttpServletRequest request, @PathVariable("session_id") String sessionId) {
        return sessionImportService.previewSessionImport(
                AuthPrecheckFilter.requireAuth(request), sessionId);
    }

    /** 将指定线上会话脱敏后导入为目标评测集下的用例草稿。 */
    @PostMapping("/datasets/{dataset_id}/cases/import-session")
    public ResponseEntity<SessionImportResponse> importSessionAsCase(
            HttpServletRequest request,
            @PathVariable("dataset_id") String datasetId,
            @Valid @RequestBody SessionImportRequest body) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(
                        sessionImportService.importSessionAsCase(
                                AuthPrecheckFilter.requireAuth(request), datasetId, body));
    }

    /** 查询指定时间窗口内的评测成本与用量统计，可按评测集过滤。 */
    @GetMapping("/reports/costs")
    public EvalCostReportResponse getCostReport(
            HttpServletRequest request,
            @RequestParam(name = "dataset_id", required = false) String datasetId,
            @RequestParam(name = "days", defaultValue = "30") int days) {
        return reportService.getCostReport(
                AuthPrecheckFilter.requireAuth(request), datasetId, days);
    }

    /** 导出 EvalRun 的 JUnit XML 报告，终态 Trial 对应测试用例，失败与错误分别映射为 failure 与 error。 */
    @GetMapping("/runs/{run_id}/report.xml")
    public ResponseEntity<String> exportJUnitXml(
            HttpServletRequest request, @PathVariable("run_id") String runId) {
        String xml = reportService.generateJUnitXml(AuthPrecheckFilter.requireAuth(request), runId);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/xml;charset=UTF-8"))
                .body(xml);
    }

    /** 导出 EvalRun 的 Markdown 摘要，可选传入 gate_pass_rate 输出 CI 门禁判定行。 */
    @GetMapping("/runs/{run_id}/report.md")
    public ResponseEntity<String> exportMarkdownSummary(
            HttpServletRequest request,
            @PathVariable("run_id") String runId,
            @RequestParam(name = "gate_pass_rate", required = false) Double gatePassRate) {
        String markdown =
                reportService.generateMarkdownSummary(
                        AuthPrecheckFilter.requireAuth(request), runId, gatePassRate);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("text/markdown;charset=UTF-8"))
                .body(markdown);
    }
}
