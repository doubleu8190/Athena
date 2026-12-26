package com.athena.eval.entity;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = true)
public record SubgraphSnapshotItem(
        @JsonProperty("checkpoint_ns") String checkpointNs,
        @JsonProperty("checkpoint_id") String checkpointId,
        @JsonProperty("graph_version_id") String graphVersionId,
        @JsonProperty("superstep") Integer superstep,
        @JsonProperty("status") String status,
        @JsonProperty("blobs") Map<String, Object> blobs) {
}
