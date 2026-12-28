package com.athena.graph.declarative;

import com.athena.common.Hashes;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.common.policy.DataBoundary;
import com.athena.common.policy.ExecutionBudget;
import com.athena.common.policy.ModelPolicy;
import com.athena.common.policy.ToolPolicy;
import com.athena.config.JacksonConfig;
import com.athena.graph.core.ActionNodeDefinition;
import com.athena.graph.core.Channel;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.ConditionalEdge;
import com.athena.graph.core.DynamicSubgraphNodeDefinition;
import com.athena.graph.core.EdgeDefinition;
import com.athena.graph.core.EdgeDescriptor;
import com.athena.graph.core.NodeAction;
import com.athena.graph.core.NodeDefinition;
import com.athena.graph.core.NodeDescriptor;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.core.StaticEdge;
import com.athena.graph.declarative.GraphSpecModels.BudgetsSpec;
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
import java.util.ArrayList;
import java.util.function.BiFunction;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class DeclarativeGraphCompiler {

    public interface DeclarativeNodeActionFactory {
        NodeAction create(NodeSpec spec, CelExpressionEngine celEngine);
    }

    private final CelExpressionEngine celEngine;
    private final DeclarativeNodeActionFactory actionFactory;
    private final DeclarativeGraphValidator validator;

    public DeclarativeGraphCompiler(
            CelExpressionEngine celEngine,
            DeclarativeNodeActionFactory actionFactory) {
        this.celEngine = celEngine;
        this.actionFactory = actionFactory;
        this.validator = new DeclarativeGraphValidator(celEngine);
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
        validator.validateAll(spec, nodeMap, lookup, strictPublishMode, diagnostics);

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

    @SuppressWarnings("unchecked")
    public Map<String, Object> toMap(GraphSpec spec) {
        return JacksonConfig.sharedJsonMapper().convertValue(spec, Map.class);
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
        fanOutDelegateMap.forEach((fanOutId, childSubId) -> edges
                .add(new ConditionalEdge(fanOutId, state -> List.of(), Set.of(childSubId))));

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
            BiFunction<NodeStateView, Map<String, Object>, Map<String, Object>> outputMapper = (s,
                    childOut) -> SubgraphNodeExecutor.mapOutput(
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
        ExecutionBudget defaultBudget = ExecutionBudget.defaults();
        BudgetsSpec b = spec.budgets();
        int maxSupersteps = b == null || b.maxSupersteps() == null
                ? defaultBudget.maxSupersteps()
                : b.maxSupersteps();
        int maxFanOut = b == null || b.maxFanOut() == null
                ? defaultBudget.maxFanOut()
                : b.maxFanOut();
        int maxTokens = b == null || b.maxTokens() == null
                ? defaultBudget.maxTokens()
                : b.maxTokens().intValue();
        java.time.Duration nodeTimeout = b == null || b.nodeTimeoutMs() == null
                ? defaultBudget.nodeTimeout()
                : java.time.Duration.ofMillis(Math.max(100L, b.nodeTimeoutMs()));
        ExecutionBudget budget = new ExecutionBudget(maxSupersteps, maxFanOut, maxTokens, nodeTimeout);
        Set<String> allowedTools = spec.allowedTools() == null ? null : Set.copyOf(spec.allowedTools());
        Set<String> deniedTools = spec.deniedTools() == null ? Set.of() : Set.copyOf(spec.deniedTools());
        ToolPolicy toolPolicy = new ToolPolicy(allowedTools, deniedTools, true, List.of());
        Set<String> allowedModels = spec.allowedModels() == null ? null : Set.copyOf(spec.allowedModels());
        ModelPolicy modelPolicy = new ModelPolicy(allowedModels, spec.maxReasoningEffort());
        DataBoundary dataBoundary = spec.dataBoundaryPrefixes() == null
                ? DataBoundary.unrestricted()
                : new DataBoundary(null, Set.copyOf(spec.dataBoundaryPrefixes()));
        return new CapabilityPolicy(budget, toolPolicy, modelPolicy, dataBoundary);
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
