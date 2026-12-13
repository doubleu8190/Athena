package com.athena.eval.worker;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import com.athena.common.Ids;
import com.athena.config.AthenaProperties;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.enums.EvalGraderType;
import com.athena.eval.enums.EvalRunStatus;
import com.athena.common.enums.EvalToolExecutionMode;
import com.athena.eval.enums.EvalTrialStatus;
import com.athena.memory.enums.MemoryScope;
import com.athena.eval.grader.EvalGraderEngine;
import com.athena.eval.grader.EvalGraderEngine.GradingOutcome;
import com.athena.eval.grader.TrialEvidence;
import com.athena.eval.mapper.EvalRunMapper;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.mapper.EvalVersionCaseMapper;
import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.athena.eval.model.EvalCaseModels.AttachmentRef;
import com.athena.eval.model.EvalCaseModels.ContextSetup;
import com.athena.eval.model.EvalCaseModels.EvalCasePayload;
import com.athena.eval.model.EvalCaseModels.EvalTurn;
import com.athena.eval.model.EvalCaseModels.InitialMemory;
import com.athena.eval.model.EvalRunModels.BudgetConfig;
import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.athena.eval.model.EvalTrialModels.InterruptDecision;
import com.athena.eval.model.EvalTrialModels.TrajectorySummary;
import com.athena.eval.service.EvalRunService;
import com.athena.file.entity.SessionFileEntity;
import com.athena.file.enums.FileExtractionStatus;
import com.athena.file.enums.SessionFileSource;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.memory.service.MemoryService;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.enums.ConversationMessageRole;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.model.MessageModels;
import com.athena.preference.entity.UserMemoryEntity;
import com.athena.preference.mapper.UserMemoryMapper;
import com.athena.preference.enums.UserMemorySource;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunStatus;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunModels.RunSubmitRequest;
import com.athena.run.service.RunEventPublisher;
import com.athena.run.service.RunService;
import com.athena.run.service.RunSnapshotService;
import com.athena.run.worker.RunExecutionOptions;
import com.athena.run.worker.RunExecutor;
import com.athena.session.entity.SessionEntity;
import com.athena.session.enums.SessionOrigin;
import com.athena.session.mapper.SessionMapper;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;

/**
 * 单个评测 Trial 执行器：构建隔离会话与上下文、按脚本驱动单轮/多轮执行、收集轨迹并触发评分。
 */
@Component
public class EvalTrialRunner {

    private static final Logger log = LoggerFactory.getLogger(EvalTrialRunner.class);

    private final EvalRunMapper evalRunMapper;
    private final EvalTrialMapper evalTrialMapper;
    private final EvalVersionCaseMapper versionCaseMapper;
    private final EvalRunService evalRunService;
    private final EvalGraderEngine graderEngine;
    private final SessionMapper sessionMapper;
    private final RunService runService;
    private final RunMapper runMapper;
    private final RunExecutor runExecutor;
    private final ConversationMessageMapper messageMapper;
    private final RunToolCallMapper toolCallMapper;
    private final UserMemoryMapper userMemoryMapper;
    private final SessionFileMapper sessionFileMapper;
    private final ObjectStorageService objectStorageService;
    private final MemoryService memoryService;
    private final RunSnapshotService runSnapshotService;
    private final AthenaProperties properties;
    private final Clock clock;
    private final EvalInterruptHandler interrupts;

