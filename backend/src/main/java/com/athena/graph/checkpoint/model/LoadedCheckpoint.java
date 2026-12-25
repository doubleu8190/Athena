package com.athena.graph.checkpoint.model;

import com.athena.graph.checkpoint.enums.CheckpointStatus;
import java.util.Map;

public record LoadedCheckpoint(
                String threadId,
                String checkpointNs,
                String checkpointId,
                String parentCheckpointId,
                String graphVersionId,
                String runId,
                int superstep,
                CheckpointStatus status,
                Map<String, Object> channelValues,
                Map<String, Long> channelVersions,
                Map<String, Map<String, Long>> versionsSeen,
                NextFrontier nextFrontier,
                Map<String, Object> metadata) {
}
