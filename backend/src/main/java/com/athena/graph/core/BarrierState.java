package com.athena.graph.core;

import java.util.Set;

public record BarrierState(Set<String> arrivedSources, boolean ready) {

    public BarrierState {
        arrivedSources = arrivedSources == null ? Set.of() : Set.copyOf(arrivedSources);
    }

    public static BarrierState empty() {
        return new BarrierState(Set.of(), false);
    }
}