    public EvalTrialRunner(
            EvalRunMapper evalRunMapper,
            EvalTrialMapper evalTrialMapper,
            EvalVersionCaseMapper versionCaseMapper,
            EvalRunService evalRunService,
            EvalGraderEngine graderEngine,
            SessionMapper sessionMapper,
            RunService runService,
            RunMapper runMapper,
            RunExecutor runExecutor,
            ConversationMessageMapper messageMapper,
            RunToolCallMapper toolCallMapper,
            UserMemoryMapper userMemoryMapper,
            SessionFileMapper sessionFileMapper,
            ObjectStorageService objectStorageService,
            MemoryService memoryService,
            RunSnapshotService runSnapshotService,
            AthenaProperties properties,
            Clock clock,
            EvalInterruptHandler interrupts) {
        this.evalRunMapper = evalRunMapper;
        this.evalTrialMapper = evalTrialMapper;
        this.versionCaseMapper = versionCaseMapper;
        this.evalRunService = evalRunService;
        this.graderEngine = graderEngine;
        this.sessionMapper = sessionMapper;
        this.runService = runService;
        this.runMapper = runMapper;
        this.runExecutor = runExecutor;
        this.messageMapper = messageMapper;
        this.toolCallMapper = toolCallMapper;
        this.userMemoryMapper = userMemoryMapper;
        this.sessionFileMapper = sessionFileMapper;
        this.objectStorageService = objectStorageService;
        this.memoryService = memoryService;
        this.runSnapshotService = runSnapshotService;
        this.properties = properties;
        this.clock = clock;
        this.interrupts = interrupts;
    }

    public void executeTrial(EvalTrialEntity trial) {
        executeTrialPhase(trial);
        if (trial != null && trial.getStatus() == EvalTrialStatus.AWAITING_GRADING) {
            gradeTrialPhase(trial);
        }
    }

