package com.athena.graph.checkpoint.model;

import com.athena.graph.checkpoint.enums.CheckpointWriteKind;
import java.util.Map;

public record TaskWriteRecord(
                String threadId,
                String checkpointNs,
                String targetCheckpointId,
                String runId,
                int superstep,
                String taskId,
                int writeIdx,
                CheckpointWriteKind writeKind,
                String channelName,
                Map<String, Object> value,
                String taskPath) {
}
