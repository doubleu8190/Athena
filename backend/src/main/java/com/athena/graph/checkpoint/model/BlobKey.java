package com.athena.graph.checkpoint.model;

import java.util.Objects;

public record BlobKey(String channelName, long version) {

    public BlobKey {
        Objects.requireNonNull(channelName, "channelName");
    }
}
