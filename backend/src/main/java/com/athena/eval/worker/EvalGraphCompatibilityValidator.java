package com.athena.eval.worker;

import com.athena.eval.entity.EvalCheckpointSnapshotEntity;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.declarative.GraphVersionResolver;
import com.athena.web.DomainException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
public class EvalGraphCompatibilityValidator {

    private final GraphVersionResolver graphVersionResolver;

    @Autowired
    public EvalGraphCompatibilityValidator(GraphVersionResolver graphVersionResolver) {
        this.graphVersionResolver = graphVersionResolver;
    }

    public record CompatibilityReport(boolean compatible, List<String> issues) {
        public static CompatibilityReport ok() {
            return new CompatibilityReport(true, List.of());
        }
    }

    public CompatibilityReport checkCompatibility(
            EvalCheckpointSnapshotEntity snapshot,
            String targetGraphVersionId,
            String targetNodeOverride) {
        if (snapshot == null || targetGraphVersionId == null || targetGraphVersionId.isBlank()) {
            return CompatibilityReport.ok();
        }
        String targetId = targetGraphVersionId.trim();
        if (targetId.equals(snapshot.getSourceGraphVersionId())) {
            return CompatibilityReport.ok();
        }
        Optional<CompiledGraph> targetOpt = graphVersionResolver.resolve(targetId);
        if (targetOpt.isEmpty()) {
            return new CompatibilityReport(false, List.of("target_graph_version_not_found:" + targetId));
        }
        CompiledGraph targetGraph = targetOpt.get();
        List<String> issues = new ArrayList<>();

        Set<String> targetChannels = targetGraph.channels().keySet();
        Map<String, Object> blobs = snapshot.getBlobsBundle();
        if (blobs != null) {
            for (String channel : blobs.keySet()) {
                if (!targetChannels.contains(channel)) {
                    issues.add("missing_channel_in_target:" + channel);
                }
            }
        }

        if (targetNodeOverride != null && !targetNodeOverride.isBlank()) {
            if (!targetGraph.nodes().containsKey(targetNodeOverride.trim())) {
                issues.add("target_node_override_not_found:" + targetNodeOverride.trim());
            }
        } else if (snapshot.getEntryNodeId() != null && !snapshot.getEntryNodeId().isBlank()) {
            if (!targetGraph.nodes().containsKey(snapshot.getEntryNodeId())) {
                issues.add("snapshot_entry_node_not_found_in_target:" + snapshot.getEntryNodeId());
            }
        }
        return new CompatibilityReport(issues.isEmpty(), List.copyOf(issues));
    }

    public void validateOrThrow(
            EvalCheckpointSnapshotEntity snapshot,
            String targetGraphVersionId,
            String targetNodeOverride) {
        CompatibilityReport report = checkCompatibility(snapshot, targetGraphVersionId, targetNodeOverride);
        if (!report.compatible()) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "eval_cross_version_incompatible",
                    "graph_version_id",
                    String.join(", ", report.issues()));
        }
    }
}
