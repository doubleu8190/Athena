package com.athena.graph.core;

import java.util.Objects;

public record StaticEdge(String from, String to) implements EdgeDefinition {

    public StaticEdge {
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
    }
}
