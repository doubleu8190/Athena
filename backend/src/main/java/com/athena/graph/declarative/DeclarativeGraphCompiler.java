package com.athena.graph.declarative;

import com.athena.common.Hashes;
import com.athena.config.JacksonConfig;
import com.athena.graph.core.ActionNodeDefinition;
import com.athena.graph.core.CapabilityPolicy;
import com.athena.graph.core.Channel;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.ConditionalEdge;
import com.athena.graph.core.DynamicSubgraphNodeDefinition;
import com.athena.graph.core.EdgeDefinition;
import com.athena.graph.core.EdgeDescriptor;
import com.athena.graph.core.GraphConstants;
import com.athena.graph.core.NodeAction;
import com.athena.graph.core.NodeDefinition;
import com.athena.graph.core.NodeDescriptor;
import com.athena.graph.core.StaticEdge;
import com.athena.graph.declarative.GraphReferenceLookup.SubgraphRefInfo;
import com.athena.graph.declarative.GraphSpecModels.BudgetsSpec;
import com.athena.graph.declarative.GraphSpecModels.ChannelSpec;
import com.athena.graph.declarative.GraphSpecModels.CompileResult;
import com.athena.graph.declarative.GraphSpecModels.DiagnosticSeverity;
import com.athena.graph.declarative.GraphSpecModels.EdgeSpec;
import com.athena.graph.declarative.GraphSpecModels.GraphDiagnostic;
import com.athena.graph.declarative.GraphSpecModels.GraphSpec;
import com.athena.graph.declarative.GraphSpecModels.NodeSpec;
import com.athena.graph.declarative.GraphSpecModels.PolicySpec;
import com.athena.graph.dsl.StateGraphCompiler;
import com.athena.graph.nodes.SubgraphNodeExecutor;
import com.fasterxml.jackson.core.JsonProcessingException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public class DeclarativeGraphCompiler {

    public interface DeclarativeNodeActionFactory {
        NodeAction create(NodeSpec spec, CelExpressionEngine celEngine);
    }

    private final CelExpressionEngine celEngine;
    private final DeclarativeNodeActionFactory actionFactory;

    public DeclarativeGraphCompiler(
            CelExpressionEngine celEngine,
            DeclarativeNodeActionFactory actionFactory) {
        this.celEngine = celEngine;
        this.actionFactory = actionFactory;
    }

    public CompileResult compile(
            String graphVersionId,
            GraphSpec spec,
            GraphReferenceLookup referenceLookup,
            boolean strictPublishMode) {
        List<GraphDiagnostic> diagnostics = new ArrayList<>();
        GraphReferenceLookup lookup = referenceLookup == null ? GraphReferenceLookup.permissive() : referenceLookup;

        GraphSpecValidator.validateStructure(spec, diagnostics);
        if (hasError(diagnostics)) {
            return new CompileResult(false, null, "", diagnostics);
        }

        Map<String, NodeSpec> nodeMap = indexNodes(spec.nodes());
        validateTopologyAndReachability(spec, nodeMap, diagnostics);
        validateNodeConfigsAndExpressions(spec, nodeMap, lookup, strictPublishMode, diagnostics);
        validateChannelParallelWrites(spec, nodeMap, diagnostics);
        validatePolicies(spec, lookup, diagnostics);

        if (hasError(diagnostics)) {
            return new CompileResult(false, null, "", diagnostics);
        }

        CompiledGraph compiled = buildCompiledGraph(graphVersionId, spec);
        String irSha256 = computeSpecSha256(spec, compiled.irSha256());
        CompiledGraph withHash = new CompiledGraph(
                compiled.graphVersionId(),
                compiled.entryNode(),
                compiled.nodes(),
                compiled.channels(),
                compiled.edges(),
                compiled.defaultPolicy(),
                compiled.recursionLimit(),
                irSha256,
                compiled.nodeDescriptors(),
                compiled.edgeDescriptors());
        return new CompileResult(true, withHash, irSha256, diagnostics);
    }

    public GraphSpec fromMap(Map<String, Object> rawSpec) {
        if (rawSpec == null) {
            return null;
        }
        return JacksonConfig.sharedJsonMapper().convertValue(rawSpec, GraphSpec.class);
    }

    public Map<String, Object> toMap(GraphSpec spec) {
        return JacksonConfig.sharedJsonMapper().convertValue(spec, Map.class);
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

        // 将 branch_router_node / human_task_node 的隐式跳转目标纳入可达性图。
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
            diagnostics.add(strictPublishMode
                    ? GraphDiagnostic.error("SUBGRAPH_NOT_PUBLISHED", "引用的子图不存在或未发布: " + (versionId.isEmpty() ? slug : versionId), node.id(), null, basePtr, "graph_slug")
                    : GraphDiagnostic.warning("SUBGRAPH_NOT_PUBLISHED", "引用的子图尚未发布: " + (versionId.isEmpty() ? slug : versionId), node.id(), null, basePtr, "graph_slug"));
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
            Map<String, Object> subSpecMap, GraphReferenceLookup lookup, Set<String> visiting) {
        if (subSpecMap == null || subSpecMap.isEmpty()) {
            return false;
        }
        GraphSpec subSpec = fromMap(subSpecMap);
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
                if (next.isPresent() && detectSubgraphCycle(next.get().spec(), lookup, visiting)) {
                    return true;
                }
            }
            return false;
        } finally {
            visiting.remove(subSpec.slug());
        }
    }

    @SuppressWarnings("unchecked")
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

    private CompiledGraph buildCompiledGraph(String graphVersionId, GraphSpec spec) {
        Map<String, Channel<?, ?>> channels = new LinkedHashMap<>();
        if (spec.channels() != null) {
            spec.channels().forEach((name, chSpec) -> channels.put(name, BuiltInReducers.buildChannel(name, chSpec)));
        }

        Map<String, NodeDefinition> nodes = new LinkedHashMap<>();
        Map<String, NodeDescriptor> nodeDescriptors = new LinkedHashMap<>();
        Map<String, String> fanOutDelegateMap = new HashMap<>();
        for (NodeSpec nodeSpec : spec.nodes()) {
            registerCompiledNode(nodeSpec, nodes, nodeDescriptors, fanOutDelegateMap);
        }

        List<EdgeDefinition> edges = new ArrayList<>();
        List<EdgeDescriptor> edgeDescriptors = new ArrayList<>();
        List<EdgeSpec> rawEdges = spec.edges() == null ? List.of() : spec.edges();
        for (int i = 0; i < rawEdges.size(); i++) {
            appendCompiledEdge(i, rawEdges.get(i), fanOutDelegateMap, edges, edgeDescriptors);
        }
        appendImplicitRouterEdges(spec.nodes(), edges, edgeDescriptors);
        fanOutDelegateMap.forEach((fanOutId, childSubId) ->
                edges.add(new ConditionalEdge(fanOutId, state -> List.of(), Set.of(childSubId))));

        int recursionLimit = spec.recursionLimit() == null ? 24 : spec.recursionLimit();
        CapabilityPolicy defaultPolicy = toCapabilityPolicy(spec.policy());
        CompiledGraph base = StateGraphCompiler.compile(
                graphVersionId, spec.entryNode(), nodes, channels, edges, defaultPolicy, recursionLimit);
        return new CompiledGraph(
                base.graphVersionId(),
                base.entryNode(),
                base.nodes(),
                base.channels(),
                base.edges(),
                base.defaultPolicy(),
                base.recursionLimit(),
                base.irSha256(),
                nodeDescriptors,
                edgeDescriptors);
    }

    private void appendImplicitRouterEdges(
            List<NodeSpec> nodeSpecs,
            List<EdgeDefinition> edges,
            List<EdgeDescriptor> edgeDescriptors) {
        for (NodeSpec node : nodeSpecs) {
            Set<String> targets = collectDeclaredRouterTargets(node);
            if (targets.isEmpty()) {
                continue;
            }
            // 注册空路由函数边供 StateGraphCompiler 拓扑可达性校验使用；实际跳转由节点 Command(goto) 执行。
            edges.add(new ConditionalEdge(node.id(), state -> List.of(), targets));
            for (String target : targets) {
                edgeDescriptors.add(new EdgeDescriptor(
                        "imp_" + node.id() + "_" + target,
                        node.id(),
                        target,
                        "CONDITIONAL",
                        null,
                        null));
            }
        }
    }

    private Set<String> collectDeclaredRouterTargets(NodeSpec node) {
        Map<String, Object> cfg = node.config() == null ? Map.of() : node.config();
        Set<String> targets = new LinkedHashSet<>();
        if ("branch_router_node".equals(node.type())) {
            String dt = stringVal(cfg.get("default_target"));
            if (!dt.isEmpty()) {
                targets.add(dt);
            }
            if (cfg.get("cases") instanceof List<?> cases) {
                for (Object item : cases) {
                    if (item instanceof Map<?, ?> m && m.get("target") instanceof String t && !t.isBlank()) {
                        targets.add(t.trim());
                    }
                }
            }
        }
        if ("human_task_node".equals(node.type())) {
            String rt = stringVal(cfg.get("on_reject_target"));
            if (!rt.isEmpty()) {
                targets.add(rt);
            }
        }
        return targets;
    }

    private void appendCompiledEdge(
            int index,
            EdgeSpec e,
            Map<String, String> fanOutDelegateMap,
            List<EdgeDefinition> edges,
            List<EdgeDescriptor> edgeDescriptors) {
        String edgeId = e.id() == null || e.id().isBlank() ? "e_" + index : e.id();
        String effectiveFrom = fanOutDelegateMap.getOrDefault(e.from(), e.from());
        boolean conditional = "CONDITIONAL".equalsIgnoreCase(e.kind())
                && e.condition() != null
                && !e.condition().isBlank();
        if (conditional) {
            String expr = e.condition();
            String target = e.to();
            edges.add(new ConditionalEdge(
                    effectiveFrom,
                    state -> celEngine.evalBoolean(expr, state.snapshot(), state.inputPayload(), Map.of())
                            ? List.of(target)
                            : List.of(),
                    Set.of(target)));
        } else {
            edges.add(new StaticEdge(effectiveFrom, e.to()));
        }
        edgeDescriptors.add(new EdgeDescriptor(
                edgeId,
                e.from(),
                e.to(),
                e.kind() == null ? "STATIC" : e.kind().toUpperCase(),
                e.condition(),
                e.label()));
    }

    private void registerCompiledNode(
            NodeSpec nodeSpec,
            Map<String, NodeDefinition> nodes,
            Map<String, NodeDescriptor> nodeDescriptors,
            Map<String, String> fanOutDelegateMap) {
        Set<String> triggers = nodeSpec.triggers() == null ? Set.of() : Set.copyOf(nodeSpec.triggers());
        CapabilityPolicy nodePolicy = toCapabilityPolicy(nodeSpec.policy());
        Map<String, Object> cfg = nodeSpec.config() == null ? Map.of() : nodeSpec.config();
        nodeDescriptors.put(
                nodeSpec.id(),
                new NodeDescriptor(
                        nodeSpec.id(),
                        nodeSpec.type(),
                        nodeSpec.label() == null || nodeSpec.label().isBlank() ? nodeSpec.id() : nodeSpec.label(),
                        cfg));
        if ("subgraph_node".equals(nodeSpec.type())) {
            String outputChannel = stringVal(cfg.get("output_channel"));
            String fanOutExpr = stringVal(cfg.get("fan_out_expr"));
            Map<String, String> outputMapping = SubgraphNodeExecutor.extractStringMap(cfg.get("output_mapping"));
            var resolver = SubgraphNodeExecutor.createSubgraphResolver(nodeSpec, celEngine);
            java.util.function.BiFunction<com.athena.graph.core.NodeStateView, Map<String, Object>, Map<String, Object>> outputMapper =
                    (s, childOut) -> SubgraphNodeExecutor.mapOutput(
                            outputChannel, outputMapping, s, childOut, celEngine);
            if (fanOutExpr.isEmpty()) {
                nodes.put(
                        nodeSpec.id(),
                        new DynamicSubgraphNodeDefinition(nodeSpec.id(), resolver, outputMapper, triggers, nodePolicy));
                return;
            }
            String subNodeId = nodeSpec.id() + "__sub";
            NodeAction fanOutAction = SubgraphNodeExecutor.createFanOutAction(nodeSpec, celEngine, subNodeId);
            nodes.put(nodeSpec.id(), new ActionNodeDefinition(nodeSpec.id(), fanOutAction, triggers, nodePolicy));
            nodes.put(
                    subNodeId,
                    new DynamicSubgraphNodeDefinition(subNodeId, resolver, outputMapper, Set.of(), nodePolicy));
            fanOutDelegateMap.put(nodeSpec.id(), subNodeId);
            return;
        }
        NodeAction action = actionFactory.create(nodeSpec, celEngine);
        nodes.put(nodeSpec.id(), new ActionNodeDefinition(nodeSpec.id(), action, triggers, nodePolicy));
    }

    private CapabilityPolicy toCapabilityPolicy(PolicySpec spec) {
        if (spec == null) {
            return CapabilityPolicy.defaults();
        }
        CapabilityPolicy defaults = CapabilityPolicy.defaults();
        BudgetsSpec b = spec.budgets();
        int maxSupersteps = b == null || b.maxSupersteps() == null ? defaults.maxSupersteps() : b.maxSupersteps();
        int maxFanOut = b == null || b.maxFanOut() == null ? defaults.maxFanOut() : b.maxFanOut();
        int maxTokens = b == null || b.maxTokens() == null ? defaults.maxTokens() : b.maxTokens().intValue();
        java.time.Duration nodeTimeout = b == null || b.nodeTimeoutMs() == null
                ? defaults.nodeTimeout()
                : java.time.Duration.ofMillis(Math.max(100L, b.nodeTimeoutMs()));
        Set<String> allowedTools = spec.allowedTools() == null ? null : Set.copyOf(spec.allowedTools());
        Set<String> deniedTools = spec.deniedTools() == null ? Set.of() : Set.copyOf(spec.deniedTools());
        Set<String> allowedModels = spec.allowedModels() == null ? null : Set.copyOf(spec.allowedModels());
        CapabilityPolicy.DataBoundary dataBoundary = spec.dataBoundaryPrefixes() == null
                ? CapabilityPolicy.DataBoundary.unrestricted()
                : new CapabilityPolicy.DataBoundary(null, Set.copyOf(spec.dataBoundaryPrefixes()));
        return new CapabilityPolicy(
                maxSupersteps,
                maxFanOut,
                maxTokens,
                nodeTimeout,
                null,
                allowedTools,
                deniedTools,
                true,
                allowedModels,
                spec.maxReasoningEffort(),
                List.of(),
                dataBoundary);
    }

    private Map<String, NodeSpec> indexNodes(List<NodeSpec> nodes) {
        Map<String, NodeSpec> map = new LinkedHashMap<>();
        for (NodeSpec node : nodes) {
            map.put(node.id(), node);
        }
        return map;
    }

    private String computeSpecSha256(GraphSpec spec, String baseIrHash) {
        try {
            Map<String, Object> canonical = new LinkedHashMap<>();
            canonical.put("base_ir", baseIrHash);
            canonical.put("spec_version", spec.schemaVersion());
            canonical.put("slug", spec.slug());
            canonical.put("entry_node", spec.entryNode());
            canonical.put("recursion_limit", spec.recursionLimit());
            canonical.put("channels", spec.channels());
            canonical.put("nodes", spec.nodes());
            canonical.put("edges", spec.edges());
            canonical.put("policy", spec.policy());
            return Hashes.sha256Hex(JacksonConfig.sharedJsonMapper().writeValueAsString(canonical));
        } catch (JsonProcessingException e) {
            return baseIrHash;
        }
    }

    private static boolean hasError(List<GraphDiagnostic> diagnostics) {
        return diagnostics.stream().anyMatch(d -> d.severity() == DiagnosticSeverity.ERROR);
    }

    private static String stringVal(Object value) {
        return value instanceof String s ? s.trim() : "";
    }
}
