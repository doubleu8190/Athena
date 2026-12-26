package com.athena.graph.dsl;

import com.athena.common.Hashes;
import com.athena.config.JacksonConfig;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.graph.core.Channel;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.ConditionalEdge;
import com.athena.graph.core.DynamicSubgraphNodeDefinition;
import com.athena.graph.core.EdgeDefinition;
import com.athena.graph.core.GraphCompilationException;
import com.athena.graph.core.GraphConstants;
import com.athena.graph.core.NodeDefinition;
import com.athena.graph.core.StaticEdge;
import com.athena.graph.core.SubgraphNodeDefinition;
import com.fasterxml.jackson.core.JsonProcessingException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

public final class StateGraphCompiler {

    private StateGraphCompiler() {
    }

    public static CompiledGraph compile(
            String graphVersionId,
            String entryNode,
            Map<String, NodeDefinition> nodes,
            Map<String, Channel<?, ?>> channels,
            List<EdgeDefinition> edges,
            CapabilityPolicy defaultPolicy,
            int recursionLimit) {
        if (graphVersionId == null || graphVersionId.isBlank()) {
            throw new GraphCompilationException("graphVersionId must not be blank");
        }
        if (recursionLimit < 1) {
            throw new GraphCompilationException("recursionLimit must be >= 1");
        }
        validateNodeIds(nodes);
        validateEntryNode(entryNode, nodes);
        validateEdges(edges, nodes);
        validateTriggers(nodes, channels);
        validateReachability(entryNode, nodes, edges);
        validateSubgraphAcyclicity(graphVersionId, nodes, new HashSet<>());

        String irSha256 = computeIrSha256(entryNode, nodes, channels, edges, recursionLimit);
        return new CompiledGraph(
                graphVersionId,
                entryNode,
                nodes,
                channels,
                edges,
                defaultPolicy,
                recursionLimit,
                irSha256);
    }

    private static void validateNodeIds(Map<String, NodeDefinition> nodes) {
        if (nodes == null || nodes.isEmpty()) {
            throw new GraphCompilationException("Graph must declare at least one node");
        }
        for (String nodeId : nodes.keySet()) {
            if (nodeId == null || nodeId.isBlank()) {
                throw new GraphCompilationException("Node id must not be blank");
            }
            if (nodeId.contains("|") || nodeId.contains(":")) {
                throw new GraphCompilationException(
                        "Node id '" + nodeId + "' must not contain '|' or ':'");
            }
            if (GraphConstants.END.equals(nodeId) || GraphConstants.START.equals(nodeId)) {
                throw new GraphCompilationException(
                        "Node id '" + nodeId + "' is reserved");
            }
        }
    }

    private static void validateEntryNode(String entryNode, Map<String, NodeDefinition> nodes) {
        if (entryNode == null || entryNode.isBlank()) {
            throw new GraphCompilationException("entryNode must be specified");
        }
        if (GraphConstants.END.equals(entryNode)) {
            throw new GraphCompilationException("entryNode must not be " + GraphConstants.END);
        }
        if (!nodes.containsKey(entryNode)) {
            throw new GraphCompilationException(
                    "entryNode '" + entryNode + "' is not registered in graph nodes");
        }
    }

    private static void validateEdges(List<EdgeDefinition> edges, Map<String, NodeDefinition> nodes) {
        if (edges == null) {
            return;
        }
        for (EdgeDefinition edge : edges) {
            if (!nodes.containsKey(edge.from())) {
                throw new GraphCompilationException(
                        "Edge source node '" + edge.from() + "' does not exist");
            }
            if (edge instanceof StaticEdge staticEdge) {
                validateTarget(staticEdge.to(), nodes);
                continue;
            }
            if (edge instanceof ConditionalEdge conditionalEdge) {
                for (String target : conditionalEdge.declaredTargets()) {
                    validateTarget(target, nodes);
                }
            }
        }
    }

    private static void validateTarget(String target, Map<String, NodeDefinition> nodes) {
        if (GraphConstants.END.equals(target)) {
            return;
        }
        if (!nodes.containsKey(target)) {
            throw new GraphCompilationException(
                    "Edge target node '" + target + "' does not exist");
        }
    }

    private static void validateTriggers(
            Map<String, NodeDefinition> nodes, Map<String, Channel<?, ?>> channels) {
        for (NodeDefinition node : nodes.values()) {
            for (String trigger : node.triggers()) {
                if (!channels.containsKey(trigger)) {
                    throw new GraphCompilationException(
                            "Node '"
                                    + node.id()
                                    + "' references unknown trigger channel '"
                                    + trigger
                                    + "'");
                }
            }
        }
    }

