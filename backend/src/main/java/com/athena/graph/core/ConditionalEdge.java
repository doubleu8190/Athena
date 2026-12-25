package com.athena.graph.core;

import java.util.Objects;
import java.util.Set;

public record ConditionalEdge(String from, EdgeRouter router, Set<String> declaredTargets)
        implements EdgeDefinition {

    public ConditionalEdge {
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(router, "router");
        declaredTargets = declaredTargets == null ? Set.of() : Set.copyOf(declaredTargets);
    }
}
