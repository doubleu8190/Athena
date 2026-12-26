package com.athena.graph.core;

import com.athena.common.policy.CapabilityPolicy;

import java.util.Map;

public record ResolvedSubgraph(
        CompiledGraph graph,
        Map<String, Object> input,
        CapabilityPolicy policy) {

    public ResolvedSubgraph {
        input = input == null ? Map.of() : Map.copyOf(input);
        policy = policy == null ? CapabilityPolicy.defaults() : policy;
    }

    public static ResolvedSubgraph notFound() {
        return new ResolvedSubgraph(null, Map.of(), CapabilityPolicy.defaults());
    }
}
