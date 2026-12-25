package com.athena.graph.artifact;

public record ArtifactRef(
        String artifactId,
        String summary,
        long byteSize,
        String contentSha256,
        String mimeType) {
}
