package com.athena.graph.context;

public record ContextEpisode(
        String episodeId,
        long startSeq,
        long endSeq,
        String summary,
        int tokenCount) {
}
