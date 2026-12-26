package com.athena.graph.core;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

public record NodeDescriptor(
        String nodeId,
        String nodeType,
        String label,
        Map<String, Object> configSummary) {

    public NodeDescriptor {
        configSummary = configSummary == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(configSummary));
    }
}
