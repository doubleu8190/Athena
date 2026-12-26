package com.athena.eval.grader;

import com.athena.graph.checkpoint.entity.CheckpointEntity;
import com.athena.graph.checkpoint.entity.InterruptTicketEntity;
import com.athena.graph.projection.RunStepMetricEntity;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

public record GraphTrialEvidence(
        List<CheckpointEntity> checkpoints,
        List<RunStepMetricEntity> stepMetrics,
        List<InterruptTicketEntity> interrupts,
        Map<String, Object> finalChannelState,
        int superstepCount,
        List<String> visitedNodes,
        List<String> visitedSubgraphs,
        int cachedInputTokens,
        BigDecimal costUsd) {

    public static final GraphTrialEvidence EMPTY = new GraphTrialEvidence(
            List.of(),
            List.of(),
            List.of(),
            Map.of(),
            0,
            List.of(),
            List.of(),
            0,
            BigDecimal.ZERO);

    public GraphTrialEvidence {
        checkpoints = checkpoints == null ? List.of() : List.copyOf(checkpoints);
        stepMetrics = stepMetrics == null ? List.of() : List.copyOf(stepMetrics);
        interrupts = interrupts == null ? List.of() : List.copyOf(interrupts);
        finalChannelState = finalChannelState == null ? Map.of() : finalChannelState;
        visitedNodes = visitedNodes == null ? List.of() : List.copyOf(visitedNodes);
        visitedSubgraphs = visitedSubgraphs == null ? List.of() : List.copyOf(visitedSubgraphs);
        costUsd = costUsd == null ? BigDecimal.ZERO : costUsd;
    }
}
