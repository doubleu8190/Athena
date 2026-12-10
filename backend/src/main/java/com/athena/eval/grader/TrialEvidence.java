package com.athena.eval.grader;

import com.athena.eval.model.EvalCaseModels.EvalCasePayload;
import com.athena.eval.model.EvalRunModels.JudgeConfig;
import com.athena.run.entity.RunToolCallEntity;
import java.time.Instant;
import java.util.List;

/**
 * 传递给评分器引擎的完整 Trial 执行证据包。
 */
public record TrialEvidence(
        String trialId,
        List<String> userTurns,
        String finalAssistantReply,
        List<RunToolCallEntity> toolCalls,
        long latencyMs,
        int inputTokens,
        int outputTokens,
        EvalCasePayload casePayload,
        JudgeConfig judgeConfig,
        Instant deadline) {

    public TrialEvidence(
            String trialId,
            List<String> userTurns,
            String finalAssistantReply,
            List<RunToolCallEntity> toolCalls,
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
                null);
    }
}
