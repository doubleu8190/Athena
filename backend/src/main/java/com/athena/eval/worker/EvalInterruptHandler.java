package com.athena.eval.worker;

import com.athena.common.Ids;
import com.athena.eval.enums.EvalApprovalAction;
import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.athena.eval.model.EvalCaseModels.ApprovalRule;
import com.athena.eval.model.EvalTrialModels.InterruptDecision;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunStatus;
import com.athena.run.mapper.RunInputRequestMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels.RunAnswerRequest;
import com.athena.run.model.RunModels.RunToolApprovalRequest;
import com.athena.run.service.RunService;
import com.athena.run.service.ToolCallProjectionHelper;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.springframework.stereotype.Component;

@Component
class EvalInterruptHandler {

    private final RunService runs;
    private final RunToolCallMapper calls;
    private final RunInputRequestMapper inputs;
    private final ToolCallProjectionHelper projections;

    EvalInterruptHandler(
            RunService runs,
            RunToolCallMapper calls,
            RunInputRequestMapper inputs,
            ToolCallProjectionHelper projections) {
        this.runs = runs;
        this.calls = calls;
        this.inputs = inputs;
        this.projections = projections;
    }

    boolean resolve(
            RunEntity run,
            ApprovalPolicy policy,
            List<String> answers,
            List<InterruptDecision> decisions) {
        ApprovalPolicy safePolicy = policy != null ? policy : ApprovalPolicy.EMPTY;
        if (run.getStatus() == RunStatus.WAITING_FOR_INPUT) {
            var input = inputs.selectPendingByRunId(run.getId());
            String answer = answers.isEmpty()
                    ? Objects.toString(safePolicy.defaultInputAnswer(), "")
                    : answers.removeFirst();
            if (input == null || answer.isBlank()) {
                return false;
            }
            runs.answerInputRequest(
                    run.getSessionId(),
                    run.getOwnerId(),
                    run.getId(),
                    input.getId(),
                    new RunAnswerRequest(Ids.newId("ereq"), answer, List.of()));
            decisions.add(InterruptDecision.inputAnswer(run.getId(), input.getId()));
            return true;
        }

        List<RunToolCallEntity> pending = calls.selectPendingApprovals(run.getId());
        if (pending.isEmpty()) {
            return false;
        }
        List<ApprovalDecision> resolvedDecisions = new ArrayList<>(pending.size());
        for (RunToolCallEntity call : pending) {
            ApprovalDecision decision = approvalDecision(safePolicy, call.getFunctionName());
            if (decision.action() != EvalApprovalAction.APPROVE
                    && decision.action() != EvalApprovalAction.REJECT) {
                decisions.add(InterruptDecision.approvalFailed(run.getId(), call.getProtocolToolCallId()));
                return false;
            }
            resolvedDecisions.add(decision);
        }
        for (int index = 0; index < pending.size(); index++) {
            RunToolCallEntity call = pending.get(index);
            ApprovalDecision decision = resolvedDecisions.get(index);
            String sha = decision.action() == EvalApprovalAction.APPROVE
                    && ToolCallProjectionHelper.isSandboxExecuteCall(call)
                            ? projections.computeExpectedSandboxApprovalHash(run, call)
                            : null;
            runs.approveOrRejectToolCall(
                    run.getSessionId(),
                    run.getOwnerId(),
                    run.getId(),
                    call.getProtocolToolCallId(),
                    new RunToolApprovalRequest(
                            Ids.newId("ereq"),
                            com.athena.run.enums.ApprovalDecision.fromValue(decision.action().value()),
                            sha));
            decisions.add(
                    InterruptDecision.toolApproval(
                            run.getId(),
                            call.getProtocolToolCallId(),
                            decision.action().value(),
                            decision.comment()));
        }
        return true;
    }

    private static ApprovalDecision approvalDecision(ApprovalPolicy policy, String name) {
        for (ApprovalRule rule : policy.rules()) {
            if (Objects.equals(name, rule.toolName())) {
                return new ApprovalDecision(rule.action(), rule.comment());
            }
        }
        return new ApprovalDecision(policy.effectiveDefaultAction(), "");
    }

    private record ApprovalDecision(EvalApprovalAction action, String comment) {
    }
}
