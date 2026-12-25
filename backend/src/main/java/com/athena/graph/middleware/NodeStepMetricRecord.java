package com.athena.graph.middleware;

public record NodeStepMetricRecord(
        String checkpointNs,
        String nodeId,
        int superstep,
        long durationMs,
        Long ttftMs,
        int inputTokens,
        int cachedInputTokens,
        int outputTokens,
        String status,
        String errorCode,
        String reasoningText) {

    public NodeStepMetricRecord {
        checkpointNs = checkpointNs == null ? "" : checkpointNs;
        durationMs = Math.max(0L, durationMs);
        inputTokens = Math.max(0, inputTokens);
        cachedInputTokens = Math.max(0, cachedInputTokens);
        outputTokens = Math.max(0, outputTokens);
        status = status == null || status.isBlank() ? "SUCCEEDED" : status;
    }

    public NodeStepMetricRecord(
            String checkpointNs,
            String nodeId,
            int superstep,
            long durationMs,
            Long ttftMs,
            int inputTokens,
            int cachedInputTokens,
            int outputTokens,
            String status,
            String errorCode) {
        this(
                checkpointNs,
                nodeId,
                superstep,
                durationMs,
                ttftMs,
                inputTokens,
                cachedInputTokens,
                outputTokens,
                status,
                errorCode,
                null);
    }
}
