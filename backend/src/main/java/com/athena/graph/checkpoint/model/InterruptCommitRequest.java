package com.athena.graph.checkpoint.model;

import java.util.List;
import java.util.Map;
import java.util.Set;

public record InterruptCommitRequest(
                String threadId,
                String branchId,
                String checkpointNs,
                String checkpointId,
                String parentCheckpointId,
                String graphVersionId,
                int superstep,
                Map<String, Object> channelValues,
                Set<String> changedChannels,
                Map<String, Long> channelVersions,
                Map<String, Map<String, Long>> versionsSeen,
                NextFrontier nextFrontier,
                Map<String, Object> metadata,
                List<BubbledInterrupt> interrupts) {
}
