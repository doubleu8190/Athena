package com.athena.graph.declarative;

import com.athena.graph.core.GraphConstants;
import com.athena.graph.declarative.GraphSpecModels.ChannelSpec;
import com.athena.graph.declarative.GraphSpecModels.EdgeSpec;
import com.athena.graph.declarative.GraphSpecModels.GraphDiagnostic;
import com.athena.graph.declarative.GraphSpecModels.GraphSpec;
import com.athena.graph.declarative.GraphSpecModels.NodeSpec;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class DeclarativeTopologyValidator {

    private final CelExpressionEngine celEngine;

    DeclarativeTopologyValidator(CelExpressionEngine celEngine) {
        this.celEngine = celEngine;
    }

    void validateTopologyAndReachability(
            GraphSpec spec, Map<String, NodeSpec> nodeMap, List<GraphDiagnostic> diagnostics) {
        Map<String, Set<String>> adjacency = new HashMap<>();
        List<EdgeSpec> edges = spec.edges() == null ? List.of() : spec.edges();
        for (int i = 0; i < edges.size(); i++) {
            EdgeSpec edge = edges.get(i);
            String pointer = "/edges/" + i;
            if (!nodeMap.containsKey(edge.from())) {
                diagnostics.add(GraphDiagnostic.error(
                        "EDGE_FROM_NOT_FOUND", "边起点节点不存在: " + edge.from(),
                        edge.from(), edge.id(), pointer, "from"));
                continue;
            }
            if (!GraphConstants.END.equals(edge.to()) && !nodeMap.containsKey(edge.to())) {
                diagnostics.add(GraphDiagnostic.error(
                        "EDGE_TO_NOT_FOUND", "边终点节点不存在: " + edge.to(),
                        edge.to(), edge.id(), pointer, "to"));
                continue;
            }
            adjacency.computeIfAbsent(edge.from(), k -> new LinkedHashSet<>()).add(edge.to());
            validateEdgeCondition(edge, pointer, diagnostics);
        }

        for (NodeSpec node : nodeMap.values()) {
            Map<String, Object> cfg = node.config() == null ? Map.of() : node.config();
            collectImplicitTargets(node, cfg, nodeMap, adjacency, diagnostics);
        }

        Set<String> reachable = bfsReachable(spec.entryNode(), nodeMap, adjacency);
        for (NodeSpec node : nodeMap.values()) {
            if (!reachable.contains(node.id())) {
                diagnostics.add(GraphDiagnostic.error(
                        "NODE_UNREACHABLE",
                        "节点不可达: " + node.id(),
                        node.id(),
                        null,
                        "/nodes",
                        node.id()));
            }
        }
    }

    void validateChannelParallelWrites(
            GraphSpec spec, Map<String, NodeSpec> nodeMap, List<GraphDiagnostic> diagnostics) {
        Map<String, ChannelSpec> channels = spec.channels() == null ? Map.of() : spec.channels();
        Map<String, List<String>> writersByParent = new HashMap<>();
        List<EdgeSpec> edges = spec.edges() == null ? List.of() : spec.edges();
        for (EdgeSpec edge : edges) {
            if (GraphConstants.END.equals(edge.to()) || !nodeMap.containsKey(edge.to())) {
                continue;
            }
            writersByParent.computeIfAbsent(edge.from(), k -> new ArrayList<>()).add(edge.to());
        }
        writersByParent.forEach((parent, targets) -> {
            if (targets.size() < 2) {
                return;
            }
            Map<String, List<String>> channelWriters = new HashMap<>();
            for (String target : targets) {
                NodeSpec node = nodeMap.get(target);
                String out = node.config() == null
                        ? ""
                        : DeclarativeGraphValidator.stringVal(node.config().get("output_channel"));
                if (!out.isEmpty()) {
                    channelWriters.computeIfAbsent(out, k -> new ArrayList<>()).add(target);
                }
            }
            channelWriters.forEach((ch, writers) -> {
                ChannelSpec chSpec = channels.get(ch);
                String type = chSpec == null || chSpec.type() == null
                        ? "last_value"
                        : chSpec.type().toLowerCase();
                if (writers.size() > 1 && "last_value".equals(type)) {
                    diagnostics.add(GraphDiagnostic.error(
                            "PARALLEL_LAST_VALUE_CONFLICT",
                            "并行节点 " + writers + " 同时写入 last_value Channel '" + ch + "'（来自 " + parent + "）",
                            writers.getFirst(),
                            null,
                            "/channels/" + ch,
                            ch));
                }
            });
        });
    }

    private void validateEdgeCondition(
            EdgeSpec edge, String pointer, List<GraphDiagnostic> diagnostics) {
        if (edge.condition() == null || edge.condition().isBlank()) {
            return;
        }
        var condRes = celEngine.validateBoolean(edge.condition());
        if (!condRes.valid()) {
            diagnostics.add(GraphDiagnostic.error(
                    "CEL_BOOL_INVALID",
                    "条件边表达式无效: " + condRes.errorMessage(),
                    edge.from(),
                    edge.id(),
                    pointer + "/condition",
                    "condition"));
        }
    }

    private void collectImplicitTargets(
            NodeSpec node,
            Map<String, Object> cfg,
            Map<String, NodeSpec> nodeMap,
            Map<String, Set<String>> adjacency,
            List<GraphDiagnostic> diagnostics) {
        if ("branch_router_node".equals(node.type())) {
            Object defaultTarget = cfg.get("default_target");
            if (defaultTarget instanceof String dt && !dt.isBlank()) {
                addTargetOrDiagnose(node.id(), dt, nodeMap, adjacency, diagnostics, "default_target");
            }
            if (cfg.get("cases") instanceof List<?> cases) {
                for (Object item : cases) {
                    if (item instanceof Map<?, ?> map && map.get("target") instanceof String t && !t.isBlank()) {
                        addTargetOrDiagnose(node.id(), t, nodeMap, adjacency, diagnostics, "cases.target");
                    }
                }
            }
        }
        if ("human_task_node".equals(node.type())
                && cfg.get("on_reject_target") instanceof String rt
                && !rt.isBlank()) {
            addTargetOrDiagnose(node.id(), rt, nodeMap, adjacency, diagnostics, "on_reject_target");
        }
    }

    private void addTargetOrDiagnose(
            String fromNode,
            String target,
            Map<String, NodeSpec> nodeMap,
            Map<String, Set<String>> adjacency,
            List<GraphDiagnostic> diagnostics,
            String field) {
        if (!GraphConstants.END.equals(target) && !nodeMap.containsKey(target)) {
            diagnostics.add(GraphDiagnostic.error(
                    "ROUTER_TARGET_NOT_FOUND",
                    "路由目标节点不存在: " + target,
                    fromNode,
                    null,
                    "/nodes/" + fromNode + "/config/" + field,
                    field));
            return;
        }
        adjacency.computeIfAbsent(fromNode, k -> new LinkedHashSet<>()).add(target);
    }

    private Set<String> bfsReachable(
            String entryNode, Map<String, NodeSpec> nodeMap, Map<String, Set<String>> adjacency) {
        Set<String> visited = new HashSet<>();
        Deque<String> queue = new ArrayDeque<>();
        if (nodeMap.containsKey(entryNode)) {
            visited.add(entryNode);
            queue.add(entryNode);
        }
        for (NodeSpec node : nodeMap.values()) {
            if (node.triggers() != null && !node.triggers().isEmpty() && visited.add(node.id())) {
                queue.add(node.id());
            }
        }
        while (!queue.isEmpty()) {
            String cur = queue.poll();
            for (String next : adjacency.getOrDefault(cur, Set.of())) {
                if (!GraphConstants.END.equals(next) && visited.add(next)) {
                    queue.add(next);
                }
            }
        }
        return visited;
    }
}
