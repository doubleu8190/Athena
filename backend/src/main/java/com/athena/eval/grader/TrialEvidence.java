package com.athena.eval.grader;

import com.athena.run.entity.RunToolCallEntity;
import java.util.List;
import java.util.Map;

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
        Map<String, Object> casePayload,
        Map<String, Object> judgeConfig) {}
