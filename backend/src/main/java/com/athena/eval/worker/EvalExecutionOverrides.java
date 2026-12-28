package com.athena.eval.worker;

import com.athena.eval.model.EvalRunModels.CompactionPolicyOverride;
import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.athena.conversation.context.CompactionPolicy;
import com.athena.run.worker.RunExecutionOptions;
import com.athena.run.worker.RunExecutionOptions.ModelOptions;
import com.athena.run.worker.RunExecutionOptions.PromptOptions;
import com.athena.tool.runtime.RetrievalOptions;
import com.athena.tool.runtime.ToolExecutionBridge.ToolInterceptor;
import com.athena.tool.runtime.ToolOptions;
import com.athena.web.DomainException;
import java.util.List;
import java.util.Set;
import java.util.function.IntPredicate;
import org.springframework.http.HttpStatus;

public final class EvalExecutionOverrides {

    private EvalExecutionOverrides() {
    }

    static RunExecutionOptions build(
            ExecutionOverrides config, ToolInterceptor interceptor, IntPredicate allowToolBatch) {
        ExecutionOverrides safe = config != null ? config : ExecutionOverrides.EMPTY;
        Set<String> skills = toUnmodifiableSet(safe.skillIds());
        return new RunExecutionOptions(
                new ModelOptions(
                        safe.maxTokens(),
                        safe.temperature(),
                        safe.topP(),
                        safe.reasoningEffort()),
                new PromptOptions(
                        safe.systemPromptOverride(),
                        safe.projectInstructionsOverride(),
                        skills),
                new ToolOptions(
                        skills,
                        toUnmodifiableSet(safe.mcpServerIds()),
                        toUnmodifiableSet(safe.subagentIds()),
                        new RetrievalOptions(
                                safe.topK(), safe.rerankEnabled(), safe.scoreThreshold()),
                        interceptor),
                allowToolBatch,
                resolveCompactionPolicy(safe.compactionPolicy()));
    }

    static CompactionPolicy resolveCompactionPolicy(CompactionPolicyOverride override) {
        if (override == null || (override.triggerRatio() == null && override.targetRatio() == null)) {
            return null;
        }
        CompactionPolicy base = CompactionPolicy.defaults();
        double trigger = override.triggerRatio() != null ? override.triggerRatio() : base.triggerRatio();
        double target = override.targetRatio() != null ? override.targetRatio() : base.targetRatio();
        if (trigger <= 0.0 || trigger >= 1.0 || target <= 0.0 || target >= trigger) {
            throw invalid();
        }
        return new CompactionPolicy(
                base.contextWindowTokens(),
                trigger,
                target,
                base.microOffloadThresholdBytes(),
                base.minRecentEntries());
    }

    public static void validate(ExecutionOverrides config) {
        if (config == null) {
            return;
        }
        validateDoubleRange(config.temperature(), 0.0, 2.0);
        validateDoubleRange(config.topP(), 0.0, 1.0);
        validateDoubleRange(config.scoreThreshold(), 0.0, 1.0);
        if (config.maxTokens() != null && config.maxTokens() < 1) {
            throw invalid();
        }
        if (config.topK() != null && (config.topK() < 1 || config.topK() > 20)) {
            throw invalid();
        }
        validateIdList(config.skillIds());
        validateIdList(config.mcpServerIds());
        validateIdList(config.subagentIds());
        resolveCompactionPolicy(config.compactionPolicy());
        validateIsolatedEnvironment(config);
    }

    public static java.util.Map<String, Object> resolveRuntimeRouting(ExecutionOverrides config) {
        if (config == null) {
            return java.util.Map.of();
        }
        java.util.Map<String, Object> routing = new java.util.LinkedHashMap<>();
        if (config.toolExecutionMode() != null) {
            routing.put("eval_tool_execution_mode", config.toolExecutionMode().value());
        }
        var env = config.isolatedEnvironment();
        if (env != null) {
            if (env.databaseSchema() != null && !env.databaseSchema().isBlank()) {
                routing.put("eval_isolated_db_schema", env.databaseSchema().trim());
            }
            if (env.sandboxEndpoint() != null && !env.sandboxEndpoint().isBlank()) {
                routing.put("eval_isolated_sandbox_endpoint", env.sandboxEndpoint().trim());
            }
            if (!env.mcpServerEndpointOverrides().isEmpty()) {
                routing.put("eval_isolated_mcp_endpoints", env.mcpServerEndpointOverrides());
            }
        }
        return routing;
    }

    private static void validateIsolatedEnvironment(ExecutionOverrides config) {
        var env = config.isolatedEnvironment();
        if (env == null) {
            return;
        }
        if (env.databaseSchema() != null && !env.databaseSchema().isBlank()
                && !env.databaseSchema().trim().matches("^[a-zA-Z0-9_]{1,63}$")) {
            throw invalid();
        }
        if (env.sandboxEndpoint() != null && !env.sandboxEndpoint().isBlank()
                && !isHttpUrl(env.sandboxEndpoint().trim())) {
            throw invalid();
        }
        for (java.util.Map.Entry<String, String> entry : env.mcpServerEndpointOverrides().entrySet()) {
            if (entry.getKey() == null || entry.getKey().isBlank()
                    || entry.getValue() == null || !isHttpUrl(entry.getValue().trim())) {
                throw invalid();
            }
        }
    }

    private static boolean isHttpUrl(String url) {
        return url.startsWith("http://") || url.startsWith("https://");
    }

    private static Set<String> toUnmodifiableSet(List<String> values) {
        return values != null ? Set.copyOf(values) : null;
    }

    private static void validateDoubleRange(Double value, double min, double max) {
        if (value != null && (!Double.isFinite(value) || value < min || value > max)) {
            throw invalid();
        }
    }

    private static void validateIdList(List<String> ids) {
        if (ids != null && ids.stream().anyMatch(id -> id == null || id.isBlank())) {
            throw invalid();
        }
    }

    private static DomainException invalid() {
        return new DomainException(
                HttpStatus.UNPROCESSABLE_ENTITY, "eval_execution_overrides_invalid");
    }
}
