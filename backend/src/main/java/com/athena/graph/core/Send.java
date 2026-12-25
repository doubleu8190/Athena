package com.athena.graph.core;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

public record Send(String targetNode, Map<String, Object> payload) {

    public Send {
        Objects.requireNonNull(targetNode, "targetNode");
        if (targetNode.isBlank()) {
            throw new IllegalArgumentException("targetNode must not be blank");
        }
        payload = payload == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(payload));
    }
}
