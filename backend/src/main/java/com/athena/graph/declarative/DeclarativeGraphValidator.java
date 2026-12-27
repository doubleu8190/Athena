package com.athena.graph.declarative;

import com.athena.graph.core.GraphConstants;
import com.athena.graph.declarative.GraphReferenceLookup.SubgraphRefInfo;
import com.athena.graph.declarative.GraphSpecModels.BudgetsSpec;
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
import java.util.Optional;
import java.util.Set;

final class DeclarativeGraphValidator {

    private final CelExpressionEngine celEngine;

    DeclarativeGraphValidator(CelExpressionEngine celEngine) {
        this.celEngine = celEngine;
    }

    void validateAll(
            GraphSpec spec,
            Map<String, NodeSpec> nodeMap,
            GraphReferenceLookup lookup,
            boolean strictPublishMode,
            List<GraphDiagnostic> diagnostics) {
        validateTopologyAndReachability(spec, nodeMap, diagnostics);
        validateNodeConfigsAndExpressions(spec, nodeMap, lookup, strictPublishMode, diagnostics);
        validateChannelParallelWrites(spec, nodeMap, diagnostics);
        validatePolicies(spec, lookup, diagnostics);
    }

    private void validateTopologyAndReachability(
            GraphSpec spec, Map<String, NodeSpec> nodeMap, List<GraphDiagnostic> diagnostics) {
        Map<String, Set<String>> adjacency = new HashMap<>();
        List<EdgeSpec> edges = spec.edges() == null ? List.of() : spec.edges();
        for (int i = 0; i < edges.size(); i++) {
            EdgeSpec edge = edges.get(i);
            String pointer = "/edges/" + i;
            if (!nodeMap.containsKey(edge.from())) {
                diagnostics.add(GraphDiagnostic.error(
                        "EDGE_FROM_NOT_FOUND", "边起点节点不存在: " + edge.from(), edge.from(), edge.id(), pointer, "from"));
                continue;
            }
            if (!GraphConstants.END.equals(edge.to()) && !nodeMap.containsKey(edge.to())) {
                diagnostics.add(GraphDiagnostic.error(
                        "EDGE_TO_NOT_FOUND", "边终点节点不存在: " + edge.to(), edge.to(), edge.id(), pointer, "to"));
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

    private void validateNodeConfigsAndExpressions(
            GraphSpec spec,
            Map<String, NodeSpec> nodeMap,
            GraphReferenceLookup lookup,
            boolean strictPublishMode,
            List<GraphDiagnostic> diagnostics) {
        Set<String> channels = spec.channels() == null ? Set.of() : spec.channels().keySet();
        for (int i = 0; i < spec.nodes().size(); i++) {
            NodeSpec node = spec.nodes().get(i);
            String basePtr = "/nodes/" + i + "/config";
            Map<String, Object> cfg = node.config() == null ? Map.of() : node.config();
            validateChannelRef(node.id(), cfg, "output_channel", channels, basePtr, diagnostics);
            validateChannelRef(node.id(), cfg, "input_channel", channels, basePtr, diagnostics);
            validateNodeTypeSpecific(spec, node, cfg, basePtr, lookup, strictPublishMode, diagnostics);
        }
    }

    private void validateNodeTypeSpecific(
            GraphSpec spec,
            NodeSpec node,
            Map<String, Object> cfg,
            String basePtr,
            GraphReferenceLookup lookup,
            boolean strictPublishMode,
            List<GraphDiagnostic> diagnostics) {
        switch (node.type()) {
            case "branch_router_node" -> validateBranchRouter(node, cfg, basePtr, diagnostics);
            case "subgraph_node" -> validateSubgraphNode(spec, node, cfg, basePtr, lookup, strictPublishMode, diagnostics);
            case "human_task_node" -> validateHumanTaskNode(node, cfg, basePtr, lookup, diagnostics);
            case "llm_node" -> validateLlmNode(node, cfg, basePtr, lookup, diagnostics);
            case "store_io_node" -> validateStoreIoNode(node, cfg, basePtr, diagnostics);
            case "sandbox_script_node" -> validateSandboxNode(node, cfg, basePtr, diagnostics);
            default -> {
            }
        }
    }

    private void validateBranchRouter(
            NodeSpec node, Map<String, Object> cfg, String basePtr, List<GraphDiagnostic> diagnostics) {
        String defaultTarget = stringVal(cfg.get("default_target"));
        if (defaultTarget.isEmpty()) {
            diagnostics.add(GraphDiagnostic.error(
                    "ROUTER_DEFAULT_TARGET_REQUIRED",
                    "branch_router_node 必须声明 default_target",
                    node.id(),
                    null,
                    basePtr + "/default_target",
                    "default_target"));
        }
        if (!(cfg.get("cases") instanceof List<?> cases)) {
            return;
        }
        for (int idx = 0; idx < cases.size(); idx++) {
            if (!(cases.get(idx) instanceof Map<?, ?> item)) {
                continue;
            }
            String expr = stringVal(item.get("expr"));
            var res = celEngine.validateBoolean(expr);
            if (!res.valid()) {
                diagnostics.add(GraphDiagnostic.error(
                        "CEL_BOOL_INVALID",
                        "路由条件表达式无效: " + res.errorMessage(),
                        node.id(),
                        null,
                        basePtr + "/cases/" + idx + "/expr",
                        "cases[" + idx + "].expr"));
            }
        }
    }

    private void validateSubgraphNode(
            GraphSpec rootSpec,
            NodeSpec node,
            Map<String, Object> cfg,
            String basePtr,
            GraphReferenceLookup lookup,
            boolean strictPublishMode,
            List<GraphDiagnostic> diagnostics) {
        String fanOutExpr = stringVal(cfg.get("fan_out_expr"));
        if (!fanOutExpr.isEmpty()) {
            var res = celEngine.validateList(fanOutExpr);
            if (!res.valid()) {
                diagnostics.add(GraphDiagnostic.error(
                        "CEL_LIST_INVALID",
                        "fan_out_expr 必须返回 list: " + res.errorMessage(),
                        node.id(),
                        null,
                        basePtr + "/fan_out_expr",
                        "fan_out_expr"));
            }
        }
        validateCelMapping(node.id(), cfg.get("input_mapping"), basePtr + "/input_mapping", "input_mapping", diagnostics);
        validateCelMapping(node.id(), cfg.get("output_mapping"), basePtr + "/output_mapping", "output_mapping", diagnostics);
        String versionId = stringVal(cfg.get("graph_version_id"));
        String slug = stringVal(cfg.get("graph_slug"));
        if (versionId.isEmpty() && slug.isEmpty()) {
            diagnostics.add(GraphDiagnostic.error(
                    "SUBGRAPH_REF_REQUIRED",
                    "subgraph_node 必须指定 graph_slug 或 graph_version_id",
                    node.id(),
                    null,
                    basePtr,
                    "graph_slug"));
            return;
        }
        Optional<SubgraphRefInfo> ref = !versionId.isEmpty()
                ? lookup.findSubgraphByVersionId(versionId)
                : lookup.findLatestPublishedSubgraphBySlug(slug);
        if (ref.isEmpty()) {
            String target = versionId.isEmpty() ? slug : versionId;
            diagnostics.add(strictPublishMode
                    ? GraphDiagnostic.error("SUBGRAPH_NOT_PUBLISHED", "引用的子图不存在或未发布: " + target, node.id(), null, basePtr, "graph_slug")
                    : GraphDiagnostic.warning("SUBGRAPH_NOT_PUBLISHED", "引用的子图尚未发布: " + target, node.id(), null, basePtr, "graph_slug"));
            return;
        }
        Set<String> visiting = new HashSet<>();
        if (rootSpec.slug() != null) {
            visiting.add(rootSpec.slug());
        }
        if (detectSubgraphCycle(ref.get().spec(), lookup, visiting)) {
            diagnostics.add(GraphDiagnostic.error(
                    "SUBGRAPH_CYCLE_DETECTED",
                    "检测到子图循环引用: " + (slug.isEmpty() ? versionId : slug),
                    node.id(),
                    null,
                    basePtr,
                    "graph_slug"));
        }
    }

    private boolean detectSubgraphCycle(
            GraphSpec subSpec, GraphReferenceLookup lookup, Set<String> visiting) {
        if (subSpec == null || subSpec.slug() == null) {
            return false;
        }
        if (!visiting.add(subSpec.slug())) {
            return true;
        }
        try {
            if (subSpec.nodes() == null) {
                return false;
            }
            for (NodeSpec child : subSpec.nodes()) {
                if (!"subgraph_node".equals(child.type()) || child.config() == null) {
                    continue;
                }
                String childVer = stringVal(child.config().get("graph_version_id"));
                String childSlug = stringVal(child.config().get("graph_slug"));
                if (!childSlug.isEmpty() && visiting.contains(childSlug)) {
                    return true;
                }
                Optional<SubgraphRefInfo> next = !childVer.isEmpty()
                        ? lookup.findSubgraphByVersionId(childVer)
                        : lookup.findLatestPublishedSubgraphBySlug(childSlug);
                if (next.map(ref -> detectSubgraphCycle(ref.spec(), lookup, visiting)).orElse(false)) {
                    return true;
                }
            }
            return false;
        } finally {
            visiting.remove(subSpec.slug());
        }
    }

    private void validateHumanTaskNode(
            NodeSpec node,
            Map<String, Object> cfg,
            String basePtr,
            GraphReferenceLookup lookup,
            List<GraphDiagnostic> diagnostics) {
        Set<String> protectedParams = lookup.identityBoundParams();
        if (cfg.get("editable_schema") instanceof Map<?, ?> schema
                && schema.get("properties") instanceof Map<?, ?> props) {
            for (Object key : props.keySet()) {
                String fieldName = String.valueOf(key);
                if (protectedParams.contains(fieldName)) {
                    diagnostics.add(GraphDiagnostic.error(
                            "IDENTITY_PARAM_EDITABLE_FORBIDDEN",
                            "editable_schema 禁止包含受保护的身份字段: " + fieldName,
                            node.id(),
                            null,
                            basePtr + "/editable_schema/properties/" + fieldName,
                            fieldName));
                }
            }
        }
    }

    private void validateLlmNode(
            NodeSpec node,
            Map<String, Object> cfg,
            String basePtr,
            GraphReferenceLookup lookup,
            List<GraphDiagnostic> diagnostics) {
        String modelProfileId = stringVal(cfg.get("model_profile_id"));
        if (!modelProfileId.isEmpty() && !lookup.modelProfileExists(modelProfileId)) {
            diagnostics.add(GraphDiagnostic.error(
                    "MODEL_PROFILE_NOT_FOUND",
                    "引用的模型配置不存在: " + modelProfileId,
                    node.id(),
                    null,
                    basePtr + "/model_profile_id",
                    "model_profile_id"));
        }
        String promptVersionId = stringVal(cfg.get("prompt_version_id"));
        if (!promptVersionId.isEmpty() && !lookup.promptVersionExists(promptVersionId)) {
            diagnostics.add(GraphDiagnostic.error(
                    "PROMPT_VERSION_NOT_FOUND",
                    "引用的 Prompt 版本不存在: " + promptVersionId,
                    node.id(),
                    null,
                    basePtr + "/prompt_version_id",
                    "prompt_version_id"));
        }
    }

    private void validateStoreIoNode(
            NodeSpec node, Map<String, Object> cfg, String basePtr, List<GraphDiagnostic> diagnostics) {
        String op = stringVal(cfg.get("operation")).toLowerCase();
        if (!Set.of("get", "put", "delete", "search").contains(op)) {
            diagnostics.add(GraphDiagnostic.error(
                    "STORE_OPERATION_INVALID",
                    "store_io_node operation 必须为 get/put/delete/search",
                    node.id(),
                    null,
                    basePtr + "/operation",
                    "operation"));
        }
        validateOptionalCelExpr(node.id(), cfg, "key_expr", basePtr, diagnostics);
        validateOptionalCelExpr(node.id(), cfg, "value_expr", basePtr, diagnostics);
        validateOptionalCelExpr(node.id(), cfg, "query_expr", basePtr, diagnostics);
    }

    private void validateCelMapping(
            String nodeId,
            Object rawMap,
            String pointer,
            String fieldName,
            List<GraphDiagnostic> diagnostics) {
        if (!(rawMap instanceof Map<?, ?> map)) {
            return;
        }
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String key = String.valueOf(entry.getKey());
            String expr = stringVal(entry.getValue());
            if (expr.isEmpty()) {
                continue;
            }
            var res = celEngine.validateAny(expr);
            if (!res.valid()) {
                diagnostics.add(GraphDiagnostic.error(
                        "CEL_EXPR_INVALID",
                        fieldName + "." + key + " 表达式无效: " + res.errorMessage(),
                        nodeId,
                        null,
                        pointer + "/" + key,
                        fieldName + "." + key));
            }
        }
    }

    private void validateOptionalCelExpr(
            String nodeId,
            Map<String, Object> cfg,
            String field,
            String basePtr,
            List<GraphDiagnostic> diagnostics) {
        String expr = stringVal(cfg.get(field));
        if (expr.isEmpty()) {
            return;
        }
        var res = celEngine.validateAny(expr);
        if (!res.valid()) {
            diagnostics.add(GraphDiagnostic.error(
                    "CEL_EXPR_INVALID",
                    field + " 表达式无效: " + res.errorMessage(),
                    nodeId,
                    null,
                    basePtr + "/" + field,
                    field));
        }
    }

    private void validateSandboxNode(
            NodeSpec node, Map<String, Object> cfg, String basePtr, List<GraphDiagnostic> diagnostics) {
        String runtime = stringVal(cfg.get("runtime")).toLowerCase();
        if (!Set.of("python", "node", "javascript").contains(runtime)) {
            diagnostics.add(GraphDiagnostic.error(
                    "SANDBOX_RUNTIME_INVALID",
                    "sandbox_script_node runtime 必须为 python/node",
                    node.id(),
                    null,
                    basePtr + "/runtime",
                    "runtime"));
        }
    }

    private void validateChannelRef(
            String nodeId,
            Map<String, Object> cfg,
            String field,
            Set<String> channels,
            String basePtr,
            List<GraphDiagnostic> diagnostics) {
        String ch = stringVal(cfg.get(field));
        if (!ch.isEmpty() && !channels.contains(ch)) {
            diagnostics.add(GraphDiagnostic.error(
                    "CHANNEL_NOT_FOUND",
                    "节点引用了未声明的 Channel: " + ch,
                    nodeId,
                    null,
                    basePtr + "/" + field,
                    ch));
        }
    }

    private void validateChannelParallelWrites(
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
                String out = node.config() == null ? "" : stringVal(node.config().get("output_channel"));
                if (!out.isEmpty()) {
                    channelWriters.computeIfAbsent(out, k -> new ArrayList<>()).add(target);
                }
            }
            channelWriters.forEach((ch, writers) -> {
                ChannelSpec chSpec = channels.get(ch);
                String type = chSpec == null || chSpec.type() == null ? "last_value" : chSpec.type().toLowerCase();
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

    private void validatePolicies(
            GraphSpec spec, GraphReferenceLookup lookup, List<GraphDiagnostic> diagnostics) {
        if (spec.policy() == null) {
            return;
        }
        validateToolPatterns(spec.policy().allowedTools(), lookup, diagnostics);
        BudgetsSpec graphBudgets = spec.policy().budgets();
        if (graphBudgets == null) {
            return;
        }
        for (NodeSpec node : spec.nodes()) {
            validateNodeBudgets(node, graphBudgets, diagnostics);
        }
    }

    private void validateToolPatterns(
            List<String> patterns, GraphReferenceLookup lookup, List<GraphDiagnostic> diagnostics) {
        if (patterns == null) {
            return;
        }
        for (String pattern : patterns) {
            if (!lookup.toolPatternMatchesAny(pattern)) {
                diagnostics.add(GraphDiagnostic.warning(
                        "TOOL_PATTERN_UNMATCHED",
                        "工具模式未匹配到任何已注册工具: " + pattern,
                        null,
                        null,
                        "/policy/allowed_tools",
                        pattern));
            }
        }
    }

    private void validateNodeBudgets(
            NodeSpec node, BudgetsSpec graphBudgets, List<GraphDiagnostic> diagnostics) {
        BudgetsSpec nodeBudgets = node.policy() == null ? null : node.policy().budgets();
        if (nodeBudgets == null) {
            return;
        }
        if (exceeds(nodeBudgets.maxTokens(), graphBudgets.maxTokens())) {
            diagnostics.add(GraphDiagnostic.error(
                    "NODE_BUDGET_EXCEEDS_GRAPH",
                    "节点 max_tokens 超出图级预算上限",
                    node.id(),
                    null,
                    "/nodes/" + node.id() + "/policy/budgets/max_tokens",
                    "max_tokens"));
        }
        if (exceeds(nodeBudgets.maxFanOut(), graphBudgets.maxFanOut())) {
            diagnostics.add(GraphDiagnostic.error(
                    "NODE_FAN_OUT_EXCEEDS_GRAPH",
                    "节点 max_fan_out 超出图级预算上限",
                    node.id(),
                    null,
                    "/nodes/" + node.id() + "/policy/budgets/max_fan_out",
                    "max_fan_out"));
        }
    }

    private static boolean exceeds(Number value, Number limit) {
        return value != null && limit != null && value.doubleValue() > limit.doubleValue();
    }

    private static String stringVal(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }
}
