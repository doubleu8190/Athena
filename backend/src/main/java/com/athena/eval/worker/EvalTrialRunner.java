package com.athena.eval.worker;

import com.athena.common.Ids;
import com.athena.config.properties.EvalProperties;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.enums.EvalGraderType;
import com.athena.eval.enums.EvalRunStatus;
import com.athena.eval.enums.EvalTrialStatus;
import com.athena.eval.grader.EvalGraderEngine;
import com.athena.eval.grader.EvalGraderEngine.GradingOutcome;
import com.athena.eval.grader.TrialEvidence;
import com.athena.eval.mapper.EvalRunMapper;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.mapper.EvalVersionCaseMapper;
import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.athena.eval.model.EvalCaseModels.ContextSetup;
import com.athena.eval.model.EvalCaseModels.EvalCasePayload;
import com.athena.eval.model.EvalRunModels.BudgetConfig;
import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.athena.eval.model.EvalTrialModels.InterruptDecision;
import com.athena.eval.service.EvalRunService;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.memory.service.MemoryService;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.preference.mapper.UserMemoryMapper;
import com.athena.run.entity.RunEntity;
import com.athena.run.enums.RunStatus;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunModels.RunSubmitRequest;
import com.athena.run.service.RunEventPublisher;
import com.athena.run.service.RunService;
import com.athena.run.service.RunSnapshotService;
import com.athena.run.worker.RunExecutionOptions;
import com.athena.run.worker.RunExecutor;
import com.athena.session.mapper.SessionMapper;
import com.athena.storage.ObjectStorageService;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 单个评测 Trial 执行器：构建隔离会话与上下文、按脚本驱动单轮/多轮执行、收集轨迹并触发评分。
 */
@Component
public class EvalTrialRunner {

    private static final Logger log = LoggerFactory.getLogger(EvalTrialRunner.class);

    @FunctionalInterface
    interface EvalRunExecutorPort {
        void execute(RunEntity claimed, boolean stream, RunExecutionOptions options);
    }

    private final EvalRunMapper evalRunMapper;
    private final EvalTrialMapper evalTrialMapper;
    private final EvalVersionCaseMapper versionCaseMapper;
    private final EvalRunService evalRunService;
    private final EvalGraderEngine graderEngine;
    private final SessionMapper sessionMapper;
    private final RunService runService;
    private final RunMapper runMapper;
    private final EvalRunExecutorPort runExecutor;
    private final ConversationMessageMapper messageMapper;
    private final RunToolCallMapper toolCallMapper;
    private final UserMemoryMapper userMemoryMapper;
    private final SessionFileMapper sessionFileMapper;
    private final ObjectStorageService objectStorageService;
    private final MemoryService memoryService;
    private final RunSnapshotService runSnapshotService;
    private final EvalProperties evalProperties;
    private final Clock clock;
    private final EvalInterruptHandler interrupts;

