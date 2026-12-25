package com.athena.graph.core;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public record CompiledGraph(
        String graphVersionId,
        String entryNode,
        Map<String, NodeDefinition> nodes,
        Map<String, Channel<?, ?>> channels,
        List<EdgeDefinition> edges,
        CapabilityPolicy defaultPolicy,
        int recursionLimit,
        String irSha256) {

    public CompiledGraph {
        Objects.requireNonNull(graphVersionId, "graphVersionId");
        Objects.requireNonNull(entryNode, "entryNode");
        Objects.requireNonNull(irSha256, "irSha256");
        nodes = Collections.unmodifiableMap(new LinkedHashMap<>(nodes));
        channels = Collections.unmodifiableMap(new LinkedHashMap<>(channels));
        edges = List.copyOf(edges);
        defaultPolicy = defaultPolicy == null ? CapabilityPolicy.defaults() : defaultPolicy;
        if (recursionLimit < 1) {
            throw new IllegalArgumentException("recursionLimit must be >= 1");
        }
    }

    public List<EdgeDefinition> outgoingEdges(String fromNode) {
        return edges.stream().filter(edge -> edge.from().equals(fromNode)).toList();
    }
}