    /**
     * 阶段一：执行评测用例（多轮对话、工具调用与轨迹落库），成功后置为 awaiting_grading。
     */
    @SuppressWarnings("null")
    public void executeTrialPhase(EvalTrialEntity trial) {
        String trialId = trial.getId();
        String evalRunId = trial.getEvalRunId();
        long startNs = System.nanoTime();
        Instant trialStarted = clock.instant();
        try (AutoCloseable ignored = RunEventPublisher.suppressRealtimeForCurrentThread()) {
            EvalRunEntity evalRun = evalRunMapper.selectById(evalRunId);
            if (evalRun == null
                    || evalRun.getStatus() == EvalRunStatus.CANCELLED
                    || evalRun.getStatus() == EvalRunStatus.BUDGET_EXCEEDED) {
                markTrialCancelled(trial);
                return;
            }
            if (evalRun.getStatus() == EvalRunStatus.QUEUED) {
                evalRunMapper.markStarted(evalRunId, trialStarted);
            }
            EvalVersionCaseEntity versionCase = versionCaseMapper.selectById(trial.getVersionCaseId());
            if (versionCase == null || versionCase.getPayload() == null) {
                markTrialFailed(trial, "eval_version_case_missing", startNs);
                return;
            }
            EvalCasePayload payload = versionCase.getPayload();
            ContextSetup contextSetup = payload.contextSetup();
            ExecutionOverrides executionOverrides = evalRun.getExecutionOverrides() != null
                    ? evalRun.getExecutionOverrides()
                    : ExecutionOverrides.EMPTY;

            String ownerId = evalRun.getTriggeredBy();
            String projectId = contextSetup.projectId();
            BudgetConfig budget = evalRun.getBudgetConfig();
            Integer maxToolCalls = budget != null ? budget.maxToolCalls() : null;
            EvalToolExecutionMode defaultToolMode =
                    properties.getEval().getDefaultToolExecutionMode() != null
                            ? properties.getEval().getDefaultToolExecutionMode()
                            : EvalToolExecutionMode.MOCK_EXTERNAL;
            EvalToolExecutionMode effectiveToolMode =
                    executionOverrides.toolExecutionMode() != null
                            ? executionOverrides.toolExecutionMode()
                            : defaultToolMode;
            var interceptor = new EvalToolMockDecorator(payload.toolMocks(), effectiveToolMode);
            RunExecutionOptions options = EvalExecutionOverrides.build(executionOverrides,
                    interceptor,
                    size -> maxToolCalls == null
                            || evalTrialMapper.countEvalTrialCalls(trialId) + size <= maxToolCalls);
            List<String> skillIds = contextSetup.defaultSkillIds().stream()
                    .filter(options.tools()::allowsSkill).toList();
            List<String> kbIds = contextSetup.knowledgeBaseIds();
            List<String> inputFileIds = contextSetup.attachments().stream()
                    .map(AttachmentRef::fileId)
                    .filter(id -> id != null && !id.isBlank())
                    .toList();
            String modelProfileId = executionOverrides.modelProfileId();

            Instant now = clock.instant();
            String sessionId = Ids.newId("sess");
            SessionEntity session = new SessionEntity();
            session.setId(sessionId);
            session.setOwnerId(ownerId);
            session.setTitle("[Eval] " + versionCase.getCaseKey() + " #" + trial.getTrialIndex());
            session.setProjectId(projectId);
            session.setLastMessageSequence(0L);
            session.setOrigin(SessionOrigin.EVAL);
            session.setEvalTrialId(trialId);
            session.setCreatedAt(now);
            session.setUpdatedAt(now);
            sessionMapper.insert(session);

            trial.setSessionId(sessionId);
            evalTrialMapper.updateById(trial);

            seedInitialMemories(ownerId, projectId, sessionId, trialId, contextSetup.initialMemories());
            List<String> evalInputFileIds = cloneAttachmentsForEvalSession(
                    ownerId, sessionId, trialId, inputFileIds, now);

            List<String> userTurns = extractUserTurns(payload.turns(), false);
            if (budget != null && budget.maxTurns() != null && userTurns.size() > budget.maxTurns()) {
                markTrialFailed(trial, "eval_max_turns_exceeded", startNs);
                return;
            }
            if (userTurns.isEmpty()) {
                markTrialFailed(trial, "eval_case_has_no_turns", startNs);
                return;
            }

            int timeoutSeconds = properties.getEval().getDefaultTrialTimeoutSeconds();

            if (budget != null && budget.trialTimeoutSeconds() != null) {
                timeoutSeconds = budget.trialTimeoutSeconds();
            }
            Instant trialDeadline = trialStarted.plusSeconds(timeoutSeconds);
            List<String> runIds = new ArrayList<>();
            int[] tokenTotals = new int[] { 0, 0 };
            String lastError = null;
            ApprovalPolicy approvalPolicy = payload.approvalPolicy();
            List<String> inputAnswers = new ArrayList<>(extractUserTurns(payload.turns(), true));
            inputAnswers.addAll(approvalPolicy.inputAnswers());
            List<InterruptDecision> decisions = new ArrayList<>();

            for (int i = 0; i < userTurns.size(); i++) {
                if (!clock.instant().isBefore(trialDeadline)) {
                    lastError = "eval_trial_timeout";
                    break;
                }
                String turnText = userTurns.get(i);
                RunSubmitRequest req = new RunSubmitRequest(
                        Ids.newId("ereq"),
                        turnText,
                        i == 0 ? skillIds : List.of(),
                        i == 0 ? evalInputFileIds : List.of(),
                        kbIds.isEmpty() ? null : kbIds,
                        modelProfileId);
                RunResponse created = runService.createEvalRun(sessionId, ownerId, trialId, req);
                runIds.add(created.id());
                trial.setRunIds(List.copyOf(runIds));

                lastError = executeEvalRunToTerminal(
                        created.id(), trialId, trialDeadline, timeoutSeconds, tokenTotals,
                        approvalPolicy, inputAnswers, decisions, options);
                if (lastError != null) {
                    break;
                }
            }
            int totalInputTokens = tokenTotals[0];
            int totalOutputTokens = tokenTotals[1];

            long latencyMs = (System.nanoTime() - startNs) / 1_000_000L;
            List<RunToolCallEntity> toolCalls = toolCallMapper.selectList(
                    new LambdaQueryWrapper<RunToolCallEntity>()
                            .eq(RunToolCallEntity::getSessionId, sessionId)
                            .orderByAsc(RunToolCallEntity::getOrdinal));

            List<String> toolNames = toolCalls.stream()
                    .map(tc -> tc.getFunctionName() != null ? tc.getFunctionName() : tc.getToolId())
                    .toList();
            long mockCallCount = toolCalls.stream()
                    .filter(tc -> Boolean.TRUE.equals(tc.getMocked()))
                    .count();
            TrajectorySummary trajectory = new TrajectorySummary(
                    toolNames,
                    toolCalls.size(),
                    mockCallCount,
                    runIds.size(),
                    decisions);

            trial.setRunIds(runIds);
            trial.setLatencyMs(latencyMs);
            trial.setInputTokens(totalInputTokens);
            trial.setOutputTokens(totalOutputTokens);
            trial.setTotalCostUsd(estimateCost(budget, totalInputTokens, totalOutputTokens));
            trial.setTrajectorySummary(trajectory);

            if (lastError == null && !clock.instant().isBefore(trialDeadline)) {
                lastError = "eval_trial_timeout";
            }
            if (lastError != null) {
                trial.setStatus("eval_trial_timeout".equals(lastError) ? EvalTrialStatus.TIMEOUT : EvalTrialStatus.FAILED);
                trial.setAutoScore(BigDecimal.ZERO);
                trial.setAutoPassed(false);
                trial.setFinalPassed(false);
                trial.setErrorMessage(lastError);
                trial.setFinishedAt(clock.instant());
                evalTrialMapper.updateById(trial);
                return;
            }

            trial.setStatus(EvalTrialStatus.AWAITING_GRADING);
            evalTrialMapper.updateById(trial);
        } catch (Exception ex) {
            log.warn("eval_trial_execution_failed trial_id={} err={}", trialId, ex.getMessage(), ex);
            markTrialFailed(trial, ex.getClass().getSimpleName() + ": " + ex.getMessage(), startNs);
        } finally {
            terminateUnfinishedEvalRuns(trialId);
            cleanupEvalMemories(trialId);
            evalRunService.refreshRunSummary(evalRunId);
        }
    }

