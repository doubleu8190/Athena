package com.athena.conversation.context;

public record ContextEpisode(
        String episodeId,
        long startSeq,
        long endSeq,
        String summary,
        int tokenCount) {
}
