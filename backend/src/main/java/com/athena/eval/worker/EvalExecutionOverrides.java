package com.athena.eval.worker;

import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.athena.run.worker.RunExecutionOptions;
import com.athena.run.worker.RunExecutionOptions.ModelOptions;
import com.athena.run.worker.RunExecutionOptions.PromptOptions;
import com.athena.run.worker.RunExecutionOptions.RetrievalOptions;
import com.athena.run.worker.RunExecutionOptions.ToolOptions;
import com.athena.run.worker.ToolExecutionBridge.ToolInterceptor;
import com.athena.web.DomainException;
import java.util.List;
import java.util.Set;
import java.util.function.IntPredicate;
import org.springframework.http.HttpStatus;

public final class EvalExecutionOverrides {

    private static final Set<String> VALID_REASONING_EFFORTS = Set.of("none", "minimal", "low", "medium", "high",
            "xhigh");
    public static final Set<String> VALID_TOOL_EXECUTION_MODES = Set.of(
            "MOCK_EXTERNAL", "READ_ONLY_LIVE", "LIVE_WITH_MOCK");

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
                allowToolBatch);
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
        if (config.reasoningEffort() != null
                && !VALID_REASONING_EFFORTS.contains(config.reasoningEffort())) {
            throw invalid();
        }
        if (config.toolExecutionMode() != null
                && !VALID_TOOL_EXECUTION_MODES.contains(config.toolExecutionMode())) {
            throw invalid();
        }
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