    /**
     * 阶段二：对已执行完成的 Trial 进行独立评判（规则断言 + LLM-as-a-Judge），使用独立超时与耗时统计。
     */
    @SuppressWarnings("null")
    public void gradeTrialPhase(EvalTrialEntity trial) {
        String trialId = trial.getId();
        String evalRunId = trial.getEvalRunId();
        long gradingStartNs = System.nanoTime();
        Instant gradingStarted = clock.instant();
        try {
            EvalRunEntity evalRun = evalRunMapper.selectById(evalRunId);
            if (evalRun == null
                    || evalRun.getStatus() == EvalRunStatus.CANCELLED
                    || evalRun.getStatus() == EvalRunStatus.BUDGET_EXCEEDED) {
                markTrialCancelled(trial);
                return;
            }
            EvalVersionCaseEntity versionCase = versionCaseMapper.selectById(trial.getVersionCaseId());
            if (versionCase == null || versionCase.getPayload() == null) {
                markGradingFailed(trial, "eval_version_case_missing", gradingStartNs);
                return;
            }
            EvalCasePayload payload = versionCase.getPayload();
            BudgetConfig budget = evalRun.getBudgetConfig();

            int gradingTimeoutSeconds = properties.getEval().getDefaultGradingTimeoutSeconds();
            if (budget != null && budget.gradingTimeoutSeconds() != null) {
                gradingTimeoutSeconds = budget.gradingTimeoutSeconds();
            }
            Instant gradingDeadline = gradingStarted.plusSeconds(gradingTimeoutSeconds);

            String sessionId = trial.getSessionId();
            List<String> userTurns = extractUserTurns(payload.turns(), false);
            String finalReply = sessionId != null ? findLastAssistantReply(sessionId) : "";
            List<RunToolCallEntity> toolCalls = sessionId != null
                    ? toolCallMapper.selectList(
                            new LambdaQueryWrapper<RunToolCallEntity>()
                                    .eq(RunToolCallEntity::getSessionId, sessionId)
                                    .orderByAsc(RunToolCallEntity::getOrdinal))
                    : List.of();

            int totalInputTokens = trial.getInputTokens() != null ? trial.getInputTokens() : 0;
            int totalOutputTokens = trial.getOutputTokens() != null ? trial.getOutputTokens() : 0;
            long executionLatencyMs = trial.getLatencyMs() != null ? trial.getLatencyMs() : 0L;

            TrialEvidence evidence = new TrialEvidence(
                    trialId,
                    userTurns,
                    finalReply,
                    toolCalls,
                    executionLatencyMs,
                    totalInputTokens,
                    totalOutputTokens,
                    payload,
                    evalRun.getJudgeConfig(),
                    gradingDeadline);
            GradingOutcome outcome = graderEngine.evaluateAndPersist(evidence);
            for (var grade : outcome.results()) {
                if (grade.getGraderType() == EvalGraderType.LLM_JUDGE && grade.getEvidence() != null) {
                    totalInputTokens += grade.getEvidence().safeInputTokens();
                    totalOutputTokens += grade.getEvidence().safeOutputTokens();
                }
            }
            trial.setInputTokens(totalInputTokens);
            trial.setOutputTokens(totalOutputTokens);
            trial.setTotalCostUsd(estimateCost(budget, totalInputTokens, totalOutputTokens));
            trial.setGradingLatencyMs((System.nanoTime() - gradingStartNs) / 1_000_000L);

            boolean timedOut = !clock.instant().isBefore(gradingDeadline)
                    || (outcome.hasGraderError()
                            && outcome.graderErrorMessage() != null
                            && outcome.graderErrorMessage().contains("eval_grading_timeout"));
            if (timedOut) {
                trial.setStatus(EvalTrialStatus.TIMEOUT);
                trial.setAutoScore(BigDecimal.ZERO);
                trial.setAutoPassed(false);
                trial.setFinalPassed(false);
                trial.setErrorMessage("eval_grading_timeout");
                trial.setFinishedAt(clock.instant());
                evalTrialMapper.updateById(trial);
                return;
            }
            if (outcome.hasGraderError()) {
                trial.setStatus(EvalTrialStatus.FAILED);
                trial.setAutoScore(outcome.autoScore());
                trial.setAutoPassed(false);
                trial.setFinalPassed(false);
                trial.setErrorMessage(outcome.graderErrorMessage());
                trial.setFinishedAt(clock.instant());
                evalTrialMapper.updateById(trial);
                return;
            }

            trial.setStatus(EvalTrialStatus.COMPLETED);
            trial.setAutoScore(outcome.autoScore());
            trial.setAutoPassed(outcome.autoPassed());
            trial.setFinalPassed(outcome.autoPassed());
            trial.setFinishedAt(clock.instant());
            evalTrialMapper.updateById(trial);
        } catch (Exception ex) {
            log.warn("eval_trial_grading_failed trial_id={} err={}", trialId, ex.getMessage(), ex);
            markGradingFailed(trial, ex.getClass().getSimpleName() + ": " + ex.getMessage(), gradingStartNs);
        } finally {
            evalRunService.refreshRunSummary(evalRunId);
        }
    }

