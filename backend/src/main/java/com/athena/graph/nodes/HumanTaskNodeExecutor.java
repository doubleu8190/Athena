package com.athena.graph.nodes;

import com.athena.graph.core.Command;
import com.athena.graph.core.GraphScope;
import com.athena.graph.core.InterruptSignal;
import com.athena.graph.core.InterruptSpec;
import com.athena.graph.core.InterruptType;
import com.athena.graph.core.NodeAction;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeOutcome;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.declarative.CelExpressionEngine;
import com.athena.graph.declarative.GraphSpecModels.NodeSpec;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class HumanTaskNodeExecutor {

    private HumanTaskNodeExecutor() {
    }

    public static NodeAction create(NodeSpec spec) {
        return create(spec, new CelExpressionEngine());
    }

    @SuppressWarnings("unchecked")
    public static NodeAction create(NodeSpec spec, CelExpressionEngine celEngine) {
        Map<String, Object> cfg = spec.config() == null ? Map.of() : spec.config();
        String outputChannel = str(cfg.get("output_channel"));
        String onRejectTarget = str(cfg.get("on_reject_target"));
        String interruptTypeRaw = str(cfg.get("interrupt_type"));
        InterruptType type = parseInterruptType(interruptTypeRaw);
        Map<String, Object> routingPolicy = cfg.get("routing_policy") instanceof Map<?, ?> m
                ? new LinkedHashMap<>((Map<String, Object>) m)
                : new LinkedHashMap<>(Map.of("mode", "SESSION_OWNER"));
        if (cfg.get("timeout_seconds") instanceof Number n && n.intValue() > 0) {
            routingPolicy.put("timeout_seconds", n.intValue());
        }
        String timeoutAction = str(cfg.get("timeout_action"));
        if (!timeoutAction.isEmpty()) {
            routingPolicy.put("timeout_action", timeoutAction.toUpperCase());
        }
        Map<String, Object> editableSchema = cfg.get("editable_schema") instanceof Map<?, ?> m
                ? (Map<String, Object>) m
                : Map.of();
        String titleExpr = str(cfg.get("title_expr"));
        CelExpressionEngine engine = celEngine == null ? new CelExpressionEngine() : celEngine;
        return (state, ctx) -> execute(
                spec.id(),
                type,
                titleExpr,
                routingPolicy,
                editableSchema,
                onRejectTarget,
                outputChannel,
                state,
                ctx,
                engine);
    }

    @SuppressWarnings("unchecked")
    private static NodeOutcome execute(
            String nodeId,
            InterruptType type,
            String titleExpr,
            Map<String, Object> routingPolicy,
            Map<String, Object> editableSchema,
            String onRejectTarget,
            String outputChannel,
            NodeStateView state,
            NodeContext ctx,
            CelExpressionEngine celEngine) {
        String interruptId = nodeId + ":" + ctx.taskId();
        Object resumeObj = ctx.resumePayloadFor(interruptId);
        if (resumeObj == null && !ctx.resumePayloads().isEmpty()) {
            resumeObj = ctx.resumePayloads().values().iterator().next();
        }
        if (resumeObj == null) {
            String resolvedTitle = resolveTitle(nodeId, titleExpr, state, celEngine);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("title", resolvedTitle);
            payload.put("node_id", nodeId);
            payload.put("state_snapshot", state.snapshot());
            if (routingPolicy.containsKey("timeout_seconds")) {
                payload.put("timeout_seconds", routingPolicy.get("timeout_seconds"));
            }
            if (routingPolicy.containsKey("timeout_action")) {
                payload.put("timeout_action", routingPolicy.get("timeout_action"));
            }
            if (!state.inputPayload().isEmpty()) {
                payload.put("input", state.inputPayload());
            }
            InterruptSpec interruptSpec = new InterruptSpec(interruptId, type, payload, editableSchema, routingPolicy);
            return new InterruptSignal(List.of(interruptSpec), Map.of());
        }
        Map<String, Object> decision = resumeObj instanceof Map<?, ?> map
                ? new LinkedHashMap<>((Map<String, Object>) map)
                : Map.of("value", resumeObj);
        String action = str(decision.get("action")).toUpperCase();
        Map<String, Object> writes = new LinkedHashMap<>();
        if (!outputChannel.isEmpty()) {
            writes.put(outputChannel, decision);
        }
        if (("REJECT".equals(action) || "REJECTED".equals(action)) && !onRejectTarget.isEmpty()) {
            return new Command(writes, onRejectTarget, GraphScope.CURRENT);
        }
        return new StateUpdate(writes);
    }

    private static String resolveTitle(
            String nodeId, String titleExpr, NodeStateView state, CelExpressionEngine celEngine) {
        if (titleExpr.isEmpty()) {
            return nodeId;
        }
        try {
            if (celEngine.validateAny(titleExpr).valid()) {
                Object evaluated = celEngine.evalAny(
                        titleExpr, state.snapshot(), state.inputPayload(), Map.of("node_id", nodeId));
                if (evaluated != null && !String.valueOf(evaluated).isBlank()) {
                    return String.valueOf(evaluated);
                }
            }
        } catch (RuntimeException ignored) {
            // 非 CEL 字面量标题回退为原始文本。
        }
        return titleExpr;
    }

    private static InterruptType parseInterruptType(String raw) {
        if (raw == null || raw.isBlank()) {
            return InterruptType.HUMAN_TASK;
        }
        try {
            return InterruptType.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return InterruptType.HUMAN_TASK;
        }
    }

    private static String str(Object value) {
        return value instanceof String s ? s.trim() : "";
    }
}
