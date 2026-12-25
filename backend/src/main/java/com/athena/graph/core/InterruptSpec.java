package com.athena.graph.core;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

public record InterruptSpec(
        String interruptId,
        InterruptType type,
        Map<String, Object> payload,
        Map<String, Object> editableSchema,
        Map<String, Object> routingPolicy) {

    public InterruptSpec {
        Objects.requireNonNull(interruptId, "interruptId");
        Objects.requireNonNull(type, "type");
        if (interruptId.isBlank()) {
            throw new IllegalArgumentException("interruptId must not be blank");
        }
        payload = copyMap(payload);
        editableSchema = copyMap(editableSchema);
        routingPolicy = copyMap(routingPolicy);
    }

    private static Map<String, Object> copyMap(Map<String, Object> source) {
        return source == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }
}
