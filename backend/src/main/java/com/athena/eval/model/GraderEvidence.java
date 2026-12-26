package com.athena.eval.model;

import com.athena.common.CommonUtils;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import java.util.List;
import java.util.Map;

/**
 * 评测评分明细的强类型证据模型（映射 eval_grader_results.evidence_json）。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record GraderEvidence(
        List<String> matched,
        List<String> missing,
        List<String> hit,
        String pattern,
        String toolName,
        Long actualCalls,
        Long latencyMs,
        Long maxMs,
        Integer totalTokens,
        Integer maxTokens,
        Integer inputTokens,
        Integer outputTokens,
        Double passThreshold,
        List<Object> judgeEvidence,
        Boolean graderError,
        String error,
        Map<String, Object> trajectoryDetails) {

    public static final GraderEvidence EMPTY = new GraderEvidence(
            null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);

    public GraderEvidence(
            List<String> matched,
            List<String> missing,
            List<String> hit,
            String pattern,
            String toolName,
            Long actualCalls,
            Long latencyMs,
            Long maxMs,
            Integer totalTokens,
            Integer maxTokens,
            Integer inputTokens,
            Integer outputTokens,
            Double passThreshold,
            List<Object> judgeEvidence,
            Boolean graderError,
            String error) {
        this(matched, missing, hit, pattern, toolName, actualCalls, latencyMs, maxMs,
                totalTokens, maxTokens, inputTokens, outputTokens, passThreshold,
                judgeEvidence, graderError, error, null);
    }

    public static GraderEvidence trajectory(Map<String, Object> details) {
        return new GraderEvidence(null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, details);
    }

    public GraderEvidence {
        matched = CommonUtils.copyNullableList(matched);
        missing = CommonUtils.copyNullableList(missing);
        hit = CommonUtils.copyNullableList(hit);
        judgeEvidence = CommonUtils.copyNullableList(judgeEvidence);
    }

    public static GraderEvidence keywords(List<String> matched, List<String> missing) {
        return new GraderEvidence(matched, missing, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
    }

    public static GraderEvidence notContains(List<String> hit) {
        return new GraderEvidence(null, null, hit, null, null, null, null, null, null, null, null, null, null, null, null, null);
    }

    public static GraderEvidence regex(String pattern) {
        return new GraderEvidence(null, null, null, pattern, null, null, null, null, null, null, null, null, null, null, null, null);
    }

    public static GraderEvidence toolCalls(String toolName, long actualCalls) {
        return new GraderEvidence(null, null, null, null, toolName, actualCalls, null, null, null, null, null, null, null, null, null, null);
    }

    public static GraderEvidence latency(long latencyMs, long maxMs) {
        return new GraderEvidence(null, null, null, null, null, null, latencyMs, maxMs, null, null, null, null, null, null, null, null);
    }

    public static GraderEvidence tokens(int totalTokens, int maxTokens) {
        return new GraderEvidence(null, null, null, null, null, null, null, null, totalTokens, maxTokens, null, null, null, null, null, null);
    }

    public static GraderEvidence llmJudge(
            Integer inputTokens, Integer outputTokens, Double passThreshold, List<Object> judgeEvidence) {
        return new GraderEvidence(null, null, null, null, null, null, null, null, null, null,
                inputTokens, outputTokens, passThreshold, judgeEvidence, null, null);
    }

    public static GraderEvidence llmJudgeError(Integer inputTokens, Integer outputTokens, String error) {
        return new GraderEvidence(null, null, null, null, null, null, null, null, null, null,
                inputTokens, outputTokens, null, null, true, error);
    }

    public boolean hasGraderError() {
        return Boolean.TRUE.equals(graderError);
    }

    public int safeInputTokens() {
        return inputTokens != null ? inputTokens : 0;
    }

    public int safeOutputTokens() {
        return outputTokens != null ? outputTokens : 0;
    }

}