    @Autowired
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
            EvalProperties evalProperties,
            Clock clock,
            EvalInterruptHandler interrupts) {
        this(evalRunMapper, evalTrialMapper, versionCaseMapper, evalRunService, graderEngine,
                sessionMapper, runService, runMapper, runExecutor::execute, messageMapper,
                toolCallMapper, userMemoryMapper, sessionFileMapper, objectStorageService,
                memoryService, runSnapshotService, evalProperties, clock, interrupts);
    }

    EvalTrialRunner(
            EvalRunMapper evalRunMapper,
            EvalTrialMapper evalTrialMapper,
            EvalVersionCaseMapper versionCaseMapper,
            EvalRunService evalRunService,
            EvalGraderEngine graderEngine,
            SessionMapper sessionMapper,
            RunService runService,
            RunMapper runMapper,
            EvalRunExecutorPort runExecutor,
            ConversationMessageMapper messageMapper,
            RunToolCallMapper toolCallMapper,
            UserMemoryMapper userMemoryMapper,
            SessionFileMapper sessionFileMapper,
            ObjectStorageService objectStorageService,
            MemoryService memoryService,
            RunSnapshotService runSnapshotService,
            EvalProperties evalProperties,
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
        this.evalProperties = evalProperties != null ? evalProperties : new EvalProperties();
        this.clock = clock;
        this.interrupts = interrupts;
    }

    public EvalProperties getConfig() {
        return evalProperties;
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
            if (EvalTrialContextSupport.isRunAborted(evalRun)) {
                EvalTrialContextSupport.markTrialCancelled(evalTrialMapper, trial, clock.instant());
                return;
            }
            if (evalRun.getStatus() == EvalRunStatus.QUEUED) {
                evalRunMapper.markStarted(evalRunId, trialStarted);
            }
            EvalVersionCaseEntity versionCase = versionCaseMapper.selectById(trial.getVersionCaseId());
            if (versionCase == null || versionCase.getPayload() == null) {
                EvalTrialContextSupport.markTrialFailed(
                        evalTrialMapper,
                        trial,
                        "eval_version_case_missing",
                        startNs,
                        clock.instant(),
                        false);
                return;
            }
            runTrialTurns(trial, evalRun, versionCase, trialStarted, startNs);
        } catch (Exception ex) {
            log.warn("eval_trial_execution_failed trial_id={} err={}", trialId, ex.getMessage(), ex);
            EvalTrialContextSupport.markTrialFailed(
                    evalTrialMapper,
                    trial,
                    ex.getClass().getSimpleName() + ": " + ex.getMessage(),
                    startNs,
                    clock.instant(),
                    false);
        } finally {
            EvalTrialContextSupport.terminateUnfinishedEvalRuns(runMapper, trialId, clock.instant());
            EvalTrialContextSupport.cleanupEvalMemories(userMemoryMapper, trialId);
            evalRunService.refreshRunSummary(evalRunId);
        }
    }

    private void runTrialTurns(
            EvalTrialEntity trial,
            EvalRunEntity evalRun,
            EvalVersionCaseEntity versionCase,
            Instant trialStarted,
            long startNs) {
        String trialId = trial.getId();
        EvalCasePayload payload = versionCase.getPayload();
        ContextSetup contextSetup = payload.contextSetup();
        ExecutionOverrides overrides = evalRun.getExecutionOverrides() != null
                ? evalRun.getExecutionOverrides()
                : ExecutionOverrides.EMPTY;
        BudgetConfig budget = evalRun.getBudgetConfig();
        RunExecutionOptions options = EvalTrialContextSupport.buildExecutionOptions(
                evalProperties, evalTrialMapper, trialId, payload, overrides, budget);

        String ownerId = evalRun.getTriggeredBy();
        String sessionId = EvalTrialContextSupport.createEvalSession(
                sessionMapper, evalTrialMapper, trial, ownerId,
                contextSetup.projectId(), versionCase, clock.instant());
        EvalTrialContextSupport.seedInitialMemories(
                memoryService, ownerId, contextSetup.projectId(),
                sessionId, trialId, contextSetup.initialMemories());
        List<String> evalInputFileIds = EvalTrialContextSupport.cloneAttachmentsForEvalSession(
                sessionFileMapper, sessionMapper, objectStorageService, ownerId,
                sessionId, trialId,
                EvalTrialContextSupport.extractAttachmentIds(contextSetup),
                clock.instant());

        List<String> userTurns = EvalTrialContextSupport.extractUserTurns(payload.turns(), false);
        String validationError = EvalTrialContextSupport.validateUserTurns(userTurns, budget);
        if (validationError != null) {
            EvalTrialContextSupport.markTrialFailed(
                    evalTrialMapper, trial, validationError, startNs, clock.instant(), false);
            return;
        }

        int timeoutSeconds = resolveTrialTimeoutSeconds(budget);
        Instant trialDeadline = trialStarted.plusSeconds(timeoutSeconds);
        TurnLoopResult loop = executeTurnLoop(
                trial, sessionId, ownerId, userTurns, payload, contextSetup,
                overrides, evalInputFileIds, options, trialDeadline, timeoutSeconds);
        EvalTrialContextSupport.finalizeExecutionPhase(
                evalTrialMapper, toolCallMapper, trial, sessionId, budget,
                loop.runIds(), loop.inputTokens(), loop.outputTokens(), loop.decisions(),
                loop.lastError(), trialDeadline, clock, startNs);
    }

    private record TurnLoopResult(
            List<String> runIds,
            int inputTokens,
            int outputTokens,
            List<InterruptDecision> decisions,
            String lastError) {
    }

    private TurnLoopResult executeTurnLoop(
            EvalTrialEntity trial,
            String sessionId,
            String ownerId,
            List<String> userTurns,
            EvalCasePayload payload,
            ContextSetup contextSetup,
            ExecutionOverrides overrides,
            List<String> evalInputFileIds,
            RunExecutionOptions options,
            Instant trialDeadline,
            int timeoutSeconds) {
        List<String> skillIds = contextSetup.defaultSkillIds().stream()
                .filter(options.tools()::allowsSkill)
                .toList();
        List<String> kbIds = contextSetup.knowledgeBaseIds();
        ApprovalPolicy approvalPolicy = payload.approvalPolicy();
        List<String> inputAnswers = new ArrayList<>(EvalTrialContextSupport.extractUserTurns(payload.turns(), true));
        inputAnswers.addAll(approvalPolicy.inputAnswers());

        List<String> runIds = new ArrayList<>();
        int[] tokenTotals = new int[] { 0, 0 };
        List<InterruptDecision> decisions = new ArrayList<>();
        String lastError = null;

        for (int i = 0; i < userTurns.size(); i++) {
            if (!clock.instant().isBefore(trialDeadline)) {
                lastError = "eval_trial_timeout";
                break;
            }
            RunSubmitRequest req = new RunSubmitRequest(
                    Ids.newId("ereq"),
                    userTurns.get(i),
                    i == 0 ? skillIds : List.of(),
                    i == 0 ? evalInputFileIds : List.of(),
                    kbIds.isEmpty() ? null : kbIds,
                    overrides.modelProfileId());
            RunResponse created = runService.createEvalRun(sessionId, ownerId, trial.getId(), req);
            runIds.add(created.id());
            trial.setRunIds(List.copyOf(runIds));

            lastError = executeEvalRunToTerminal(
                    created.id(),
                    trial.getId(),
                    trialDeadline,
                    timeoutSeconds,
                    tokenTotals,
                    approvalPolicy,
                    inputAnswers,
                    decisions,
                    options);
            if (lastError != null) {
                break;
            }
        }
        return new TurnLoopResult(runIds, tokenTotals[0], tokenTotals[1], decisions, lastError);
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
            if (EvalTrialContextSupport.isRunAborted(evalRun)) {
                EvalTrialContextSupport.markTrialCancelled(evalTrialMapper, trial, clock.instant());
                return;
            }
            EvalVersionCaseEntity versionCase = versionCaseMapper.selectById(trial.getVersionCaseId());
            if (versionCase == null || versionCase.getPayload() == null) {
                EvalTrialContextSupport.markTrialFailed(
                        evalTrialMapper,
                        trial,
                        "eval_version_case_missing",
                        gradingStartNs,
                        clock.instant(),
                        true);
                return;
            }
            runGrading(trial, evalRun, versionCase.getPayload(), gradingStarted, gradingStartNs);
        } catch (Exception ex) {
            log.warn("eval_trial_grading_failed trial_id={} err={}", trialId, ex.getMessage(), ex);
            EvalTrialContextSupport.markTrialFailed(
                    evalTrialMapper,
                    trial,
                    ex.getClass().getSimpleName() + ": " + ex.getMessage(),
                    gradingStartNs,
                    clock.instant(),
                    true);
        } finally {
            evalRunService.refreshRunSummary(evalRunId);
        }
    }

    private void runGrading(
            EvalTrialEntity trial,
            EvalRunEntity evalRun,
            EvalCasePayload payload,
            Instant gradingStarted,
            long gradingStartNs) {
        BudgetConfig budget = evalRun.getBudgetConfig();
        Instant gradingDeadline = gradingStarted.plusSeconds(resolveGradingTimeoutSeconds(budget));

        int totalInputTokens = trial.getInputTokens() != null ? trial.getInputTokens() : 0;
        int totalOutputTokens = trial.getOutputTokens() != null ? trial.getOutputTokens() : 0;
        long executionLatencyMs = trial.getLatencyMs() != null ? trial.getLatencyMs() : 0L;

        TrialEvidence evidence = new TrialEvidence(
                trial.getId(),
                EvalTrialContextSupport.extractUserTurns(payload.turns(), false),
                EvalTrialContextSupport.findLastAssistantReply(
                        messageMapper, trial.getSessionId()),
                EvalTrialContextSupport.loadSessionToolCalls(
                        toolCallMapper, trial.getSessionId()),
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
        trial.setTotalCostUsd(
                EvalTrialContextSupport.estimateCost(budget, totalInputTokens, totalOutputTokens));
        trial.setGradingLatencyMs((System.nanoTime() - gradingStartNs) / 1_000_000L);
        EvalTrialContextSupport.applyGradingOutcome(
                evalTrialMapper, trial, outcome, gradingDeadline, clock.instant());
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
            if (tryResolveInterrupt(current, deadline, approvalPolicy, inputAnswers, decisions)) {
                continue;
            }
            if (current.getStatus() != RunStatus.WAITING_FOR_SUBAGENTS) {
                return evaluateNonSubagentOutcome(current, deadline, tokenTotals);
            }
            String subagentOutcome = driveChildSubagentRuns(
                    runId,
                    trialId,
                    deadline,
                    timeoutSeconds,
                    tokenTotals,
                    approvalPolicy,
                    inputAnswers,
                    decisions,
                    options);
            if (subagentOutcome == null) {
                continue;
            }
            return "COMPLETED_AFTER_CHILDREN".equals(subagentOutcome) ? null : subagentOutcome;
        }
    }

    private boolean tryResolveInterrupt(
            RunEntity current,
            Instant deadline,
            ApprovalPolicy approvalPolicy,
            List<String> inputAnswers,
            List<InterruptDecision> decisions) {
        return clock.instant().isBefore(deadline)
                && (current.getStatus() == RunStatus.WAITING_FOR_APPROVAL
                        || current.getStatus() == RunStatus.WAITING_FOR_INPUT)
                && interrupts.resolve(current, approvalPolicy, inputAnswers, decisions);
    }

    private String evaluateNonSubagentOutcome(
            RunEntity current, Instant deadline, int[] tokenTotals) {
        EvalTrialContextSupport.accumulateRunUsage(current, tokenTotals);
        if (!clock.instant().isBefore(deadline)) {
            return "eval_trial_timeout";
        }
        return current.getStatus() == RunStatus.COMPLETED
                ? null
                : EvalTrialContextSupport.formatRunErrorStatus(current);
    }

    private String driveChildSubagentRuns(
            String runId,
            String trialId,
            Instant deadline,
            int timeoutSeconds,
            int[] tokenTotals,
            ApprovalPolicy approvalPolicy,
            List<String> inputAnswers,
            List<InterruptDecision> decisions,
            RunExecutionOptions options) {
        List<RunEntity> children = runMapper.listByParentRunId(runId);
        String lastChildError = null;
        if (children != null) {
            for (RunEntity child : children) {
                if (child.getStatus() != RunStatus.QUEUED) {
                    continue;
                }
                Instant childDeadline = EvalTrialContextSupport.resolveRunDeadline(
                        clock.instant(), deadline, child.getTimeoutSeconds());
                String childError = executeEvalRunToTerminal(
                        child.getId(),
                        trialId,
                        childDeadline,
                        timeoutSeconds,
                        tokenTotals,
                        approvalPolicy,
                        inputAnswers,
                        decisions,
                        options);
                if (childError != null) {
                    lastChildError = childError;
                    if (isBlockingChildError(child.getId(), childError)) {
                        return childError;
                    }
                }
            }
        }
        return resolveParentAfterChildren(runId, lastChildError, tokenTotals);
    }

    private String resolveParentAfterChildren(
            String runId, String lastChildError, int[] tokenTotals) {
        RunEntity afterChildren = runMapper.selectById(runId);
        if (afterChildren == null) {
            return "eval_run_disappeared";
        }
        if (afterChildren.getStatus() == RunStatus.QUEUED) {
            return null;
        }
        if (afterChildren.getStatus() == RunStatus.COMPLETED) {
            EvalTrialContextSupport.accumulateRunUsage(afterChildren, tokenTotals);
            return "COMPLETED_AFTER_CHILDREN";
        }
        if (lastChildError != null && afterChildren.getStatus() == RunStatus.WAITING_FOR_SUBAGENTS) {
            return lastChildError;
        }
        return EvalTrialContextSupport.formatRunErrorStatus(afterChildren);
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

    private int resolveTrialTimeoutSeconds(BudgetConfig budget) {
        return budget != null && budget.trialTimeoutSeconds() != null
                ? budget.trialTimeoutSeconds()
                : evalProperties.getDefaultTrialTimeoutSeconds();
    }

    private int resolveGradingTimeoutSeconds(BudgetConfig budget) {
        return budget != null && budget.gradingTimeoutSeconds() != null
                ? budget.gradingTimeoutSeconds()
                : evalProperties.getDefaultGradingTimeoutSeconds();
    }
}
