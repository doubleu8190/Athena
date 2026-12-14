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
import com.athena.eval.model.EvalRunModels.BudgetConfig;
import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.athena.eval.model.EvalRunModels.JudgeConfig;
import com.athena.eval.model.EvalRunModels.RunSummaryMetrics;
import com.athena.eval.model.GraderEvidence;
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
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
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

        private final EvalDatasetService datasetService;
        private final EvalVersionCaseMapper versionCaseMapper;
        private final EvalRunMapper evalRunMapper;
        private final EvalTrialMapper evalTrialMapper;
        private final EvalGraderResultMapper graderResultMapper;
        private final ConversationMessageMapper messageMapper;
        private final RunToolCallMapper toolCallMapper;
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
                        Clock clock) {
                this.datasetService = datasetService;
                this.versionCaseMapper = versionCaseMapper;
                this.evalRunMapper = evalRunMapper;
                this.evalTrialMapper = evalTrialMapper;
                this.graderResultMapper = graderResultMapper;
                this.messageMapper = messageMapper;
                this.toolCallMapper = toolCallMapper;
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
                int trialsPerCase = EvalRunSummarySupport.validateCreateRequest(request);
                EvalDatasetVersionEntity version = datasetService.resolveVersionForRun(
                                actorId,
                                request.datasetId().trim(),
                                request.datasetVersionId(),
                                requestedVersionNo);
                List<EvalVersionCaseEntity> versionCases = loadVersionCases(version.getId());
                EvalRunSummarySupport.validateBudget(request.budgetConfig());
                EvalExecutionOverrides.validate(request.executionOverrides());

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
                evalTrialMapper.insert(
                                EvalRunSummarySupport.buildInitialTrials(
                                                run.getId(), versionCases, trialsPerCase, now));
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
                validatePagination(page, pageSize);

                LambdaQueryWrapper<EvalTrialEntity> wrapper = EvalRunSummarySupport.buildTrialFilterWrapper(
                                runId, status, reviewStatus, autoPassed);
                Page<EvalTrialEntity> result = evalTrialMapper.selectPage(new Page<>(page, pageSize), wrapper);
                Map<String, EvalVersionCaseEntity> versionCaseMap = loadVersionCaseMap(result.getRecords());
                List<EvalTrialResponse> items = result.getRecords().stream()
                                .map(
                                                t -> {
                                                        EvalVersionCaseEntity vc = versionCaseMap
                                                                        .get(t.getVersionCaseId());
                                                        return EvalTrialResponse.fromEntity(
                                                                        t,
                                                                        vc != null ? vc.getCaseKey()
                                                                                        : t.getDraftCaseId(),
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
                BigDecimal score = EvalRunSummarySupport.resolveReviewScore(request);
                String reasoning = EvalRunSummarySupport.resolveReviewReasoning(request);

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
                RunSummaryMetrics summary = EvalRunSummarySupport.computeAndApplySummary(run, trials, evalTrialMapper,
                                now);

                EvalRunEntity update = new EvalRunEntity();
                update.setId(evalRunId);
                update.setStatus(run.getStatus());
                update.setStartedAt(run.getStartedAt());
                update.setFinishedAt(run.getFinishedAt());
                update.setUpdatedAt(now);
                update.setSummaryMetrics(summary);
                evalRunMapper.updateById(update);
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
                        throw new DomainException(
                                        HttpStatus.UNPROCESSABLE_ENTITY, "eval_comparison_unavailable");
                }
                Map<String, CaseMetrics> current = loadCaseMetrics(runId);
                Map<String, CaseMetrics> previous = loadCaseMetrics(baseline.getId());
                List<CaseComparison> cases = EvalRunSummarySupport.compareCaseMetrics(current, previous);
                return new RunComparison(runId, baseline.getId(), cases);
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
                        throw new DomainException(
                                        HttpStatus.UNPROCESSABLE_ENTITY, "eval_dataset_version_empty");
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
                                request.executionOverrides() != null
                                                ? request.executionOverrides()
                                                : ExecutionOverrides.EMPTY);
                run.setJudgeConfig(
                                request.judgeConfig() != null ? request.judgeConfig() : JudgeConfig.EMPTY);
                run.setTrialsPerCase(trialsPerCase);
                run.setBudgetConfig(
                                request.budgetConfig() != null ? request.budgetConfig() : BudgetConfig.EMPTY);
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

        @SuppressWarnings("null")
        private List<TrialMessageView> loadTrialMessages(String sessionId) {
                if (sessionId == null) {
                        return List.of();
                }
                return messageMapper
                                .selectList(
                                                new LambdaQueryWrapper<ConversationMessageEntity>()
                                                                .eq(ConversationMessageEntity::getSessionId, sessionId)
                                                                .orderByAsc(ConversationMessageEntity::getSequence))
                                .stream()
                                .map(
                                                m -> new TrialMessageView(
                                                                m.getId(),
                                                                m.getRole() != null ? m.getRole().value() : null,
                                                                MessageModels.extractText(m.getParts()),
                                                                m.getSequence(),
                                                                m.getCreatedAt()))
                                .toList();
        }

        @SuppressWarnings("null")
        private List<TrialToolCallView> loadTrialToolCalls(String sessionId) {
                if (sessionId == null) {
                        return List.of();
                }
                return toolCallMapper
                                .selectList(
                                                new LambdaQueryWrapper<RunToolCallEntity>()
                                                                .eq(RunToolCallEntity::getSessionId, sessionId)
                                                                .orderByAsc(RunToolCallEntity::getOrdinal))
                                .stream()
                                .map(
                                                tc -> new TrialToolCallView(
                                                                tc.getId(),
                                                                tc.getToolId(),
                                                                tc.getFunctionName(),
                                                                tc.getStatus(),
                                                                Boolean.TRUE.equals(tc.getMocked()),
                                                                tc.getOutcome() != null ? tc.getOutcome() : Map.of(),
                                                                tc.getStartedAt(),
                                                                tc.getFinishedAt()))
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

        @SuppressWarnings("null")
        private Map<String, CaseMetrics> loadCaseMetrics(String runId) {
                List<EvalTrialEntity> trials = evalTrialMapper.selectList(
                                new LambdaQueryWrapper<EvalTrialEntity>()
                                                .eq(EvalTrialEntity::getEvalRunId, runId));
                return EvalRunSummarySupport.buildCaseMetrics(trials, loadVersionCaseMap(trials));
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
}
