package com.athena.eval.snapshot;

import com.athena.eval.enums.EvalCaseSeverity;
import com.athena.eval.model.EvalCaseModels.GraderSpec;
import com.athena.eval.model.EvalModels.RedactionHit;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class EvalSnapshotModels {

    private EvalSnapshotModels() {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record CheckpointPreviewRequest(
            String threadId,
            String checkpointId,
            String checkpointNs,
            Boolean applyRedaction,
            Map<String, Object> customStatePatch) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record CheckpointSnapshotCreateRequest(
            String threadId,
            String checkpointId,
            String checkpointNs,
            String targetNodeId,
            Boolean applyRedaction,
            Map<String, Object> customStatePatch,
            String datasetId,
            String caseKey,
            String title,
            String category,
            EvalCaseSeverity severity,
            List<GraderSpec> graders) {
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record ArtifactPreviewItem(
            String id,
            String mimeType,
            long byteSize,
            String sha256) {
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record CheckpointPreviewResponse(
            String threadId,
            String checkpointId,
            String checkpointNs,
            String graphVersionId,
            int superstep,
            boolean redactionApplied,
            List<RedactionHit> redactionHits,
            Map<String, Object> channels,
            List<ArtifactPreviewItem> artifacts,
            List<String> subgraphNamespaces,
            List<GraderSpec> suggestedGraders) {
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record CheckpointSnapshotResponse(
            String id,
            String sourceThreadId,
            String sourceRunId,
            String sourceCheckpointId,
            String sourceCheckpointNs,
            String sourceGraphVersionId,
            String entryNodeId,
            int superstep,
            boolean redactionApplied,
            List<Map<String, Object>> redactionSummary,
            List<String> channelKeys,
            List<ArtifactPreviewItem> artifacts,
            List<String> subgraphNamespaces,
            String draftCaseId,
            String createdBy,
            Instant createdAt) {
    }

    public record MaterializedCheckpoint(
            String sessionId,
            String threadId,
            String branchId,
            String baseCheckpointId,
            String graphVersionId) {
    }
}
