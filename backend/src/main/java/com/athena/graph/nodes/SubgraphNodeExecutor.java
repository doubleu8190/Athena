package com.athena.graph.nodes;

import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.GraphExecutionException;
import com.athena.graph.core.NodeAction;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeOutcome;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.core.ResolvedSubgraph;
import com.athena.graph.core.Send;
import com.athena.graph.core.SendBatch;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.core.SubgraphResolver;
import com.athena.graph.declarative.CelExpressionEngine;
import com.athena.graph.declarative.GraphSpecModels.NodeSpec;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class SubgraphNodeExecutor {

    private SubgraphNodeExecutor() {
    }

    public static NodeAction createFanOutAction(NodeSpec spec, CelExpressionEngine celEngine, String childNodeId) {
        Map<String, Object> cfg = spec.config() == null ? Map.of() : spec.config();
        String fanOutExpr = str(cfg.get("fan_out_expr"));
        return (state, ctx) -> expandFanOut(childNodeId, fanOutExpr, state, ctx, celEngine);
    }

    public static SubgraphResolver createSubgraphResolver(NodeSpec spec, CelExpressionEngine celEngine) {
        Map<String, Object> cfg = spec.config() == null ? Map.of() : spec.config();
        String graphVersionId = str(cfg.get("graph_version_id"));
        String graphSlug = str(cfg.get("graph_slug"));
        String targetRef = !graphVersionId.isEmpty() ? graphVersionId : graphSlug;
        Map<String, String> inputMapping = extractStringMap(cfg.get("input_mapping"));
        return (parentState, ctx) -> resolveSubgraph(targetRef, inputMapping, parentState, ctx, celEngine);
    }

    public static Map<String, Object> mapOutput(
            String outputChannel,
            Map<String, String> outputMapping,
            NodeStateView parentState,
            Map<String, Object> childOutput,
            CelExpressionEngine celEngine) {
        if (outputChannel.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> safeChild = childOutput == null ? Map.of() : childOutput;
        if (outputMapping.isEmpty() || celEngine == null) {
            return Map.of(outputChannel, safeChild);
        }
        Map<String, Object> mapped = new LinkedHashMap<>();
        Map<String, Object> parentSnap = parentState == null ? Map.of() : parentState.snapshot();
        outputMapping.forEach((key, expr) ->
                mapped.put(key, celEngine.evalAny(expr, safeChild, parentSnap, Map.of())));
        return Map.of(outputChannel, mapped);
    }

    public static Map<String, String> extractStringMap(Object raw) {
        Map<String, String> result = new LinkedHashMap<>();
        if (raw instanceof Map<?, ?> map) {
            map.forEach((k, v) -> {
                if (v instanceof String expr && !expr.isBlank()) {
                    result.put(String.valueOf(k), expr.trim());
                }
            });
        }
        return result;
    }

    private static ResolvedSubgraph resolveSubgraph(
            String targetRef,
            Map<String, String> inputMapping,
            NodeStateView parentState,
            NodeContext ctx,
            CelExpressionEngine celEngine) {
        NodeExecutionServices services = NodeExecutionServices.current()
                .orElseThrow(() -> new GraphExecutionException(
                        "SUBGRAPH_SERVICES_UNBOUND", "NodeExecutionServices 未绑定"));
        CompiledGraph childGraph = services.subgraphResolver()
                .apply(targetRef)
                .orElseThrow(() -> new GraphExecutionException(
                        "SUBGRAPH_NOT_FOUND", "未找到子图版本: " + targetRef));
        Map<String, Object> childInput = new LinkedHashMap<>();
        if (!inputMapping.isEmpty() && celEngine != null) {
            Map<String, Object> meta = Map.of("superstep", ctx.superstep(), "checkpoint_ns", ctx.checkpointNs());
            inputMapping.forEach((key, expr) ->
                    childInput.put(key, celEngine.evalAny(expr, parentState.snapshot(), parentState.inputPayload(), meta)));
        } else if (!parentState.inputPayload().isEmpty()) {
            childInput.putAll(parentState.inputPayload());
        } else {
            childInput.putAll(parentState.snapshot());
        }
        return new ResolvedSubgraph(childGraph, childInput, ctx.effectivePolicy());
    }

    private static NodeOutcome expandFanOut(
            String childNodeId,
            String fanOutExpr,
            NodeStateView state,
            NodeContext ctx,
            CelExpressionEngine celEngine) {
        List<Object> items = celEngine.evalList(
                fanOutExpr, state.snapshot(), state.inputPayload(), Map.of("superstep", ctx.superstep()));
        if (items.isEmpty()) {
            return new StateUpdate(Map.of());
        }
        int maxFanOut = Math.max(1, ctx.effectivePolicy().budget().maxFanOut());
        if (items.size() > maxFanOut) {
            throw new GraphExecutionException(
                    "FAN_OUT_LIMIT_EXCEEDED",
                    "fan_out_expr 返回元素数量 " + items.size() + " 超过预算上限 " + maxFanOut);
        }
        List<Send> sends = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            Map<String, Object> payload = new LinkedHashMap<>();
            Object item = items.get(i);
            if (item instanceof Map<?, ?> map) {
                map.forEach((k, v) -> payload.put(String.valueOf(k), v));
            } else {
                payload.put("item", item);
            }
            payload.put("__fan_out_index", i);
            sends.add(new Send(childNodeId, payload));
        }
        return new SendBatch(sends, Map.of());
    }

    private static String str(Object value) {
        return value instanceof String s ? s.trim() : "";
    }
}
