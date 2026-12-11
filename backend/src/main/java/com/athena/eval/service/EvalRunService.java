package com.athena.eval.service;

import com.athena.common.Ids;
import com.athena.config.AthenaProperties;
import com.athena.eval.entity.EvalDatasetVersionEntity;
import com.athena.eval.entity.EvalGraderResultEntity;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.entity.EvalVersionCaseEntity;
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
import com.athena.eval.model.EvalModels.TrialMessageView;
import com.athena.eval.model.EvalModels.TrialToolCallView;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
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
import java.util.stream.Collectors;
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
    private static final Set<String> TERMINAL_TRIAL_STATUSES =
            Set.of("completed", "failed", "timeout", "cancelled");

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
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    @Transactional(rollbackFor = Exception.class)
    public EvalRunResponse createRun(
            AuthContext actor, EvalRunCreateRequest request, String triggerSource) {
        String actorId = EvalAuthHelper.requireSuperAdmin(actor);
        return createRunForActor(actorId, request, triggerSource, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public EvalRunResponse createRunForActor(
            String actorId,
            EvalRunCreateRequest request,
            String triggerSource,
            Integer requestedVersionNo) {
        if (request == null || request.datasetId() == null || request.datasetId().isBlank()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_run_dataset_required");
        }
        int trialsPerCase = request.trialsPerCase() != null ? request.trialsPerCase() : 1;
        if (trialsPerCase < 1 || trialsPerCase > 10) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_run_trials_invalid");
        }

        EvalDatasetVersionEntity version =
                datasetService.resolveVersionForRun(
                        actorId, request.datasetId().trim(), request.datasetVersionId(), requestedVersionNo);

        List<EvalVersionCaseEntity> versionCases =
                versionCaseMapper.selectList(
                        new LambdaQueryWrapper<EvalVersionCaseEntity>()
                                .eq(EvalVersionCaseEntity::getDatasetVersionId, version.getId())
                                .orderByAsc(EvalVersionCaseEntity::getSortOrder)
                                .orderByAsc(EvalVersionCaseEntity::getId));
        if (versionCases.isEmpty()) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "eval_dataset_version_empty");
        }

        Instant now = clock.instant();
        String runId = Ids.newId("erun");
        String runName =
                request.name() != null && !request.name().isBlank()
                        ? request.name().trim()
                        : "Eval v" + version.getVersionNo();
        String source =
                triggerSource != null && Set.of("web", "api", "ci").contains(triggerSource)
                        ? triggerSource
                        : "web";

        EvalRunEntity run = new EvalRunEntity();
        run.setId(runId);
        run.setName(runName);
        run.setDatasetId(version.getDatasetId());
        run.setDatasetVersionId(version.getId());
        run.setBaselineRunId(request.baselineRunId());
        run.setIsBaseline(false);
        run.setTargetConfigJson(
                request.targetConfig() != null ? request.targetConfig() : Map.of());
        run.setJudgeConfigJson(request.judgeConfig() != null ? request.judgeConfig() : Map.of());
        run.setTrialsPerCase(trialsPerCase);
        run.setBudgetConfigJson(
                request.budgetConfig() != null ? request.budgetConfig() : Map.of());
        run.setStatus("queued");
        run.setSummaryMetricsJson(
                Map.of(
                        "total_trials",
                        versionCases.size() * trialsPerCase,
                        "completed_trials",
                        0,
                        "passed_trials",
                        0,
                        "failed_trials",
                        0));
        run.setTriggerSource(source);
        run.setGitCommit(request.gitCommit());
        run.setTriggeredBy(actorId);
        run.setCreatedAt(now);
        run.setUpdatedAt(now);
        evalRunMapper.insert(run);

        for (EvalVersionCaseEntity vc : versionCases) {
            for (int i = 1; i <= trialsPerCase; i++) {
                EvalTrialEntity trial = new EvalTrialEntity();
                trial.setId(Ids.newId("etrial"));
                trial.setEvalRunId(runId);
                trial.setCaseId(vc.getCaseId());
                trial.setVersionCaseId(vc.getId());
                trial.setTrialIndex(i);
                trial.setRunIdsJson(List.of());
                trial.setStatus("pending");
                trial.setInputTokens(0);
                trial.setOutputTokens(0);
                trial.setTotalCostUsd(BigDecimal.ZERO);
                trial.setTrajectorySummaryJson(Map.of());
                trial.setCreatedAt(now);
                evalTrialMapper.insert(trial);
            }
        }
        return EvalRunResponse.fromEntity(run);
    }

    public EvalRunListResponse listRuns(
            AuthContext actor, String datasetId, int page, int pageSize) {
        EvalAuthHelper.requireSuperAdmin(actor);
        if (page < 1 || pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_pagination");
        }
        LambdaQueryWrapper<EvalRunEntity> wrapper = new LambdaQueryWrapper<>();
        if (datasetId != null && !datasetId.isBlank()) {
            wrapper.eq(EvalRunEntity::getDatasetId, datasetId.trim());
        }
        wrapper.orderByDesc(EvalRunEntity::getCreatedAt).orderByDesc(EvalRunEntity::getId);

        Page<EvalRunEntity> result = evalRunMapper.selectPage(new Page<>(page, pageSize), wrapper);
        List<EvalRunResponse> items =
                result.getRecords().stream().map(EvalRunResponse::fromEntity).toList();
        return new EvalRunListResponse(items, result.getTotal(), page, pageSize);
    }

    public EvalRunResponse getRun(AuthContext actor, String runId) {
        EvalAuthHelper.requireSuperAdmin(actor);
        return EvalRunResponse.fromEntity(requireRun(runId));
    }

    @Transactional(rollbackFor = Exception.class)
    public EvalRunResponse cancelRun(AuthContext actor, String runId) {
        EvalAuthHelper.requireSuperAdmin(actor);
        EvalRunEntity run = requireRun(runId);
        if (Set.of("completed", "failed", "cancelled", "budget_exceeded").contains(run.getStatus())) {
            return EvalRunResponse.fromEntity(run);
        }
        evalTrialMapper.cancelPendingTrials(runId);
        Instant now = clock.instant();
        run.setStatus("cancelled");
        run.setFinishedAt(now);
        run.setUpdatedAt(now);
        evalRunMapper.updateById(run);
        refreshRunSummary(runId);
        return EvalRunResponse.fromEntity(requireRun(runId));
    }

    public EvalTrialListResponse listTrials(
            AuthContext actor, String runId, String status, int page, int pageSize) {
        return listTrials(actor, runId, status, null, null, page, pageSize);
    }

    public EvalTrialListResponse listTrials(
            AuthContext actor,
            String runId,
            String status,
            String reviewStatus,
            Boolean autoPassed,
            int page,
            int pageSize) {
        EvalAuthHelper.requireSuperAdmin(actor);
        requireRun(runId);
        if (page < 1 || pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_pagination");
        }
        LambdaQueryWrapper<EvalTrialEntity> wrapper =
                new LambdaQueryWrapper<EvalTrialEntity>().eq(EvalTrialEntity::getEvalRunId, runId);
        if (status != null && !status.isBlank()) {
            wrapper.eq(EvalTrialEntity::getStatus, status.trim().toUpperCase());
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
        Page<EvalTrialEntity> result =
                evalTrialMapper.selectPage(new Page<>(page, pageSize), wrapper);

        Map<String, EvalVersionCaseEntity> versionCaseMap = loadVersionCaseMap(result.getRecords());
        List<EvalTrialResponse> items =
                result.getRecords().stream()
                        .map(
                                t -> {
                                    EvalVersionCaseEntity vc =
                                            versionCaseMap.get(t.getVersionCaseId());
                                    return EvalTrialResponse.fromEntity(
                                            t,
                                            vc != null ? vc.getCaseKey() : t.getCaseId(),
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
        EvalTrialResponse trialResp =
                EvalTrialResponse.fromEntity(
                        trial,
                        vc != null ? vc.getCaseKey() : trial.getCaseId(),
                        vc != null ? vc.getTitle() : "");

        List<TrialMessageView> messages = List.of();
        List<TrialToolCallView> toolCalls = List.of();
        if (trial.getSessionId() != null) {
            List<ConversationMessageEntity> msgRows =
                    messageMapper.selectList(
                            new LambdaQueryWrapper<ConversationMessageEntity>()
                                    .eq(ConversationMessageEntity::getSessionId, trial.getSessionId())
                                    .orderByAsc(ConversationMessageEntity::getSequence));
            messages =
                    msgRows.stream()
                            .map(
                                    m ->
                                            new TrialMessageView(
                                                    m.getId(),
                                                    m.getRole(),
                                                    extractTextFromParts(m.getParts()),
                                                    m.getSequence(),
                                                    m.getCreatedAt()))
                            .toList();

            List<RunToolCallEntity> tcRows =
                    toolCallMapper.selectList(
                            new LambdaQueryWrapper<RunToolCallEntity>()
                                    .eq(RunToolCallEntity::getSessionId, trial.getSessionId())
                                    .orderByAsc(RunToolCallEntity::getOrdinal));
            toolCalls =
                    tcRows.stream()
                            .map(
                                    tc ->
                                            new TrialToolCallView(
                                                    tc.getId(),
                                                    tc.getToolId(),
                                                    tc.getModelName(),
                                                    tc.getStatus(),
                                                    Boolean.TRUE.equals(tc.getMocked()),
                                                    tc.getOutcome() != null
                                                            ? tc.getOutcome()
                                                            : Map.of(),
                                                    tc.getStartedAt(),
                                                    tc.getFinishedAt()))
                            .toList();
        }

        List<EvalGraderResultEntity> graderRows =
                graderResultMapper.selectList(
                        new LambdaQueryWrapper<EvalGraderResultEntity>()
                                .eq(EvalGraderResultEntity::getTrialId, trialId)
                                .orderByAsc(EvalGraderResultEntity::getCreatedAt));
        List<GraderResultResponse> graderResults =
                graderRows.stream().map(GraderResultResponse::fromEntity).toList();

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
        if (!TERMINAL_TRIAL_STATUSES.contains(trial.getStatus())) {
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
        reviewResult.setGraderType("human");
        reviewResult.setScore(score);
        reviewResult.setMaxScore(BigDecimal.ONE);
        reviewResult.setPassed(request.passed());
        reviewResult.setReasoning(reasoning);
        reviewResult.setEvidenceJson(evidence);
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
    public synchronized void refreshRunSummary(String evalRunId) {
        EvalRunEntity run = evalRunMapper.selectById(evalRunId);
        if (run == null) {
            return;
        }
        List<EvalTrialEntity> trials =
                evalTrialMapper.selectList(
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
            byCase.computeIfAbsent(t.getCaseId(), k -> new ArrayList<>()).add(t);
            if (!"pending".equals(t.getStatus())) {
                anyStarted = true;
            }
            if (!TERMINAL_TRIAL_STATUSES.contains(t.getStatus())) {
                allTerminal = false;
            } else {
                completedTrials++;
                if ("failed".equals(t.getStatus()) || "timeout".equals(t.getStatus())) {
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
            boolean anyPassed =
                    caseTrials.stream().anyMatch(t -> Boolean.TRUE.equals(t.getFinalPassed()));
            boolean allPassed =
                    !caseTrials.isEmpty()
                            && caseTrials.stream()
                                    .allMatch(t -> Boolean.TRUE.equals(t.getFinalPassed()));
            if (anyPassed) {
                casePassAtK++;
            }
            if (allPassed) {
                casePassPowK++;
            }
        }

        double passRate = completedTrials > 0 ? (double) passedTrials / completedTrials : 0.0;
        double passAtKRate = caseCount > 0 ? (double) casePassAtK / caseCount : 0.0;
        double passPowKRate = caseCount > 0 ? (double) casePassPowK / caseCount : 0.0;
        double meanScore =
                scores.isEmpty()
                        ? 0.0
                        : scores.stream()
                                .mapToDouble(BigDecimal::doubleValue)
                                .average()
                                .orElse(0.0);
        double autoMeanScore =
                autoScores.isEmpty()
                        ? 0.0
                        : autoScores.stream()
                                .mapToDouble(BigDecimal::doubleValue)
                                .average()
                                .orElse(0.0);
        Double judgeHumanAgreementRate =
                judgeHumanComparableCount > 0
                        ? round4((double) judgeHumanAgreedCount / judgeHumanComparableCount)
                        : null;

        Collections.sort(latencies);
        long p50Latency = percentile(latencies, 0.50);
        long p95Latency = percentile(latencies, 0.95);

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total_trials", totalTrials);
        summary.put("completed_trials", completedTrials);
        summary.put("passed_trials", passedTrials);
        summary.put("failed_trials", failedTrials);
        summary.put("error_trials", errorTrials);
        summary.put("pass_rate", round4(passRate));
        summary.put("case_count", caseCount);
        summary.put("case_pass_at_k", round4(passAtKRate));
        summary.put("case_pass_pow_k", round4(passPowKRate));
        summary.put("mean_score", round4(meanScore));
        summary.put("auto_mean_score", round4(autoMeanScore));
        summary.put("p50_latency_ms", p50Latency);
        summary.put("p95_latency_ms", p95Latency);
        summary.put("total_input_tokens", totalInputTokens);
        summary.put("total_output_tokens", totalOutputTokens);
        summary.put("total_cost_usd", totalCost);
        summary.put("human_reviewed_count", humanReviewedCount);
        summary.put("judge_human_comparable_count", judgeHumanComparableCount);
        summary.put("judge_human_agreed_count", judgeHumanAgreedCount);
        summary.put("judge_human_agreement_rate", judgeHumanAgreementRate);

        Instant now = clock.instant();
        run.setSummaryMetricsJson(summary);
        run.setUpdatedAt(now);
        if (!"cancelled".equals(run.getStatus()) && !"budget_exceeded".equals(run.getStatus())) {
            if (allTerminal) {
                run.setStatus(
                        errorTrials > 0 && errorTrials == totalTrials ? "failed" : "completed");
                if (run.getFinishedAt() == null) {
                    run.setFinishedAt(now);
                }
            } else if (anyStarted && "queued".equals(run.getStatus())) {
                run.setStatus("running");
                if (run.getStartedAt() == null) {
                    run.setStartedAt(now);
                }
            }
        }
        evalRunMapper.updateById(run);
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

    private Map<String, EvalVersionCaseEntity> loadVersionCaseMap(List<EvalTrialEntity> trials) {
        Set<String> ids =
                trials.stream()
                        .map(EvalTrialEntity::getVersionCaseId)
                        .filter(Objects::nonNull)
                        .collect(Collectors.toSet());
        if (ids.isEmpty()) {
            return Map.of();
        }
        return versionCaseMapper.selectBatchIds(ids).stream()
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

    @SuppressWarnings("unchecked")
    private static String extractTextFromParts(List<Object> parts) {
        if (parts == null || parts.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Object part : parts) {
            if (part instanceof Map<?, ?> map) {
                Object type = map.get("type");
                if ("text".equals(type) && map.get("text") instanceof String text) {
                    if (!sb.isEmpty()) {
                        sb.append('\n');
                    }
                    sb.append(text);
                }
            }
        }
        return sb.toString();
    }
}
