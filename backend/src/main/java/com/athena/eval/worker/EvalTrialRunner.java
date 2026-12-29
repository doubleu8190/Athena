package com.athena.eval.worker;

import com.athena.common.enums.EvalToolExecutionMode;
import com.athena.config.properties.EvalProperties;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.enums.EvalCaseKind;
import com.athena.eval.enums.EvalRunStatus;
import com.athena.eval.enums.EvalTrialStatus;
import com.athena.eval.grader.EvalGraderEngine;
import com.athena.eval.grader.EvalGraderEngine.GradingOutcome;
import com.athena.eval.grader.GraphTrialEvidenceCollector;
import com.athena.eval.grader.TrialEvidence;
import com.athena.eval.mapper.EvalRunMapper;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.mapper.EvalVersionCaseMapper;
import com.athena.eval.model.EvalCaseModels.ContextSetup;
import com.athena.eval.model.EvalCaseModels.EvalCasePayload;
import com.athena.eval.model.EvalRunModels.BudgetConfig;
import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.athena.eval.model.EvalTrialModels.TrajectorySummary;
import com.athena.eval.service.EvalAuthHelper;
import com.athena.eval.service.EvalRunService;
import com.athena.eval.worker.EvalTurnExecutor.TurnExecutionRequest;
import com.athena.eval.worker.EvalTurnExecutor.TurnExecutionSummary;
import com.athena.graph.api.WorkflowCommandFacade;
import com.athena.graph.api.WorkflowQueryFacade;
import com.athena.graph.projection.ConversationMessageViewMapper;
import com.athena.graph.projection.ToolCallAuditEntity;
import com.athena.graph.projection.ToolCallAuditMapper;
import com.athena.org.service.UserLookupService;
import com.athena.run.scheduler.GraphRunScheduler;
import com.athena.run.scheduler.RunDispatchOptions;
import com.athena.run.service.RunService;
import com.athena.run.worker.RunExecutionOptions;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

@Component
public class EvalTrialRunner {

    private static final Logger log = LoggerFactory.getLogger(EvalTrialRunner.class);
    private static final String GRADING_TIMEOUT_ERROR = "eval_grading_timeout";
    private final AtomicLong gradingTimeoutTotal = new AtomicLong();
    private final AtomicLong budgetExceededTotal = new AtomicLong();

    private final EvalRunMapper evalRunMapper;
    private final EvalTrialMapper evalTrialMapper;
    private final EvalVersionCaseMapper versionCaseMapper;
    private final EvalRunService evalRunService;
    private final EvalGraderEngine graderEngine;
    private final EvalTrialFixtureManager fixtureManager;
    private final WorkflowCommandFacade workflowCommandFacade;
    private final ToolCallAuditMapper toolCallAuditMapper;
    private final EvalProperties evalProperties;
    private final Clock clock;
    private final UserLookupService userLookupService;
    private final EvalForkReplayExecutor forkReplayExecutor;
    private final GraphTrialEvidenceCollector evidenceCollector;
    private final EvalTurnExecutor turnExecutor;

    @Autowired
    public EvalTrialRunner(
            EvalRunMapper evalRunMapper,
            EvalTrialMapper evalTrialMapper,
            EvalVersionCaseMapper versionCaseMapper,
            EvalRunService evalRunService,
            EvalGraderEngine graderEngine,
            EvalTrialFixtureManager fixtureManager,
            RunService runService,
            WorkflowQueryFacade workflowQueryFacade,
            WorkflowCommandFacade workflowCommandFacade,
            GraphRunScheduler graphRunScheduler,
            ConversationMessageViewMapper messageViewMapper,
            ToolCallAuditMapper toolCallAuditMapper,
            EvalProperties evalProperties,
            Clock clock,
            EvalInterruptHandler interrupts,
            UserLookupService userLookupService,
            EvalForkReplayExecutor forkReplayExecutor,
            GraphTrialEvidenceCollector evidenceCollector) {
        this.evalRunMapper = evalRunMapper;
        this.evalTrialMapper = evalTrialMapper;
        this.versionCaseMapper = versionCaseMapper;
        this.evalRunService = evalRunService;
        this.graderEngine = graderEngine;
        this.fixtureManager = fixtureManager;
        this.workflowCommandFacade = workflowCommandFacade;
        this.toolCallAuditMapper = toolCallAuditMapper;
        this.evalProperties = evalProperties != null ? evalProperties : EvalProperties.defaults();
        this.clock = clock;
        this.userLookupService = userLookupService;
        this.forkReplayExecutor = forkReplayExecutor;
        this.evidenceCollector = evidenceCollector;
        this.turnExecutor =
                new EvalTurnExecutor(
                        runService,
                        workflowQueryFacade,
                        workflowCommandFacade,
                        graphRunScheduler,
                        interrupts,
                        clock);
    }

