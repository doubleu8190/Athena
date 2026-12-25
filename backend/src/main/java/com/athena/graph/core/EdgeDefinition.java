package com.athena.graph.core;

public sealed interface EdgeDefinition permits StaticEdge, ConditionalEdge {
    String from();
}
