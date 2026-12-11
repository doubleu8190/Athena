package com.athena.eval.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 评测运行任务（EvalRun）强类型配置与汇总指标模型（映射 eval_runs 表的 4 个 JSONB 字段）。
 */
public final class EvalRunModels {

    private EvalRunModels() {
    }

    /**
     * 评测执行覆写配置（映射 execution_overrides_json）。
     * 注意：skillIds / mcpServerIds / subagentIds 保留 null（不覆盖）与空列表（显式禁止全部）的语义差异。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ExecutionOverrides(
            String modelProfileId,
            @DecimalMin("0.0") @DecimalMax("2.0") Double temperature,
            @DecimalMin("0.0") @DecimalMax("1.0") Double topP,
            @Min(1) Integer maxTokens,
            @Pattern(regexp = "^(none|minimal|low|medium|high|xhigh)$", message = "reasoning_effort must be none, minimal, low, medium, high, or xhigh") String reasoningEffort,
            String systemPromptOverride,
            String projectInstructionsOverride,
            List<@NotBlank String> skillIds,
            List<@NotBlank String> mcpServerIds,
            List<@NotBlank String> subagentIds,
            @Min(1) @Max(20) Integer topK,
            Boolean rerankEnabled,
            @DecimalMin("0.0") @DecimalMax("1.0") Double scoreThreshold,
            @Pattern(regexp = "^(MOCK_EXTERNAL|READ_ONLY_LIVE|LIVE_WITH_MOCK)$", message = "tool_execution_mode must be MOCK_EXTERNAL, READ_ONLY_LIVE, or LIVE_WITH_MOCK") String toolExecutionMode) {

        public static final ExecutionOverrides EMPTY = new ExecutionOverrides(
                null, null, null, null, null, null, null, null, null, null, null, null,
                null, null);

        public ExecutionOverrides(
                String modelProfileId,
                Double temperature,
                Double topP,
                Integer maxTokens,
                String reasoningEffort,
                String systemPromptOverride,
                String projectInstructionsOverride,
                List<String> skillIds,
                List<String> mcpServerIds,
                List<String> subagentIds,
                Integer topK,
                Boolean rerankEnabled,
                Double scoreThreshold) {
            this(
                    modelProfileId,
                    temperature,
                    topP,
                    maxTokens,
                    reasoningEffort,
                    systemPromptOverride,
                    projectInstructionsOverride,
                    skillIds,
                    mcpServerIds,
                    subagentIds,
                    topK,
                    rerankEnabled,
                    scoreThreshold,
                    null);
        }

        public ExecutionOverrides {
            modelProfileId = normalizeBlank(modelProfileId);
            toolExecutionMode = normalizeBlank(toolExecutionMode);
            skillIds = copyNullableList(skillIds);
            mcpServerIds = copyNullableList(mcpServerIds);
            subagentIds = copyNullableList(subagentIds);
        }
    }

    /**
     * 评测裁判全局默认配置（映射 judge_config_json）。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record JudgeConfig(String modelProfileId) {

        public static final JudgeConfig EMPTY = new JudgeConfig(null);

        public JudgeConfig {
            modelProfileId = normalizeBlank(modelProfileId);
        }
    }

    /**
     * 评测预算与运行上限配置（映射 budget_config_json）。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record BudgetConfig(
            @Min(0) Long maxTokens,
            @DecimalMin("0.0") BigDecimal maxCostUsd,
            @Min(1) Integer trialTimeoutSeconds,
            @DecimalMin("0.0") BigDecimal inputCostPerMillionTokens,
            @DecimalMin("0.0") BigDecimal outputCostPerMillionTokens,
            @Min(1) Integer maxTurns,
            @Min(1) Integer maxToolCalls,
            @Min(1) Integer gradingTimeoutSeconds) {

        public static final BudgetConfig EMPTY =
                new BudgetConfig(null, null, null, null, null, null, null, null);

        public BudgetConfig(
                Long maxTokens,
                BigDecimal maxCostUsd,
                Integer trialTimeoutSeconds,
                BigDecimal inputCostPerMillionTokens,
                BigDecimal outputCostPerMillionTokens,
                Integer maxTurns,
                Integer maxToolCalls) {
            this(
                    maxTokens,
                    maxCostUsd,
                    trialTimeoutSeconds,
                    inputCostPerMillionTokens,
                    outputCostPerMillionTokens,
                    maxTurns,
                    maxToolCalls,
                    null);
        }
    }

    /**
     * 评测任务聚合统计指标（映射 summary_metrics_json）。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RunSummaryMetrics(
            Integer totalTrials,
            Integer completedTrials,
            Integer passedTrials,
            Integer failedTrials,
            Integer errorTrials,
            Double passRate,
            Integer caseCount,
            Double casePassAtK,
            Double casePassPowK,
            Double meanScore,
            Long p50LatencyMs,
            Long p95LatencyMs,
            Long totalInputTokens,
            Long totalOutputTokens,
            BigDecimal totalCostUsd) {

        public static final RunSummaryMetrics EMPTY = new RunSummaryMetrics(
                null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null);

        public static RunSummaryMetrics initial(int totalTrials) {
            return new RunSummaryMetrics(
                    totalTrials,
                    0,
                    0,
                    0,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null);
        }
    }

    private static String normalizeBlank(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static List<String> copyNullableList(List<String> source) {
        if (source == null) {
            return null;
        }
        return Collections.unmodifiableList(new ArrayList<>(source));
    }
}
