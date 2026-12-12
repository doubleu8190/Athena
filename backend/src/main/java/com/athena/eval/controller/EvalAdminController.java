package com.athena.eval.controller;

import com.athena.eval.enums.EvalTrialStatus;
import com.athena.eval.enums.EvalTriggerSource;
import com.athena.eval.model.EvalModels.BaselineRequest;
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
import com.athena.eval.model.EvalModels.EvalRunCreateRequest;
import com.athena.eval.model.EvalModels.EvalRunListResponse;
import com.athena.eval.model.EvalModels.EvalRunResponse;
import com.athena.eval.model.EvalModels.EvalTrialDetailResponse;
import com.athena.eval.model.EvalModels.EvalTrialListResponse;
import com.athena.eval.model.EvalModels.RunComparison;
import com.athena.eval.service.EvalDatasetExchangeService;
import com.athena.eval.service.EvalDatasetService;
import com.athena.eval.service.EvalRunService;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.Locale;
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

/**
 * 评测系统管理后台 REST 控制器（仅超级管理员可访问）。
 */
@RestController
@RequestMapping("/api/v1/admin/evals")
public class EvalAdminController {

    private final EvalDatasetService datasetService;
    private final EvalRunService runService;
    private final EvalDatasetExchangeService exchange;

    @Autowired
    public EvalAdminController(EvalDatasetService datasetService, EvalRunService runService,
            EvalDatasetExchangeService exchange) {
        this.datasetService = datasetService;
        this.runService = runService;
        this.exchange = exchange;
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

    @PostMapping("/datasets/import")
    public DatasetResponse importDataset(HttpServletRequest request, @RequestBody String document) {
        String contentType = request.getContentType();
        boolean isJson = contentType != null
                && contentType.toLowerCase(Locale.ROOT).contains("application/json");
        return exchange.importDataset(requireAuth(request), document, isJson);
    }

    @GetMapping("/datasets/{dataset_id}/export")
    public ResponseEntity<String> exportDataset(HttpServletRequest request,
            @PathVariable("dataset_id") String datasetId,
            @RequestParam(name = "version_id", required = false) String versionId,
            @RequestParam(defaultValue = "json") String format) {
        String content = exchange.exportDataset(requireAuth(request), datasetId, versionId, format);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(
                        ("yaml".equals(format) ? "application/yaml" : "application/json") + ";charset=UTF-8"))
                .body(content);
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
            @Valid @RequestBody CaseCreateRequest body) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(datasetService.createCase(requireAuth(request), datasetId, body));
    }

    @PatchMapping("/cases/{case_id}")
    public CaseResponse updateCase(
            HttpServletRequest request,
            @PathVariable("case_id") String caseId,
            @Valid @RequestBody CaseUpdateRequest body) {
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
            HttpServletRequest request, @Valid @RequestBody EvalRunCreateRequest body) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(runService.createRun(requireAuth(request), body, EvalTriggerSource.WEB));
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

    @PostMapping("/runs/{run_id}/baseline")
    public EvalRunResponse setBaseline(
            HttpServletRequest request, @PathVariable("run_id") String runId,
            @RequestBody BaselineRequest body) {
        return runService.setBaseline(requireAuth(request), runId, body.enabled());
    }

    @GetMapping("/runs/{run_id}/diff")
    public RunComparison compareRuns(
            HttpServletRequest request, @PathVariable("run_id") String runId,
            @RequestParam(name = "baseline", required = false) String baselineId) {
        return runService.compareRuns(requireAuth(request), runId, baselineId);
    }

    @GetMapping("/runs/{run_id}/trials")
    public EvalTrialListResponse listTrials(
            HttpServletRequest request,
            @PathVariable("run_id") String runId,
            @RequestParam(name = "status", required = false) EvalTrialStatus status,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "page_size", defaultValue = "50") int pageSize) {
        return runService.listTrials(requireAuth(request), runId, status, page, pageSize);
    }

    @GetMapping("/trials/{trial_id}")
    public EvalTrialDetailResponse getTrialDetail(
            HttpServletRequest request, @PathVariable("trial_id") String trialId) {
        return runService.getTrialDetail(requireAuth(request), trialId);
    }

    private static AuthContext requireAuth(HttpServletRequest request) {
        Object attr = request.getAttribute(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR);
        if (attr instanceof AuthContext ctx) {
            return ctx;
        }
        throw new DomainException(HttpStatus.UNAUTHORIZED, "not_authenticated");
    }
}
