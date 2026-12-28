package com.athena.graph.declarative;

import com.athena.graph.declarative.GraphSpecModels.BudgetsSpec;
import com.athena.graph.declarative.GraphSpecModels.GraphDiagnostic;
import com.athena.graph.declarative.GraphSpecModels.GraphSpec;
import com.athena.graph.declarative.GraphSpecModels.NodeSpec;
import java.util.List;
import java.util.Map;

final class DeclarativeGraphValidator {

    private final DeclarativeTopologyValidator topologyValidator;
    private final DeclarativeNodeConfigValidator nodeConfigValidator;

    DeclarativeGraphValidator(CelExpressionEngine celEngine) {
        this.topologyValidator = new DeclarativeTopologyValidator(celEngine);
        this.nodeConfigValidator = new DeclarativeNodeConfigValidator(celEngine);
    }

    void validateAll(
            GraphSpec spec,
            Map<String, NodeSpec> nodeMap,
            GraphReferenceLookup lookup,
            boolean strictPublishMode,
            List<GraphDiagnostic> diagnostics) {
        topologyValidator.validateTopologyAndReachability(spec, nodeMap, diagnostics);
        nodeConfigValidator.validateNodeConfigsAndExpressions(
                spec, nodeMap, lookup, strictPublishMode, diagnostics);
        topologyValidator.validateChannelParallelWrites(spec, nodeMap, diagnostics);
        validatePolicies(spec, lookup, diagnostics);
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

    static String stringVal(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }
}
