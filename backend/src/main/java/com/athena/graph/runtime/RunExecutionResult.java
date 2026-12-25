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
        Command parentCommand) {

    public static RunExecutionResult completed(
            String headCheckpointId, int superstepsExecuted, Map<String, Object> finalState) {
        return new RunExecutionResult(
                GraphRunStatus.COMPLETED,
                headCheckpointId,
                superstepsExecuted,
                finalState == null ? Map.of() : finalState,
                List.of(),
                null,
                null);
    }

    public static RunExecutionResult interrupted(
            String headCheckpointId,
            int superstepsExecuted,
            Map<String, Object> currentState,
            List<BubbledInterrupt> interrupts) {
        return new RunExecutionResult(
                GraphRunStatus.WAITING_FOR_INTERACTION,
                headCheckpointId,
                superstepsExecuted,
                currentState == null ? Map.of() : currentState,
                interrupts == null ? List.of() : List.copyOf(interrupts),
                null,
                null);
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
                command);
    }
}
