package com.athena.eval.controller;

import com.athena.eval.model.EvalModels.CaseCreateRequest;
import com.athena.eval.model.EvalModels.CaseListResponse;
import com.athena.eval.model.EvalModels.CaseResponse;
import com.athena.eval.model.EvalModels.CaseUpdateRequest;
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
import com.athena.eval.model.EvalModels.SessionImportPreviewRequest;
import com.athena.eval.model.EvalModels.SessionImportPreviewResponse;
import com.athena.eval.model.EvalModels.SessionImportRequest;
import com.athena.eval.model.EvalModels.SessionImportResponse;
import com.athena.eval.service.EvalDatasetService;
import com.athena.eval.service.EvalReportService;
import com.athena.eval.service.EvalRunService;
import com.athena.eval.service.EvalSessionImportService;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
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

/**
 * 评测系统管理后台 REST 控制器（仅超级管理员可访问）。
 */
@RestController
@RequestMapping("/api/v1/admin/evals")
public class EvalAdminController {

    private final EvalDatasetService datasetService;
    private final EvalRunService runService;
    private final EvalSessionImportService sessionImportService;
    private final EvalReportService reportService;

    @Autowired
    public EvalAdminController(
            EvalDatasetService datasetService,
            EvalRunService runService,
            EvalSessionImportService sessionImportService,
            EvalReportService reportService) {
        this.datasetService = datasetService;
        this.runService = runService;
        this.sessionImportService = sessionImportService;
        this.reportService = reportService;
    }

