package com.athena.eval.worker;

import com.athena.common.Ids;
import com.athena.eval.enums.EvalApprovalAction;
import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.athena.eval.model.EvalCaseModels.ApprovalRule;
import com.athena.eval.model.EvalTrialModels.InterruptDecision;
import com.athena.graph.api.WorkflowQueryFacade;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.entity.InterruptTicketEntity;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.core.InterruptType;
import com.athena.run.enums.ApprovalDecision;
import com.athena.run.model.RunModels.RunInteractionsSubmitRequest;
import com.athena.run.model.RunModels.ToolApprovalDecisionItem;
import com.athena.run.model.RunModels.UserInputAnswerItem;
import com.athena.run.service.RunService;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Component
class EvalInterruptHandler {

    private final RunService runs;
    private final WorkflowQueryFacade workflowQueryFacade;

    EvalInterruptHandler(RunService runs, WorkflowQueryFacade workflowQueryFacade) {
        this.runs = runs;
        this.workflowQueryFacade = workflowQueryFacade;
    }

    boolean resolve(
            GraphRunEntity run,
            ApprovalPolicy policy,
            List<String> answers,
            List<InterruptDecision> decisions) {
        if (run == null || run.getStatus() != GraphRunStatus.WAITING_FOR_INTERACTION) {
            return false;
        }
        ApprovalPolicy safePolicy = policy != null ? policy : ApprovalPolicy.EMPTY;
        List<InterruptTicketEntity> pending =
                workflowQueryFacade.listPendingInterruptTicketsByRunId(run.getId());
        if (pending.isEmpty()) {
            return false;
        }

        List<ToolApprovalDecisionItem> approvalItems = new ArrayList<>();
        List<UserInputAnswerItem> inputItems = new ArrayList<>();
        List<InterruptDecision> stagedDecisions = new ArrayList<>(pending.size());

        for (InterruptTicketEntity ticket : pending) {
            if (!stageTicketDecision(
                    run.getId(),
                    ticket,
                    safePolicy,
                    answers,
                    approvalItems,
                    inputItems,
                    stagedDecisions)) {
                return false;
            }
        }

        runs.submitInteractions(
                run.getSessionId(),
                run.getOwnerId(),
                run.getId(),
                new RunInteractionsSubmitRequest(Ids.newId("ereq"), approvalItems, inputItems));
        decisions.addAll(stagedDecisions);
        return true;
    }

    private static boolean stageTicketDecision(
            String runId,
            InterruptTicketEntity ticket,
            ApprovalPolicy safePolicy,
            List<String> answers,
            List<ToolApprovalDecisionItem> approvalItems,
            List<UserInputAnswerItem> inputItems,
            List<InterruptDecision> stagedDecisions) {
        Map<String, Object> payload = ticket.getPayload() == null ? Map.of() : ticket.getPayload();
        String protoId =
                payload.get("protocol_tool_call_id") instanceof String s ? s : ticket.getId();
        if (ticket.getInterruptType() == InterruptType.USER_INPUT) {
            String answer =
                    answers.isEmpty()
                            ? Objects.toString(safePolicy.defaultInputAnswer(), "")
                            : answers.removeFirst();
            if (answer.isBlank()) {
                return false;
            }
            inputItems.add(new UserInputAnswerItem(ticket.getId(), answer));
            stagedDecisions.add(InterruptDecision.inputAnswer(runId, ticket.getId()));
            return true;
        }
        String fnName = payload.get("function_name") instanceof String s ? s : "";
        EvaluatedRuleDecision decision = approvalDecision(safePolicy, fnName);
        if (decision.action() != EvalApprovalAction.APPROVE
                && decision.action() != EvalApprovalAction.REJECT) {
            stagedDecisions.add(InterruptDecision.approvalFailed(runId, protoId));
            return false;
        }
        String sha =
                decision.action() == EvalApprovalAction.APPROVE
                                && payload.get("script_sha256") instanceof String s
                        ? s
                        : null;
        approvalItems.add(
                new ToolApprovalDecisionItem(
                        protoId, ApprovalDecision.fromValue(decision.action().value()), sha));
        stagedDecisions.add(
                InterruptDecision.toolApproval(
                        runId, protoId, decision.action().value(), decision.comment()));
        return true;
    }

    private static EvaluatedRuleDecision approvalDecision(ApprovalPolicy policy, String name) {
        for (ApprovalRule rule : policy.rules()) {
            if (Objects.equals(name, rule.toolName())) {
                return new EvaluatedRuleDecision(rule.action(), rule.comment());
            }
        }
        return new EvaluatedRuleDecision(policy.effectiveDefaultAction(), "");
    }

    private record EvaluatedRuleDecision(EvalApprovalAction action, String comment) {}
}