    /**
     * 自驱动执行指定评测 Run（含其派生的子 Agent Run），直到进入非 waiting_for_subagents 的终态。
     */
    private String executeEvalRunToTerminal(
            String runId,
            String trialId,
            Instant deadline,
            int timeoutSeconds,
            int[] tokenTotals,
            ApprovalPolicy approvalPolicy,
            List<String> inputAnswers,
            List<InterruptDecision> decisions,
            RunExecutionOptions options) {
        while (true) {
            if (!clock.instant().isBefore(deadline)) {
                return "eval_trial_timeout";
            }
            Instant claimNow = clock.instant();
            RunEntity claimed = runMapper.claimEvalRunById(
                    runId,
                    "eval-worker-" + trialId,
                    claimNow,
                    claimNow.plusSeconds(Math.max(60, timeoutSeconds)),
                    deadline);
            if (claimed == null) {
                return "failed_to_claim_eval_run";
            }
            runSnapshotService.hydrate(claimed);
            runExecutor.execute(claimed, false, options);

            RunEntity current = runMapper.selectById(runId);
            if (current == null) {
                return "eval_run_disappeared";
            }
            if (clock.instant().isBefore(deadline)
                    && (current.getStatus() == RunStatus.WAITING_FOR_APPROVAL
                            || current.getStatus() == RunStatus.WAITING_FOR_INPUT)
                    && interrupts.resolve(current, approvalPolicy, inputAnswers, decisions)) {
                continue;
            }
            if (current.getStatus() != RunStatus.WAITING_FOR_SUBAGENTS) {
                if (current.getUsage() != null) {
                    tokenTotals[0] += intVal(current.getUsage().inputTokens());
                    tokenTotals[1] += intVal(current.getUsage().outputTokens());
                }
                if (!clock.instant().isBefore(deadline)) {
                    return "eval_trial_timeout";
                }
                if (current.getStatus() == RunStatus.COMPLETED) {
                    return null;
                }
                return "run_ended_with_status:"
                        + (current.getStatus() != null ? current.getStatus().value() : null)
                        + (current.getErrorCode() != null
                                ? "(" + current.getErrorCode() + ")"
                                : "");
            }

            // 父 Run 正在等待子 Agent：在评测线程内依次执行全部 queued 子 Run，再恢复父 Run
            List<RunEntity> children = runMapper.listByParentRunId(runId);
            String blockingChildError = null;
            String lastChildError = null;
            if (children != null) {
                for (RunEntity child : children) {
                    if (child.getStatus() == RunStatus.QUEUED) {
                        Instant childDeadline = resolveRunDeadline(
                                clock.instant(), deadline, child.getTimeoutSeconds());
                        String childError = executeEvalRunToTerminal(
                                child.getId(), trialId, childDeadline, timeoutSeconds, tokenTotals,
                                approvalPolicy, inputAnswers, decisions, options);
                        if (childError != null) {
                            lastChildError = childError;
                            if (isBlockingChildError(child.getId(), childError)) {
                                blockingChildError = childError;
                                break;
                            }
                        }
                    }
                }
            }
            if (blockingChildError != null) {
                return blockingChildError;
            }
            RunEntity afterChildren = runMapper.selectById(runId);
            if (afterChildren == null) {
                return "eval_run_disappeared";
            }
            if (afterChildren.getStatus() == RunStatus.QUEUED) {
                continue;
            }
            if (afterChildren.getStatus() == RunStatus.COMPLETED) {
                if (afterChildren.getUsage() != null) {
                    tokenTotals[0] += intVal(afterChildren.getUsage().inputTokens());
                    tokenTotals[1] += intVal(afterChildren.getUsage().outputTokens());
                }
                return null;
            }
            if (lastChildError != null && afterChildren.getStatus() == RunStatus.WAITING_FOR_SUBAGENTS) {
                return lastChildError;
            }
            return "run_ended_with_status:"
                    + (afterChildren.getStatus() != null ? afterChildren.getStatus().value() : null)
                    + (afterChildren.getErrorCode() != null
                            ? "(" + afterChildren.getErrorCode() + ")"
                            : "");
        }
    }

