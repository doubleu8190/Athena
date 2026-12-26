package com.athena.graph.core;

import com.athena.common.policy.CapabilityPolicy;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;

public record DynamicSubgraphNodeDefinition(
        String id,
        SubgraphResolver resolver,
        BiFunction<NodeStateView, Map<String, Object>, Map<String, Object>> outputMapper,
        Set<String> triggers,
        CapabilityPolicy policy)
        implements NodeDefinition {

    public DynamicSubgraphNodeDefinition {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(resolver, "resolver");
        outputMapper = outputMapper == null ? (parent, child) -> Map.of() : outputMapper;
        triggers = triggers == null ? Set.of() : Set.copyOf(triggers);
        policy = policy == null ? CapabilityPolicy.defaults() : policy;
    }
}
