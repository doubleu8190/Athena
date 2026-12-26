package com.athena.graph.checkpoint;

import java.util.List;
import java.util.Map;

public interface GraphCheckpointQueryPort {

    Map<String, Object> loadCheckpointState(String threadId, String checkpointId);

    List<CheckpointRecord> listCheckpointsByRunId(String runId);

    List<StepMetricRecord> listStepMetricsByRunId(String runId);

    List<InterruptTicketRecord> listInterruptTicketsByRunId(String runId);

    record CheckpointRecord(
            String checkpointId,
            String parentCheckpointId,
            String checkpointNs,
            Integer superstep,
            String status,
            String graphVersionId) {
    }

    record StepMetricRecord(
            String nodeId,
            String checkpointNs,
            Integer superstep,
            Long durationMs,
            Integer inputTokens,
            Integer cachedInputTokens,
            Integer outputTokens,
            String errorCode) {
    }

    record InterruptTicketRecord(
            String id,
            String interruptType,
            String status,
            String resolvedBy) {
    }
}