    private boolean isBlockingChildError(String childRunId, String childError) {
        if ("eval_trial_timeout".equals(childError)) {
            return true;
        }
        RunEntity latestChild = runMapper.selectById(childRunId);
        return latestChild == null
                || latestChild.getStatus() == null
                || !latestChild.getStatus().isTerminal();
    }

    private static BigDecimal estimateCost(BudgetConfig budget, int inputTokens, int outputTokens) {
        BigDecimal inputRate = budget != null ? budget.inputCostPerMillionTokens() : null;
        BigDecimal outputRate = budget != null ? budget.outputCostPerMillionTokens() : null;
        return estimateTokenCost(inputRate, inputTokens)
                .add(estimateTokenCost(outputRate, outputTokens))
                .setScale(6, RoundingMode.HALF_UP);
    }

    private static BigDecimal estimateTokenCost(BigDecimal ratePerMillion, int tokens) {
        if (ratePerMillion == null) {
            return BigDecimal.ZERO;
        }
        return ratePerMillion.multiply(BigDecimal.valueOf(tokens)).movePointLeft(6);
    }

    private Instant resolveRunDeadline(
            Instant now, Instant parentDeadline, Integer runTimeoutSeconds) {
        if (runTimeoutSeconds == null || runTimeoutSeconds <= 0) {
            return parentDeadline;
        }
        Instant runDeadline = now.plusSeconds(runTimeoutSeconds);
        return runDeadline.isBefore(parentDeadline) ? runDeadline : parentDeadline;
    }

