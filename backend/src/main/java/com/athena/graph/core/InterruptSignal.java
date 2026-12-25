package com.athena.graph.core;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public record InterruptSignal(List<InterruptSpec> specs, Map<String, Object> partialWrites)
        implements NodeOutcome {

    public InterruptSignal {
        if (specs == null || specs.isEmpty()) {
            throw new IllegalArgumentException("InterruptSignal requires at least one spec");
        }
        specs = List.copyOf(specs);
        partialWrites = partialWrites == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(partialWrites));
    }

    public static InterruptSignal of(InterruptSpec spec, Map<String, Object> partialWrites) {
        return new InterruptSignal(List.of(spec), partialWrites);
    }
}
