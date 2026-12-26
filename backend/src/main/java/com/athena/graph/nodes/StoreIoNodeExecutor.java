package com.athena.graph.nodes;

import com.athena.graph.core.NodeAction;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeOutcome;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.declarative.CelExpressionEngine;
import com.athena.graph.declarative.GraphSpecModels.NodeSpec;
import com.athena.graph.store.GraphStore;
import com.athena.graph.store.StoreAccessContext;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

public final class StoreIoNodeExecutor {

    private StoreIoNodeExecutor() {
    }

    public static NodeAction create(NodeSpec spec, CelExpressionEngine celEngine) {
        Map<String, Object> cfg = spec.config() == null ? Map.of() : spec.config();
        String op = str(cfg.get("operation")).toLowerCase();
        String namespaceRaw = str(cfg.get("namespace_template"));
        String keyExpr = str(cfg.get("key_expr"));
        String queryExpr = str(cfg.get("query_expr"));
        String valueExpr = str(cfg.get("value_expr"));
        String outputChannel = str(cfg.get("output_channel"));
        int topK = cfg.get("top_k") instanceof Number n ? Math.max(1, n.intValue()) : 5;
        return (state, ctx) -> execute(
                op, namespaceRaw, keyExpr, queryExpr, valueExpr, outputChannel, topK, state, ctx, celEngine);
    }

    @SuppressWarnings("unchecked")
    private static NodeOutcome execute(
            String op,
            String namespaceRaw,
            String keyExpr,
            String queryExpr,
            String valueExpr,
            String outputChannel,
            int topK,
            NodeStateView state,
            NodeContext ctx,
            CelExpressionEngine celEngine) {
        GraphStore store = ctx.store();
        if (store == null) {
            return new StateUpdate(Map.of());
        }
        StoreAccessContext access = ctx.storeAccessContext();
        List<String> namespace = namespaceRaw.isEmpty()
                ? List.of("default")
                : Arrays.stream(namespaceRaw.split("/")).filter(s -> !s.isBlank()).toList();
        Map<String, Object> snap = state.snapshot();
        Map<String, Object> input = state.inputPayload();
        Object result = switch (op) {
            case "get" -> store.get(namespace, evalStr(celEngine, keyExpr, snap, input), access).orElse(null);
            case "delete" -> {
                store.delete(namespace, evalStr(celEngine, keyExpr, snap, input), access);
                yield Map.of("deleted", true);
            }
            case "put" -> {
                Object val = celEngine.evalAny(valueExpr, snap, input, Map.of());
                Map<String, Object> mapVal = val instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of("value", val);
                store.put(namespace, evalStr(celEngine, keyExpr, snap, input), mapVal, Map.of(), Map.of());
                yield mapVal;
            }
            case "search" -> store.search(namespace, evalStr(celEngine, queryExpr, snap, input), Map.of(), topK, access);
            default -> Map.of();
        };
        if (outputChannel.isEmpty() || result == null) {
            return new StateUpdate(Map.of());
        }
        return new StateUpdate(Map.of(outputChannel, result));
    }

    private static String evalStr(
            CelExpressionEngine celEngine, String expr, Map<String, Object> state, Map<String, Object> input) {
        if (expr.isEmpty()) {
            return "";
        }
        Object val = celEngine.evalAny(expr, state, input, Map.of());
        return val == null ? "" : String.valueOf(val);
    }

    private static String str(Object value) {
        return value instanceof String s ? s.trim() : "";
    }
}