    private void seedInitialMemories(
            String ownerId,
            String projectId,
            String sessionId,
            String trialId,
            List<InitialMemory> initialMemories) {
        if (initialMemories == null || initialMemories.isEmpty()) {
            return;
        }
        for (InitialMemory memory : initialMemories) {
            if (memory == null || memory.content() == null) {
                continue;
            }
            String memProjectId = memory.scope() == MemoryScope.PROJECT ? projectId : null;
            memoryService.saveMemory(
                    ownerId,
                    memory.content(),
                    memory.scope() != null ? memory.scope().value() : MemoryScope.PERSONAL.value(),
                    memProjectId,
                    memory.category(),
                    memory.pinned(),
                    UserMemorySource.MANUAL,
                    sessionId,
                    trialId);
        }
    }

    private List<String> cloneAttachmentsForEvalSession(
            String ownerId,
            String evalSessionId,
            String trialId,
            List<String> sourceFileIds,
            Instant now) {
        if (sourceFileIds == null || sourceFileIds.isEmpty()) {
            return List.of();
        }
        List<String> clonedIds = new ArrayList<>(sourceFileIds.size());
        for (String sourceFileId : sourceFileIds) {
            SessionFileEntity source = sessionFileMapper.selectById(sourceFileId);
            if (source == null || !ownerId.equals(source.getOwnerId())) {
                throw new DomainException(HttpStatus.NOT_FOUND, "eval_attachment_not_found");
            }
            SessionEntity sourceSession = source.getSessionId() != null
                    ? sessionMapper.selectById(source.getSessionId())
                    : null;
            if (sourceSession == null
                    || !ownerId.equals(sourceSession.getOwnerId())
                    || sourceSession.getDeletedAt() != null) {
                throw new DomainException(HttpStatus.NOT_FOUND, "eval_attachment_not_found");
            }
            String newFileId = Ids.newId("sfile");
            String newObjectKey = "session-files/" + evalSessionId + "/" + newFileId;
            int maxBytes = (int) Math.min(Integer.MAX_VALUE, Math.max(1024L, source.getSizeBytes() + 1024L));
            byte[] fileBytes = objectStorageService.getBytes(source.getObjectKey(), maxBytes);
            objectStorageService.putBytes(newObjectKey, fileBytes, source.getMimeType());

            String newExtractedKey = null;
            Long newExtractedBytes = null;
            FileExtractionStatus extractionStatus = FileExtractionStatus.NONE;
            if (source.getExtractionStatus() == FileExtractionStatus.READY
                    && source.getExtractedTextObjectKey() != null
                    && !source.getExtractedTextObjectKey().isBlank()) {
                int maxTextBytes = source.getExtractedTextBytes() != null
                        ? (int) Math.min(
                                Integer.MAX_VALUE,
                                Math.max(1024L, source.getExtractedTextBytes() + 1024L))
                        : 10 * 1024 * 1024;
                byte[] textBytes = objectStorageService.getBytes(source.getExtractedTextObjectKey(), maxTextBytes);
                newExtractedKey = "session-files-extracted/" + evalSessionId + "/" + newFileId + ".txt";
                objectStorageService.putBytes(
                        newExtractedKey, textBytes, "text/plain; charset=utf-8");
                newExtractedBytes = (long) textBytes.length;
                extractionStatus = FileExtractionStatus.READY;
            }

            SessionFileEntity cloned = new SessionFileEntity();
            cloned.setId(newFileId);
            cloned.setSessionId(evalSessionId);
            cloned.setOwnerId(ownerId);
            cloned.setSource(SessionFileSource.UPLOAD);
            cloned.setFilename(source.getFilename());
            cloned.setLabel(source.getLabel());
            cloned.setMimeType(source.getMimeType());
            cloned.setSizeBytes(source.getSizeBytes());
            cloned.setContentSha256(source.getContentSha256());
            cloned.setObjectKey(newObjectKey);
            cloned.setIdempotencyKey("eval:" + trialId + ":" + sourceFileId);
            cloned.setRequestFingerprint(source.getContentSha256());
            cloned.setExtractionStatus(extractionStatus);
            cloned.setExtractedTextObjectKey(newExtractedKey);
            cloned.setExtractedTextBytes(newExtractedBytes);
            cloned.setCreatedAt(now);
            sessionFileMapper.insert(cloned);
            clonedIds.add(newFileId);
        }
        return clonedIds;
    }

