package com.athena.eval.grader;

import com.athena.eval.model.EvalCaseModels.EvalCasePayload;
import com.athena.eval.model.EvalRunModels.JudgeConfig;
import com.athena.graph.projection.ToolCallAuditEntity;
import java.time.Instant;
import java.util.List;

public record TrialEvidence(
        String trialId,
        List<String> userTurns,
        String finalAssistantReply,
        List<ToolCallAuditEntity> toolCalls,
        long latencyMs,
        int inputTokens,
        int outputTokens,
        EvalCasePayload casePayload,
        JudgeConfig judgeConfig,
        Instant deadline,
        GraphTrialEvidence graphEvidence) {

    public TrialEvidence(
            String trialId,
            List<String> userTurns,
            String finalAssistantReply,
            List<ToolCallAuditEntity> toolCalls,
            long latencyMs,
            int inputTokens,
            int outputTokens,
            EvalCasePayload casePayload,
            JudgeConfig judgeConfig,
            Instant deadline) {
        this(
                trialId,
                userTurns,
                finalAssistantReply,
                toolCalls,
                latencyMs,
                inputTokens,
                outputTokens,
                casePayload,
                judgeConfig,
                deadline,
                GraphTrialEvidence.EMPTY);
    }

    public TrialEvidence(
            String trialId,
            List<String> userTurns,
            String finalAssistantReply,
            List<ToolCallAuditEntity> toolCalls,
            long latencyMs,
            int inputTokens,
            int outputTokens,
            EvalCasePayload casePayload,
            JudgeConfig judgeConfig) {
        this(
                trialId,
                userTurns,
                finalAssistantReply,
                toolCalls,
                latencyMs,
                inputTokens,
                outputTokens,
                casePayload,
                judgeConfig,
                null,
                GraphTrialEvidence.EMPTY);
    }
}
