package com.athena.graph.checkpoint.model;

import com.athena.graph.context.CanonicalHistoryEntry;
import com.athena.graph.middleware.NodeStepMetricRecord;
import com.athena.graph.middleware.ToolAuditRecord;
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
                List<BubbledInterrupt> interrupts,
                List<NodeStepMetricRecord> stepMetrics,
                List<ToolAuditRecord> toolAudits,
                List<CanonicalHistoryEntry> projectedMessages) {

        public InterruptCommitRequest {
                stepMetrics = stepMetrics == null ? List.of() : List.copyOf(stepMetrics);
                toolAudits = toolAudits == null ? List.of() : List.copyOf(toolAudits);
                projectedMessages = projectedMessages == null ? List.of() : List.copyOf(projectedMessages);
        }

        public InterruptCommitRequest(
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
                this(
                                threadId,
                                branchId,
                                checkpointNs,
                                checkpointId,
                                parentCheckpointId,
                                graphVersionId,
                                superstep,
                                channelValues,
                                changedChannels,
                                channelVersions,
                                versionsSeen,
                                nextFrontier,
                                metadata,
                                interrupts,
                                List.of(),
                                List.of(),
                                List.of());
        }
}
