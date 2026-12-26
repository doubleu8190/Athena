package com.athena.graph.nodes;

import com.athena.config.JacksonConfig;
import com.athena.graph.middleware.tool.CircuitBreakerChannel;
import com.athena.graph.middleware.tool.CircuitBreakerState;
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
import com.athena.graph.middleware.tool.ToolResumeSupport;
import com.athena.graph.middleware.tool.ToolResumeSupport.ResolvedToolResume;
import com.athena.graph.middleware.tool.ToolResumeSupport.TerminalDecision;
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
            return executeWithServices(nodeId, outputChannel, state, ctx, services, toolId, callId, argsJson, seq);
        }

        Map<String, Object> fallback = new LinkedHashMap<>(input);
        fallback.put("node_id", nodeId);
        fallback.put("status", "COMPLETED");
        return new StateUpdate(Map.of(outputChannel, fallback));
    }

    private static NodeOutcome executeWithServices(
            String nodeId,
            String outputChannel,
            NodeStateView state,
            NodeContext ctx,
            NodeExecutionServices services,
            String toolId,
            String callId,
            String argsJson,
            int seq) {
        LlmToolCall call = new LlmToolCall(
                callId.isEmpty() ? ctx.taskId() : callId, toolId, argsJson);
        ToolInvocation base = services.toolInvocationBuilder().build(call, seq, ctx);
        ResolvedToolResume resume = ToolResumeSupport.resolve(base, ctx, seq, call.name(), call.id());
        if (resume.terminalDecision() != TerminalDecision.NONE) {
            return buildTerminalOutcome(nodeId, outputChannel, toolId, call.id(), resume.terminalDecision());
        }

        CircuitBreakerState cbState = state.get(CircuitBreakerChannel.DEFAULT_NAME) instanceof CircuitBreakerState cb
                ? cb
                : CircuitBreakerState.empty();
        ToolInvocation invocation = resume.invocation().withCircuitBreakerState(cbState);
        try {
            ToolInvocationResult result = services.toolInterceptorChain().execute(invocation);
            return buildResultOutcome(nodeId, outputChannel, state, toolId, call.id(), result);
        } catch (ToolApprovalInterruptException e) {
            return new InterruptSignal(List.of(e.interruptSpec()), Map.of());
        }
    }

    private static NodeOutcome buildTerminalOutcome(
            String nodeId, String outputChannel, String toolId, String callId, TerminalDecision decision) {
        boolean expired = decision == TerminalDecision.EXPIRED;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("node_id", nodeId);
        out.put("tool_id", toolId);
        out.put("call_id", callId);
        out.put("success", false);
        out.put("status", expired ? "EXPIRED" : "REJECTED");
        out.put("output", expired ? "工具调用审批已超时过期: " + toolId : "工具调用已被审批拒绝: " + toolId);
        out.put("error_code", expired ? "approval_expired" : "approval_rejected");
        return new StateUpdate(Map.of(outputChannel, out));
    }

    private static NodeOutcome buildResultOutcome(
            String nodeId,
            String outputChannel,
            NodeStateView state,
            String toolId,
            String callId,
            ToolInvocationResult result) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("node_id", nodeId);
        out.put("tool_id", toolId);
        out.put("call_id", callId);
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
        Map<String, Object> writes = new LinkedHashMap<>();
        writes.put(outputChannel, out);
        if (result.circuitBreakerDelta() != null
                && state.get(CircuitBreakerChannel.DEFAULT_NAME) instanceof CircuitBreakerState) {
            writes.put(CircuitBreakerChannel.DEFAULT_NAME, result.circuitBreakerDelta());
        }
        return new StateUpdate(writes);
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
