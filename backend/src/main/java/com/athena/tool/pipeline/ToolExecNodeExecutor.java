package com.athena.tool.pipeline;

import com.athena.config.JacksonConfig;
import com.athena.graph.core.InterruptSignal;
import com.athena.graph.core.NodeAction;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeOutcome;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.declarative.GraphSpecModels.NodeSpec;
import com.athena.tool.pipeline.ToolResumeSupport.ResolvedToolResume;
import com.athena.tool.pipeline.ToolResumeSupport.TerminalDecision;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class ToolExecNodeExecutor {

    private ToolExecNodeExecutor() {}

    public static NodeAction create(NodeSpec spec) {
        Map<String, Object> cfg = spec.config() == null ? Map.of() : spec.config();
        String outputChannel =
                cfg.get("output_channel") instanceof String s && !s.isBlank()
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

        ToolNodeRuntime runtime = ctx.extension(ToolNodeRuntime.class).orElse(null);
        if (runtime != null
                && runtime.toolExecutionPipeline() != null
                && runtime.toolInvocationResolver() != null
                && !toolId.isEmpty()) {
            return executeWithRuntime(
                    nodeId, outputChannel, state, ctx, runtime, toolId, callId, argsJson, seq);
        }

        Map<String, Object> fallback = new LinkedHashMap<>(input);
        fallback.put("node_id", nodeId);
        fallback.put("status", "COMPLETED");
        return new StateUpdate(Map.of(outputChannel, fallback));
    }

    private static NodeOutcome executeWithRuntime(
            String nodeId,
            String outputChannel,
            NodeStateView state,
            NodeContext ctx,
            ToolNodeRuntime runtime,
            String toolId,
            String callId,
            String argsJson,
            int seq) {
        String effectiveCallId = callId.isEmpty() ? ctx.taskId() : callId;
        ToolNodeRuntime.ToolCallInput callInput =
                new ToolNodeRuntime.ToolCallInput(effectiveCallId, toolId, argsJson, seq);
        ToolInvocation base = runtime.toolInvocationResolver().resolve(callInput, ctx);
        ResolvedToolResume resume =
                ToolResumeSupport.resolve(base, ctx, seq, toolId, effectiveCallId);
        if (resume.terminalDecision() != TerminalDecision.NONE) {
            return buildRejectedOutcome(nodeId, outputChannel, toolId, effectiveCallId);
        }

        CircuitBreakerState cbState =
                state.get(CircuitBreakerChannel.DEFAULT_NAME) instanceof CircuitBreakerState cb
                        ? cb
                        : CircuitBreakerState.empty();
        ToolInvocation invocation = resume.invocation().withCircuitBreakerState(cbState);
        ToolExecutionOutcome outcome = runtime.toolExecutionPipeline().execute(invocation);
        return switch (outcome) {
            case ToolExecutionOutcome.Completed completed ->
                    buildResultOutcome(
                            nodeId,
                            outputChannel,
                            state,
                            toolId,
                            effectiveCallId,
                            completed.result());
            case ToolExecutionOutcome.Interrupted interrupted ->
                    new InterruptSignal(List.of(interrupted.interruptSpec()), Map.of());
        };
    }

    private static NodeOutcome buildRejectedOutcome(
            String nodeId,
            String outputChannel,
            String toolId,
            String callId) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("node_id", nodeId);
        out.put("tool_id", toolId);
        out.put("call_id", callId);
        out.put("success", false);
        out.put("status", "REJECTED");
        out.put("output", "工具调用已被审批拒绝: " + toolId);
        out.put("error_code", "approval_rejected");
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
