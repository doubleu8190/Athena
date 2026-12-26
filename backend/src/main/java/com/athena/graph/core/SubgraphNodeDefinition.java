package com.athena.graph.core;

import com.athena.common.policy.CapabilityPolicy;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;

public record SubgraphNodeDefinition(
        String id,
        CompiledGraph compiledSubgraph,
        Function<NodeStateView, Map<String, Object>> inputMapper,
        BiFunction<NodeStateView, Map<String, Object>, Map<String, Object>> outputMapper,
        Set<String> triggers,
        CapabilityPolicy policy)
        implements NodeDefinition {

    public SubgraphNodeDefinition {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(compiledSubgraph, "compiledSubgraph");
        inputMapper = inputMapper == null ? NodeStateView::snapshot : inputMapper;
        outputMapper = outputMapper == null ? (parentState, childState) -> childState : outputMapper;
        triggers = triggers == null ? Set.of() : Set.copyOf(triggers);
        policy = policy == null ? CapabilityPolicy.defaults() : policy;
    }
}
