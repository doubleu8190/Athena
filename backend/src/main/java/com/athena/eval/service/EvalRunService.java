package com.athena.eval.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.athena.common.Ids;
import com.athena.config.AthenaProperties;
import com.athena.eval.entity.EvalDatasetVersionEntity;
import com.athena.eval.entity.EvalGraderResultEntity;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.enums.EvalGraderType;
import com.athena.eval.enums.EvalRunStatus;
import com.athena.eval.enums.EvalTrialStatus;
import com.athena.eval.enums.EvalTriggerSource;
import com.athena.eval.mapper.EvalGraderResultMapper;
import com.athena.eval.mapper.EvalRunMapper;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.mapper.EvalVersionCaseMapper;
import com.athena.eval.model.EvalModels.CaseComparison;
import com.athena.eval.model.EvalModels.CaseMetrics;
import com.athena.eval.model.EvalModels.EvalRunCreateRequest;
import com.athena.eval.model.EvalModels.EvalRunListResponse;
import com.athena.eval.model.EvalModels.EvalRunResponse;
import com.athena.eval.model.EvalModels.EvalTrialDetailResponse;
import com.athena.eval.model.EvalModels.EvalTrialListResponse;
import com.athena.eval.model.EvalModels.EvalTrialResponse;
import com.athena.eval.model.EvalModels.GraderResultResponse;
import com.athena.eval.model.EvalModels.HumanReviewRequest;
import com.athena.eval.model.EvalModels.RunComparison;
import com.athena.eval.model.EvalModels.TrialMessageView;
import com.athena.eval.model.EvalModels.TrialToolCallView;
import com.athena.eval.model.GraderEvidence;
import com.athena.eval.model.EvalRunModels.BudgetConfig;
import com.athena.eval.model.EvalRunModels.JudgeConfig;
import com.athena.eval.model.EvalRunModels.RunSummaryMetrics;
import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.athena.eval.model.EvalTrialModels.TrajectorySummary;
import com.athena.eval.worker.EvalExecutionOverrides;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.model.MessageModels;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;

/**
 * 评测实验任务（EvalRun）、Trial 编排与聚合指标计算服务。
 */
@Service
public class EvalRunService {

    private static final int MAX_PAGE_SIZE = 100;

    private final EvalDatasetService datasetService;
    private final EvalVersionCaseMapper versionCaseMapper;
    private final EvalRunMapper evalRunMapper;
    private final EvalTrialMapper evalTrialMapper;
    private final EvalGraderResultMapper graderResultMapper;
    private final ConversationMessageMapper messageMapper;
    private final RunToolCallMapper toolCallMapper;
    private final AthenaProperties properties;
    private final Clock clock;

    @Autowired
    public EvalRunService(
            EvalDatasetService datasetService,
            EvalVersionCaseMapper versionCaseMapper,
            EvalRunMapper evalRunMapper,
            EvalTrialMapper evalTrialMapper,
            EvalGraderResultMapper graderResultMapper,
            ConversationMessageMapper messageMapper,
            RunToolCallMapper toolCallMapper,
            AthenaProperties properties,
            Clock clock) {
        this.datasetService = datasetService;
        this.versionCaseMapper = versionCaseMapper;
        this.evalRunMapper = evalRunMapper;
        this.evalTrialMapper = evalTrialMapper;
        this.graderResultMapper = graderResultMapper;
        this.messageMapper = messageMapper;
        this.toolCallMapper = toolCallMapper;
        this.properties = properties;
        this.clock = clock;
    }

