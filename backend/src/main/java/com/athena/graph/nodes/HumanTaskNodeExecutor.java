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
import com.athena.graph.runtime.IdempotencyScope.PrefixedKeySpec;

import org.springframework.lang.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class HumanTaskNodeExecutor {

    private static final String CFG_EDITED_CHANNEL_MAPPING = "edited_channel_mapping";
    private static final String KEY_EDITED_ARGUMENTS = "edited_arguments";
    private static final String KEY_ACTION = "action";
    private static final String KEY_DECISION = "decision";
    private static final String ACTION_REJECT = "REJECT";
    private static final String ACTION_REJECTED = "REJECTED";
    private static final String DOMAIN_HUMAN_TASK = "human_task";
    private static final String TICKET_PREFIX = "tkt_";
    private static final int TICKET_HASH_LENGTH = 24;

    private HumanTaskNodeExecutor() {}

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
        Map<String, Object> editableSchema =
                cfg.get("editable_schema") instanceof Map<?, ?> m
                        ? (Map<String, Object>) m
                        : Map.of();
        Map<String, String> editedChannelMapping =
                extractStringMap(cfg.get(CFG_EDITED_CHANNEL_MAPPING));
        String titleExpr = str(cfg.get("title_expr"));
        HumanTaskConfig config =
                new HumanTaskConfig(
                        spec.id(),
                        type,
                        titleExpr,
                        editableSchema,
                        editedChannelMapping,
                        onRejectTarget,
                        outputChannel);
        CelExpressionEngine engine = celEngine == null ? new CelExpressionEngine() : celEngine;
        return (state, ctx) -> execute(config, state, ctx, engine);
    }

    @SuppressWarnings("unchecked")
    private static NodeOutcome execute(
            HumanTaskConfig config,
            NodeStateView state,
            NodeContext ctx,
            CelExpressionEngine celEngine) {
        String interruptId = interruptIdFor(ctx);
        Object resumeObj = ctx.resumePayloadFor(interruptId);
        if (resumeObj == null && !ctx.resumePayloads().isEmpty()) {
            resumeObj = ctx.resumePayloads().values().iterator().next();
        }
        if (resumeObj == null) {
            String resolvedTitle =
                    resolveTitle(config.nodeId(), config.titleExpr(), state, celEngine);
            Map<String, Object> snapshot = state.snapshot();
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("title", resolvedTitle);
            payload.put("node_id", config.nodeId());
            payload.put("state_snapshot", snapshot);
            projectEditableFieldsToPayload(
                    payload, snapshot, config.type(), config.editableSchema());
            if (!state.inputPayload().isEmpty()) {
                payload.put("input", state.inputPayload());
            }
            InterruptSpec interruptSpec =
                    new InterruptSpec(interruptId, config.type(), payload, config.editableSchema());
            return new InterruptSignal(List.of(interruptSpec), Map.of());
        }
        Map<String, Object> decision =
                resumeObj instanceof Map<?, ?> map
                        ? new LinkedHashMap<>((Map<String, Object>) map)
                        : Map.of("value", resumeObj);
        String action = str(decision.get(KEY_ACTION)).toUpperCase();
        if (action.isEmpty()) {
            action = str(decision.get(KEY_DECISION)).toUpperCase();
        }
        Map<String, Object> writes = new LinkedHashMap<>();
        if (!config.outputChannel().isEmpty()) {
            writes.put(config.outputChannel(), decision);
        }
        if ((ACTION_REJECT.equals(action) || ACTION_REJECTED.equals(action))
                && !config.onRejectTarget().isEmpty()) {
            return new Command(writes, config.onRejectTarget(), GraphScope.CURRENT);
        }
        applyEditedChannelMappings(decision, config.editedChannelMapping(), writes);
        return new StateUpdate(writes);
    }

    static String interruptIdFor(NodeContext ctx) {
        return ctx.idempotencyScope()
                .derivePrefixedKey(
                        new PrefixedKeySpec(
                                TICKET_PREFIX, DOMAIN_HUMAN_TASK, ctx.runId(), TICKET_HASH_LENGTH));
    }

    private static void projectEditableFieldsToPayload(
            Map<String, Object> payload,
            Map<String, Object> snapshot,
            InterruptType type,
            Map<String, Object> editableSchema) {
        if (snapshot == null || snapshot.isEmpty()) {
            return;
        }
        if (type == InterruptType.PLAN_REVIEW && !payload.containsKey("plan")) {
            Object planValue = snapshot.get("plan");
            if (isPresentValue(planValue)) {
                payload.put("plan", planValue);
            }
        }
        if (editableSchema.get("properties") instanceof Map<?, ?> properties) {
            properties
                    .keySet()
                    .forEach(rawKey -> {
                        if (rawKey == null) {
                            return;
                        }
                        String key = String.valueOf(rawKey).trim();
                        if (key.isEmpty() || payload.containsKey(key)) {
                            return;
                        }
                        Object value = snapshot.get(key);
                        if (isPresentValue(value)) {
                            payload.put(key, value);
                        }
                    });
        }
    }

    private static void applyEditedChannelMappings(
            Map<String, Object> decision, Map<String, String> mapping, Map<String, Object> writes) {
        if (mapping.isEmpty()) {
            return;
        }
        Map<?, ?> editedArgs =
                decision.get(KEY_EDITED_ARGUMENTS) instanceof Map<?, ?> map ? map : Map.of();
        mapping.forEach((sourceField, targetChannel) -> {
            Object value =
                    editedArgs.containsKey(sourceField)
                            ? editedArgs.get(sourceField)
                            : decision.get(sourceField);
            if (isPresentValue(value)) {
                writes.put(targetChannel, value);
            }
        });
    }

    private static boolean isPresentValue(@Nullable Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof String s) {
            return !s.isBlank();
        }
        return true;
    }

    private static Map<String, String> extractStringMap(@Nullable Object raw) {
        if (!(raw instanceof Map<?, ?> map) || map.isEmpty()) {
            return Map.of();
        }
        Map<String, String> result = new LinkedHashMap<>();
        map.forEach((key, value) -> {
            if (key == null || !(value instanceof String s) || s.isBlank()) {
                return;
            }
            String trimmedKey = String.valueOf(key).trim();
            if (!trimmedKey.isEmpty()) {
                result.put(trimmedKey, s.trim());
            }
        });
        return result;
    }

    private static String resolveTitle(
            String nodeId, String titleExpr, NodeStateView state, CelExpressionEngine celEngine) {
        if (titleExpr.isEmpty()) {
            return nodeId;
        }
        try {
            if (celEngine.validateAny(titleExpr).valid()) {
                Object evaluated =
                        celEngine.evalAny(
                                titleExpr,
                                state.snapshot(),
                                state.inputPayload(),
                                Map.of("node_id", nodeId));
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

    private record HumanTaskConfig(
            String nodeId,
            InterruptType type,
            String titleExpr,
            Map<String, Object> editableSchema,
            Map<String, String> editedChannelMapping,
            String onRejectTarget,
            String outputChannel) {}
}