    public EvalProperties getConfig() {
        return evalProperties;
    }

    public long getGradingTimeoutTotal() {
        return gradingTimeoutTotal.get();
    }

    public long getBudgetExceededTotal() {
        return budgetExceededTotal.get();
    }

    public void executeTrial(EvalTrialEntity trial) {
        executeTrialPhase(trial);
        if (trial != null && trial.getStatus() == EvalTrialStatus.AWAITING_GRADING) {
            gradeTrialPhase(trial);
        }
    }

    public void executeTrialPhase(EvalTrialEntity trial) {
        String trialId = trial.getId();
        String evalRunId = trial.getEvalRunId();
        String leaseWorkerId = trial.getWorkerId();
        long startNs = System.nanoTime();
        Instant trialStarted = clock.instant();
        try {
            EvalRunEntity evalRun = evalRunMapper.selectById(evalRunId);
            if (isRunAborted(evalRun)) {
                markTrialCancelled(trial, EvalTrialStatus.RUNNING, leaseWorkerId, clock.instant());
                return;
            }
            if (evalRun.getStatus() == EvalRunStatus.QUEUED) {
                evalRunMapper.markStarted(evalRunId, trialStarted);
            }
            EvalVersionCaseEntity versionCase =
                    versionCaseMapper.selectById(trial.getVersionCaseId());
            if (versionCase == null || versionCase.getPayload() == null) {
                markTrialFailed(
                        trial,
                        EvalTrialStatus.RUNNING,
                        leaseWorkerId,
                        "eval_version_case_missing",
                        startNs,
                        clock.instant(),
                        false);
                return;
            }
            if (versionCase.getCaseKind() == EvalCaseKind.CHECKPOINT_FORK) {
                runForkReplayTrial(
                        trial, leaseWorkerId, evalRun, versionCase, trialStarted, startNs);
            } else {
                runTrialTurns(trial, leaseWorkerId, evalRun, versionCase, trialStarted, startNs);
            }
        } catch (Exception ex) {
            log.warn(
                    "eval_trial_execution_failed trial_id={} err={}", trialId, ex.getMessage(), ex);
            markTrialFailed(
                    trial,
                    EvalTrialStatus.RUNNING,
                    leaseWorkerId,
                    ex.getClass().getSimpleName() + ": " + ex.getMessage(),
                    startNs,
                    clock.instant(),
                    false);
        } finally {
            workflowCommandFacade.terminateUnfinishedByEvalTrialId(trialId, "eval_trial_finished");
            fixtureManager.cleanupEvalMemories(trialId);
            evalRunService.refreshRunSummary(evalRunId);
        }
    }

