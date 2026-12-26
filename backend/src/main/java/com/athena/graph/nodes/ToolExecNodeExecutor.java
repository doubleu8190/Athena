package com.athena.graph.nodes;

import com.athena.config.JacksonConfig;
import com.athena.graph.core.InterruptSignal;
import com.athena.graph.core.NodeAction;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeOutcome;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.declarative.GraphSpecModels.NodeSpec;
import com.athena.graph.middleware.tool.ToolApprovalInterruptException;
import com.athena.graph.middleware.tool.ToolInvocation;
import com.athena.graph.middleware.tool.ToolInvocationResult;
import com.athena.llm.client.LlmToolCall;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class ToolExecNodeExecutor {

    private ToolExecNodeExecutor() {
    }

    public static NodeAction create(NodeSpec spec) {
        Map<String, Object> cfg = spec.config() == null ? Map.of() : spec.config();
        String outputChannel = cfg.get("output_channel") instanceof String s && !s.isBlank()
                ? s.trim()
                : "tool_results";
        return (state, ctx) -> execute(spec.id(), outputChannel, state, ctx);
    }

    private static NodeOutcome execute(
            String nodeId, String outputChannel, NodeStateView state, NodeContext ctx) {
        Map<String, Object> input = state.inputPayload();
        String toolId = str(input.get("tool_id"));
        String callId = str(input.get("call_id"));
        String argsJson = resolveArgsJson(input);
        int seq = input.get("seq") instanceof Number n ? n.intValue() : 0;

        NodeExecutionServices services = NodeExecutionServices.current().orElse(null);
        if (services != null
                && services.toolInterceptorChain() != null
                && services.toolInvocationBuilder() != null
                && !toolId.isEmpty()) {
            LlmToolCall call = new LlmToolCall(
                    callId.isEmpty() ? ctx.taskId() : callId, toolId, argsJson);
            ToolInvocation invocation = services.toolInvocationBuilder().build(call, seq, ctx);
            try {
                ToolInvocationResult result = services.toolInterceptorChain().execute(invocation);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("node_id", nodeId);
                out.put("tool_id", toolId);
                out.put("call_id", call.id());
                out.put("success", result.success());
                out.put("status", result.success() ? "COMPLETED" : "FAILED");
                out.put("output", result.outputText());
                if (result.errorCode() != null) {
                    out.put("error_code", result.errorCode());
                }
                if (result.artifactRef() != null) {
                    out.put("artifact_ref", result.artifactRef());
                }
                out.put("duration_ms", result.durationMs());
                return new StateUpdate(Map.of(outputChannel, out));
            } catch (ToolApprovalInterruptException e) {
                return new InterruptSignal(List.of(e.interruptSpec()), Map.of());
            }
        }

        Map<String, Object> fallback = new LinkedHashMap<>(input);
        fallback.put("node_id", nodeId);
        fallback.put("status", "COMPLETED");
        return new StateUpdate(Map.of(outputChannel, fallback));
    }

    private static String resolveArgsJson(Map<String, Object> input) {
        if (input.get("arguments_json") instanceof String s && !s.isBlank()) {
            return s;
        }
        if (input.get("arguments") instanceof Map<?, ?> map) {
            try {
                return JacksonConfig.sharedJsonMapper().writeValueAsString(map);
            } catch (Exception ignored) {
                return "{}";
            }
        }
        return "{}";
    }

    private static String str(Object value) {
        return value instanceof String s ? s.trim() : "";
    }
}
