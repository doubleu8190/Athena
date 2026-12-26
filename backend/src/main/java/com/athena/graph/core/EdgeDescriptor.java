package com.athena.graph.core;

public record EdgeDescriptor(
        String id,
        String from,
        String to,
        String kind,
        String conditionExpr,
        String label) {
}
