package com.athena.eval.experiment;

import com.athena.common.Hashes;
import com.athena.common.Ids;
import com.athena.config.JacksonConfig;
import com.athena.eval.entity.EvalCheckpointSnapshotEntity;
import com.athena.eval.entity.EvalDatasetEntity;
import com.athena.eval.entity.EvalDatasetVersionEntity;
import com.athena.eval.entity.EvalExperimentEntity;
import com.athena.eval.entity.EvalExperimentVariantEntity;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.enums.EvalCaseKind;
import com.athena.eval.enums.EvalCaseSeverity;
import com.athena.eval.enums.EvalExperimentMode;
import com.athena.eval.enums.EvalExperimentStatus;
import com.athena.eval.enums.EvalRunStatus;
import com.athena.eval.enums.EvalTrialStatus;
import com.athena.eval.enums.EvalTriggerSource;
import com.athena.eval.experiment.EvalExperimentModels.AssertionValidateResponse;
import com.athena.eval.experiment.EvalExperimentModels.BranchDiffResponse;
import com.athena.eval.experiment.EvalExperimentModels.CaseComparisonRow;
import com.athena.eval.experiment.EvalExperimentModels.CaseVariantOutcome;
import com.athena.eval.experiment.EvalExperimentModels.CheckpointSampleInput;
import com.athena.eval.experiment.EvalExperimentModels.DatasetExperimentCreateRequest;
import com.athena.eval.experiment.EvalExperimentModels.ExperimentListResponse;
import com.athena.eval.experiment.EvalExperimentModels.ExperimentReportResponse;
import com.athena.eval.experiment.EvalExperimentModels.ExperimentResponse;
import com.athena.eval.experiment.EvalExperimentModels.ForkReplayRequest;
import com.athena.eval.experiment.EvalExperimentModels.PairwiseJudgeRequest;
import com.athena.eval.experiment.EvalExperimentModels.PairwiseJudgeResponse;
import com.athena.eval.experiment.EvalExperimentModels.TrialTrajectoryResponse;
import com.athena.eval.grader.PairwiseJudgeService;
import com.athena.eval.experiment.EvalExperimentModels.VariantDelta;
import com.athena.eval.experiment.EvalExperimentModels.VariantSpec;
import com.athena.eval.experiment.EvalExperimentModels.VariantSummary;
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
import com.athena.graph.checkpoint.entity.CheckpointBlobEntity;
import com.athena.graph.checkpoint.entity.CheckpointEntity;
import com.athena.graph.checkpoint.entity.InterruptTicketEntity;
import com.athena.graph.checkpoint.mapper.CheckpointBlobMapper;
import com.athena.graph.checkpoint.mapper.CheckpointMapper;
import com.athena.graph.checkpoint.mapper.InterruptTicketMapper;
import com.athena.graph.checkpoint.model.BlobKey;
import com.athena.graph.projection.RunStepMetricEntity;
import com.athena.graph.projection.RunStepMetricMapper;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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
    private final CheckpointMapper checkpointMapper;
    private final CheckpointBlobMapper checkpointBlobMapper;
    private final RunStepMetricMapper stepMetricMapper;
    private final InterruptTicketMapper interruptTicketMapper;
    private final PairwiseJudgeService pairwiseJudgeService;
    private final Clock clock;
    private final ObjectMapper objectMapper = JacksonConfig.sharedJsonMapper();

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
            CheckpointMapper checkpointMapper,
            CheckpointBlobMapper checkpointBlobMapper,
            RunStepMetricMapper stepMetricMapper,
            InterruptTicketMapper interruptTicketMapper,
            @org.springframework.lang.Nullable PairwiseJudgeService pairwiseJudgeService,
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
        this.checkpointMapper = checkpointMapper;
        this.checkpointBlobMapper = checkpointBlobMapper;
        this.stepMetricMapper = stepMetricMapper;
        this.interruptTicketMapper = interruptTicketMapper;
        this.pairwiseJudgeService = pairwiseJudgeService;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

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
            CheckpointMapper checkpointMapper,
            CheckpointBlobMapper checkpointBlobMapper,
            RunStepMetricMapper stepMetricMapper,
            InterruptTicketMapper interruptTicketMapper,
            Clock clock) {
        this(experimentMapper, variantMapper, datasetMapper, versionMapper, versionCaseMapper,
                evalRunMapper, evalTrialMapper, snapshotMapper, snapshotService, compatibilityValidator,
                checkpointMapper, checkpointBlobMapper, stepMetricMapper, interruptTicketMapper, null, clock);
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

        List<EvalVersionCaseEntity> versionCases = new ArrayList<>(snapshots.size());
        for (int i = 0; i < snapshots.size(); i++) {
            EvalCheckpointSnapshotEntity snap = snapshots.get(i);
            CheckpointSampleInput sample = req.samples().get(i);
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
        List<ExperimentResponse> items = entities.stream().map(this::toExperimentResponse).toList();
        return new ExperimentListResponse(items, total, safePage, safeSize);
    }

    public ExperimentResponse getExperiment(AuthContext actor, String experimentId) {
        EvalAuthHelper.requireSuperAdmin(actor);
        EvalExperimentEntity entity = requireExperiment(experimentId);
        return toExperimentResponse(entity);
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
        return toExperimentResponse(exp);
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
        EvalExperimentStatus nextStatus = computeExperimentStatus(variants);
        exp.setStatus(nextStatus);
        exp.setSummaryDiff(computeSummaryDiffMap(variants));
        if (nextStatus.isTerminal() && exp.getFinishedAt() == null) {
            exp.setFinishedAt(clock.instant());
        }
        experimentMapper.updateById(exp);
    }

    private Map<String, Object> computeSummaryDiffMap(List<EvalExperimentVariantEntity> variants) {
        if (variants.size() < 2) {
            return Map.of();
        }
        List<VariantSummary> summaries = variants.stream().map(this::summarizeVariant).toList();
        VariantSummary control = summaries.stream()
                .filter(VariantSummary::isControl)
                .findFirst()
                .orElse(summaries.getFirst());
        Map<String, Object> diffMap = new LinkedHashMap<>();
        diffMap.put("control_variant_key", control.variantKey());
        List<Map<String, Object>> variantDiffs = new ArrayList<>();
        for (VariantSummary vs : summaries) {
            if (vs.variantKey().equals(control.variantKey())) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("variant_key", vs.variantKey());
            item.put("pass_rate_delta", round4(vs.passRate() - control.passRate()));
            item.put("mean_score_delta", round4(vs.meanScore() - control.meanScore()));
            item.put("avg_supersteps_delta", round4(vs.avgSupersteps() - control.avgSupersteps()));
            item.put("cost_delta_usd", vs.totalCostUsd().subtract(control.totalCostUsd()).toPlainString());
            variantDiffs.add(item);
        }
        diffMap.put("variants", variantDiffs);
        return diffMap;
    }

    public PairwiseJudgeResponse judgeCasePairwise(
            AuthContext actor, String experimentId, String caseKey, PairwiseJudgeRequest req) {
        EvalAuthHelper.requireSuperAdmin(actor);
        if (pairwiseJudgeService == null) {
            throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "eval_pairwise_judge_unavailable");
        }
        BranchDiffResponse diff = getCaseBranchDiff(
                actor, experimentId, caseKey, req == null ? null : req.treatmentVariantKey());
        String ctrlReply = extractReplyFromState(loadCheckpointState(diff.controlThreadId(), diff.controlHeadCheckpointId()));
        String treatReply = extractReplyFromState(loadCheckpointState(diff.treatmentThreadId(), diff.treatmentHeadCheckpointId()));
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

    private static String extractReplyFromState(Map<String, Object> state) {
        Object val = state.get("final_reply");
        if (val == null) {
            val = state.get("output");
        }
        if (val == null) {
            val = state.get("answer");
        }
        return val == null ? "" : String.valueOf(val);
    }

    private EvalExperimentStatus computeExperimentStatus(List<EvalExperimentVariantEntity> variants) {
        if (variants.isEmpty()) {
            return EvalExperimentStatus.QUEUED;
        }
        int completedCount = 0;
        int failedCount = 0;
        int cancelledCount = 0;
        int runningCount = 0;
        for (EvalExperimentVariantEntity v : variants) {
            EvalRunEntity run = evalRunMapper.selectById(v.getEvalRunId());
            EvalRunStatus st = run == null ? null : run.getStatus();
            if (st == EvalRunStatus.COMPLETED) {
                completedCount++;
            } else if (st == EvalRunStatus.FAILED || st == EvalRunStatus.BUDGET_EXCEEDED) {
                failedCount++;
            } else if (st == EvalRunStatus.CANCELLED) {
                cancelledCount++;
            } else if (st == EvalRunStatus.RUNNING) {
                runningCount++;
            }
        }
        return resolveExperimentStatus(variants.size(), completedCount, failedCount, cancelledCount, runningCount);
    }

    private static EvalExperimentStatus resolveExperimentStatus(
            int total, int completed, int failed, int cancelled, int running) {
        if (completed == total) {
            return EvalExperimentStatus.COMPLETED;
        }
        if (failed == total) {
            return EvalExperimentStatus.FAILED;
        }
        if (cancelled == total) {
            return EvalExperimentStatus.CANCELLED;
        }
        if (completed + failed + cancelled == total) {
            return EvalExperimentStatus.PARTIAL_FAILED;
        }
        boolean anyActive = running > 0 || completed > 0 || failed > 0;
        return anyActive ? EvalExperimentStatus.RUNNING : EvalExperimentStatus.QUEUED;
    }

    public ExperimentReportResponse getExperimentReport(AuthContext actor, String experimentId) {
        EvalAuthHelper.requireSuperAdmin(actor);
        EvalExperimentEntity exp = requireExperiment(experimentId);
        ExperimentResponse expResp = toExperimentResponse(exp);
        List<EvalExperimentVariantEntity> variants = variantMapper.listByExperimentId(exp.getId());
        if (variants.isEmpty()) {
            return new ExperimentReportResponse(expResp, List.of(), List.of());
        }
        EvalExperimentVariantEntity control = variants.stream()
                .filter(v -> Boolean.TRUE.equals(v.getIsControl()))
                .findFirst()
                .orElse(variants.getFirst());

        Map<String, EvalVersionCaseEntity> versionCaseById = loadVersionCaseMap(exp.getDatasetVersionId());
        Map<String, Map<String, EvalTrialEntity>> groupedTrials = groupTrialsByCaseAndVariant(variants, versionCaseById);

        List<CaseComparisonRow> rows = new ArrayList<>();
        Map<String, int[]> counters = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, EvalTrialEntity>> entry : groupedTrials.entrySet()) {
            rows.add(buildCaseComparisonRow(entry.getKey(), entry.getValue(), control, variants, versionCaseById, counters));
        }
        List<VariantDelta> deltas = buildVariantDeltas(expResp.variants(), control.getVariantKey(), counters);
        return new ExperimentReportResponse(expResp, deltas, rows);
    }

    private Map<String, EvalVersionCaseEntity> loadVersionCaseMap(String datasetVersionId) {
        Map<String, EvalVersionCaseEntity> map = new LinkedHashMap<>();
        if (datasetVersionId == null) {
            return map;
        }
        for (EvalVersionCaseEntity vc : versionCaseMapper.selectList(
                new LambdaQueryWrapper<EvalVersionCaseEntity>()
                        .eq(EvalVersionCaseEntity::getDatasetVersionId, datasetVersionId))) {
            map.put(vc.getId(), vc);
        }
        return map;
    }

    private Map<String, Map<String, EvalTrialEntity>> groupTrialsByCaseAndVariant(
            List<EvalExperimentVariantEntity> variants, Map<String, EvalVersionCaseEntity> versionCaseById) {
        Map<String, Map<String, EvalTrialEntity>> grouped = new LinkedHashMap<>();
        for (EvalExperimentVariantEntity v : variants) {
            List<EvalTrialEntity> trials = evalTrialMapper.selectList(
                    new LambdaQueryWrapper<EvalTrialEntity>()
                            .eq(EvalTrialEntity::getEvalRunId, v.getEvalRunId())
                            .orderByAsc(EvalTrialEntity::getTrialIndex));
            for (EvalTrialEntity t : trials) {
                EvalVersionCaseEntity vc = versionCaseById.get(t.getVersionCaseId());
                String caseKey = vc != null ? vc.getCaseKey() : t.getVersionCaseId();
                grouped.computeIfAbsent(caseKey, k -> new LinkedHashMap<>())
                        .putIfAbsent(v.getVariantKey(), t);
            }
        }
        return grouped;
    }

    private static CaseComparisonRow buildCaseComparisonRow(
            String caseKey,
            Map<String, EvalTrialEntity> varTrials,
            EvalExperimentVariantEntity control,
            List<EvalExperimentVariantEntity> variants,
            Map<String, EvalVersionCaseEntity> versionCaseById,
            Map<String, int[]> counters) {
        EvalTrialEntity ctrlTrial = varTrials.get(control.getVariantKey());
        List<String> ctrlNodes = safeNodes(ctrlTrial);
        String title = ctrlTrial != null && versionCaseById.containsKey(ctrlTrial.getVersionCaseId())
                ? versionCaseById.get(ctrlTrial.getVersionCaseId()).getTitle()
                : caseKey;

        Map<String, CaseVariantOutcome> outcomes = new LinkedHashMap<>();
        String rowKind = "unchanged";
        for (EvalExperimentVariantEntity v : variants) {
            EvalTrialEntity t = varTrials.get(v.getVariantKey());
            if (t == null) {
                continue;
            }
            List<String> nodes = safeNodes(t);
            List<String> added = nodes.stream().filter(n -> !ctrlNodes.contains(n)).toList();
            List<String> removed = ctrlNodes.stream().filter(n -> !nodes.contains(n)).toList();
            if (!v.getVariantKey().equals(control.getVariantKey())) {
                rowKind = updateComparisonCounter(counters, v.getVariantKey(), ctrlTrial, t, added, removed, rowKind);
            }
            outcomes.put(v.getVariantKey(), toCaseVariantOutcome(v.getVariantKey(), t, nodes, added, removed));
        }
        return new CaseComparisonRow(caseKey, title, rowKind, outcomes);
    }

    private static String updateComparisonCounter(
            Map<String, int[]> counters,
            String variantKey,
            EvalTrialEntity ctrlTrial,
            EvalTrialEntity treatTrial,
            List<String> added,
            List<String> removed,
            String currentKind) {
        int[] c = counters.computeIfAbsent(variantKey, k -> new int[3]);
        boolean ctrlPass = ctrlTrial != null && Boolean.TRUE.equals(ctrlTrial.getFinalPassed());
        boolean treatPass = Boolean.TRUE.equals(treatTrial.getFinalPassed());
        if (!ctrlPass && treatPass) {
            c[0]++;
            return "improved";
        }
        if (ctrlPass && !treatPass) {
            c[1]++;
            return "regressed";
        }
        c[2]++;
        boolean diverged = !added.isEmpty() || !removed.isEmpty();
        return diverged && "unchanged".equals(currentKind) ? "diverged" : currentKind;
    }

    private static CaseVariantOutcome toCaseVariantOutcome(
            String variantKey, EvalTrialEntity t, List<String> nodes, List<String> added, List<String> removed) {
        return new CaseVariantOutcome(
                variantKey,
                t.getId(),
                t.getStatus() == null ? null : t.getStatus().value(),
                t.getFinalPassed(),
                t.getAutoScore() == null ? null : t.getAutoScore().doubleValue(),
                t.getLatencyMs(),
                t.getSuperstepCount() == null ? 0.0 : t.getSuperstepCount().doubleValue(),
                t.getInputTokens(),
                t.getOutputTokens(),
                t.getTotalCostUsd(),
                nodes,
                added,
                removed,
                t.getBranchId(),
                t.getThreadId(),
                t.getHeadCheckpointId());
    }

    private static List<VariantDelta> buildVariantDeltas(
            List<VariantSummary> summaries, String controlKey, Map<String, int[]> counters) {
        VariantSummary ctrlSummary = summaries.stream()
                .filter(v -> v.variantKey().equals(controlKey))
                .findFirst()
                .orElse(summaries.getFirst());
        List<VariantDelta> deltas = new ArrayList<>();
        for (VariantSummary vs : summaries) {
            if (vs.variantKey().equals(ctrlSummary.variantKey())) {
                continue;
            }
            int[] c = counters.getOrDefault(vs.variantKey(), new int[3]);
            deltas.add(new VariantDelta(
                    vs.variantKey(),
                    round4(vs.passRate() - ctrlSummary.passRate()),
                    round4(vs.meanScore() - ctrlSummary.meanScore()),
                    vs.p50LatencyMs() - ctrlSummary.p50LatencyMs(),
                    round4(vs.avgSupersteps() - ctrlSummary.avgSupersteps()),
                    vs.totalCostUsd().subtract(ctrlSummary.totalCostUsd()),
                    c[0],
                    c[1],
                    c[2]));
        }
        return deltas;
    }

    private static List<String> safeNodes(EvalTrialEntity trial) {
        return trial == null || trial.getVisitedNodes() == null ? List.of() : trial.getVisitedNodes();
    }

    public BranchDiffResponse getCaseBranchDiff(
            AuthContext actor, String experimentId, String caseKey, String treatmentVariantKey) {
        EvalAuthHelper.requireSuperAdmin(actor);
        ExperimentReportResponse report = getExperimentReport(actor, experimentId);
        CaseComparisonRow row = report.cases().stream()
                .filter(c -> caseKey.equals(c.caseKey()))
                .findFirst()
                .orElseThrow(() -> new DomainException(HttpStatus.NOT_FOUND, "eval_case_not_found_in_experiment"));
        VariantSummary control = report.experiment().variants().stream()
                .filter(VariantSummary::isControl)
                .findFirst()
                .orElseThrow(() -> new DomainException(HttpStatus.NOT_FOUND, "eval_control_variant_missing"));
        CaseVariantOutcome ctrlOut = row.variants().get(control.variantKey());
        String treatKey = treatmentVariantKey;
        if (isBlank(treatKey)) {
            treatKey = row.variants().keySet().stream()
                    .filter(k -> !k.equals(control.variantKey()))
                    .findFirst()
                    .orElse(control.variantKey());
        }
        CaseVariantOutcome treatOut = row.variants().get(treatKey);
        if (ctrlOut == null || treatOut == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "eval_variant_trial_not_found");
        }

        List<String> ctrlNodes = ctrlOut.visitedNodes() == null ? List.of() : ctrlOut.visitedNodes();
        List<String> treatNodes = treatOut.visitedNodes() == null ? List.of() : treatOut.visitedNodes();
        List<String> added = treatNodes.stream().filter(n -> !ctrlNodes.contains(n)).toList();
        List<String> removed = ctrlNodes.stream().filter(n -> !treatNodes.contains(n)).toList();
        Integer firstDivergent = findFirstDivergentIndex(ctrlNodes, treatNodes);

        List<Map<String, Object>> channelDiffs = computeCrossBranchChannelDiffs(
                ctrlOut.threadId(), ctrlOut.headCheckpointId(),
                treatOut.threadId(), treatOut.headCheckpointId());

        return new BranchDiffResponse(
                experimentId,
                caseKey,
                control.variantKey(),
                treatKey,
                ctrlOut.threadId(),
                ctrlOut.branchId(),
                ctrlOut.headCheckpointId(),
                treatOut.threadId(),
                treatOut.branchId(),
                treatOut.headCheckpointId(),
                ctrlNodes,
                treatNodes,
                added,
                removed,
                firstDivergent,
                channelDiffs);
    }

    public String generateExperimentMarkdownSummary(
            AuthContext actor, String experimentId, Double minPassRate, Integer maxRegressionCount) {
        ExperimentReportResponse report = getExperimentReport(actor, experimentId);
        StringBuilder md = new StringBuilder();
        md.append("# Eval A/B Experiment Report: ").append(report.experiment().name()).append("\n\n");
        md.append("- Experiment ID: `").append(report.experiment().id()).append("`\n");
        md.append("- Mode: `").append(report.experiment().mode().value()).append("`\n");
        md.append("- Status: `").append(report.experiment().status().value()).append("`\n\n");

        md.append("## Variants Summary\n\n");
        md.append("| Variant | Role | Pass Rate | Mean Score | Avg Supersteps | P50 Latency (ms) | Cost (USD) |\n");
        md.append("| :--- | :--- | ---: | ---: | ---: | ---: | ---: |\n");
        for (VariantSummary v : report.experiment().variants()) {
            md.append("| ").append(v.label()).append(" (`").append(v.variantKey()).append("`)")
                    .append(" | ").append(v.isControl() ? "Control" : "Treatment")
                    .append(" | ").append(String.format("%.2f%%", v.passRate() * 100.0))
                    .append(" | ").append(String.format("%.4f", v.meanScore()))
                    .append(" | ").append(String.format("%.2f", v.avgSupersteps()))
                    .append(" | ").append(v.p50LatencyMs())
                    .append(" | $").append(v.totalCostUsd().toPlainString())
                    .append(" |\n");
        }

        if (!report.deltas().isEmpty()) {
            md.append("\n## Deltas vs Control\n\n");
            md.append("| Variant | Pass Rate Δ | Mean Score Δ | Supersteps Δ | Improved | Regressed | Unchanged |\n");
            md.append("| :--- | ---: | ---: | ---: | ---: | ---: | ---: |\n");
            boolean gateFailed = false;
            for (VariantDelta d : report.deltas()) {
                md.append("| `").append(d.variantKey()).append("`")
                        .append(" | ").append(String.format("%+.2f%%", d.passRateDelta() * 100.0))
                        .append(" | ").append(String.format("%+.4f", d.meanScoreDelta()))
                        .append(" | ").append(String.format("%+.2f", d.avgSuperstepsDelta()))
                        .append(" | ").append(d.improvedCount())
                        .append(" | ").append(d.regressedCount())
                        .append(" | ").append(d.unchangedCount())
                        .append(" |\n");
                if (maxRegressionCount != null && d.regressedCount() > maxRegressionCount) {
                    gateFailed = true;
                }
            }
            if (minPassRate != null) {
                for (VariantSummary v : report.experiment().variants()) {
                    if (!v.isControl() && v.passRate() < minPassRate) {
                        gateFailed = true;
                    }
                }
            }
            if (minPassRate != null || maxRegressionCount != null) {
                md.append("\n**Gate Status**: ").append(gateFailed ? "FAILED" : "PASSED").append("\n");
            }
        }
        return md.toString();
    }

    public TrialTrajectoryResponse getTrialTrajectory(AuthContext actor, String trialId) {
        EvalAuthHelper.requireSuperAdmin(actor);
        EvalTrialEntity trial = evalTrialMapper.selectById(trialId);
        if (trial == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "eval_trial_not_found");
        }
        List<String> runIds = trial.getRunIds() == null ? List.of() : trial.getRunIds();
        List<Map<String, Object>> checkpoints = new ArrayList<>();
        List<Map<String, Object>> metrics = new ArrayList<>();
        List<Map<String, Object>> interrupts = new ArrayList<>();
        for (String runId : runIds) {
            for (CheckpointEntity ck : checkpointMapper.listByRunId(runId)) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("checkpoint_id", ck.getCheckpointId());
                m.put("parent_checkpoint_id", ck.getParentCheckpointId());
                m.put("checkpoint_ns", ck.getCheckpointNs());
                m.put("superstep", ck.getSuperstep());
                m.put("status", ck.getStatus() == null ? null : ck.getStatus().value());
                m.put("graph_version_id", ck.getGraphVersionId());
                checkpoints.add(m);
            }
            for (RunStepMetricEntity sm : stepMetricMapper.listByRunId(runId)) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("node_id", sm.getNodeId());
                m.put("checkpoint_ns", sm.getCheckpointNs());
                m.put("superstep", sm.getSuperstep());
                m.put("duration_ms", sm.getDurationMs());
                m.put("input_tokens", sm.getInputTokens());
                m.put("cached_input_tokens", sm.getCachedInputTokens());
                m.put("output_tokens", sm.getOutputTokens());
                m.put("error_code", sm.getErrorCode());
                metrics.add(m);
            }
            for (InterruptTicketEntity it : interruptTicketMapper.selectByRunId(runId)) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", it.getId());
                m.put("interrupt_type", it.getInterruptType() == null ? null : it.getInterruptType().name());
                m.put("status", it.getStatus() == null ? null : it.getStatus().name());
                m.put("resolved_by", it.getResolvedBy());
                interrupts.add(m);
            }
        }
        return new TrialTrajectoryResponse(
                trial.getId(),
                trial.getThreadId(),
                trial.getBranchId(),
                trial.getBaseCheckpointId(),
                trial.getHeadCheckpointId(),
                trial.getGraphVersionId(),
                trial.getSuperstepCount() == null ? 0 : trial.getSuperstepCount(),
                trial.getVisitedNodes() == null ? List.of() : trial.getVisitedNodes(),
                trial.getVisitedSubgraphs() == null ? List.of() : trial.getVisitedSubgraphs(),
                checkpoints,
                metrics,
                interrupts);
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
        exp.setSummaryDiff(Map.of());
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
            variant.setExecutionOverrides(toMap(overrides));
            variant.setCreatedAt(now);
            variantMapper.insert(variant);

            if (isControl && controlVariantId == null) {
                controlVariantId = variant.getId();
            }
        }

        exp.setControlVariantId(controlVariantId);
        experimentMapper.updateById(exp);
        return toExperimentResponse(exp);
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

    private List<Map<String, Object>> computeCrossBranchChannelDiffs(
            String ctrlThreadId, String ctrlCkptId, String treatThreadId, String treatCkptId) {
        Map<String, Object> ctrlState = loadCheckpointState(ctrlThreadId, ctrlCkptId);
        Map<String, Object> treatState = loadCheckpointState(treatThreadId, treatCkptId);
        Set<String> allChannels = new LinkedHashSet<>();
        allChannels.addAll(ctrlState.keySet());
        allChannels.addAll(treatState.keySet());

        List<Map<String, Object>> diffs = new ArrayList<>();
        for (String channel : allChannels) {
            Object before = ctrlState.get(channel);
            Object after = treatState.get(channel);
            String status;
            if (!ctrlState.containsKey(channel)) {
                status = "ADDED";
            } else if (!treatState.containsKey(channel)) {
                status = "REMOVED";
            } else if (Objects.equals(before, after)) {
                status = "UNCHANGED";
            } else {
                status = "MODIFIED";
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("channel", channel);
            item.put("status", status);
            item.put("before", before);
            item.put("after", after);
            diffs.add(item);
        }
        return diffs;
    }

    private Map<String, Object> loadCheckpointState(String threadId, String checkpointId) {
        if (isBlank(threadId) || isBlank(checkpointId)) {
            return Map.of();
        }
        CheckpointEntity ck = checkpointMapper.selectByKey(threadId, "", checkpointId);
        if (ck == null || ck.getChannelVersions() == null || ck.getChannelVersions().isEmpty()) {
            return Map.of();
        }
        List<BlobKey> keys = ck.getChannelVersions().entrySet().stream()
                .map(e -> new BlobKey(e.getKey(), e.getValue()))
                .toList();
        List<CheckpointBlobEntity> blobs = checkpointBlobMapper.selectByKeys(threadId, "", keys);
        Map<String, Object> state = new LinkedHashMap<>();
        for (CheckpointBlobEntity blob : blobs) {
            if (blob.getPayloadBytes() == null) {
                continue;
            }
            try {
                state.put(blob.getChannelName(), objectMapper.readValue(blob.getPayloadBytes(), Object.class));
            } catch (IOException ignored) {
                state.put(blob.getChannelName(), Map.of("codec", blob.getCodec()));
            }
        }
        return state;
    }

    private VariantSummary summarizeVariant(EvalExperimentVariantEntity v) {
        EvalRunEntity run = evalRunMapper.selectById(v.getEvalRunId());
        List<EvalTrialEntity> trials = evalTrialMapper.selectList(
                new LambdaQueryWrapper<EvalTrialEntity>().eq(EvalTrialEntity::getEvalRunId, v.getEvalRunId()));
        int total = trials.size();
        int completed = 0;
        int passed = 0;
        double scoreSum = 0.0;
        int scoreCount = 0;
        long inputSum = 0L;
        long outputSum = 0L;
        double stepSum = 0.0;
        BigDecimal costSum = BigDecimal.ZERO;
        List<Long> latencies = new ArrayList<>();
        for (EvalTrialEntity t : trials) {
            if (t.getStatus() == EvalTrialStatus.COMPLETED) {
                completed++;
            }
            if (Boolean.TRUE.equals(t.getFinalPassed())) {
                passed++;
            }
            if (t.getAutoScore() != null) {
                scoreSum += t.getAutoScore().doubleValue();
                scoreCount++;
            }
            inputSum += t.getInputTokens() == null ? 0 : t.getInputTokens();
            outputSum += t.getOutputTokens() == null ? 0 : t.getOutputTokens();
            stepSum += t.getSuperstepCount() == null ? 0 : t.getSuperstepCount();
            costSum = costSum.add(t.getTotalCostUsd() == null ? BigDecimal.ZERO : t.getTotalCostUsd());
            if (t.getLatencyMs() != null) {
                latencies.add(t.getLatencyMs());
            }
        }
        Collections.sort(latencies);
        return new VariantSummary(
                v.getId(),
                v.getVariantKey(),
                v.getLabel(),
                Boolean.TRUE.equals(v.getIsControl()),
                v.getEvalRunId(),
                run == null || run.getStatus() == null ? null : run.getStatus().value(),
                v.getOverrideGraphVersionId(),
                v.getOverrideModelProfileId(),
                v.getOverridePromptVersionId(),
                total,
                completed,
                passed,
                total > 0 ? round4((double) passed / total) : 0.0,
                scoreCount > 0 ? round4(scoreSum / scoreCount) : 0.0,
                percentile(latencies, 0.50),
                percentile(latencies, 0.95),
                total > 0 ? round4(stepSum / total) : 0.0,
                inputSum,
                outputSum,
                costSum.setScale(6, RoundingMode.HALF_UP));
    }

    private ExperimentResponse toExperimentResponse(EvalExperimentEntity exp) {
        List<EvalExperimentVariantEntity> variants = variantMapper.listByExperimentId(exp.getId());
        List<VariantSummary> summaries = variants.stream().map(this::summarizeVariant).toList();
        return new ExperimentResponse(
                exp.getId(),
                exp.getName(),
                exp.getDescription(),
                exp.getMode(),
                exp.getDatasetId(),
                exp.getDatasetVersionId(),
                exp.getControlVariantId(),
                exp.getStatus(),
                summaries,
                exp.getSummaryDiff() == null ? Map.of() : exp.getSummaryDiff(),
                exp.getCreatedBy(),
                exp.getCreatedAt(),
                exp.getFinishedAt());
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

    private static Integer findFirstDivergentIndex(List<String> a, List<String> b) {
        int min = Math.min(a.size(), b.size());
        for (int i = 0; i < min; i++) {
            if (!Objects.equals(a.get(i), b.get(i))) {
                return i;
            }
        }
        return a.size() == b.size() ? null : min;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> toMap(Object obj) {
        if (obj == null) {
            return Map.of();
        }
        return objectMapper.convertValue(obj, Map.class);
    }

    private static long percentile(List<Long> sorted, double p) {
        if (sorted.isEmpty()) {
            return 0L;
        }
        int idx = Math.min(sorted.size() - 1, Math.max(0, (int) Math.ceil(sorted.size() * p) - 1));
        return sorted.get(idx);
    }

    private static double round4(double v) {
        return BigDecimal.valueOf(v).setScale(4, RoundingMode.HALF_UP).doubleValue();
    }

    private static String blankOr(String val, String fallback) {
        return isBlank(val) ? fallback : val.trim();
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
