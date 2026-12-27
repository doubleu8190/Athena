package com.athena.graph.nodes;

import com.athena.graph.core.NodeAction;
import com.athena.graph.core.NodeOutcome;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.core.Send;
import com.athena.graph.core.SendBatch;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.declarative.GraphSpecModels.NodeSpec;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class ToolRouterNodeExecutor {

    private ToolRouterNodeExecutor() {
    }

    public static NodeAction create(NodeSpec spec) {
        Map<String, Object> cfg = spec.config() == null ? Map.of() : spec.config();
        String inputChannel = cfg.get("input_channel") instanceof String s && !s.isBlank()
                ? s.trim()
                : "pending_tool_calls";
        String targetNode = cfg.get("target_node") instanceof String s && !s.isBlank()
                ? s.trim()
                : "tool_exec";
        return (state, ctx) -> routeTools(
                inputChannel, targetNode, state, ctx.effectivePolicy().budget().maxFanOut());
    }

    private static NodeOutcome routeTools(
            String inputChannel, String targetNode, NodeStateView state, int maxFanOut) {
        Object raw = state.get(inputChannel);
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return new StateUpdate(Map.of());
        }
        int limit = Math.min(list.size(), Math.max(1, maxFanOut));
        List<Send> sends = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            Map<String, Object> payload = new LinkedHashMap<>();
            if (list.get(i) instanceof Map<?, ?> map) {
                map.forEach((k, v) -> payload.put(String.valueOf(k), v));
            }
            payload.put("seq", i);
            sends.add(new Send(targetNode, payload));
        }
        return new SendBatch(sends, Map.of());
    }
}