    private void markTrialCancelled(EvalTrialEntity trial) {
        trial.setStatus(EvalTrialStatus.CANCELLED);
        trial.setFinishedAt(clock.instant());
        evalTrialMapper.updateById(trial);
    }

    private void markTrialFailed(EvalTrialEntity trial, String error, long startNs) {
        trial.setStatus(EvalTrialStatus.FAILED);
        trial.setLatencyMs((System.nanoTime() - startNs) / 1_000_000L);
        trial.setAutoScore(BigDecimal.ZERO);
        trial.setAutoPassed(false);
        trial.setFinalPassed(false);
        trial.setErrorMessage(error);
        trial.setFinishedAt(clock.instant());
        evalTrialMapper.updateById(trial);
    }

    private void markGradingFailed(EvalTrialEntity trial, String error, long gradingStartNs) {
        trial.setStatus(EvalTrialStatus.FAILED);
        trial.setGradingLatencyMs((System.nanoTime() - gradingStartNs) / 1_000_000L);
        trial.setAutoScore(BigDecimal.ZERO);
        trial.setAutoPassed(false);
        trial.setFinalPassed(false);
        trial.setErrorMessage(error);
        trial.setFinishedAt(clock.instant());
        evalTrialMapper.updateById(trial);
    }

    private void terminateUnfinishedEvalRuns(String trialId) {
        Instant now = clock.instant();
        try {
            runMapper.failUnfinishedEvalRuns(trialId, "eval_trial_terminated", now);
            runMapper.failUnfinishedEvalToolCalls(trialId, "eval_trial_terminated", now);
            runMapper.closePendingEvalInputRequests(trialId, now);
        } catch (Exception ex) {
            log.warn(
                    "terminate_unfinished_eval_runs_failed trial_id={} err={}",
                    trialId,
                    ex.getMessage());
        }
    }

    private void cleanupEvalMemories(String trialId) {
        try {
            userMemoryMapper.delete(
                    new LambdaQueryWrapper<UserMemoryEntity>()
                            .eq(UserMemoryEntity::getEvalTrialId, trialId));
        } catch (Exception ex) {
            log.debug("cleanup_eval_memories_failed trial_id={} err={}", trialId, ex.getMessage());
        }
    }

    private String findLastAssistantReply(String sessionId) {
        List<ConversationMessageEntity> msgs = messageMapper.selectList(
                new LambdaQueryWrapper<ConversationMessageEntity>()
                        .eq(ConversationMessageEntity::getSessionId, sessionId)
                        .eq(ConversationMessageEntity::getRole, ConversationMessageRole.ASSISTANT)
                        .orderByDesc(ConversationMessageEntity::getSequence));
        if (msgs.isEmpty()) {
            return "";
        }
        return MessageModels.extractText(msgs.get(0).getParts());
    }

    private static List<String> extractUserTurns(List<EvalTurn> rawTurns, boolean inputAnswers) {
        if (rawTurns == null || rawTurns.isEmpty()) {
            return List.of();
        }
        List<String> turns = new ArrayList<>();
        for (EvalTurn turn : rawTurns) {
            if (turn != null
                    && "user".equals(turn.role())
                    && turn.content() != null
                    && turn.isInputAnswer() == inputAnswers) {
                turns.add(turn.content());
            }
        }
        return turns;
    }

    private static int intVal(Object v) {
        return v instanceof Number n ? n.intValue() : 0;
    }

}
