package com.athena.graph.checkpoint.model;

import com.athena.graph.core.Send;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public record NextFrontier(
        List<Send> sends,
        List<String> gotos,
        Map<String, Object> ephemeralValues,
        Map<String, Map<String, Object>> pendingInputPayloads) {

    public NextFrontier {
        sends = sends == null ? List.of() : List.copyOf(sends);
        gotos = gotos == null ? List.of() : List.copyOf(gotos);
        ephemeralValues = ephemeralValues == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(ephemeralValues));
        pendingInputPayloads = pendingInputPayloads == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(pendingInputPayloads));
    }

    public static NextFrontier empty() {
        return new NextFrontier(List.of(), List.of(), Map.of(), Map.of());
    }
}
