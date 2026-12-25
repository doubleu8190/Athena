package com.athena.graph.dsl;

import com.athena.graph.core.ActionNodeDefinition;
import com.athena.graph.core.CapabilityPolicy;
import com.athena.graph.core.Channel;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.ConditionalEdge;
import com.athena.graph.core.DynamicSubgraphNodeDefinition;
import com.athena.graph.core.EdgeDefinition;
import com.athena.graph.core.EdgeRouter;
import com.athena.graph.core.NodeAction;
import com.athena.graph.core.NodeDefinition;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.core.StaticEdge;
import com.athena.graph.core.SubgraphNodeDefinition;
import com.athena.graph.core.SubgraphResolver;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;

public final class StateGraphBuilder {

    private final Map<String, Channel<?, ?>> channels = new LinkedHashMap<>();
    private final Map<String, NodeDefinition> nodes = new LinkedHashMap<>();
    private final List<EdgeDefinition> edges = new ArrayList<>();
    private String entryNode;
    private CapabilityPolicy defaultPolicy = CapabilityPolicy.defaults();
    private int recursionLimit = 25;

    public StateGraphBuilder channel(Channel<?, ?> channel) {
        Objects.requireNonNull(channel, "channel");
        channels.put(channel.name(), channel);
        return this;
    }

    public StateGraphBuilder addNode(String id, NodeAction action) {
        return addNode(id, action, Set.of(), defaultPolicy);
    }

    public StateGraphBuilder addNode(String id, NodeAction action, Set<String> triggers) {
        return addNode(id, action, triggers, defaultPolicy);
    }

    public StateGraphBuilder addNode(
            String id, NodeAction action, Set<String> triggers, CapabilityPolicy policy) {
        nodes.put(id, new ActionNodeDefinition(id, action, triggers, policy));
        return this;
    }

    public StateGraphBuilder addSubgraphNode(
            String id,
            CompiledGraph compiledSubgraph,
            Function<NodeStateView, Map<String, Object>> inputMapper,
            BiFunction<NodeStateView, Map<String, Object>, Map<String, Object>> outputMapper) {
        return addSubgraphNode(
                id, compiledSubgraph, inputMapper, outputMapper, Set.of(), defaultPolicy);
    }

    public StateGraphBuilder addSubgraphNode(
            String id,
            CompiledGraph compiledSubgraph,
            Function<NodeStateView, Map<String, Object>> inputMapper,
            BiFunction<NodeStateView, Map<String, Object>, Map<String, Object>> outputMapper,
            Set<String> triggers,
            CapabilityPolicy policy) {
        nodes.put(
                id,
                new SubgraphNodeDefinition(
                        id, compiledSubgraph, inputMapper, outputMapper, triggers, policy));
        return this;
    }

    public StateGraphBuilder addDynamicSubgraphNode(
            String id,
            SubgraphResolver resolver,
            BiFunction<NodeStateView, Map<String, Object>, Map<String, Object>> outputMapper) {
        return addDynamicSubgraphNode(id, resolver, outputMapper, Set.of(), defaultPolicy);
    }

    public StateGraphBuilder addDynamicSubgraphNode(
            String id,
            SubgraphResolver resolver,
            BiFunction<NodeStateView, Map<String, Object>, Map<String, Object>> outputMapper,
            Set<String> triggers,
            CapabilityPolicy policy) {
        nodes.put(
                id,
                new DynamicSubgraphNodeDefinition(id, resolver, outputMapper, triggers, policy));
        return this;
    }

    public StateGraphBuilder addEdge(String from, String to) {
        edges.add(new StaticEdge(from, to));
        return this;
    }

    public StateGraphBuilder addConditionalEdge(
            String from, EdgeRouter router, Set<String> declaredTargets) {
        edges.add(new ConditionalEdge(from, router, declaredTargets));
        return this;
    }

    public StateGraphBuilder entryPoint(String nodeId) {
        this.entryNode = nodeId;
        return this;
    }

    public StateGraphBuilder recursionLimit(int limit) {
        this.recursionLimit = limit;
        return this;
    }

    public StateGraphBuilder defaultPolicy(CapabilityPolicy policy) {
        this.defaultPolicy = Objects.requireNonNull(policy, "policy");
        return this;
    }

    public CompiledGraph compile(String graphVersionId) {
        return StateGraphCompiler.compile(
                graphVersionId, entryNode, nodes, channels, edges, defaultPolicy, recursionLimit);
    }
}
