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
import com.athena.graph.declarative.GraphSpecModels.NodeSpec;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class HumanTaskNodeExecutor {

    private HumanTaskNodeExecutor() {
    }

    @SuppressWarnings("unchecked")
    public static NodeAction create(NodeSpec spec) {
        Map<String, Object> cfg = spec.config() == null ? Map.of() : spec.config();
        String outputChannel = str(cfg.get("output_channel"));
        String onRejectTarget = str(cfg.get("on_reject_target"));
        String interruptTypeRaw = str(cfg.get("interrupt_type"));
        InterruptType type = parseInterruptType(interruptTypeRaw);
        Map<String, Object> routingPolicy = cfg.get("routing_policy") instanceof Map<?, ?> m
                ? (Map<String, Object>) m
                : Map.of("mode", "SESSION_OWNER");
        Map<String, Object> editableSchema = cfg.get("editable_schema") instanceof Map<?, ?> m
                ? (Map<String, Object>) m
                : Map.of();
        String title = str(cfg.get("title_expr"));
        return (state, ctx) -> execute(
                spec.id(), type, title, routingPolicy, editableSchema, onRejectTarget, outputChannel, state, ctx);
    }

    @SuppressWarnings("unchecked")
    private static NodeOutcome execute(
            String nodeId,
            InterruptType type,
            String title,
            Map<String, Object> routingPolicy,
            Map<String, Object> editableSchema,
            String onRejectTarget,
            String outputChannel,
            NodeStateView state,
            NodeContext ctx) {
        String interruptId = nodeId + ":" + ctx.taskId();
        Object resumeObj = ctx.resumePayloadFor(interruptId);
        if (resumeObj == null && !ctx.resumePayloads().isEmpty()) {
            resumeObj = ctx.resumePayloads().values().iterator().next();
        }
        if (resumeObj == null) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("title", title.isEmpty() ? nodeId : title);
            payload.put("node_id", nodeId);
            payload.put("state_snapshot", state.snapshot());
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
