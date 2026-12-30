package com.athena.eval.worker;

import com.athena.common.Ids;
import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.athena.eval.model.EvalCaseModels.ContextSetup;
import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.athena.eval.model.EvalTrialModels.InterruptDecision;
import com.athena.graph.api.WorkflowCommandFacade;
import com.athena.graph.api.WorkflowQueryFacade;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunModels.RunSubmitRequest;
import com.athena.run.scheduler.GraphRunScheduler;
import com.athena.run.scheduler.RunDispatchOptions;
import com.athena.run.service.RunService;
import com.athena.run.worker.RunExecutionOptions;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** 评测多轮对话驱动器，负责逐轮提交图运行并推进到终态。 */
final class EvalTurnExecutor {

    record TurnExecutionSummary(
            List<String> runIds,
            int inputTokens,
            int outputTokens,
            List<InterruptDecision> decisions,
            String lastError,
            boolean timedOut,
            String sessionId) {}

    record TurnExecutionRequest(
            String trialId,
            String sessionId,
            String ownerId,
            List<String> userTurns,
            ContextSetup contextSetup,
            ExecutionOverrides overrides,
            List<String> evalInputFileIds,
            RunExecutionOptions options,
            ApprovalPolicy approvalPolicy,
            List<String> inputAnswers,
            int timeoutSeconds,
            Instant deadline) {}

    private static final int MAX_DRIVE_ITERATIONS = 20;

    private final RunService runService;
    private final WorkflowQueryFacade workflowQueryFacade;
    private final WorkflowCommandFacade workflowCommandFacade;
    private final GraphRunScheduler graphRunScheduler;
    private final EvalInterruptHandler interrupts;
    private final Clock clock;

    EvalTurnExecutor(
            RunService runService,
            WorkflowQueryFacade workflowQueryFacade,
            WorkflowCommandFacade workflowCommandFacade,
            GraphRunScheduler graphRunScheduler,
            EvalInterruptHandler interrupts,
            Clock clock) {
        this.runService = runService;
        this.workflowQueryFacade = workflowQueryFacade;
        this.workflowCommandFacade = workflowCommandFacade;
        this.graphRunScheduler = graphRunScheduler;
        this.interrupts = interrupts;
        this.clock = clock;
    }

    TurnExecutionSummary executeTurns(TurnExecutionRequest request) {
        List<String> runIds = new ArrayList<>();
        List<InterruptDecision> decisions = new ArrayList<>();
        int inputTokens = 0;
        int outputTokens = 0;
        String lastError = null;
        boolean timedOut = false;

        RunDispatchOptions dispatchOptions = new RunDispatchOptions(request.options(), true);

        for (String turnText : request.userTurns()) {
            if (clock.instant().isAfter(request.deadline())) {
                timedOut = true;
                lastError = "eval_trial_timeout";
                break;
            }
            RunResponse created =
                    runService.createEvalRun(
                            request.sessionId(),
                            request.ownerId(),
                            request.trialId(),
                            new RunSubmitRequest(
                                    Ids.newId("ereq"),
                                    turnText,
                                    request.contextSetup().defaultSkillIds(),
                                    request.evalInputFileIds(),
                                    request.contextSetup().knowledgeBaseIds(),
                                    request.overrides().modelProfileId(),
                                    null));
            runIds.add(created.id());
            GraphRunEntity finished =
                    driveRunToTerminal(
                            created.id(),
                            request.approvalPolicy(),
                            request.inputAnswers(),
                            decisions,
                            dispatchOptions,
                            request.timeoutSeconds(),
                            request.deadline());
            if (finished == null) {
                lastError = "eval_run_missing";
                break;
            }
            if (finished.getUsage() != null) {
                inputTokens +=
                        finished.getUsage().inputTokens() == null
                                ? 0
                                : finished.getUsage().inputTokens();
                outputTokens +=
                        finished.getUsage().outputTokens() == null
                                ? 0
                                : finished.getUsage().outputTokens();
            }
            if (finished.getStatus() != GraphRunStatus.COMPLETED) {
                lastError =
                        finished.getErrorCode() != null
                                ? finished.getErrorCode()
                                : finished.getStatus().value();
                break;
            }
        }
        return new TurnExecutionSummary(
                runIds,
                inputTokens,
                outputTokens,
                decisions,
                lastError,
                timedOut,
                request.sessionId());
    }

    private GraphRunEntity driveRunToTerminal(
            String runId,
            ApprovalPolicy approvalPolicy,
            List<String> inputAnswers,
            List<InterruptDecision> decisions,
            RunDispatchOptions dispatchOptions,
            int timeoutSeconds,
            Instant deadline) {
        for (int i = 0; i < MAX_DRIVE_ITERATIONS; i++) {
            if (clock.instant().isAfter(deadline)) {
                return workflowQueryFacade.findRun(runId).orElse(null);
            }
            GraphRunEntity claimed =
                    workflowCommandFacade
                            .claimRunById(
                                    runId,
                                    "eval-" + runId,
                                    Math.max(30, timeoutSeconds),
                                    Math.max(30, timeoutSeconds))
                            .orElse(null);
            if (claimed != null && graphRunScheduler != null) {
                graphRunScheduler.executeClaimedRun(claimed, dispatchOptions);
            }
            GraphRunEntity current = workflowQueryFacade.findRun(runId).orElse(null);
            if (current == null || current.getStatus() != GraphRunStatus.WAITING_FOR_INTERACTION) {
                return current;
            }
            boolean resolved = interrupts.resolve(current, approvalPolicy, inputAnswers, decisions);
            if (!resolved) {
                return current;
            }
        }
        return workflowQueryFacade.findRun(runId).orElse(null);
    }
}
