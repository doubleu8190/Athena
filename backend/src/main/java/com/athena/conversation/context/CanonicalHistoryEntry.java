package com.athena.conversation.context;

import com.athena.graph.artifact.ArtifactRef;
import com.fasterxml.jackson.annotation.JsonIgnore;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

public record CanonicalHistoryEntry(
        long seq,
        String role,
        String content,
        String toolCallId,
        String toolName,
        ArtifactRef artifactRef,
        Map<String, Object> metadata) {

    public CanonicalHistoryEntry {
        metadata = metadata == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }

    public CanonicalHistoryEntry withArtifactRef(ArtifactRef ref, String summaryContent) {
        return new CanonicalHistoryEntry(
                seq, role, summaryContent, toolCallId, toolName, ref, metadata);
    }

    @JsonIgnore
    public boolean isOffloaded() {
        return artifactRef != null;
    }
}
