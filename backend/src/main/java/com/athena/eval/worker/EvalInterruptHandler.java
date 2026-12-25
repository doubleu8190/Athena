package com.athena.eval.worker;

import com.athena.common.Ids;
import com.athena.eval.enums.EvalApprovalAction;
import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.athena.eval.model.EvalCaseModels.ApprovalRule;
import com.athena.eval.model.EvalTrialModels.InterruptDecision;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunInputRequestEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunStatus;
import com.athena.run.mapper.RunInputRequestMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels.RunInteractionsSubmitRequest;
import com.athena.run.model.RunModels.ToolApprovalDecisionItem;
import com.athena.run.model.RunModels.UserInputAnswerItem;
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
        if (run == null || run.getStatus() != RunStatus.WAITING_FOR_USER_ACTION) {
            return false;
        }
        ApprovalPolicy safePolicy = policy != null ? policy : ApprovalPolicy.EMPTY;
        List<RunToolCallEntity> pendingApprovals = calls.selectPendingApprovals(run.getId());
        List<RunInputRequestEntity> pendingInputs = inputs.listPendingByRunId(run.getId());
        if (pendingApprovals.isEmpty() && pendingInputs.isEmpty()) {
            return false;
        }

        List<ToolApprovalDecisionItem> approvalItems = new ArrayList<>(pendingApprovals.size());
        List<InterruptDecision> stagedDecisions = new ArrayList<>(pendingApprovals.size() + pendingInputs.size());
        for (RunToolCallEntity call : pendingApprovals) {
            ApprovalDecision decision = approvalDecision(safePolicy, call.getFunctionName());
            if (decision.action() != EvalApprovalAction.APPROVE
                    && decision.action() != EvalApprovalAction.REJECT) {
                decisions.add(InterruptDecision.approvalFailed(run.getId(), call.getProtocolToolCallId()));
                return false;
            }
            String sha = decision.action() == EvalApprovalAction.APPROVE
                    && ToolCallProjectionHelper.isSandboxExecuteCall(call)
                            ? projections.computeExpectedSandboxApprovalHash(run, call)
                            : null;
            approvalItems.add(new ToolApprovalDecisionItem(
                    call.getProtocolToolCallId(),
                    com.athena.run.enums.ApprovalDecision.fromValue(decision.action().value()),
                    sha));
            stagedDecisions.add(
                    InterruptDecision.toolApproval(
                            run.getId(),
                            call.getProtocolToolCallId(),
                            decision.action().value(),
                            decision.comment()));
        }

        List<UserInputAnswerItem> inputItems = new ArrayList<>(pendingInputs.size());
        for (RunInputRequestEntity input : pendingInputs) {
            String answer = answers.isEmpty()
                    ? Objects.toString(safePolicy.defaultInputAnswer(), "")
                    : answers.removeFirst();
            if (answer.isBlank()) {
                return false;
            }
            inputItems.add(new UserInputAnswerItem(input.getId(), answer));
            stagedDecisions.add(InterruptDecision.inputAnswer(run.getId(), input.getId()));
        }

        runs.submitInteractions(
                run.getSessionId(),
                run.getOwnerId(),
                run.getId(),
                new RunInteractionsSubmitRequest(Ids.newId("ereq"), approvalItems, inputItems));
        decisions.addAll(stagedDecisions);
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
