package com.athena.graph.core;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

public record StateUpdate(Map<String, Object> writes) implements NodeOutcome {

    public StateUpdate {
        writes = writes == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(writes));
    }

    public static StateUpdate of(Map<String, Object> writes) {
        return new StateUpdate(writes);
    }

    public static StateUpdate empty() {
        return new StateUpdate(Map.of());
    }
}