    private static void validateReachability(
            String entryNode, Map<String, NodeDefinition> nodes, List<EdgeDefinition> edges) {
        Map<String, Set<String>> adjacency = buildAdjacency(edges);
        Set<String> reachable = new HashSet<>();
        Deque<String> queue = new ArrayDeque<>();
        reachable.add(entryNode);
        queue.add(entryNode);

        // 带 Channel 触发器的节点允许由 Reducer/Barrier 唤醒，不依赖显式出边。
        for (NodeDefinition node : nodes.values()) {
            if (!node.triggers().isEmpty() && reachable.add(node.id())) {
                queue.add(node.id());
            }
        }

        while (!queue.isEmpty()) {
            String current = queue.poll();
            for (String next : adjacency.getOrDefault(current, Set.of())) {
                if (!GraphConstants.END.equals(next) && reachable.add(next)) {
                    queue.add(next);
                }
            }
        }

        List<String> unreachable = new ArrayList<>();
        for (String nodeId : nodes.keySet()) {
            if (!reachable.contains(nodeId)) {
                unreachable.add(nodeId);
            }
        }
        if (!unreachable.isEmpty()) {
            throw new GraphCompilationException(
                    "Unreachable nodes detected: " + String.join(", ", unreachable));
        }
    }

    private static Map<String, Set<String>> buildAdjacency(List<EdgeDefinition> edges) {
        Map<String, Set<String>> adjacency = new HashMap<>();
        if (edges == null) {
            return adjacency;
        }
        for (EdgeDefinition edge : edges) {
            Set<String> targets = adjacency.computeIfAbsent(edge.from(), ignored -> new HashSet<>());
            if (edge instanceof StaticEdge staticEdge) {
                targets.add(staticEdge.to());
            } else if (edge instanceof ConditionalEdge conditionalEdge) {
                targets.addAll(conditionalEdge.declaredTargets());
            }
        }
        return adjacency;
    }

    private static void validateSubgraphAcyclicity(
            String currentVersionId, Map<String, NodeDefinition> nodes, Set<String> stack) {
        if (!stack.add(currentVersionId)) {
            throw new GraphCompilationException(
                    "Cyclic subgraph reference detected involving '" + currentVersionId + "'");
        }
        try {
            for (NodeDefinition node : nodes.values()) {
                if (node instanceof SubgraphNodeDefinition subgraphNode) {
                    CompiledGraph child = subgraphNode.compiledSubgraph();
                    validateSubgraphAcyclicity(child.graphVersionId(), child.nodes(), stack);
                }
            }
        } finally {
            stack.remove(currentVersionId);
        }
    }

    private static String computeIrSha256(
            String entryNode,
            Map<String, NodeDefinition> nodes,
            Map<String, Channel<?, ?>> channels,
            List<EdgeDefinition> edges,
            int recursionLimit) {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("entry_node", entryNode);
        canonical.put("recursion_limit", recursionLimit);

        Map<String, Object> canonicalChannels = new TreeMap<>();
        for (Channel<?, ?> channel : channels.values()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("type", channel.getClass().getSimpleName());
            item.put("schema_version", channel.schemaVersion());
            item.put("codec_id", channel.codecId());
            item.put("ephemeral", channel.isEphemeral());
            canonicalChannels.put(channel.name(), item);
        }
        canonical.put("channels", canonicalChannels);

        Map<String, Object> canonicalNodes = new TreeMap<>();
        for (NodeDefinition node : nodes.values()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("kind", node.getClass().getSimpleName());
            item.put("triggers", new TreeSet<>(node.triggers()));
            if (node instanceof SubgraphNodeDefinition subgraphNode) {
                item.put("subgraph_ir_sha256", subgraphNode.compiledSubgraph().irSha256());
            } else if (node instanceof DynamicSubgraphNodeDefinition) {
                item.put("dynamic_subgraph", true);
            }
            canonicalNodes.put(node.id(), item);
        }
        canonical.put("nodes", canonicalNodes);

        List<Map<String, Object>> canonicalEdges = new ArrayList<>();
        List<EdgeDefinition> sortedEdges = new ArrayList<>(edges == null ? List.of() : edges);
        sortedEdges.sort(
                Comparator.comparing(EdgeDefinition::from)
                        .thenComparing(edge -> edge.getClass().getSimpleName())
                        .thenComparing(StateGraphCompiler::edgeTargetKey));
        for (EdgeDefinition edge : sortedEdges) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("from", edge.from());
            if (edge instanceof StaticEdge staticEdge) {
                item.put("kind", "static");
                item.put("to", staticEdge.to());
            } else if (edge instanceof ConditionalEdge conditionalEdge) {
                item.put("kind", "conditional");
                item.put("targets", new TreeSet<>(conditionalEdge.declaredTargets()));
            }
            canonicalEdges.add(item);
        }
        canonical.put("edges", canonicalEdges);

        try {
            String json = JacksonConfig.sharedJsonMapper().writeValueAsString(canonical);
            return Hashes.sha256Hex(json);
        } catch (JsonProcessingException e) {
            throw new GraphCompilationException("Failed to serialize canonical graph IR", e);
        }
    }

    private static String edgeTargetKey(EdgeDefinition edge) {
        if (edge instanceof StaticEdge staticEdge) {
            return staticEdge.to();
        }
        if (edge instanceof ConditionalEdge conditionalEdge) {
            return String.join(",", new TreeSet<>(conditionalEdge.declaredTargets()));
        }
        return "";
    }
}
