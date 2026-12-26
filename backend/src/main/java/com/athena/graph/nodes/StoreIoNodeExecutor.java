package com.athena.graph.nodes;

import com.athena.graph.core.GraphExecutionException;
import com.athena.graph.core.NodeAction;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeOutcome;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.declarative.CelExpressionEngine;
import com.athena.graph.declarative.GraphSpecModels.NodeSpec;
import com.athena.common.store.GraphStore;
import com.athena.common.store.StoreAccessContext;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class StoreIoNodeExecutor {

    private static final Pattern TEMPLATE_VAR = Pattern.compile("\\{([^{}]+)}");

    private StoreIoNodeExecutor() {
    }

    @SuppressWarnings("unchecked")
    public static NodeAction create(NodeSpec spec, CelExpressionEngine celEngine) {
        Map<String, Object> cfg = spec.config() == null ? Map.of() : spec.config();
        String op = str(cfg.get("operation")).toLowerCase();
        String namespaceRaw = str(cfg.get("namespace_template"));
        String keyExpr = str(cfg.get("key_expr"));
        String queryExpr = str(cfg.get("query_expr"));
        String valueExpr = str(cfg.get("value_expr"));
        String outputChannel = str(cfg.get("output_channel"));
        Map<String, Object> metadataCfg = cfg.get("metadata") instanceof Map<?, ?> m
                ? new LinkedHashMap<>((Map<String, Object>) m)
                : Map.of();
        Map<String, Object> aclCfg = cfg.get("acl") instanceof Map<?, ?> m
                ? new LinkedHashMap<>((Map<String, Object>) m)
                : Map.of();
        String metadataExpr = str(cfg.get("metadata_expr"));
        String aclExpr = str(cfg.get("acl_expr"));
        int topK = cfg.get("top_k") instanceof Number n ? Math.max(1, n.intValue()) : 5;
        return (state, ctx) -> execute(
                op,
                namespaceRaw,
                keyExpr,
                queryExpr,
                valueExpr,
                metadataCfg,
                aclCfg,
                metadataExpr,
                aclExpr,
                outputChannel,
                topK,
                state,
                ctx,
                celEngine);
    }

    @SuppressWarnings("unchecked")
    private static NodeOutcome execute(
            String op,
            String namespaceRaw,
            String keyExpr,
            String queryExpr,
            String valueExpr,
            Map<String, Object> metadataCfg,
            Map<String, Object> aclCfg,
            String metadataExpr,
            String aclExpr,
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
        Map<String, Object> snap = state.snapshot();
        Map<String, Object> input = state.inputPayload();
        List<String> namespace = resolveNamespace(namespaceRaw, ctx, access, snap, input);
        if (!ctx.effectivePolicy().allowsStoreNamespace(namespace)) {
            throw new GraphExecutionException(
                    "store_namespace_denied",
                    "CapabilityPolicy forbids store namespace: " + String.join("/", namespace));
        }

        Object result = switch (op) {
            case "get" -> store.get(namespace, evalStr(celEngine, keyExpr, snap, input), access).orElse(null);
            case "delete" -> {
                store.delete(namespace, evalStr(celEngine, keyExpr, snap, input), access);
                yield Map.of("deleted", true);
            }
            case "put" -> {
                Object val = celEngine.evalAny(valueExpr, snap, input, Map.of());
                Map<String, Object> mapVal = val instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of("value", val);
                Map<String, Object> metadata = resolveMapParam(celEngine, metadataCfg, metadataExpr, snap, input);
                Map<String, Object> acl = resolveMapParam(celEngine, aclCfg, aclExpr, snap, input);
                store.put(namespace, evalStr(celEngine, keyExpr, snap, input), mapVal, metadata, acl, access);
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

    private static List<String> resolveNamespace(
            String template,
            NodeContext ctx,
            StoreAccessContext access,
            Map<String, Object> snap,
            Map<String, Object> input) {
        if (template == null || template.isBlank()) {
            return List.of("default");
        }
        Matcher matcher = TEMPLATE_VAR.matcher(template);
        StringBuilder resolved = new StringBuilder();
        while (matcher.find()) {
            String key = matcher.group(1).trim();
            String value = resolveTemplateVar(key, ctx, access, snap, input);
            matcher.appendReplacement(resolved, Matcher.quoteReplacement(value));
        }
        matcher.appendTail(resolved);
        List<String> segments = Arrays.stream(resolved.toString().split("/"))
                .map(String::trim)
                .filter(s -> !s.isBlank())
                .toList();
        return segments.isEmpty() ? List.of("default") : segments;
    }

    private static String resolveTemplateVar(
            String key,
            NodeContext ctx,
            StoreAccessContext access,
            Map<String, Object> snap,
            Map<String, Object> input) {
        return switch (key) {
            case "org_id" -> nonNullOr(access == null ? null : access.orgId(), "default");
            case "user_id", "actor_id" -> nonNullOr(access == null ? null : access.actorId(), "anonymous");
            case "thread_id" -> nonNullOr(ctx.threadId(), "");
            case "run_id" -> nonNullOr(ctx.runId(), "");
            default -> lookupDynamicVar(key, snap, input);
        };
    }

    private static String lookupDynamicVar(
            String key, Map<String, Object> snap, Map<String, Object> input) {
        if (key.startsWith("state.")) {
            return mapValueAsString(snap, key.substring("state.".length()));
        }
        if (key.startsWith("input.")) {
            return mapValueAsString(input, key.substring("input.".length()));
        }
        String fromInput = mapValueAsString(input, key);
        return !fromInput.isEmpty() ? fromInput : mapValueAsString(snap, key);
    }

    private static String mapValueAsString(Map<String, Object> map, String key) {
        if (map == null) {
            return "";
        }
        Object val = map.get(key);
        return val == null ? "" : String.valueOf(val);
    }

    private static String nonNullOr(String value, String fallback) {
        return value == null ? fallback : value;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> resolveMapParam(
            CelExpressionEngine celEngine,
            Map<String, Object> staticMap,
            String expr,
            Map<String, Object> state,
            Map<String, Object> input) {
        Map<String, Object> merged = new LinkedHashMap<>(staticMap == null ? Map.of() : staticMap);
        if (expr != null && !expr.isBlank()) {
            Object evaluated = celEngine.evalAny(expr, state, input, Map.of());
            if (evaluated instanceof Map<?, ?> m) {
                m.forEach((k, v) -> merged.put(String.valueOf(k), v));
            }
        }
        return merged;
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
