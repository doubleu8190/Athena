package com.athena.eval.experiment;

import com.athena.common.Hashes;
import com.athena.common.Ids;
import com.athena.eval.entity.EvalCheckpointSnapshotEntity;
import com.athena.eval.entity.EvalDatasetEntity;
import com.athena.eval.entity.EvalDatasetVersionEntity;
import com.athena.eval.entity.EvalExperimentEntity;
import com.athena.eval.entity.EvalExperimentVariantEntity;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.entity.ExperimentSummaryDiff;
import com.athena.eval.enums.EvalCaseKind;
import com.athena.eval.enums.EvalCaseSeverity;
import com.athena.eval.enums.EvalExperimentMode;
import com.athena.eval.enums.EvalExperimentStatus;
import com.athena.eval.enums.EvalRunStatus;
import com.athena.eval.enums.EvalTrialStatus;
import com.athena.eval.enums.EvalTriggerSource;
import com.athena.eval.experiment.EvalExperimentModels.AssertionValidateResponse;
import com.athena.eval.experiment.EvalExperimentModels.BranchDiffResponse;
import com.athena.eval.experiment.EvalExperimentModels.CheckpointSampleInput;
import com.athena.eval.experiment.EvalExperimentModels.DatasetExperimentCreateRequest;
import com.athena.eval.experiment.EvalExperimentModels.ExperimentListResponse;
import com.athena.eval.experiment.EvalExperimentModels.ExperimentReportResponse;
import com.athena.eval.experiment.EvalExperimentModels.ExperimentResponse;
import com.athena.eval.experiment.EvalExperimentModels.ForkReplayRequest;
import com.athena.eval.experiment.EvalExperimentModels.PairwiseJudgeRequest;
import com.athena.eval.experiment.EvalExperimentModels.PairwiseJudgeResponse;
import com.athena.eval.experiment.EvalExperimentModels.TrialTrajectoryResponse;
import com.athena.eval.experiment.EvalExperimentModels.VariantSpec;
import com.athena.eval.grader.PairwiseJudgeService;
import com.athena.eval.mapper.EvalCheckpointSnapshotMapper;
import com.athena.eval.mapper.EvalDatasetMapper;
import com.athena.eval.mapper.EvalDatasetVersionMapper;
import com.athena.eval.mapper.EvalExperimentMapper;
import com.athena.eval.mapper.EvalExperimentVariantMapper;
import com.athena.eval.mapper.EvalRunMapper;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.mapper.EvalVersionCaseMapper;
import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.athena.eval.model.EvalCaseModels.ContextSetup;
import com.athena.eval.model.EvalCaseModels.EvalCasePayload;
import com.athena.eval.model.EvalCaseModels.GraderSpec;
import com.athena.eval.model.EvalCaseValidator;
import com.athena.eval.model.EvalRunModels.BudgetConfig;
import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.athena.eval.model.EvalRunModels.JudgeConfig;
import com.athena.eval.model.EvalRunModels.RunSummaryMetrics;
import com.athena.eval.service.EvalAuthHelper;
import com.athena.eval.snapshot.EvalCheckpointSnapshotService;
import com.athena.eval.snapshot.EvalSnapshotModels.CheckpointSnapshotCreateRequest;
import com.athena.eval.snapshot.EvalSnapshotModels.CheckpointSnapshotResponse;
import com.athena.eval.worker.EvalGraphCompatibilityValidator;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class EvalExperimentService {

    private final EvalExperimentMapper experimentMapper;
    private final EvalExperimentVariantMapper variantMapper;
    private final EvalDatasetMapper datasetMapper;
    private final EvalDatasetVersionMapper versionMapper;
    private final EvalVersionCaseMapper versionCaseMapper;
    private final EvalRunMapper evalRunMapper;
    private final EvalTrialMapper evalTrialMapper;
    private final EvalCheckpointSnapshotMapper snapshotMapper;
    private final EvalCheckpointSnapshotService snapshotService;
    private final EvalGraphCompatibilityValidator compatibilityValidator;
    private final EvalExperimentReportService reportService;
    private final EvalBranchDiffService branchDiffService;
    private final PairwiseJudgeService pairwiseJudgeService;
    private final Clock clock;

    @Autowired
    public EvalExperimentService(
            EvalExperimentMapper experimentMapper,
            EvalExperimentVariantMapper variantMapper,
            EvalDatasetMapper datasetMapper,
            EvalDatasetVersionMapper versionMapper,
            EvalVersionCaseMapper versionCaseMapper,
            EvalRunMapper evalRunMapper,
            EvalTrialMapper evalTrialMapper,
            EvalCheckpointSnapshotMapper snapshotMapper,
            EvalCheckpointSnapshotService snapshotService,
            EvalGraphCompatibilityValidator compatibilityValidator,
            EvalExperimentReportService reportService,
            EvalBranchDiffService branchDiffService,
            PairwiseJudgeService pairwiseJudgeService,
            Clock clock) {
        this.experimentMapper = experimentMapper;
        this.variantMapper = variantMapper;
        this.datasetMapper = datasetMapper;
        this.versionMapper = versionMapper;
        this.versionCaseMapper = versionCaseMapper;
        this.evalRunMapper = evalRunMapper;
        this.evalTrialMapper = evalTrialMapper;
        this.snapshotMapper = snapshotMapper;
        this.snapshotService = snapshotService;
        this.compatibilityValidator = compatibilityValidator;
        this.reportService = reportService;
        this.branchDiffService = branchDiffService;
        this.pairwiseJudgeService = pairwiseJudgeService;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    @Transactional(rollbackFor = Exception.class)
    public ExperimentResponse createForkReplayExperiment(AuthContext actor, ForkReplayRequest req) {
        String actorId = EvalAuthHelper.requireSuperAdmin(actor);
        if (req == null || req.samples() == null || req.samples().isEmpty()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_fork_samples_required");
        }
        validateVariants(req.variants());
        List<GraderSpec> graders = req.graders() == null ? List.of() : req.graders();
        EvalCaseValidator.validateGraders(graders);

        List<EvalCheckpointSnapshotEntity> snapshots = resolveOrCreateSnapshots(actorId, req.samples());
        for (VariantSpec variant : req.variants()) {
            ExecutionOverrides ov = variant.executionOverrides() == null
                    ? ExecutionOverrides.EMPTY
                    : variant.executionOverrides();
            if (ov.graphVersionId() != null && !Boolean.TRUE.equals(ov.crossVersionCompatibleConfirmed())) {
                for (EvalCheckpointSnapshotEntity snap : snapshots) {
                    compatibilityValidator.validateOrThrow(snap, ov.graphVersionId(), ov.targetNodeOverride());
                }
            }
        }

        Instant now = clock.instant();
        String expId = Ids.newId("eexp");
        String datasetId = Ids.newId("eds");
        String versionId = Ids.newId("edver");

        EvalDatasetEntity dataset = new EvalDatasetEntity();
        dataset.setId(datasetId);
        dataset.setSlug("fork-replay-" + expId);
        dataset.setName(blankOr(req.name(), "Fork Replay " + expId));
        dataset.setDescription(req.description());
        dataset.setLatestVersionNo(1);
        dataset.setDraftDirty(false);
        dataset.setTags(List.of("checkpoint_fork", "auto_generated"));
        dataset.setCreatedBy(actorId);
        dataset.setCreatedAt(now);
        dataset.setUpdatedAt(now);
        datasetMapper.insert(dataset);

        EvalDatasetVersionEntity version = new EvalDatasetVersionEntity();
        version.setId(versionId);
        version.setDatasetId(datasetId);
        version.setVersionNo(1);
        version.setSnapshotSha256(Hashes.sha256Hex(expId.getBytes(StandardCharsets.UTF_8)));
        version.setCaseCount(snapshots.size());
        version.setChangelog("Stage 5 checkpoint fork replay");
        version.setCreatedBy(actorId);
        version.setCreatedAt(now);
        versionMapper.insert(version);

        List<EvalVersionCaseEntity> versionCases = insertForkVersionCases(versionId, snapshots, req.samples(), graders);

        return createExperimentWithVariants(
                actorId,
                expId,
                blankOr(req.name(), "Fork Replay Experiment"),
                req.description(),
                EvalExperimentMode.CHECKPOINT_FORK_REPLAY,
                datasetId,
                versionId,
                versionCases,
                req.variants(),
                req.trialsPerCase() == null ? 1 : Math.min(Math.max(1, req.trialsPerCase()), 10),
                req.judgeConfig(),
                req.budgetConfig(),
                now);
    }

    @Transactional(rollbackFor = Exception.class)
    public ExperimentResponse createDatasetExperiment(AuthContext actor, DatasetExperimentCreateRequest req) {
        String actorId = EvalAuthHelper.requireSuperAdmin(actor);
        if (req == null || isBlank(req.datasetId()) || isBlank(req.datasetVersionId())) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_dataset_version_required");
        }
        validateVariants(req.variants());
        List<EvalVersionCaseEntity> versionCases = versionCaseMapper.selectList(
                new LambdaQueryWrapper<EvalVersionCaseEntity>()
                        .eq(EvalVersionCaseEntity::getDatasetVersionId, req.datasetVersionId().trim())
                        .orderByAsc(EvalVersionCaseEntity::getSortOrder));
        if (versionCases.isEmpty()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_dataset_version_empty");
        }
        return createExperimentWithVariants(
                actorId,
                Ids.newId("eexp"),
                blankOr(req.name(), "Dataset A/B Experiment"),
                req.description(),
                EvalExperimentMode.DATASET_AB,
                req.datasetId().trim(),
                req.datasetVersionId().trim(),
                versionCases,
                req.variants(),
                req.trialsPerCase() == null ? 1 : Math.min(Math.max(1, req.trialsPerCase()), 10),
                req.judgeConfig(),
                req.budgetConfig(),
                clock.instant());
    }

    public ExperimentListResponse listExperiments(AuthContext actor, int page, int pageSize) {
        EvalAuthHelper.requireSuperAdmin(actor);
        int safePage = Math.max(1, page);
        int safeSize = Math.min(Math.max(1, pageSize), 100);
        List<EvalExperimentEntity> entities = experimentMapper.listPaged(safeSize, (safePage - 1) * safeSize);
        long total = experimentMapper.countAll();
        List<ExperimentResponse> items = entities.stream().map(reportService::toExperimentResponse).toList();
        return new ExperimentListResponse(items, total, safePage, safeSize);
    }

    public ExperimentResponse getExperiment(AuthContext actor, String experimentId) {
        EvalAuthHelper.requireSuperAdmin(actor);
        return reportService.toExperimentResponse(requireExperiment(experimentId));
    }

    @Transactional(rollbackFor = Exception.class)
    public ExperimentResponse cancelExperiment(AuthContext actor, String experimentId) {
        EvalAuthHelper.requireSuperAdmin(actor);
        EvalExperimentEntity exp = requireExperiment(experimentId);
        List<EvalExperimentVariantEntity> variants = variantMapper.listByExperimentId(exp.getId());
        Instant now = clock.instant();
        for (EvalExperimentVariantEntity v : variants) {
            EvalRunEntity run = evalRunMapper.selectById(v.getEvalRunId());
            if (run != null && run.getStatus() != null && !run.getStatus().isTerminal()) {
                run.setStatus(EvalRunStatus.CANCELLED);
                run.setFinishedAt(now);
                run.setUpdatedAt(now);
                evalRunMapper.updateById(run);
            }
        }
        exp.setStatus(EvalExperimentStatus.CANCELLED);
        exp.setFinishedAt(now);
        experimentMapper.updateById(exp);
        return reportService.toExperimentResponse(exp);
    }

    public void refreshExperimentSummary(String experimentId) {
        if (isBlank(experimentId)) {
            return;
        }
        EvalExperimentEntity exp = experimentMapper.selectById(experimentId);
        if (exp == null) {
            return;
        }
        List<EvalExperimentVariantEntity> variants = variantMapper.listByExperimentId(experimentId);
        EvalExperimentStatus nextStatus = reportService.computeExperimentStatus(variants);
        exp.setStatus(nextStatus);
        exp.setSummaryDiff(reportService.computeSummaryDiff(variants));
        if (nextStatus.isTerminal() && exp.getFinishedAt() == null) {
            exp.setFinishedAt(clock.instant());
        }
        experimentMapper.updateById(exp);
    }

    public PairwiseJudgeResponse judgeCasePairwise(
            AuthContext actor, String experimentId, String caseKey, PairwiseJudgeRequest req) {
        EvalAuthHelper.requireSuperAdmin(actor);
        BranchDiffResponse diff = branchDiffService.getCaseBranchDiff(
                actor, experimentId, caseKey, req == null ? null : req.treatmentVariantKey());
        String ctrlReply = branchDiffService.extractFinalReply(diff.controlThreadId(), diff.controlHeadCheckpointId());
        String treatReply = branchDiffService.extractFinalReply(diff.treatmentThreadId(), diff.treatmentHeadCheckpointId());
        PairwiseJudgeService.PairwiseResult result = pairwiseJudgeService.judge(
                req == null ? null : req.judgeModelProfileId(),
                "Case: " + caseKey,
                ctrlReply,
                treatReply,
                req == null ? null : req.rubric());
        return new PairwiseJudgeResponse(
                experimentId,
                caseKey,
                diff.controlVariantKey(),
                diff.treatmentVariantKey(),
                result.winner().name(),
                result.reasoning(),
                result.swapped());
    }

    public ExperimentReportResponse getExperimentReport(AuthContext actor, String experimentId) {
        return reportService.getExperimentReport(actor, experimentId);
    }

    public BranchDiffResponse getCaseBranchDiff(
            AuthContext actor, String experimentId, String caseKey, String treatmentVariantKey) {
        return branchDiffService.getCaseBranchDiff(actor, experimentId, caseKey, treatmentVariantKey);
    }

    public String generateExperimentMarkdownSummary(
            AuthContext actor, String experimentId, Double minPassRate, Integer maxRegressionCount) {
        return reportService.generateExperimentMarkdownSummary(actor, experimentId, minPassRate, maxRegressionCount);
    }

    public TrialTrajectoryResponse getTrialTrajectory(AuthContext actor, String trialId) {
        return branchDiffService.getTrialTrajectory(actor, trialId);
    }

    public AssertionValidateResponse validateAssertions(AuthContext actor, List<GraderSpec> graders) {
        EvalAuthHelper.requireSuperAdmin(actor);
        if (graders == null || graders.isEmpty()) {
            return new AssertionValidateResponse(true, List.of());
        }
        List<String> errors = new ArrayList<>();
        for (int i = 0; i < graders.size(); i++) {
            GraderSpec spec = graders.get(i);
            try {
                EvalCaseValidator.validateGraders(List.of(spec));
            } catch (DomainException e) {
                errors.add("[" + (i + 1) + "] " + e.getCode() + (e.getMemberPath() != null ? ": " + e.getMemberPath() : ""));
            }
        }
        return new AssertionValidateResponse(errors.isEmpty(), errors);
    }

    private List<EvalVersionCaseEntity> insertForkVersionCases(
            String versionId,
            List<EvalCheckpointSnapshotEntity> snapshots,
            List<CheckpointSampleInput> samples,
            List<GraderSpec> graders) {
        List<EvalVersionCaseEntity> versionCases = new ArrayList<>(snapshots.size());
        for (int i = 0; i < snapshots.size(); i++) {
            EvalCheckpointSnapshotEntity snap = snapshots.get(i);
            CheckpointSampleInput sample = samples.get(i);
            String caseKey = blankOr(sample.caseKey(), "ckpt_" + snap.getId());
            String title = blankOr(sample.title(), "Checkpoint S" + snap.getSuperstep() + " " + snap.getSourceCheckpointId());
            String caseId = Ids.newId("evc");
            EvalCasePayload payload = new EvalCasePayload(
                    caseId,
                    caseKey,
                    title,
                    "checkpoint_fork",
                    EvalCaseSeverity.NORMAL,
                    EvalCaseKind.CHECKPOINT_FORK,
                    snap.getId(),
                    ContextSetup.EMPTY,
                    List.of(),
                    List.of(),
                    ApprovalPolicy.EMPTY,
                    graders);
            EvalVersionCaseEntity vc = new EvalVersionCaseEntity();
            vc.setId(caseId);
            vc.setDatasetVersionId(versionId);
            vc.setDraftCaseId(caseId);
            vc.setCaseKey(caseKey);
            vc.setTitle(title);
            vc.setCategory("checkpoint_fork");
            vc.setSeverity(EvalCaseSeverity.NORMAL);
            vc.setCaseKind(EvalCaseKind.CHECKPOINT_FORK);
            vc.setCheckpointSnapshotId(snap.getId());
            vc.setSortOrder(i);
            vc.setPayload(payload);
            versionCaseMapper.insert(vc);
            versionCases.add(vc);
        }
        return versionCases;
    }

    private ExperimentResponse createExperimentWithVariants(
            String actorId,
            String expId,
            String name,
            String description,
            EvalExperimentMode mode,
            String datasetId,
            String datasetVersionId,
            List<EvalVersionCaseEntity> versionCases,
            List<VariantSpec> variantSpecs,
            int trialsPerCase,
            JudgeConfig judgeConfig,
            BudgetConfig budgetConfig,
            Instant now) {
        EvalExperimentEntity exp = new EvalExperimentEntity();
        exp.setId(expId);
        exp.setName(name);
        exp.setDescription(description);
        exp.setMode(mode);
        exp.setDatasetId(datasetId);
        exp.setDatasetVersionId(datasetVersionId);
        exp.setStatus(EvalExperimentStatus.QUEUED);
        exp.setSummaryDiff(ExperimentSummaryDiff.EMPTY);
        exp.setCreatedBy(actorId);
        exp.setCreatedAt(now);
        experimentMapper.insert(exp);

        boolean hasExplicitControl = variantSpecs.stream().anyMatch(v -> Boolean.TRUE.equals(v.isControl()));
        String controlVariantId = null;

        for (int i = 0; i < variantSpecs.size(); i++) {
            VariantSpec spec = variantSpecs.get(i);
            boolean isControl = Boolean.TRUE.equals(spec.isControl()) || (!hasExplicitControl && i == 0);
            String variantKey = blankOr(spec.variantKey(), isControl ? "control" : "variant_" + (i + 1));
            String label = blankOr(spec.label(), variantKey);
            ExecutionOverrides overrides = spec.executionOverrides() == null
                    ? ExecutionOverrides.EMPTY
                    : spec.executionOverrides();

            String evalRunId = Ids.newId("erun");
            int totalTrials = versionCases.size() * trialsPerCase;
            EvalRunEntity run = new EvalRunEntity();
            run.setId(evalRunId);
            run.setName(name + " [" + label + "]");
            run.setDatasetId(datasetId);
            run.setDatasetVersionId(datasetVersionId);
            run.setExperimentId(expId);
            run.setVariantKey(variantKey);
            run.setBaseline(isControl);
            run.setExecutionOverrides(overrides);
            run.setJudgeConfig(judgeConfig == null ? JudgeConfig.EMPTY : judgeConfig);
            run.setBudgetConfig(budgetConfig == null ? BudgetConfig.EMPTY : budgetConfig);
            run.setTrialsPerCase(trialsPerCase);
            run.setStatus(EvalRunStatus.QUEUED);
            run.setSummaryMetrics(RunSummaryMetrics.initial(totalTrials));
            run.setTriggerSource(EvalTriggerSource.WEB);
            run.setTriggeredBy(actorId);
            run.setCreatedAt(now);
            run.setUpdatedAt(now);
            evalRunMapper.insert(run);

            for (EvalVersionCaseEntity vc : versionCases) {
                for (int tIdx = 0; tIdx < trialsPerCase; tIdx++) {
                    EvalTrialEntity trial = new EvalTrialEntity();
                    trial.setId(Ids.newId("etrial"));
                    trial.setEvalRunId(evalRunId);
                    trial.setDraftCaseId(vc.getDraftCaseId());
                    trial.setVersionCaseId(vc.getId());
                    trial.setTrialIndex(tIdx);
                    trial.setRunIds(List.of());
                    trial.setStatus(EvalTrialStatus.PENDING);
                    trial.setInputTokens(0);
                    trial.setOutputTokens(0);
                    trial.setTotalCostUsd(BigDecimal.ZERO);
                    trial.setSuperstepCount(0);
                    trial.setVisitedNodes(List.of());
                    trial.setVisitedSubgraphs(List.of());
                    trial.setCreatedAt(now);
                    evalTrialMapper.insert(trial);
                }
            }

            EvalExperimentVariantEntity variant = new EvalExperimentVariantEntity();
            variant.setId(Ids.newId("evar"));
            variant.setExperimentId(expId);
            variant.setVariantKey(variantKey);
            variant.setLabel(label);
            variant.setIsControl(isControl);
            variant.setEvalRunId(evalRunId);
            variant.setOverrideGraphVersionId(overrides.graphVersionId());
            variant.setOverrideModelProfileId(overrides.modelProfileId());
            variant.setOverridePromptVersionId(overrides.promptVersionId());
            variant.setExecutionOverrides(overrides);
            variant.setCreatedAt(now);
            variantMapper.insert(variant);

            if (isControl && controlVariantId == null) {
                controlVariantId = variant.getId();
            }
        }

        exp.setControlVariantId(controlVariantId);
        experimentMapper.updateById(exp);
        return reportService.toExperimentResponse(exp);
    }

    private List<EvalCheckpointSnapshotEntity> resolveOrCreateSnapshots(
            String actorId, List<CheckpointSampleInput> samples) {
        List<EvalCheckpointSnapshotEntity> result = new ArrayList<>(samples.size());
        for (CheckpointSampleInput sample : samples) {
            if (!isBlank(sample.snapshotId())) {
                result.add(snapshotService.requireSnapshot(sample.snapshotId()));
            } else {
                CheckpointSnapshotResponse created = snapshotService.createSnapshotInternal(
                        actorId,
                        new CheckpointSnapshotCreateRequest(
                                sample.threadId(),
                                sample.checkpointId(),
                                sample.checkpointNs(),
                                sample.targetNodeId(),
                                sample.applyRedaction(),
                                sample.customStatePatch(),
                                null,
                                sample.caseKey(),
                                sample.title(),
                                "checkpoint_fork",
                                EvalCaseSeverity.NORMAL,
                                List.of()));
                result.add(snapshotMapper.selectById(created.id()));
            }
        }
        return result;
    }

    private EvalExperimentEntity requireExperiment(String experimentId) {
        EvalExperimentEntity exp = experimentMapper.selectById(experimentId);
        if (exp == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "eval_experiment_not_found");
        }
        return exp;
    }

    private static void validateVariants(List<VariantSpec> variants) {
        if (variants == null || variants.size() < 2) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_experiment_min_two_variants");
        }
    }

    private static String blankOr(String val, String fallback) {
        return isBlank(val) ? fallback : val.trim();
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