    @GetMapping("/datasets")
    public DatasetListResponse listDatasets(
            HttpServletRequest request,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "page_size", defaultValue = "20") int pageSize,
            @RequestParam(name = "q", required = false) String q) {
        return datasetService.listDatasets(requireAuth(request), page, pageSize, q);
    }

    @PostMapping("/datasets")
    public ResponseEntity<DatasetResponse> createDataset(
            HttpServletRequest request, @RequestBody DatasetCreateRequest body) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(datasetService.createDataset(requireAuth(request), body));
    }

    @GetMapping("/datasets/{dataset_id}")
    public DatasetResponse getDataset(
            HttpServletRequest request, @PathVariable("dataset_id") String datasetId) {
        return datasetService.getDataset(requireAuth(request), datasetId);
    }

    @PatchMapping("/datasets/{dataset_id}")
    public DatasetResponse updateDataset(
            HttpServletRequest request,
            @PathVariable("dataset_id") String datasetId,
            @RequestBody DatasetUpdateRequest body) {
        return datasetService.updateDataset(requireAuth(request), datasetId, body);
    }

    @DeleteMapping("/datasets/{dataset_id}")
    public ResponseEntity<Void> deleteDataset(
            HttpServletRequest request, @PathVariable("dataset_id") String datasetId) {
        datasetService.deleteDataset(requireAuth(request), datasetId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/datasets/{dataset_id}/publish")
    public ResponseEntity<DatasetVersionResponse> publishVersion(
            HttpServletRequest request,
            @PathVariable("dataset_id") String datasetId,
            @RequestBody(required = false) DatasetPublishRequest body) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(datasetService.publishVersion(requireAuth(request), datasetId, body));
    }

    @GetMapping("/datasets/{dataset_id}/cases")
    public CaseListResponse listCases(
            HttpServletRequest request, @PathVariable("dataset_id") String datasetId) {
        return datasetService.listCases(requireAuth(request), datasetId);
    }

    @PostMapping("/datasets/{dataset_id}/cases")
    public ResponseEntity<CaseResponse> createCase(
            HttpServletRequest request,
            @PathVariable("dataset_id") String datasetId,
            @RequestBody CaseCreateRequest body) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(datasetService.createCase(requireAuth(request), datasetId, body));
    }

    @PatchMapping("/cases/{case_id}")
    public CaseResponse updateCase(
            HttpServletRequest request,
            @PathVariable("case_id") String caseId,
            @RequestBody CaseUpdateRequest body) {
        return datasetService.updateCase(requireAuth(request), caseId, body);
    }

    @DeleteMapping("/cases/{case_id}")
    public ResponseEntity<Void> deleteCase(
            HttpServletRequest request, @PathVariable("case_id") String caseId) {
        datasetService.deleteCase(requireAuth(request), caseId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/runs")
    public EvalRunListResponse listRuns(
            HttpServletRequest request,
            @RequestParam(name = "dataset_id", required = false) String datasetId,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "page_size", defaultValue = "20") int pageSize) {
        return runService.listRuns(requireAuth(request), datasetId, page, pageSize);
    }

    @PostMapping("/runs")
    public ResponseEntity<EvalRunResponse> createRun(
            HttpServletRequest request, @RequestBody EvalRunCreateRequest body) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(runService.createRun(requireAuth(request), body, "web"));
    }

    @GetMapping("/runs/{run_id}")
    public EvalRunResponse getRun(
            HttpServletRequest request, @PathVariable("run_id") String runId) {
        return runService.getRun(requireAuth(request), runId);
    }

    @PostMapping("/runs/{run_id}/cancel")
    public EvalRunResponse cancelRun(
            HttpServletRequest request, @PathVariable("run_id") String runId) {
        return runService.cancelRun(requireAuth(request), runId);
    }

    @GetMapping("/runs/{run_id}/trials")
    public EvalTrialListResponse listTrials(
            HttpServletRequest request,
            @PathVariable("run_id") String runId,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "review_status", required = false) String reviewStatus,
            @RequestParam(name = "auto_passed", required = false) Boolean autoPassed,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "page_size", defaultValue = "50") int pageSize) {
        return runService.listTrials(
                requireAuth(request), runId, status, reviewStatus, autoPassed, page, pageSize);
    }

    @GetMapping("/trials/{trial_id}")
    public EvalTrialDetailResponse getTrialDetail(
            HttpServletRequest request, @PathVariable("trial_id") String trialId) {
        return runService.getTrialDetail(requireAuth(request), trialId);
    }

    @PostMapping("/trials/{trial_id}/human-review")
    public EvalTrialDetailResponse submitHumanReview(
            HttpServletRequest request,
            @PathVariable("trial_id") String trialId,
            @RequestBody HumanReviewRequest body) {
        return runService.submitHumanReview(requireAuth(request), trialId, body);
    }

    @PostMapping("/sessions/preview")
    public SessionImportPreviewResponse previewSessionImport(
            HttpServletRequest request, @RequestBody SessionImportPreviewRequest body) {
        String sessionId = body != null ? body.sessionId() : null;
        return sessionImportService.previewSessionImport(requireAuth(request), sessionId);
    }

    @PostMapping("/datasets/{dataset_id}/import-session")
    public ResponseEntity<SessionImportResponse> importSessionAsCase(
            HttpServletRequest request,
            @PathVariable("dataset_id") String datasetId,
            @RequestBody SessionImportRequest body) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(
                        sessionImportService.importSessionAsCase(
                                requireAuth(request), datasetId, body));
    }

    @GetMapping("/reports/cost")
    public EvalCostReportResponse getCostReport(
            HttpServletRequest request,
            @RequestParam(name = "dataset_id", required = false) String datasetId,
            @RequestParam(name = "days", defaultValue = "30") int days) {
        return reportService.getCostReport(requireAuth(request), datasetId, days);
    }

    @GetMapping("/runs/{run_id}/report")
    public ResponseEntity<byte[]> exportRunReport(
            HttpServletRequest request,
            @PathVariable("run_id") String runId,
            @RequestParam(name = "format", defaultValue = "markdown") String format,
            @RequestParam(name = "gate_pass_rate", required = false) Double gatePassRate) {
        AuthContext actor = requireAuth(request);
        String normalized = format != null ? format.trim().toLowerCase() : "markdown";
        String body;
        MediaType mediaType;
        String ext;
        switch (normalized) {
            case "junit", "xml" -> {
                body = reportService.generateJUnitXml(actor, runId);
                mediaType = new MediaType("application", "xml", StandardCharsets.UTF_8);
                ext = "xml";
            }
            case "markdown", "md" -> {
                body = reportService.generateMarkdownSummary(actor, runId, gatePassRate);
                mediaType = new MediaType("text", "markdown", StandardCharsets.UTF_8);
                ext = "md";
            }
            default ->
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "eval_report_format_invalid");
        }
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(mediaType);
        headers.setContentDisposition(
                ContentDisposition.attachment()
                        .filename("eval-report-" + runId + "." + ext)
                        .build());
        return ResponseEntity.ok().headers(headers).body(body.getBytes(StandardCharsets.UTF_8));
    }

    private static AuthContext requireAuth(HttpServletRequest request) {
        Object attr = request.getAttribute(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR);
        if (attr instanceof AuthContext ctx) {
            return ctx;
        }
        throw new DomainException(HttpStatus.UNAUTHORIZED, "not_authenticated");
    }
}
