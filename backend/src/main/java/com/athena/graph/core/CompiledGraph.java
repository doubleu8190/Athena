package com.athena.graph.core;

import com.athena.common.policy.CapabilityPolicy;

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
        String irSha256,
        Map<String, NodeDescriptor> nodeDescriptors,
        List<EdgeDescriptor> edgeDescriptors) {

    public CompiledGraph {
        Objects.requireNonNull(graphVersionId, "graphVersionId");
        Objects.requireNonNull(entryNode, "entryNode");
        Objects.requireNonNull(irSha256, "irSha256");
        nodes = Collections.unmodifiableMap(new LinkedHashMap<>(nodes));
        channels = Collections.unmodifiableMap(new LinkedHashMap<>(channels));
        edges = List.copyOf(edges);
        defaultPolicy = defaultPolicy == null ? CapabilityPolicy.defaults() : defaultPolicy;
        nodeDescriptors = nodeDescriptors == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(nodeDescriptors));
        edgeDescriptors = edgeDescriptors == null ? List.of() : List.copyOf(edgeDescriptors);
        if (recursionLimit < 1) {
            throw new IllegalArgumentException("recursionLimit must be >= 1");
        }
    }

    public CompiledGraph(
            String graphVersionId,
            String entryNode,
            Map<String, NodeDefinition> nodes,
            Map<String, Channel<?, ?>> channels,
            List<EdgeDefinition> edges,
            CapabilityPolicy defaultPolicy,
            int recursionLimit,
            String irSha256) {
        this(
                graphVersionId,
                entryNode,
                nodes,
                channels,
                edges,
                defaultPolicy,
                recursionLimit,
                irSha256,
                Map.of(),
                List.of());
    }

    public List<EdgeDefinition> outgoingEdges(String fromNode) {
        return edges.stream().filter(edge -> edge.from().equals(fromNode)).toList();
    }
}