    public void gradeTrialPhase(EvalTrialEntity trial) {
        String trialId = trial.getId();
        String evalRunId = trial.getEvalRunId();
        String leaseWorkerId = trial.getWorkerId();
        long startNs = System.nanoTime();
        try {
            EvalRunEntity evalRun = evalRunMapper.selectById(evalRunId);
            if (isRunAborted(evalRun)) {
                markTrialCancelled(trial, EvalTrialStatus.GRADING, leaseWorkerId, clock.instant());
                return;
            }
            EvalVersionCaseEntity versionCase =
                    versionCaseMapper.selectById(trial.getVersionCaseId());
            if (versionCase == null || versionCase.getPayload() == null) {
                markTrialFailed(
                        trial,
                        EvalTrialStatus.GRADING,
                        leaseWorkerId,
                        "eval_version_case_missing",
                        startNs,
                        clock.instant(),
                        false);
                return;
            }
            Instant gradingDeadline =
                    clock.instant()
                            .plusSeconds(
                                    EvalTrialExecutionSupport.resolveGradingTimeoutSeconds(
                                            evalRun, evalProperties));
            TrialEvidence evidence =
                    evidenceCollector
                            .collect(trial, evalRun, versionCase)
                            .withDeadline(gradingDeadline);

            GradingOutcome outcome = graderEngine.evaluateAndPersist(evidence);
            if (outcome.timedOut()) {
                gradingTimeoutTotal.incrementAndGet();
                markTrialFailed(
                        trial,
                        EvalTrialStatus.GRADING,
                        leaseWorkerId,
                        GRADING_TIMEOUT_ERROR,
                        startNs,
                        clock.instant(),
                        true);
                return;
            }
            trial.setStatus(EvalTrialStatus.COMPLETED);
            trial.setAutoPassed(outcome.autoPassed());
            trial.setAutoScore(
                    outcome.autoScore() == null
                            ? BigDecimal.ZERO
                            : outcome.autoScore().setScale(4, RoundingMode.HALF_UP));
            trial.setFinalPassed(outcome.autoPassed());
            trial.setFinishedAt(clock.instant());
            persistIfLeaseHeld(trial, EvalTrialStatus.GRADING, leaseWorkerId);
        } catch (Exception ex) {
            log.warn("eval_trial_grading_failed trial_id={} err={}", trialId, ex.getMessage(), ex);
            markTrialFailed(
                    trial,
                    EvalTrialStatus.GRADING,
                    leaseWorkerId,
                    ex.getClass().getSimpleName() + ": " + ex.getMessage(),
                    startNs,
                    clock.instant(),
                    false);
        } finally {
            evalRunService.refreshRunSummary(evalRunId);
        }
    }

    private void runForkReplayTrial(
            EvalTrialEntity trial,
            String leaseWorkerId,
            EvalRunEntity evalRun,
            EvalVersionCaseEntity versionCase,
            Instant trialStarted,
            long startNs) {
        EvalCasePayload payload = versionCase.getPayload();
        ExecutionOverrides overrides =
                evalRun.getExecutionOverrides() != null
                        ? evalRun.getExecutionOverrides()
                        : ExecutionOverrides.EMPTY;
        BudgetConfig budget = evalRun.getBudgetConfig();
        String effectiveRunAs =
                payload.contextSetup().runAsUserId() != null
                        ? payload.contextSetup().runAsUserId()
                        : overrides.runAsUserId();
        if (effectiveRunAs != null) {
            EvalAuthHelper.validateRunAsUser(userLookupService, effectiveRunAs);
        }
        String ownerId = effectiveRunAs != null ? effectiveRunAs : evalRun.getTriggeredBy();
        int timeoutSeconds =
                EvalTrialExecutionSupport.resolveTrialTimeoutSeconds(budget, evalProperties);
        Instant deadline = trialStarted.plusSeconds(timeoutSeconds);
        PreparedTrialExecution execution = buildExecutionOptions(payload, overrides, budget);
        RunDispatchOptions dispatchOptions = new RunDispatchOptions(execution.options(), true);

        EvalForkReplayExecutor.ForkReplayOutcome outcome =
                forkReplayExecutor.executeForkReplay(
                        trial,
                        versionCase,
                        ownerId,
                        overrides,
                        dispatchOptions,
                        timeoutSeconds,
                        deadline);

        trial.setSessionId(outcome.sessionId());
        trial.setThreadId(outcome.threadId());
        trial.setBranchId(outcome.branchId());
        trial.setBaseCheckpointId(outcome.baseCheckpointId());
        trial.setHeadCheckpointId(outcome.headCheckpointId());
        trial.setGraphVersionId(outcome.graphVersionId());
        trial.setSuperstepCount(outcome.superstepCount());
        trial.setVisitedNodes(outcome.visitedNodes());
        trial.setVisitedSubgraphs(outcome.visitedSubgraphs());
        trial.setLatencyMs(Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L));
        trial.setInputTokens(outcome.inputTokens());
        trial.setOutputTokens(outcome.outputTokens());
        trial.setTotalCostUsd(
                EvalTrialExecutionSupport.estimateTrialCost(
                        outcome.inputTokens(), outcome.outputTokens(), budget, evalProperties));
        trial.setRunIds(outcome.runId() == null ? List.of() : List.of(outcome.runId()));
        trial.setTrajectorySummary(outcome.trajectorySummary());

