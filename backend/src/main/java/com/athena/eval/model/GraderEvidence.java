package com.athena.eval.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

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
        String error) {

    public static final GraderEvidence EMPTY =
            new GraderEvidence(
                    null, null, null, null, null, null, null, null, null, null, null, null, null,
                    null, null, null);

    public GraderEvidence {
        matched = copyNullableList(matched);
        missing = copyNullableList(missing);
        hit = copyNullableList(hit);
        judgeEvidence = copyNullableList(judgeEvidence);
    }

    public static GraderEvidence keywords(List<String> matched, List<String> missing) {
        return new GraderEvidence(
                matched, missing, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null);
    }

    public static GraderEvidence notContains(List<String> hit) {
        return new GraderEvidence(
                null, null, hit, null, null, null, null, null, null, null, null, null, null, null,
                null, null);
    }

    public static GraderEvidence regex(String pattern) {
        return new GraderEvidence(
                null, null, null, pattern, null, null, null, null, null, null, null, null, null,
                null, null, null);
    }

    public static GraderEvidence toolCalls(String toolName, long actualCalls) {
        return new GraderEvidence(
                null, null, null, null, toolName, actualCalls, null, null, null, null, null, null,
                null, null, null, null);
    }

    public static GraderEvidence latency(long latencyMs, long maxMs) {
        return new GraderEvidence(
                null, null, null, null, null, null, latencyMs, maxMs, null, null, null, null, null,
                null, null, null);
    }

    public static GraderEvidence tokens(int totalTokens, int maxTokens) {
        return new GraderEvidence(
                null, null, null, null, null, null, null, null, totalTokens, maxTokens, null, null,
                null, null, null, null);
    }

    public static GraderEvidence llmJudge(
            Integer inputTokens,
            Integer outputTokens,
            Double passThreshold,
            List<Object> judgeEvidence) {
        return new GraderEvidence(
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                inputTokens,
                outputTokens,
                passThreshold,
                judgeEvidence,
                null,
                null);
    }

    public static GraderEvidence llmJudgeError(
            Integer inputTokens, Integer outputTokens, String error) {
        return new GraderEvidence(
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                inputTokens,
                outputTokens,
                null,
                null,
                true,
                error);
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

    private static <T> List<T> copyNullableList(List<T> source) {
        if (source == null) {
            return null;
        }
        return Collections.unmodifiableList(new ArrayList<>(source));
    }
}