    @Transactional(rollbackFor = Exception.class)
    public EvalRunResponse createRun(
            AuthContext actor, EvalRunCreateRequest request, EvalTriggerSource triggerSource) {
        String actorId = EvalAuthHelper.requireSuperAdmin(actor);
        return createRunForActor(actorId, request, triggerSource, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public EvalRunResponse createRunForActor(
            String actorId,
            EvalRunCreateRequest request,
            EvalTriggerSource triggerSource,
            Integer requestedVersionNo) {
        if (request == null || request.datasetId() == null || request.datasetId().isBlank()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_run_dataset_required");
        }
        int trialsPerCase = request.trialsPerCase() != null ? request.trialsPerCase() : 1;
        if (trialsPerCase < 1 || trialsPerCase > 10) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_run_trials_invalid");
        }

        EvalDatasetVersionEntity version = datasetService.resolveVersionForRun(
                actorId, request.datasetId().trim(), request.datasetVersionId(), requestedVersionNo);

        List<EvalVersionCaseEntity> versionCases = versionCaseMapper.selectList(
                new LambdaQueryWrapper<EvalVersionCaseEntity>()
                        .eq(EvalVersionCaseEntity::getDatasetVersionId, version.getId())
                        .orderByAsc(EvalVersionCaseEntity::getSortOrder)
                        .orderByAsc(EvalVersionCaseEntity::getId));
        if (versionCases.isEmpty()) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "eval_dataset_version_empty");
        }

        validateBudget(request.budgetConfig());
        EvalExecutionOverrides.validate(request.executionOverrides());

        Instant now = clock.instant();
        String runId = Ids.newId("erun");
        String runName = request.name() != null && !request.name().isBlank()
                ? request.name().trim()
                : "Eval v" + version.getVersionNo();
        EvalTriggerSource source = triggerSource != null ? triggerSource : EvalTriggerSource.WEB;

        EvalRunEntity run = new EvalRunEntity();
        run.setId(runId);
        run.setName(runName);
        run.setDatasetId(version.getDatasetId());
        run.setDatasetVersionId(version.getId());
        EvalRunEntity baseline = findBaseline(version.getDatasetId(), request.baselineRunId());
        run.setBaselineRunId(baseline == null ? null : baseline.getId());
        run.setBaseline(false);
        run.setExecutionOverrides(
                request.executionOverrides() != null
                        ? request.executionOverrides()
                        : ExecutionOverrides.EMPTY);
        run.setJudgeConfig(
                request.judgeConfig() != null ? request.judgeConfig() : JudgeConfig.EMPTY);
        run.setTrialsPerCase(trialsPerCase);
        run.setBudgetConfig(
                request.budgetConfig() != null ? request.budgetConfig() : BudgetConfig.EMPTY);
        run.setStatus(EvalRunStatus.QUEUED);
        run.setSummaryMetrics(RunSummaryMetrics.initial(versionCases.size() * trialsPerCase));
        run.setTriggerSource(source);
        run.setGitCommit(request.gitCommit());
        run.setTriggeredBy(actorId);
        run.setCreatedAt(now);
        run.setUpdatedAt(now);
        evalRunMapper.insert(run);

