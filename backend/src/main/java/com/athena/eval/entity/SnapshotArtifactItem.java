package com.athena.eval.entity;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

@JsonIgnoreProperties(ignoreUnknown = true)
public record SnapshotArtifactItem(
        @JsonProperty("id") @JsonAlias("artifact_id") String id,
        @JsonProperty("mime_type") String mimeType,
        @JsonProperty("byte_size") long byteSize,
        @JsonProperty("sha256") String sha256,
        @JsonProperty("text") String text) {
}
