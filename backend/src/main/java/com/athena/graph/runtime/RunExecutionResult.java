package com.athena.graph.runtime;

import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.checkpoint.model.BubbledInterrupt;
import com.athena.graph.core.Command;
import java.util.List;
import java.util.Map;

public record RunExecutionResult(
        GraphRunStatus status,
        String headCheckpointId,
        int superstepsExecuted,
        Map<String, Object> finalState,
        List<BubbledInterrupt> interrupts,
        String errorCode,
        Command parentCommand,
        Map<String, Object> usage) {

    public RunExecutionResult(
            GraphRunStatus status,
            String headCheckpointId,
            int superstepsExecuted,
            Map<String, Object> finalState,
            List<BubbledInterrupt> interrupts,
            String errorCode,
            Command parentCommand) {
        this(
                status,
                headCheckpointId,
                superstepsExecuted,
                finalState,
                interrupts,
                errorCode,
                parentCommand,
                Map.of());
    }

    public static RunExecutionResult completed(
            String headCheckpointId, int superstepsExecuted, Map<String, Object> finalState) {
        return completed(headCheckpointId, superstepsExecuted, finalState, Map.of());
    }

    public static RunExecutionResult completed(
            String headCheckpointId,
            int superstepsExecuted,
            Map<String, Object> finalState,
            Map<String, Object> usage) {
        return new RunExecutionResult(
                GraphRunStatus.COMPLETED,
                headCheckpointId,
                superstepsExecuted,
                finalState == null ? Map.of() : finalState,
                List.of(),
                null,
                null,
                usage == null ? Map.of() : Map.copyOf(usage));
    }

    public static RunExecutionResult interrupted(
            String headCheckpointId,
            int superstepsExecuted,
            Map<String, Object> currentState,
            List<BubbledInterrupt> interrupts) {
        return interrupted(headCheckpointId, superstepsExecuted, currentState, interrupts, Map.of());
    }

    public static RunExecutionResult interrupted(
            String headCheckpointId,
            int superstepsExecuted,
            Map<String, Object> currentState,
            List<BubbledInterrupt> interrupts,
            Map<String, Object> usage) {
        return new RunExecutionResult(
                GraphRunStatus.WAITING_FOR_INTERACTION,
                headCheckpointId,
                superstepsExecuted,
                currentState == null ? Map.of() : currentState,
                interrupts == null ? List.of() : List.copyOf(interrupts),
                null,
                null,
                usage == null ? Map.of() : Map.copyOf(usage));
    }

    public static RunExecutionResult parentCommand(
            String headCheckpointId, int superstepsExecuted, Command command) {
        return new RunExecutionResult(
                GraphRunStatus.COMPLETED,
                headCheckpointId,
                superstepsExecuted,
                Map.of(),
                List.of(),
                null,
                command,
                Map.of());
    }
}
