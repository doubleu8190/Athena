package com.athena.graph.nodes;

import com.athena.common.Ids;
import com.athena.graph.artifact.ArtifactRef;
import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.graph.core.NodeAction;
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
        String runtime = cfg.get("runtime") instanceof String s && !s.isBlank() ? s.trim().toLowerCase() : "python";
        String scriptInline = cfg.get("script_inline") instanceof String s ? s : "";
        String outputChannel = cfg.get("output_channel") instanceof String s && !s.isBlank()
                ? s.trim()
                : "script_output";
        int timeoutSeconds = cfg.get("timeout_seconds") instanceof Number n ? Math.max(1, n.intValue()) : 15;
        return (state, ctx) -> {
            NodeExecutionServices services = NodeExecutionServices.current().orElse(null);
            if (services == null || services.sandboxClient() == null || scriptInline.isBlank()) {
                return new StateUpdate(Map.of(outputChannel, Map.of("status", "SKIPPED")));
            }
            SandboxExecutionClient client = services.sandboxClient();
            SandboxExecutionRequest req = new SandboxExecutionRequest(
                    Ids.newId("sbx"),
                    runtime,
                    "",
                    null,
                    scriptInline,
                    "{}",
                    Duration.ofSeconds(timeoutSeconds),
                    List.of());
            SandboxExecutionResult result = client.execute(req);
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
            return new StateUpdate(Map.of(outputChannel, out));
        };
    }
}