        List<EvalTrialEntity> trials = new ArrayList<>(versionCases.size() * trialsPerCase);
        for (EvalVersionCaseEntity vc : versionCases) {
            for (int i = 1; i <= trialsPerCase; i++) {
                EvalTrialEntity trial = new EvalTrialEntity();
                trial.setId(Ids.newId("etrial"));
                trial.setEvalRunId(runId);
                trial.setDraftCaseId(vc.getDraftCaseId());
                trial.setVersionCaseId(vc.getId());
                trial.setTrialIndex(i);
                trial.setRunIds(List.of());
                trial.setStatus(EvalTrialStatus.PENDING);
                trial.setInputTokens(0);
                trial.setOutputTokens(0);
                trial.setTotalCostUsd(BigDecimal.ZERO);
                trial.setTrajectorySummary(TrajectorySummary.EMPTY);
                trial.setCreatedAt(now);
                trials.add(trial);
            }
        }
        evalTrialMapper.insert(trials);
        return EvalRunResponse.fromEntity(run);
    }

    public EvalRunListResponse listRuns(
            AuthContext actor, String datasetId, int page, int pageSize) {
        EvalAuthHelper.requireSuperAdmin(actor);
        if (page < 1 || pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_pagination");
        }
        String normalizedDatasetId = datasetId != null && !datasetId.isBlank() ? datasetId.trim() : null;
        LambdaQueryWrapper<EvalRunEntity> wrapper = new LambdaQueryWrapper<>();
        if (normalizedDatasetId != null) {
            wrapper.eq(EvalRunEntity::getDatasetId, normalizedDatasetId);
        }
        wrapper.orderByDesc(EvalRunEntity::getCreatedAt).orderByDesc(EvalRunEntity::getId);

        Page<EvalRunEntity> result = evalRunMapper.selectPage(new Page<>(page, pageSize), wrapper);
        List<EvalRunResponse> items = result.getRecords().stream().map(EvalRunResponse::fromEntity).toList();
        EvalRunEntity recommendedBaseline = normalizedDatasetId != null
                ? findBaseline(normalizedDatasetId, null)
                : null;
        return new EvalRunListResponse(
                items,
                result.getTotal(),
                page,
                pageSize,
                recommendedBaseline != null ? EvalRunResponse.fromEntity(recommendedBaseline) : null);
    }

    public EvalRunResponse getRun(AuthContext actor, String runId) {
        EvalAuthHelper.requireSuperAdmin(actor);
        return EvalRunResponse.fromEntity(requireRun(runId));
    }

    @Transactional(rollbackFor = Exception.class)
    public EvalRunResponse cancelRun(AuthContext actor, String runId) {
        EvalAuthHelper.requireSuperAdmin(actor);
        evalRunMapper.lockRun(runId);
        EvalRunEntity run = requireRun(runId);
        if (run.getStatus() != null && run.getStatus().isTerminal()) {
            return EvalRunResponse.fromEntity(run);
        }
        evalTrialMapper.cancelPendingTrials(runId);
        Instant now = clock.instant();
        run.setStatus(EvalRunStatus.CANCELLED);
        run.setFinishedAt(now);
        run.setUpdatedAt(now);
        evalRunMapper.update(null, new LambdaUpdateWrapper<EvalRunEntity>()
                .eq(EvalRunEntity::getId, runId)
                .set(EvalRunEntity::getStatus, run.getStatus())
                .set(EvalRunEntity::getFinishedAt, now)
                .set(EvalRunEntity::getUpdatedAt, now));
        refreshRunSummary(runId);
        return EvalRunResponse.fromEntity(requireRun(runId));
    }

    public EvalTrialListResponse listTrials(
            AuthContext actor, String runId, EvalTrialStatus status, int page, int pageSize) {
        return listTrials(actor, runId, status, null, null, page, pageSize);
    }

    public EvalTrialListResponse listTrials(
            AuthContext actor,
            String runId,
            EvalTrialStatus status,
            String reviewStatus,
            Boolean autoPassed,
            int page,
            int pageSize) {
        EvalAuthHelper.requireSuperAdmin(actor);
        requireRun(runId);
        if (page < 1 || pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_pagination");
        }
        LambdaQueryWrapper<EvalTrialEntity> wrapper = new LambdaQueryWrapper<EvalTrialEntity>()
                .eq(EvalTrialEntity::getEvalRunId, runId);
        if (status != null) {
            wrapper.eq(EvalTrialEntity::getStatus, status);
        }
        if (autoPassed != null) {
            wrapper.eq(EvalTrialEntity::getAutoPassed, autoPassed);
        }
        if (reviewStatus != null && !reviewStatus.isBlank()) {
            String normalizedReview = reviewStatus.trim().toLowerCase();
            switch (normalizedReview) {
                case "all" -> {
                    // no additional filter
                }
                case "reviewed" -> wrapper.isNotNull(EvalTrialEntity::getHumanOverridePassed);
                case "unreviewed" -> wrapper.isNull(EvalTrialEntity::getHumanOverridePassed);
                case "disagreed" ->
                        wrapper.isNotNull(EvalTrialEntity::getHumanOverridePassed)
                                .isNotNull(EvalTrialEntity::getAutoPassed)
                                .apply("human_override_passed <> auto_passed");
                case "borderline" ->
                        wrapper.isNotNull(EvalTrialEntity::getAutoScore)
                                .ge(EvalTrialEntity::getAutoScore, new BigDecimal("0.4"))
                                .le(EvalTrialEntity::getAutoScore, new BigDecimal("0.7"));
                default ->
                        throw new DomainException(
                                HttpStatus.UNPROCESSABLE_ENTITY, "eval_trial_filter_invalid");
            }
        }
        wrapper.orderByAsc(EvalTrialEntity::getCreatedAt).orderByAsc(EvalTrialEntity::getId);
        Page<EvalTrialEntity> result = evalTrialMapper.selectPage(new Page<>(page, pageSize), wrapper);

        Map<String, EvalVersionCaseEntity> versionCaseMap = loadVersionCaseMap(result.getRecords());
        List<EvalTrialResponse> items = result.getRecords().stream()
                .map(
                        t -> {
                            EvalVersionCaseEntity vc = versionCaseMap.get(t.getVersionCaseId());
                            return EvalTrialResponse.fromEntity(
                                    t,
                                    vc != null ? vc.getCaseKey() : t.getDraftCaseId(),
                                    vc != null ? vc.getTitle() : "");
                        })
                .toList();
        return new EvalTrialListResponse(items, result.getTotal(), page, pageSize);
    }

    public EvalTrialDetailResponse getTrialDetail(AuthContext actor, String trialId) {
        EvalAuthHelper.requireSuperAdmin(actor);
        EvalTrialEntity trial = evalTrialMapper.selectById(trialId);
        if (trial == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "eval_trial_not_found");
        }
        EvalVersionCaseEntity vc = versionCaseMapper.selectById(trial.getVersionCaseId());
        EvalTrialResponse trialResp = EvalTrialResponse.fromEntity(
                trial,
                vc != null ? vc.getCaseKey() : trial.getDraftCaseId(),
                vc != null ? vc.getTitle() : "");

        List<TrialMessageView> messages = List.of();
        List<TrialToolCallView> toolCalls = List.of();
        if (trial.getSessionId() != null) {
            List<ConversationMessageEntity> msgRows = messageMapper.selectList(
                    new LambdaQueryWrapper<ConversationMessageEntity>()
                            .eq(ConversationMessageEntity::getSessionId, trial.getSessionId())
                            .orderByAsc(ConversationMessageEntity::getSequence));
            messages = msgRows.stream()
                    .map(
                            m -> new TrialMessageView(
                                    m.getId(),
                                    m.getRole() != null ? m.getRole().value() : null,
                                    MessageModels.extractText(m.getParts()),
                                    m.getSequence(),
                                    m.getCreatedAt()))
                    .toList();

            List<RunToolCallEntity> tcRows = toolCallMapper.selectList(
                    new LambdaQueryWrapper<RunToolCallEntity>()
                            .eq(RunToolCallEntity::getSessionId, trial.getSessionId())
                            .orderByAsc(RunToolCallEntity::getOrdinal));
            toolCalls = tcRows.stream()
                    .map(
                            tc -> new TrialToolCallView(
                                    tc.getId(),
                                    tc.getToolId(),
                                    tc.getFunctionName(),
                                    tc.getStatus(),
                                    Boolean.TRUE.equals(tc.getMocked()),
                                    tc.getOutcome() != null
                                            ? tc.getOutcome()
                                            : Map.of(),
                                    tc.getStartedAt(),
                                    tc.getFinishedAt()))
                    .toList();
        }

        List<EvalGraderResultEntity> graderRows = graderResultMapper.selectList(
                new LambdaQueryWrapper<EvalGraderResultEntity>()
                        .eq(EvalGraderResultEntity::getTrialId, trialId)
                        .orderByAsc(EvalGraderResultEntity::getCreatedAt));
        List<GraderResultResponse> graderResults = graderRows.stream().map(GraderResultResponse::fromEntity).toList();

        return new EvalTrialDetailResponse(trialResp, messages, toolCalls, graderResults);
    }

    @Transactional(rollbackFor = Exception.class)
    public EvalTrialDetailResponse submitHumanReview(
            AuthContext actor, String trialId, HumanReviewRequest request) {
        String actorId = EvalAuthHelper.requireSuperAdmin(actor);
        if (trialId == null || trialId.isBlank()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_trial_id_invalid");
        }
        EvalTrialEntity trial = evalTrialMapper.selectById(trialId.trim());
        if (trial == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "eval_trial_not_found");
        }
        if (trial.getStatus() == null || !trial.getStatus().isTerminal()) {
            throw new DomainException(HttpStatus.CONFLICT, "eval_trial_not_terminal");
        }
        if (request == null || request.passed() == null) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "eval_human_review_invalid");
        }
        BigDecimal score;
        if (request.score() != null) {
            if (request.score().compareTo(BigDecimal.ZERO) < 0
                    || request.score().compareTo(BigDecimal.ONE) > 0) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "eval_human_review_invalid");
            }
            score = request.score().setScale(4, RoundingMode.HALF_UP);
        } else {
            score = Boolean.TRUE.equals(request.passed()) ? BigDecimal.ONE : BigDecimal.ZERO;
        }
        String reasoning =
                request.reasoning() != null && !request.reasoning().isBlank()
                        ? request.reasoning().trim()
                        : null;
        if (reasoning != null && reasoning.length() > 4000) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "eval_human_review_invalid");
        }

        Map<String, Object> evidence = new LinkedHashMap<>();
        if (trial.getAutoScore() != null) {
            evidence.put("previous_auto_score", trial.getAutoScore());
        }
        if (trial.getAutoPassed() != null) {
            evidence.put("previous_auto_passed", trial.getAutoPassed());
            evidence.put(
                    "agreed_with_auto",
                    Objects.equals(trial.getAutoPassed(), request.passed()));
        }

        Instant now = clock.instant();
        EvalGraderResultEntity reviewResult = new EvalGraderResultEntity();
        reviewResult.setId(Ids.newId("escore"));
        reviewResult.setTrialId(trial.getId());
        reviewResult.setGraderName("human_review");
        reviewResult.setGraderType(EvalGraderType.HUMAN);
        reviewResult.setScore(score);
        reviewResult.setMaxScore(BigDecimal.ONE);
        reviewResult.setPassed(request.passed());
        reviewResult.setReasoning(reasoning);
        reviewResult.setEvidence(GraderEvidence.EMPTY);
        reviewResult.setReviewerId(actorId);
        reviewResult.setCreatedAt(now);
        graderResultMapper.insert(reviewResult);

        // 保留原始 auto_score / auto_passed，仅更新人工覆盖分与最终判定
        trial.setHumanOverrideScore(score);
        trial.setHumanOverridePassed(request.passed());
        trial.setFinalPassed(request.passed());
        evalTrialMapper.updateById(trial);

        refreshRunSummary(trial.getEvalRunId());
        return getTrialDetail(actor, trial.getId());
    }

    /**
     * 重新汇总 EvalRun 的聚合指标并在全部 Trial 终态时流转 Run 状态。
     */
    @Transactional(rollbackFor = Exception.class)
    public void refreshRunSummary(String evalRunId) {
        evalRunMapper.lockRun(evalRunId);
        EvalRunEntity run = evalRunMapper.selectById(evalRunId);
        if (run == null) {
            return;
        }
        List<EvalTrialEntity> trials = evalTrialMapper.selectList(
                new LambdaQueryWrapper<EvalTrialEntity>()
                        .eq(EvalTrialEntity::getEvalRunId, evalRunId));

        int totalTrials = trials.size();
        int completedTrials = 0;
        int passedTrials = 0;
        int failedTrials = 0;
        int errorTrials = 0;
        long totalInputTokens = 0L;
        long totalOutputTokens = 0L;
        BigDecimal totalCost = BigDecimal.ZERO;
        List<Long> latencies = new ArrayList<>();
        List<BigDecimal> scores = new ArrayList<>();
        List<BigDecimal> autoScores = new ArrayList<>();
        int humanReviewedCount = 0;
        int judgeHumanComparableCount = 0;
        int judgeHumanAgreedCount = 0;
        Map<String, List<EvalTrialEntity>> byCase = new LinkedHashMap<>();

        boolean allTerminal = !trials.isEmpty();
        boolean anyStarted = false;
        for (EvalTrialEntity t : trials) {
            byCase.computeIfAbsent(t.getDraftCaseId(), k -> new ArrayList<>()).add(t);
            if (t.getStatus() != EvalTrialStatus.PENDING) {
                anyStarted = true;
            }
            if (t.getStatus() == null || !t.getStatus().isTerminal()) {
                allTerminal = false;
            } else {
                completedTrials++;
                if (t.getStatus() == EvalTrialStatus.FAILED || t.getStatus() == EvalTrialStatus.TIMEOUT) {
                    errorTrials++;
                }
                if (Boolean.TRUE.equals(t.getFinalPassed())) {
                    passedTrials++;
                } else {
                    failedTrials++;
                }
            }
            if (t.getLatencyMs() != null) {
                latencies.add(t.getLatencyMs());
            }
            BigDecimal effectiveScore =
                    t.getHumanOverrideScore() != null
                            ? t.getHumanOverrideScore()
                            : t.getAutoScore();
            if (effectiveScore != null) {
                scores.add(effectiveScore);
            }
            if (t.getAutoScore() != null) {
                autoScores.add(t.getAutoScore());
            }
            if (t.getHumanOverridePassed() != null) {
                humanReviewedCount++;
                if (t.getAutoPassed() != null) {
                    judgeHumanComparableCount++;
                    if (Objects.equals(t.getAutoPassed(), t.getHumanOverridePassed())) {
                        judgeHumanAgreedCount++;
                    }
                }
            }
            totalInputTokens += t.getInputTokens() != null ? t.getInputTokens() : 0;
            totalOutputTokens += t.getOutputTokens() != null ? t.getOutputTokens() : 0;
            if (t.getTotalCostUsd() != null) {
                totalCost = totalCost.add(t.getTotalCostUsd());
            }
        }

        int caseCount = byCase.size();
        int casePassAtK = 0;
        int casePassPowK = 0;
        for (List<EvalTrialEntity> caseTrials : byCase.values()) {
            boolean anyPassed = caseTrials.stream().anyMatch(t -> Boolean.TRUE.equals(t.getFinalPassed()));
            boolean allPassed = !caseTrials.isEmpty()
                    && caseTrials.stream()
                            .allMatch(t -> Boolean.TRUE.equals(t.getFinalPassed()));
            if (anyPassed) {
                casePassAtK++;
            }
            if (allPassed) {
                casePassPowK++;
            }
        }

        BudgetConfig budget = run.getBudgetConfig();
        if ((run.getStatus() == EvalRunStatus.QUEUED || run.getStatus() == EvalRunStatus.RUNNING)
                && (exceedsTokens(budget, totalInputTokens + totalOutputTokens)
                        || exceedsCost(budget, totalCost))) {
            int cancelled = evalTrialMapper.cancelPendingTrials(evalRunId);
            completedTrials += cancelled;
            failedTrials += cancelled;
            run.setStatus(EvalRunStatus.BUDGET_EXCEEDED);
            run.setFinishedAt(clock.instant());
        }

        double passRate = completedTrials > 0 ? (double) passedTrials / completedTrials : 0.0;
        double passAtKRate = caseCount > 0 ? (double) casePassAtK / caseCount : 0.0;
        double passPowKRate = caseCount > 0 ? (double) casePassPowK / caseCount : 0.0;
        double meanScore = scores.isEmpty()
                ? 0.0
                : scores.stream()
                        .mapToDouble(BigDecimal::doubleValue)
                        .average()
                        .orElse(0.0);

        Collections.sort(latencies);
        long p50Latency = percentile(latencies, 0.50);
        long p95Latency = percentile(latencies, 0.95);

        RunSummaryMetrics summary = new RunSummaryMetrics(
                totalTrials,
                completedTrials,
                passedTrials,
                failedTrials,
                errorTrials,
                round4(passRate),
                caseCount,
                round4(passAtKRate),
                round4(passPowKRate),
                round4(meanScore),
                p50Latency,
                p95Latency,
                totalInputTokens,
                totalOutputTokens,
                totalCost);

        Instant now = clock.instant();
        run.setSummaryMetrics(summary);
        run.setUpdatedAt(now);
        if (run.getStatus() != EvalRunStatus.CANCELLED && run.getStatus() != EvalRunStatus.BUDGET_EXCEEDED) {
            if (allTerminal) {
                run.setStatus(
                        errorTrials > 0 && errorTrials == totalTrials ? EvalRunStatus.FAILED : EvalRunStatus.COMPLETED);
                if (run.getFinishedAt() == null) {
                    run.setFinishedAt(now);
                }
            } else if (anyStarted && run.getStatus() == EvalRunStatus.QUEUED) {
                run.setStatus(EvalRunStatus.RUNNING);
                if (run.getStartedAt() == null) {
                    run.setStartedAt(now);
                }
            }
        }
        EvalRunEntity update = new EvalRunEntity();
        update.setId(evalRunId);
        update.setStatus(run.getStatus());
        update.setStartedAt(run.getStartedAt());
        update.setFinishedAt(run.getFinishedAt());
        update.setUpdatedAt(now);
        update.setSummaryMetrics(summary);
        evalRunMapper.updateById(update);
    }

    private static void validateBudget(BudgetConfig budget) {
        if (budget == null) {
            return;
        }
        if ((budget.maxTokens() != null && budget.maxTokens() < 0)
                || (budget.maxCostUsd() != null && budget.maxCostUsd().signum() < 0)
                || (budget.inputCostPerMillionTokens() != null
                        && budget.inputCostPerMillionTokens().signum() < 0)
                || (budget.outputCostPerMillionTokens() != null
                        && budget.outputCostPerMillionTokens().signum() < 0)
                || (budget.trialTimeoutSeconds() != null && budget.trialTimeoutSeconds() <= 0)
                || (budget.gradingTimeoutSeconds() != null && budget.gradingTimeoutSeconds() <= 0)
                || (budget.maxTurns() != null && budget.maxTurns() <= 0)
                || (budget.maxToolCalls() != null && budget.maxToolCalls() <= 0)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_budget_invalid");
        }
        if (budget.maxCostUsd() != null
                && (budget.inputCostPerMillionTokens() == null
                        || budget.outputCostPerMillionTokens() == null)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "eval_budget_token_rates_required");
        }
    }

    private static boolean exceedsTokens(BudgetConfig budget, long totalTokens) {
        return budget != null && budget.maxTokens() != null && totalTokens > budget.maxTokens();
    }

    private static boolean exceedsCost(BudgetConfig budget, BigDecimal totalCost) {
        return budget != null
                && budget.maxCostUsd() != null
                && totalCost.compareTo(budget.maxCostUsd()) > 0;
    }

    @SuppressWarnings("null")
    private EvalRunEntity findBaseline(String datasetId, String baselineId) {
        if (baselineId == null || baselineId.isBlank()) {
            return evalRunMapper.selectOne(new LambdaQueryWrapper<EvalRunEntity>()
                    .eq(EvalRunEntity::getDatasetId, datasetId)
                    .eq(EvalRunEntity::getBaseline, true)
                    .eq(EvalRunEntity::getStatus, EvalRunStatus.COMPLETED));
        }
        EvalRunEntity baseline = requireRun(baselineId);
        if (!datasetId.equals(baseline.getDatasetId()) || baseline.getStatus() != EvalRunStatus.COMPLETED) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_baseline_invalid");
        }
        return baseline;
    }

    @SuppressWarnings("null")
    @Transactional(rollbackFor = Exception.class)
    public EvalRunResponse setBaseline(AuthContext actor, String runId, boolean enabled) {
        EvalAuthHelper.requireSuperAdmin(actor);
        EvalRunEntity run = requireRun(runId);
        evalRunMapper.lockDataset(run.getDatasetId());
        if (enabled) {
            findBaseline(run.getDatasetId(), runId);
            evalRunMapper.update(null, new LambdaUpdateWrapper<EvalRunEntity>()
                    .eq(EvalRunEntity::getDatasetId, run.getDatasetId())
                    .eq(EvalRunEntity::getBaseline, true)
                    .set(EvalRunEntity::getBaseline, false)
                    .set(EvalRunEntity::getUpdatedAt, clock.instant()));
        }
        evalRunMapper.update(null, new LambdaUpdateWrapper<EvalRunEntity>()
                .eq(EvalRunEntity::getId, runId)
                .set(EvalRunEntity::getBaseline, enabled)
                .set(EvalRunEntity::getUpdatedAt, clock.instant()));
        return EvalRunResponse.fromEntity(requireRun(runId));
    }

    public RunComparison compareRuns(AuthContext actor, String runId, String baselineId) {
        EvalAuthHelper.requireSuperAdmin(actor);
        EvalRunEntity run = requireRun(runId);
        EvalRunEntity baseline = findBaseline(run.getDatasetId(),
                baselineId == null ? run.getBaselineRunId() : baselineId);
        if (baseline == null || run.getStatus() != EvalRunStatus.COMPLETED) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_comparison_unavailable");
        }
        Map<String, CaseMetrics> current = caseMetrics(runId);
        Map<String, CaseMetrics> previous = caseMetrics(baseline.getId());
        var caseIds = new TreeSet<>(current.keySet());
        caseIds.addAll(previous.keySet());
        List<CaseComparison> cases = new ArrayList<>(caseIds.size());
        for (String caseId : caseIds) {
            CaseMetrics before = previous.get(caseId);
            CaseMetrics after = current.get(caseId);
            String change;
            if (before == null) {
                change = "ADDED";
            } else if (after == null) {
                change = "REMOVED";
            } else if (after.passRate() < before.passRate()) {
                change = "REGRESSED";
            } else if (after.passRate() > before.passRate()) {
                change = "IMPROVED";
            } else {
                change = after.passPowK() ? "PASSING" : "FAILING";
            }
            cases.add(new CaseComparison(caseId, change, before, after));
        }
        return new RunComparison(runId, baseline.getId(), cases);
    }

    @SuppressWarnings("null")
    private Map<String, CaseMetrics> caseMetrics(String runId) {
        List<EvalTrialEntity> trials = evalTrialMapper.selectList(new LambdaQueryWrapper<EvalTrialEntity>()
                .eq(EvalTrialEntity::getEvalRunId, runId));
        Map<String, EvalVersionCaseEntity> versions = loadVersionCaseMap(trials);
        Map<String, CaseMetrics> metrics = new LinkedHashMap<>();
        for (var entry : trials.stream().collect(Collectors.groupingBy(EvalTrialEntity::getDraftCaseId)).entrySet()) {
            List<EvalTrialEntity> samples = entry.getValue();
            EvalVersionCaseEntity version = versions.get(samples.getFirst().getVersionCaseId());
            long passed = samples.stream().filter(t -> Boolean.TRUE.equals(t.getFinalPassed())).count();
            double score = samples.stream().map(EvalTrialEntity::getAutoScore).filter(Objects::nonNull)
                    .mapToDouble(BigDecimal::doubleValue).average().orElse(0);
            double latency = samples.stream().map(EvalTrialEntity::getLatencyMs).filter(Objects::nonNull)
                    .mapToLong(Long::longValue).average().orElse(0);
            long tokens = samples.stream().mapToLong(t -> Objects.requireNonNullElse(t.getInputTokens(), 0)
                    + (long) Objects.requireNonNullElse(t.getOutputTokens(), 0)).sum();
            String caseKey = version != null ? version.getCaseKey() : entry.getKey();
            String title = version != null ? version.getTitle() : "";
            metrics.put(entry.getKey(), new CaseMetrics(caseKey, title,
                    samples.size(), (double) passed / samples.size(), passed > 0, passed == samples.size(),
                    round4(score), Math.round(latency), Math.round((double) tokens / samples.size())));
        }
        return metrics;
    }

    public EvalRunEntity requireRun(String runId) {
        if (runId == null || runId.isBlank()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_run_id_invalid");
        }
        EvalRunEntity entity = evalRunMapper.selectById(runId.trim());
        if (entity == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "eval_run_not_found");
        }
        return entity;
    }

    @SuppressWarnings("null")
    private Map<String, EvalVersionCaseEntity> loadVersionCaseMap(List<EvalTrialEntity> trials) {
        Set<String> ids = trials.stream()
                .map(EvalTrialEntity::getVersionCaseId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (ids.isEmpty()) {
            return Map.of();
        }
        return versionCaseMapper.selectByIds(ids).stream()
                .collect(Collectors.toMap(EvalVersionCaseEntity::getId, v -> v));
    }

    private static long percentile(List<Long> sorted, double p) {
        if (sorted.isEmpty()) {
            return 0L;
        }
        int idx = (int) Math.ceil(p * sorted.size()) - 1;
        idx = Math.max(0, Math.min(idx, sorted.size() - 1));
        return sorted.get(idx);
    }

    private static double round4(double value) {
        return BigDecimal.valueOf(value).setScale(4, RoundingMode.HALF_UP).doubleValue();
    }
}
