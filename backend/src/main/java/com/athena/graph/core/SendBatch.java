package com.athena.graph.core;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public record SendBatch(List<Send> sends, Map<String, Object> update) implements NodeOutcome {

    public SendBatch {
        sends = sends == null ? List.of() : List.copyOf(sends);
        update = update == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(update));
    }
}
