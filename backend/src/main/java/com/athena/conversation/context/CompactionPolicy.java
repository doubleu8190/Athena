package com.athena.conversation.context;

import com.athena.graph.artifact.GraphArtifactStore;

public record CompactionPolicy(
        int contextWindowTokens,
        double triggerRatio,
        double targetRatio,
        int microOffloadThresholdBytes,
        int minRecentEntries) {

    public CompactionPolicy {
        if (contextWindowTokens <= 0) {
            throw new IllegalArgumentException("contextWindowTokens must be > 0");
        }
        if (triggerRatio <= 0.0 || triggerRatio >= 1.0) {
            throw new IllegalArgumentException("triggerRatio must be in (0, 1)");
        }
        if (targetRatio <= 0.0 || targetRatio >= triggerRatio) {
            throw new IllegalArgumentException("targetRatio must be in (0, triggerRatio)");
        }
        if (microOffloadThresholdBytes < 128) {
            throw new IllegalArgumentException("microOffloadThresholdBytes must be >= 128");
        }
        if (minRecentEntries < 1) {
            throw new IllegalArgumentException("minRecentEntries must be >= 1");
        }
    }

    public int triggerTokens() {
        return Math.max(1, (int) Math.floor(contextWindowTokens * triggerRatio));
    }

    public int targetTokens() {
        return Math.max(1, (int) Math.floor(contextWindowTokens * targetRatio));
    }

    public static CompactionPolicy defaults() {
        return new CompactionPolicy(
                32768, 0.75, 0.50, GraphArtifactStore.DEFAULT_OFFLOAD_THRESHOLD_BYTES, 4);
    }
}
