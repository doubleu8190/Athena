package com.athena.eval.service;

import com.athena.common.Ids;
import com.athena.eval.entity.EvalDatasetVersionEntity;
import com.athena.eval.entity.EvalGraderResultEntity;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.enums.EvalGraderType;
import com.athena.eval.enums.EvalRunStatus;
import com.athena.eval.enums.EvalTrialStatus;
import com.athena.eval.enums.EvalTriggerSource;
import com.athena.eval.experiment.EvalExperimentService;
import com.athena.eval.mapper.EvalGraderResultMapper;
import com.athena.eval.mapper.EvalRunMapper;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.mapper.EvalVersionCaseMapper;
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
import com.athena.eval.model.EvalRunModels.BudgetConfig;
import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.athena.eval.model.EvalRunModels.JudgeConfig;
import com.athena.eval.model.EvalRunModels.RunSummaryMetrics;
import com.athena.eval.model.EvalTrialModels.TrajectorySummary;
import com.athena.eval.model.GraderEvidence;
import com.athena.eval.worker.EvalExecutionOverrides;
import com.athena.graph.projection.ConversationMessageViewMapper;
import com.athena.graph.projection.ToolCallAuditMapper;
import com.athena.message.model.MessageModels;
import com.athena.org.service.UserLookupService;
import com.athena.run.model.RunModels;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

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
    private final ConversationMessageViewMapper messageMapper;
    private final ToolCallAuditMapper toolCallMapper;
    private final Clock clock;
    private final UserLookupService userLookupService;
    private final EvalExperimentService experimentService;
    private final EvalRunComparisonService comparisonService;

    @Autowired
    public EvalRunService(
            EvalDatasetService datasetService,
            EvalVersionCaseMapper versionCaseMapper,
            EvalRunMapper evalRunMapper,
            EvalTrialMapper evalTrialMapper,
            EvalGraderResultMapper graderResultMapper,
            ConversationMessageViewMapper messageMapper,
            ToolCallAuditMapper toolCallMapper,
            Clock clock,
            UserLookupService userLookupService,
            EvalExperimentService experimentService,
            EvalRunComparisonService comparisonService) {
        this.datasetService = datasetService;
        this.versionCaseMapper = versionCaseMapper;
        this.evalRunMapper = evalRunMapper;
        this.evalTrialMapper = evalTrialMapper;
        this.graderResultMapper = graderResultMapper;
        this.messageMapper = messageMapper;
        this.toolCallMapper = toolCallMapper;
        this.clock = clock;
        this.userLookupService = userLookupService;
        this.experimentService = experimentService;
        this.comparisonService = comparisonService;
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
        int trialsPerCase = validateCreateRequest(request);
        EvalDatasetVersionEntity version = datasetService.resolveVersionForRun(
                actorId,
                request.datasetId().trim(),
                request.datasetVersionId(),
                requestedVersionNo);
        List<EvalVersionCaseEntity> versionCases = loadVersionCases(version.getId());
        validateBudget(request.budgetConfig());
        EvalExecutionOverrides.validate(request.executionOverrides());
        if (request.executionOverrides() != null) {
            EvalAuthHelper.validateRunAsUser(userLookupService, request.executionOverrides().runAsUserId());
        }

        Instant now = clock.instant();
        EvalRunEntity run = buildEvalRunEntity(
                actorId,
                request,
                triggerSource,
                version,
                versionCases.size(),
                trialsPerCase,
                now);
        evalRunMapper.insert(run);
        evalTrialMapper.insert(buildInitialTrials(run.getId(), versionCases, trialsPerCase, now));
        return EvalRunResponse.fromEntity(run);
    }

    @SuppressWarnings("null")
    public EvalRunListResponse listRuns(
            AuthContext actor, String datasetId, int page, int pageSize) {
        EvalAuthHelper.requireSuperAdmin(actor);
        validatePagination(page, pageSize);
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
                recommendedBaseline != null
                        ? EvalRunResponse.fromEntity(recommendedBaseline)
                        : null);
    }

    public EvalRunResponse getRun(AuthContext actor, String runId) {
        EvalAuthHelper.requireSuperAdmin(actor);
        return EvalRunResponse.fromEntity(requireRun(runId));
    }

    @SuppressWarnings("null")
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
        evalRunMapper.update(
                null,
                new LambdaUpdateWrapper<EvalRunEntity>()
                        .eq(EvalRunEntity::getId, runId)
                        .set(EvalRunEntity::getStatus, EvalRunStatus.CANCELLED)
                        .set(EvalRunEntity::getFinishedAt, now)
                        .set(EvalRunEntity::getUpdatedAt, now));
        refreshRunSummary(runId);
        return EvalRunResponse.fromEntity(requireRun(runId));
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
        validatePagination(page, pageSize);

        LambdaQueryWrapper<EvalTrialEntity> wrapper = buildTrialFilterWrapper(
                runId, status, reviewStatus, autoPassed);
        Page<EvalTrialEntity> result = evalTrialMapper.selectPage(new Page<>(page, pageSize), wrapper);
        Map<String, EvalVersionCaseEntity> versionCaseMap = comparisonService.loadVersionCaseMap(result.getRecords());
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

    @SuppressWarnings("null")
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
        List<TrialMessageView> messages = loadTrialMessages(trial.getSessionId());
        List<TrialToolCallView> toolCalls = loadTrialToolCalls(trial.getSessionId());
        List<GraderResultResponse> graderResults = graderResultMapper
                .selectList(
                        new LambdaQueryWrapper<EvalGraderResultEntity>()
                                .eq(EvalGraderResultEntity::getTrialId, trialId)
                                .orderByAsc(EvalGraderResultEntity::getCreatedAt))
                .stream()
                .map(GraderResultResponse::fromEntity)
                .toList();
        return new EvalTrialDetailResponse(trialResp, messages, toolCalls, graderResults);
    }

    @Transactional(rollbackFor = Exception.class)
    public EvalTrialDetailResponse submitHumanReview(
            AuthContext actor, String trialId, HumanReviewRequest request) {
        String actorId = EvalAuthHelper.requireSuperAdmin(actor);
        EvalTrialEntity trial = requireTerminalTrial(trialId);
        BigDecimal score = resolveReviewScore(request);
        String reasoning = resolveReviewReasoning(request);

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

        trial.setHumanOverrideScore(score);
        trial.setHumanOverridePassed(request.passed());
        trial.setFinalPassed(request.passed());
        evalTrialMapper.updateById(trial);

        refreshRunSummary(trial.getEvalRunId());
        return getTrialDetail(actor, trial.getId());
    }

    @SuppressWarnings("null")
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
        Instant now = clock.instant();
        RunSummaryMetrics summary = comparisonService.computeAndApplySummary(run, trials, now);

        EvalRunEntity update = new EvalRunEntity();
        update.setId(evalRunId);
        update.setStatus(run.getStatus());
        update.setStartedAt(run.getStartedAt());
        update.setFinishedAt(run.getFinishedAt());
        update.setUpdatedAt(now);
        update.setSummaryMetrics(summary);
        evalRunMapper.updateById(update);
        if (run.getExperimentId() != null) {
            experimentService.refreshExperimentSummary(run.getExperimentId());
        }
    }

    @SuppressWarnings("null")
    @Transactional(rollbackFor = Exception.class)
    public EvalRunResponse setBaseline(AuthContext actor, String runId, boolean enabled) {
        EvalAuthHelper.requireSuperAdmin(actor);
        EvalRunEntity run = requireRun(runId);
        evalRunMapper.lockDataset(run.getDatasetId());
        if (enabled) {
            findBaseline(run.getDatasetId(), runId);
            evalRunMapper.update(
                    null,
                    new LambdaUpdateWrapper<EvalRunEntity>()
                            .eq(EvalRunEntity::getDatasetId, run.getDatasetId())
                            .eq(EvalRunEntity::getBaseline, true)
                            .set(EvalRunEntity::getBaseline, false)
                            .set(EvalRunEntity::getUpdatedAt, clock.instant()));
        }
        evalRunMapper.update(
                null,
                new LambdaUpdateWrapper<EvalRunEntity>()
                        .eq(EvalRunEntity::getId, runId)
                        .set(EvalRunEntity::getBaseline, enabled)
                        .set(EvalRunEntity::getUpdatedAt, clock.instant()));
        return EvalRunResponse.fromEntity(requireRun(runId));
    }

    public RunComparison compareRuns(AuthContext actor, String runId, String baselineId) {
        EvalAuthHelper.requireSuperAdmin(actor);
        EvalRunEntity run = requireRun(runId);
        EvalRunEntity baseline = findBaseline(
                run.getDatasetId(), baselineId == null ? run.getBaselineRunId() : baselineId);
        if (baseline == null || run.getStatus() != EvalRunStatus.COMPLETED) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_comparison_unavailable");
        }
        return comparisonService.compareRuns(runId, baseline.getId());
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
    private List<EvalVersionCaseEntity> loadVersionCases(String versionId) {
        List<EvalVersionCaseEntity> versionCases = versionCaseMapper.selectList(
                new LambdaQueryWrapper<EvalVersionCaseEntity>()
                        .eq(EvalVersionCaseEntity::getDatasetVersionId, versionId)
                        .orderByAsc(EvalVersionCaseEntity::getSortOrder)
                        .orderByAsc(EvalVersionCaseEntity::getId));
        if (versionCases.isEmpty()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_dataset_version_empty");
        }
        return versionCases;
    }

    private EvalRunEntity buildEvalRunEntity(
            String actorId,
            EvalRunCreateRequest request,
            EvalTriggerSource triggerSource,
            EvalDatasetVersionEntity version,
            int caseCount,
            int trialsPerCase,
            Instant now) {
        String runName = request.name() != null && !request.name().isBlank()
                ? request.name().trim()
                : "Eval v" + version.getVersionNo();
        EvalRunEntity baseline = findBaseline(version.getDatasetId(), request.baselineRunId());

        EvalRunEntity run = new EvalRunEntity();
        run.setId(Ids.newId("erun"));
        run.setName(runName);
        run.setDatasetId(version.getDatasetId());
        run.setDatasetVersionId(version.getId());
        run.setBaselineRunId(baseline == null ? null : baseline.getId());
        run.setBaseline(false);
        run.setExecutionOverrides(
                request.executionOverrides() != null ? request.executionOverrides() : ExecutionOverrides.EMPTY);
        run.setJudgeConfig(request.judgeConfig() != null ? request.judgeConfig() : JudgeConfig.EMPTY);
        run.setTrialsPerCase(trialsPerCase);
        run.setBudgetConfig(request.budgetConfig() != null ? request.budgetConfig() : BudgetConfig.EMPTY);
        run.setStatus(EvalRunStatus.QUEUED);
        run.setSummaryMetrics(RunSummaryMetrics.initial(caseCount * trialsPerCase));
        run.setTriggerSource(triggerSource != null ? triggerSource : EvalTriggerSource.WEB);
        run.setGitCommit(request.gitCommit());
        run.setTriggeredBy(actorId);
        run.setCreatedAt(now);
        run.setUpdatedAt(now);
        return run;
    }

    private static void validatePagination(int page, int pageSize) {
        if (page < 1 || pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_pagination");
        }
    }

    private List<TrialMessageView> loadTrialMessages(String sessionId) {
        if (sessionId == null) {
            return List.of();
        }
        return messageMapper.listBySessionOrdered(sessionId).stream()
                .map(
                        m -> new TrialMessageView(
                                m.getId(),
                                m.getRole() != null ? m.getRole().toLowerCase() : null,
                                MessageModels.extractViewText(m.getParts()),
                                m.getSequence(),
                                m.getCreatedAt()))
                .toList();
    }

    private List<TrialToolCallView> loadTrialToolCalls(String sessionId) {
        if (sessionId == null) {
            return List.of();
        }
        return toolCallMapper.listBySessionOrdered(sessionId).stream()
                .map(
                        tc -> new TrialToolCallView(
                                tc.getId(),
                                tc.getToolId(),
                                tc.getFunctionName() != null ? tc.getFunctionName() : tc.getToolId(),
                                RunModels.mapToolCallStatus(tc.getStatus()),
                                false,
                                tc.getSummaryText() != null ? Map.of("summary", tc.getSummaryText()) : Map.of(),
                                tc.getCreatedAt(),
                                tc.getCreatedAt()))
                .toList();
    }

    private EvalTrialEntity requireTerminalTrial(String trialId) {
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
        return trial;
    }

    @SuppressWarnings("null")
    private EvalRunEntity findBaseline(String datasetId, String baselineId) {
        if (baselineId == null || baselineId.isBlank()) {
            return evalRunMapper.selectOne(
                    new LambdaQueryWrapper<EvalRunEntity>()
                            .eq(EvalRunEntity::getDatasetId, datasetId)
                            .eq(EvalRunEntity::getBaseline, true)
                            .eq(EvalRunEntity::getStatus, EvalRunStatus.COMPLETED));
        }
        EvalRunEntity baseline = requireRun(baselineId);
        if (!datasetId.equals(baseline.getDatasetId())
                || baseline.getStatus() != EvalRunStatus.COMPLETED) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_baseline_invalid");
        }
        return baseline;
    }

    private static void validateBudget(BudgetConfig budget) {
        if (budget == null) {
            return;
        }
        if (hasNegativeBudgetValue(budget) || hasNonPositiveLimit(budget)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_budget_invalid");
        }
        if (budget.maxCostUsd() != null
                && (budget.inputCostPerMillionTokens() == null
                        || budget.outputCostPerMillionTokens() == null)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_budget_token_rates_required");
        }
    }

    private static boolean hasNegativeBudgetValue(BudgetConfig budget) {
        return (budget.maxTokens() != null && budget.maxTokens() < 0)
                || (budget.maxCostUsd() != null && budget.maxCostUsd().signum() < 0)
                || (budget.inputCostPerMillionTokens() != null
                        && budget.inputCostPerMillionTokens().signum() < 0)
                || (budget.outputCostPerMillionTokens() != null
                        && budget.outputCostPerMillionTokens().signum() < 0);
    }

    private static boolean hasNonPositiveLimit(BudgetConfig budget) {
        return (budget.trialTimeoutSeconds() != null && budget.trialTimeoutSeconds() <= 0)
                || (budget.gradingTimeoutSeconds() != null && budget.gradingTimeoutSeconds() <= 0)
                || (budget.maxTurns() != null && budget.maxTurns() <= 0)
                || (budget.maxToolCalls() != null && budget.maxToolCalls() <= 0);
    }

    private static int validateCreateRequest(EvalRunCreateRequest request) {
        if (request == null || request.datasetId() == null || request.datasetId().isBlank()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_run_dataset_required");
        }
        int trialsPerCase = request.trialsPerCase() != null ? request.trialsPerCase() : 1;
        if (trialsPerCase < 1 || trialsPerCase > 10) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_run_trials_invalid");
        }
        return trialsPerCase;
    }

    private static List<EvalTrialEntity> buildInitialTrials(
            String runId,
            List<EvalVersionCaseEntity> versionCases,
            int trialsPerCase,
            Instant now) {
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
        return trials;
    }

    @SuppressWarnings("null")
    private static LambdaQueryWrapper<EvalTrialEntity> buildTrialFilterWrapper(
            String runId, EvalTrialStatus status, String reviewStatus, Boolean autoPassed) {
        LambdaQueryWrapper<EvalTrialEntity> wrapper = new LambdaQueryWrapper<EvalTrialEntity>()
                .eq(EvalTrialEntity::getEvalRunId, runId);
        if (status != null) {
            wrapper.eq(EvalTrialEntity::getStatus, status);
        }
        if (autoPassed != null) {
            wrapper.eq(EvalTrialEntity::getAutoPassed, autoPassed);
        }
        applyReviewStatusFilter(wrapper, reviewStatus);
        wrapper.orderByAsc(EvalTrialEntity::getCreatedAt).orderByAsc(EvalTrialEntity::getId);
        return wrapper;
    }

    @SuppressWarnings("null")
    private static void applyReviewStatusFilter(
            LambdaQueryWrapper<EvalTrialEntity> wrapper, String reviewStatus) {
        if (reviewStatus == null || reviewStatus.isBlank()) {
            return;
        }
        switch (reviewStatus.trim().toLowerCase()) {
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
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_trial_filter_invalid");
        }
    }

    private static BigDecimal resolveReviewScore(HumanReviewRequest request) {
        if (request == null || request.passed() == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_human_review_invalid");
        }
        if (request.score() == null) {
            return Boolean.TRUE.equals(request.passed()) ? BigDecimal.ONE : BigDecimal.ZERO;
        }
        if (request.score().compareTo(BigDecimal.ZERO) < 0
                || request.score().compareTo(BigDecimal.ONE) > 0) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_human_review_invalid");
        }
        return request.score().setScale(4, RoundingMode.HALF_UP);
    }

    private static String resolveReviewReasoning(HumanReviewRequest request) {
        String reasoning = request.reasoning() != null && !request.reasoning().isBlank()
                ? request.reasoning().trim()
                : null;
        if (reasoning != null && reasoning.length() > 4000) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_human_review_invalid");
        }
        return reasoning;
    }

    Map<String, EvalVersionCaseEntity> loadVersionCaseMap(List<EvalTrialEntity> trials) {
        return comparisonService.loadVersionCaseMap(trials);
    }

    static double round4(double value) {
        return EvalRunComparisonService.round4(value);
    }
}
