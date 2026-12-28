package com.athena.run.graph;

import com.athena.common.Ids;
import com.athena.config.JacksonConfig;
import com.athena.graph.artifact.ArtifactRef;
import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.graph.core.NodeAction;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.declarative.CelExpressionEngine;
import com.athena.graph.declarative.DeclarativeNodeHandlerProvider;
import com.athena.graph.declarative.GraphSpecModels.NodeSpec;
import com.athena.sandbox.SandboxExecutionClient;
import com.athena.sandbox.SandboxModels.SandboxExecutionRequest;
import com.athena.sandbox.SandboxModels.SandboxExecutionResult;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

/**
 * 声明式 {@code sandbox_script_node} 节点的处理器提供方，负责在隔离沙箱中执行脚本并将大输出卸载为 Artifact。
 */
@Component
public class SandboxScriptNodeHandlerProvider implements DeclarativeNodeHandlerProvider {

    public static final String NODE_TYPE = "sandbox_script_node";

    private static final Logger log = LoggerFactory.getLogger(SandboxScriptNodeHandlerProvider.class);

    private final SandboxExecutionClient sandboxClient;

    @Autowired
    public SandboxScriptNodeHandlerProvider(SandboxExecutionClient sandboxClient) {
        this.sandboxClient = sandboxClient;
    }

    @Override
    public String nodeType() {
        return NODE_TYPE;
    }

    @Override
    public NodeAction create(NodeSpec spec, CelExpressionEngine celEngine) {
        Map<String, Object> cfg = spec.config() == null ? Map.of() : spec.config();
        ScriptExecutionConfig config = parseConfig(cfg);
        return (state, ctx) -> execute(config, state, ctx);
    }

    private static ScriptExecutionConfig parseConfig(Map<String, Object> cfg) {
        String runtime = strOr(cfg.get("runtime"), "python").toLowerCase();
        String scriptInline = cfg.get("script_inline") instanceof String s ? s : "";
        String scriptRef = strOr(cfg.get("script_ref"), "");
        String inputChannel = strOr(cfg.get("input_channel"), "");
        String outputChannel = strOr(cfg.get("output_channel"), "script_output");
        int timeoutSeconds = cfg.get("timeout_seconds") instanceof Number n ? Math.max(1, n.intValue()) : 15;
        Integer memoryLimitMb = cfg.get("memory_limit_mb") instanceof Number n && n.intValue() > 0
                ? n.intValue()
                : null;
        return new ScriptExecutionConfig(
                runtime,
                scriptInline,
                scriptRef,
                inputChannel,
                outputChannel,
                timeoutSeconds,
                memoryLimitMb);
    }

    private StateUpdate execute(ScriptExecutionConfig config, NodeStateView state, NodeContext ctx) {
        if (sandboxClient == null) {
            return new StateUpdate(Map.of(config.outputChannel(), Map.of("status", "SKIPPED")));
        }
        String script = resolveScript(config.scriptInline(), config.scriptRef(), ctx);
        if (script.isBlank()) {
            return new StateUpdate(Map.of(config.outputChannel(), Map.of("status", "SKIPPED")));
        }
        SandboxExecutionRequest req = new SandboxExecutionRequest(
                Ids.newId("sbx"),
                config.runtime(),
                "",
                null,
                script,
                serializeInput(config.inputChannel(), state),
                Duration.ofSeconds(config.timeoutSeconds()),
                List.of(),
                ctx.taskId(),
                config.memoryLimitMb());
        SandboxExecutionResult result = sandboxClient.execute(req);
        return new StateUpdate(Map.of(config.outputChannel(), buildResultPayload(result, ctx)));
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
            } catch (RuntimeException e) {
                log.warn("sandbox_script_ref_read_failed ref={} err={}", scriptRef, e.getMessage());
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
            // 输入载荷无法序列化为 JSON 时降级为空对象，避免阻塞沙箱脚本执行。
            log.warn("sandbox_script_input_serialize_failed channel={} err={}", inputChannel, e.getMessage());
            return "{}";
        }
    }

    private record ScriptExecutionConfig(
            String runtime,
            String scriptInline,
            String scriptRef,
            String inputChannel,
            String outputChannel,
            int timeoutSeconds,
            @Nullable Integer memoryLimitMb) {
    }
}