        if (outcome.errorCode() != null) {
            markTrialFailed(
                    trial,
                    EvalTrialStatus.RUNNING,
                    leaseWorkerId,
                    outcome.errorCode(),
                    startNs,
                    clock.instant(),
                    outcome.timedOut());
            return;
        }
        if (execution.toolMock().maxToolCallsExceeded()) {
            budgetExceededTotal.incrementAndGet();
            markTrialFailed(
                    trial,
                    EvalTrialStatus.RUNNING,
                    leaseWorkerId,
                    EvalToolMockDecorator.MAX_TOOL_CALLS_ERROR,
                    startNs,
                    clock.instant(),
                    false);
            return;
        }
        trial.setStatus(EvalTrialStatus.AWAITING_GRADING);
        persistIfLeaseHeld(trial, EvalTrialStatus.RUNNING, leaseWorkerId);
    }

    private void runTrialTurns(
            EvalTrialEntity trial,
            String leaseWorkerId,
            EvalRunEntity evalRun,
            EvalVersionCaseEntity versionCase,
            Instant trialStarted,
            long startNs) {
        String trialId = trial.getId();
        EvalCasePayload payload = versionCase.getPayload();
        ContextSetup contextSetup = payload.contextSetup();
        ExecutionOverrides overrides =
                evalRun.getExecutionOverrides() != null
                        ? evalRun.getExecutionOverrides()
                        : ExecutionOverrides.EMPTY;
        BudgetConfig budget = evalRun.getBudgetConfig();
        List<String> userTurns = EvalTrialExecutionSupport.extractUserTurns(payload.turns(), false);
        if (userTurns.isEmpty()) {
            markTrialFailed(
                    trial,
                    EvalTrialStatus.RUNNING,
                    leaseWorkerId,
                    "eval_turns_empty",
                    startNs,
                    clock.instant(),
                    false);
            return;
        }
        if (EvalTrialExecutionSupport.exceedsMaxTurns(budget, userTurns.size())) {
            budgetExceededTotal.incrementAndGet();
            markTrialFailed(
                    trial,
                    EvalTrialStatus.RUNNING,
                    leaseWorkerId,
                    "eval_trial_max_turns_exceeded",
                    startNs,
                    clock.instant(),
                    false);
            return;
        }
        PreparedTrialExecution execution = buildExecutionOptions(payload, overrides, budget);

        String effectiveRunAs =
                contextSetup.runAsUserId() != null
                        ? contextSetup.runAsUserId()
                        : overrides.runAsUserId();
        if (effectiveRunAs != null) {
            EvalAuthHelper.validateRunAsUser(userLookupService, effectiveRunAs);
        }
        String ownerId = effectiveRunAs != null ? effectiveRunAs : evalRun.getTriggeredBy();
        String sessionId =
                fixtureManager.createEvalSession(
                        trial, ownerId, contextSetup.projectId(), versionCase);
        fixtureManager.seedInitialMemories(
                ownerId,
                contextSetup.projectId(),
                sessionId,
                trialId,
                contextSetup.initialMemories());
        List<String> evalInputFileIds =
                fixtureManager.cloneAttachments(
                        ownerId,
                        sessionId,
                        trialId,
                        EvalTrialExecutionSupport.extractAttachmentIds(contextSetup));

        int timeoutSeconds =
                EvalTrialExecutionSupport.resolveTrialTimeoutSeconds(budget, evalProperties);
        Instant deadline = trialStarted.plusSeconds(timeoutSeconds);
        List<String> inputAnswers =
                new ArrayList<>(EvalTrialExecutionSupport.extractUserTurns(payload.turns(), true));
        inputAnswers.addAll(payload.approvalPolicy().inputAnswers());

        TurnExecutionSummary summary =
                turnExecutor.executeTurns(
                        new TurnExecutionRequest(
                                trialId,
                                sessionId,
                                ownerId,
                                userTurns,
                                contextSetup,
                                overrides,
                                evalInputFileIds,
                                execution.options(),
                                payload.approvalPolicy(),
                                inputAnswers,
                                timeoutSeconds,
                                deadline));
        finalizeTrialExecution(
                trial,
                leaseWorkerId,
                summary,
                budget,
                execution.toolMock().maxToolCallsExceeded(),
                startNs);
    }

    private void finalizeTrialExecution(
            EvalTrialEntity trial,
            String leaseWorkerId,
            TurnExecutionSummary summary,
            BudgetConfig budget,
            boolean maxToolCallsExceeded,
            long startNs) {
        long latencyMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
        List<ToolCallAuditEntity> audits =
                toolCallAuditMapper.listBySessionOrdered(summary.sessionId());
        List<String> observedTools =
                audits.stream()
                        .map(tc ->
                                tc.getFunctionName() != null
                                        ? tc.getFunctionName()
                                        : tc.getToolId())
                        .filter(name -> name != null && !name.isBlank())
                        .distinct()
                        .toList();
        trial.setLatencyMs(latencyMs);
        trial.setInputTokens(summary.inputTokens());
        trial.setOutputTokens(summary.outputTokens());
        trial.setTotalCostUsd(
                EvalTrialExecutionSupport.estimateTrialCost(
                        summary.inputTokens(), summary.outputTokens(), budget, evalProperties));
        trial.setRunIds(summary.runIds());
        trial.setTrajectorySummary(
                new TrajectorySummary(
                        observedTools,
                        audits.size(),
                        0L,
                        summary.runIds().size(),
                        summary.decisions()));

        if (summary.lastError() != null) {
            markTrialFailed(
                    trial,
                    EvalTrialStatus.RUNNING,
                    leaseWorkerId,
                    summary.lastError(),
                    startNs,
                    clock.instant(),
                    summary.timedOut());
            return;
        }
        if (maxToolCallsExceeded) {
            budgetExceededTotal.incrementAndGet();
            markTrialFailed(
                    trial,
                    EvalTrialStatus.RUNNING,
                    leaseWorkerId,
                    EvalToolMockDecorator.MAX_TOOL_CALLS_ERROR,
                    startNs,
                    clock.instant(),
                    false);
            return;
        }
        trial.setStatus(EvalTrialStatus.AWAITING_GRADING);
        persistIfLeaseHeld(trial, EvalTrialStatus.RUNNING, leaseWorkerId);
    }

    private PreparedTrialExecution buildExecutionOptions(
            EvalCasePayload payload, ExecutionOverrides overrides, BudgetConfig budget) {
        EvalToolExecutionMode mode =
                overrides.toolExecutionMode() != null
                        ? overrides.toolExecutionMode()
                        : evalProperties.defaultToolExecutionMode();
        EvalToolMockDecorator mockDecorator =
                new EvalToolMockDecorator(
                        payload.toolMocks(), mode, budget != null ? budget.maxToolCalls() : null);
        RunExecutionOptions options =
                EvalExecutionOverrides.build(overrides, mockDecorator, size -> true);
        return new PreparedTrialExecution(options, mockDecorator);
    }

    private record PreparedTrialExecution(
            RunExecutionOptions options, EvalToolMockDecorator toolMock) {}

    private boolean isRunAborted(EvalRunEntity run) {
        return run == null
                || run.getStatus() == EvalRunStatus.CANCELLED
                || run.getStatus() == EvalRunStatus.BUDGET_EXCEEDED;
    }

    private void markTrialCancelled(
            EvalTrialEntity trial,
            EvalTrialStatus expectedStatus,
            String leaseWorkerId,
            Instant now) {
        trial.setStatus(EvalTrialStatus.CANCELLED);
        trial.setFinishedAt(now);
        persistIfLeaseHeld(trial, expectedStatus, leaseWorkerId);
    }

    private void markTrialFailed(
            EvalTrialEntity trial,
            EvalTrialStatus expectedStatus,
            String leaseWorkerId,
            String errorCode,
            long startNs,
            Instant now,
            boolean timeout) {
        trial.setStatus(timeout ? EvalTrialStatus.TIMEOUT : EvalTrialStatus.FAILED);
        trial.setErrorMessage(errorCode);
        trial.setAutoPassed(false);
        trial.setFinalPassed(false);
        trial.setLatencyMs(Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L));
        trial.setFinishedAt(now);
        persistIfLeaseHeld(trial, expectedStatus, leaseWorkerId);
    }

    private void persistIfLeaseHeld(
            EvalTrialEntity trial, EvalTrialStatus expectedStatus, String leaseWorkerId) {
        int updated = evalTrialMapper.updateTrialIfLeaseHeld(trial, expectedStatus, leaseWorkerId);
        if (updated == 0) {
            log.warn(
                    "eval_trial_lease_lost_on_persist trial_id={} expected_status={} worker_id={}",
                    trial.getId(),
                    expectedStatus.value(),
                    leaseWorkerId);
        }
    }
}
