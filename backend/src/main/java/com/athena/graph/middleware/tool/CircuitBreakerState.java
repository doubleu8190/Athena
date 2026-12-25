package com.athena.graph.middleware.tool;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

public record CircuitBreakerState(
        Map<String, Integer> sameArgsFailures,
        Map<String, Integer> sameToolFailures) {

    public CircuitBreakerState {
        sameArgsFailures = sameArgsFailures == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(sameArgsFailures));
        sameToolFailures = sameToolFailures == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(sameToolFailures));
    }

    public static CircuitBreakerState empty() {
        return new CircuitBreakerState(Map.of(), Map.of());
    }

    public int sameArgsCount(String key) {
        if (key == null) {
            return 0;
        }
        Integer count = sameArgsFailures.get(key);
        return count == null ? 0 : Math.max(0, count);
    }

    public int sameToolCount(String key) {
        if (key == null) {
            return 0;
        }
        Integer count = sameToolFailures.get(key);
        return count == null ? 0 : Math.max(0, count);
    }
}
