package com.athena.graph.nodes;

import com.athena.common.Ids;
import com.athena.config.JacksonConfig;
import com.athena.graph.artifact.ArtifactRef;
import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.graph.core.NodeAction;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.declarative.GraphSpecModels.NodeSpec;
import com.athena.sandbox.SandboxExecutionClient;
import com.athena.sandbox.SandboxModels.SandboxExecutionRequest;
import com.athena.sandbox.SandboxModels.SandboxExecutionResult;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class SandboxScriptNodeExecutor {

    private SandboxScriptNodeExecutor() {
    }

    public static NodeAction create(NodeSpec spec) {
        Map<String, Object> cfg = spec.config() == null ? Map.of() : spec.config();
        String runtime = strOr(cfg.get("runtime"), "python").toLowerCase();
        String scriptInline = cfg.get("script_inline") instanceof String s ? s : "";
        String scriptRef = strOr(cfg.get("script_ref"), "");
        String inputChannel = strOr(cfg.get("input_channel"), "");
        String outputChannel = strOr(cfg.get("output_channel"), "script_output");
        int timeoutSeconds = cfg.get("timeout_seconds") instanceof Number n ? Math.max(1, n.intValue()) : 15;
        Integer memoryLimitMb = cfg.get("memory_limit_mb") instanceof Number n && n.intValue() > 0
                ? n.intValue()
                : null;
        return (state, ctx) -> execute(
                runtime,
                scriptInline,
                scriptRef,
                inputChannel,
                outputChannel,
                timeoutSeconds,
                memoryLimitMb,
                state,
                ctx);
    }

    private static StateUpdate execute(
            String runtime,
            String scriptInline,
            String scriptRef,
            String inputChannel,
            String outputChannel,
            int timeoutSeconds,
            Integer memoryLimitMb,
            NodeStateView state,
            NodeContext ctx) {
        NodeExecutionServices services = NodeExecutionServices.current().orElse(null);
        if (services == null || services.sandboxClient() == null) {
            return new StateUpdate(Map.of(outputChannel, Map.of("status", "SKIPPED")));
        }
        String script = resolveScript(scriptInline, scriptRef, ctx);
        if (script.isBlank()) {
            return new StateUpdate(Map.of(outputChannel, Map.of("status", "SKIPPED")));
        }
        SandboxExecutionClient client = services.sandboxClient();
        SandboxExecutionRequest req = new SandboxExecutionRequest(
                Ids.newId("sbx"),
                runtime,
                "",
                null,
                script,
                serializeInput(inputChannel, state),
                Duration.ofSeconds(timeoutSeconds),
                List.of(),
                ctx.taskId(),
                memoryLimitMb);
        SandboxExecutionResult result = client.execute(req);
        return new StateUpdate(Map.of(outputChannel, buildResultPayload(result, ctx)));
    }

    private static Map<String, Object> buildResultPayload(
            SandboxExecutionResult result, NodeContext ctx) {
        String rawOutput = result.output() == null ? "" : result.output();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("exit_code", result.exitCode());
        out.put("timed_out", result.timedOut());
        out.put("truncated", result.truncated());
        byte[] bytes = rawOutput.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > GraphArtifactStore.DEFAULT_OFFLOAD_THRESHOLD_BYTES
                && ctx.artifactStore() != null) {
            ArtifactRef ref = ctx.artifactStore().storeText(
                    ctx.threadId(), rawOutput, "text/plain", GraphArtifactStore.DEFAULT_SUMMARY_MAX_CHARS);
            out.put("artifact_ref", ref);
            out.put("output", ref.summary());
        } else {
            out.put("output", rawOutput);
        }
        return out;
    }

    private static String strOr(Object value, String fallback) {
        return value instanceof String s && !s.isBlank() ? s.trim() : fallback;
    }

    private static String resolveScript(String scriptInline, String scriptRef, NodeContext ctx) {
        if (scriptInline != null && !scriptInline.isBlank()) {
            return scriptInline;
        }
        if (scriptRef == null || scriptRef.isBlank()) {
            return "";
        }
        if (ctx.artifactStore() != null) {
            try {
                return ctx.artifactStore().readText(ctx.threadId(), scriptRef).orElse("");
            } catch (RuntimeException ignored) {
                // 回退为空脚本。
            }
        }
        return "";
    }

    private static String serializeInput(String inputChannel, NodeStateView state) {
        Object payload = !inputChannel.isEmpty() ? state.get(inputChannel) : state.inputPayload();
        if (payload == null) {
            return "{}";
        }
        if (payload instanceof String s && !s.isBlank()) {
            return s;
        }
        try {
            return JacksonConfig.sharedJsonMapper().writeValueAsString(payload);
        } catch (Exception e) {
            return "{}";
        }
    }
}
