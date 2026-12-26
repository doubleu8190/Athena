package com.athena.eval.experiment;

import com.athena.eval.experiment.EvalExperimentModels.AssertionValidateRequest;
import com.athena.eval.experiment.EvalExperimentModels.AssertionValidateResponse;
import com.athena.eval.experiment.EvalExperimentModels.BranchDiffResponse;
import com.athena.eval.experiment.EvalExperimentModels.DatasetExperimentCreateRequest;
import com.athena.eval.experiment.EvalExperimentModels.ExperimentListResponse;
import com.athena.eval.experiment.EvalExperimentModels.ExperimentReportResponse;
import com.athena.eval.experiment.EvalExperimentModels.ExperimentResponse;
import com.athena.eval.experiment.EvalExperimentModels.ForkReplayRequest;
import com.athena.eval.experiment.EvalExperimentModels.PairwiseJudgeRequest;
import com.athena.eval.experiment.EvalExperimentModels.PairwiseJudgeResponse;
import com.athena.eval.experiment.EvalExperimentModels.TrialTrajectoryResponse;
import com.athena.eval.snapshot.EvalCheckpointSnapshotService;
import com.athena.eval.snapshot.EvalSnapshotModels.CheckpointPreviewRequest;
import com.athena.eval.snapshot.EvalSnapshotModels.CheckpointPreviewResponse;
import com.athena.eval.snapshot.EvalSnapshotModels.CheckpointSnapshotCreateRequest;
import com.athena.eval.snapshot.EvalSnapshotModels.CheckpointSnapshotResponse;
import com.athena.security.filter.AuthPrecheckFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin/evals")
public class EvalExperimentController {

    private final EvalCheckpointSnapshotService snapshotService;
    private final EvalExperimentService experimentService;

    @Autowired
    public EvalExperimentController(
            EvalCheckpointSnapshotService snapshotService,
            EvalExperimentService experimentService) {
        this.snapshotService = snapshotService;
        this.experimentService = experimentService;
    }

    @PostMapping("/checkpoints/preview")
    public CheckpointPreviewResponse previewCheckpoint(
            HttpServletRequest request,
            @RequestBody CheckpointPreviewRequest body) {
        return snapshotService.previewCheckpoint(AuthPrecheckFilter.requireAuth(request), body);
    }

    @PostMapping("/checkpoints/snapshots")
    public ResponseEntity<CheckpointSnapshotResponse> createSnapshot(
            HttpServletRequest request,
            @RequestBody CheckpointSnapshotCreateRequest body) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(snapshotService.createSnapshot(AuthPrecheckFilter.requireAuth(request), body));
    }

    @GetMapping("/checkpoints/snapshots/{snapshot_id}")
    public CheckpointSnapshotResponse getSnapshot(
            HttpServletRequest request,
            @PathVariable("snapshot_id") String snapshotId) {
        return snapshotService.getSnapshot(AuthPrecheckFilter.requireAuth(request), snapshotId);
    }

    @PostMapping("/fork-replay")
    public ResponseEntity<ExperimentResponse> forkReplay(
            HttpServletRequest request,
            @RequestBody ForkReplayRequest body) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(experimentService.createForkReplayExperiment(AuthPrecheckFilter.requireAuth(request), body));
    }

    @GetMapping("/experiments")
    public ExperimentListResponse listExperiments(
            HttpServletRequest request,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "page_size", defaultValue = "20") int pageSize) {
        return experimentService.listExperiments(AuthPrecheckFilter.requireAuth(request), page, pageSize);
    }

    @PostMapping("/experiments")
    public ResponseEntity<ExperimentResponse> createExperiment(
            HttpServletRequest request,
            @RequestBody DatasetExperimentCreateRequest body) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(experimentService.createDatasetExperiment(AuthPrecheckFilter.requireAuth(request), body));
    }

    @GetMapping("/experiments/{experiment_id}")
    public ExperimentResponse getExperiment(
            HttpServletRequest request,
            @PathVariable("experiment_id") String experimentId) {
        return experimentService.getExperiment(AuthPrecheckFilter.requireAuth(request), experimentId);
    }

    @GetMapping("/experiments/{experiment_id}/report")
    public ExperimentReportResponse getExperimentReport(
            HttpServletRequest request,
            @PathVariable("experiment_id") String experimentId) {
        return experimentService.getExperimentReport(AuthPrecheckFilter.requireAuth(request), experimentId);
    }

    @GetMapping("/experiments/{experiment_id}/cases/{case_key}/diff")
    public BranchDiffResponse getCaseBranchDiff(
            HttpServletRequest request,
            @PathVariable("experiment_id") String experimentId,
            @PathVariable("case_key") String caseKey,
            @RequestParam(name = "treatment", required = false) String treatmentVariantKey) {
        return experimentService.getCaseBranchDiff(
                AuthPrecheckFilter.requireAuth(request), experimentId, caseKey, treatmentVariantKey);
    }

    @PostMapping("/experiments/{experiment_id}/cases/{case_key}/pairwise")
    public PairwiseJudgeResponse judgeCasePairwise(
            HttpServletRequest request,
            @PathVariable("experiment_id") String experimentId,
            @PathVariable("case_key") String caseKey,
            @RequestBody(required = false) PairwiseJudgeRequest body) {
        return experimentService.judgeCasePairwise(
                AuthPrecheckFilter.requireAuth(request), experimentId, caseKey, body);
    }

    @PostMapping("/experiments/{experiment_id}/cancel")
    public ExperimentResponse cancelExperiment(
            HttpServletRequest request,
            @PathVariable("experiment_id") String experimentId) {
        return experimentService.cancelExperiment(AuthPrecheckFilter.requireAuth(request), experimentId);
    }

    @GetMapping("/experiments/{experiment_id}/report.md")
    public ResponseEntity<String> exportExperimentMarkdown(
            HttpServletRequest request,
            @PathVariable("experiment_id") String experimentId,
            @RequestParam(name = "min_pass_rate", required = false) Double minPassRate,
            @RequestParam(name = "max_regression_count", required = false) Integer maxRegressionCount) {
        String markdown = experimentService.generateExperimentMarkdownSummary(
                AuthPrecheckFilter.requireAuth(request), experimentId, minPassRate, maxRegressionCount);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("text/markdown;charset=UTF-8"))
                .body(markdown);
    }

    @GetMapping("/trials/{trial_id}/trajectory")
    public TrialTrajectoryResponse getTrialTrajectory(
            HttpServletRequest request,
            @PathVariable("trial_id") String trialId) {
        return experimentService.getTrialTrajectory(AuthPrecheckFilter.requireAuth(request), trialId);
    }

    @PostMapping("/assertions/validate")
    public AssertionValidateResponse validateAssertions(
            HttpServletRequest request,
            @RequestBody AssertionValidateRequest body) {
        return experimentService.validateAssertions(
                AuthPrecheckFilter.requireAuth(request),
                body == null ? List.of() : body.graders());
    }
}
