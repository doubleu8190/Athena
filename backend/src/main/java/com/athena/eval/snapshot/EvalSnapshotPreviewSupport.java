package com.athena.eval.snapshot;

import com.athena.eval.entity.EvalCheckpointSnapshotEntity;
import com.athena.eval.entity.SnapshotArtifactItem;
import com.athena.eval.entity.SubgraphSnapshotItem;
import com.athena.eval.snapshot.EvalSnapshotModels.ArtifactPreviewItem;
import com.athena.eval.snapshot.EvalSnapshotModels.CheckpointSnapshotResponse;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 评测快照实体到响应 DTO 的无状态投影辅助类。 */
final class EvalSnapshotPreviewSupport {

    private EvalSnapshotPreviewSupport() {}

    static ArtifactPreviewItem toArtifactPreview(SnapshotArtifactItem raw) {
        String id = raw.id() == null ? "" : raw.id();
        String mimeType = raw.mimeType() == null ? "text/plain" : raw.mimeType();
        String sha256 = raw.sha256() == null ? "" : raw.sha256();
        return new ArtifactPreviewItem(id, mimeType, raw.byteSize(), sha256);
    }

    static CheckpointSnapshotResponse toResponse(
            EvalCheckpointSnapshotEntity e, String draftCaseId) {
        List<String> channelKeys =
                e.getBlobsBundle() == null
                        ? List.of()
                        : new ArrayList<>(e.getBlobsBundle().keySet());
        List<ArtifactPreviewItem> artifacts =
                e.getArtifactsBundle() == null
                        ? List.of()
                        : e.getArtifactsBundle().stream()
                                .map(EvalSnapshotPreviewSupport::toArtifactPreview)
                                .toList();
        List<String> subNamespaces =
                e.getSubgraphSnapshots() == null
                        ? List.of()
                        : e.getSubgraphSnapshots().stream()
                                .map(SubgraphSnapshotItem::checkpointNs)
                                .filter(s -> s != null && !s.isBlank())
                                .toList();
        return new CheckpointSnapshotResponse(
                e.getId(),
                e.getSourceThreadId(),
                e.getSourceRunId(),
                e.getSourceCheckpointId(),
                e.getSourceCheckpointNs(),
                e.getSourceGraphVersionId(),
                e.getEntryNodeId(),
                e.getSuperstep() == null ? 0 : e.getSuperstep(),
                Boolean.TRUE.equals(e.getRedactionApplied()),
                e.getRedactionSummary() == null
                        ? List.of()
                        : e.getRedactionSummary().stream()
                                .map(h ->
                                        Map.<String, Object>of(
                                                "type", h.type() == null ? "" : h.type(),
                                                "placeholder",
                                                        h.placeholder() == null
                                                                ? ""
                                                                : h.placeholder(),
                                                "count", h.count()))
                                .toList(),
                channelKeys,
                artifacts,
                subNamespaces,
                draftCaseId,
                e.getCreatedBy(),
                e.getCreatedAt());
    }
}
