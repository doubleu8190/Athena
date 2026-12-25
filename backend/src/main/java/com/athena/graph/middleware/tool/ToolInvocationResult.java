package com.athena.graph.middleware.tool;

import com.athena.graph.artifact.ArtifactRef;
import java.util.Map;

public record ToolInvocationResult(
        boolean success,
        String outputText,
        String errorCode,
        Map<String, Object> outcome,
        ArtifactRef artifactRef,
        long durationMs,
        CircuitBreakerDelta circuitBreakerDelta) {

    public ToolInvocationResult(
            boolean success,
            String outputText,
            String errorCode,
            Map<String, Object> outcome,
            ArtifactRef artifactRef,
            long durationMs) {
        this(success, outputText, errorCode, outcome, artifactRef, durationMs, null);
    }

    public static ToolInvocationResult ok(String outputText, Map<String, Object> outcome) {
        return new ToolInvocationResult(
                true,
                outputText == null ? "" : outputText,
                null,
                outcome == null ? Map.of() : outcome,
                null,
                0L,
                null);
    }

    public static ToolInvocationResult error(String errorCode, String message) {
        String safeMsg = message == null ? "" : message;
        return new ToolInvocationResult(
                false,
                safeMsg,
                errorCode,
                Map.of("status", "error", "summary", safeMsg),
                null,
                0L,
                null);
    }

    public ToolInvocationResult withArtifact(ArtifactRef ref, String modelOutputText) {
        return new ToolInvocationResult(
                success, modelOutputText, errorCode, outcome, ref, durationMs, circuitBreakerDelta);
    }

    public ToolInvocationResult withDurationMs(long ms) {
        return new ToolInvocationResult(
                success, outputText, errorCode, outcome, artifactRef, Math.max(0L, ms), circuitBreakerDelta);
    }

    public ToolInvocationResult withCircuitBreakerDelta(CircuitBreakerDelta delta) {
        return new ToolInvocationResult(
                success, outputText, errorCode, outcome, artifactRef, durationMs, delta);
    }
}
