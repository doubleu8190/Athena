package com.athena.eval.model;

import com.athena.common.CommonUtils;
import com.athena.common.enums.EvalToolExecutionMode;
import com.athena.llm.enums.ReasoningEffort;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 评测运行任务（EvalRun）强类型配置与汇总指标模型（映射 eval_runs 表的 4 个 JSONB 字段）。 */
public final class EvalRunModels {

    private EvalRunModels() {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CompactionPolicyOverride(
            @DecimalMin("0.0") @DecimalMax("1.0") Double triggerRatio,
            @DecimalMin("0.0") @DecimalMax("1.0") Double targetRatio) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record IsolatedEnvironmentConfig(
            String databaseSchema,
            String sandboxEndpoint,
            String sandboxAuthToken,
            Map<String, String> mcpServerEndpointOverrides) {

        public IsolatedEnvironmentConfig {
            mcpServerEndpointOverrides =
                    mcpServerEndpointOverrides == null
                            ? Map.of()
                            : Map.copyOf(mcpServerEndpointOverrides);
        }
    }

    /**
     * 评测执行覆写配置（映射 execution_overrides_json）。 注意：skillIds / mcpServerIds / subagentIds 保留
     * null（不覆盖）与空列表（显式禁止全部）的语义差异。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ExecutionOverrides(
            String modelProfileId,
            @DecimalMin("0.0") @DecimalMax("2.0") Double temperature,
            @DecimalMin("0.0") @DecimalMax("1.0") Double topP,
            @Min(1) Integer maxTokens,
            ReasoningEffort reasoningEffort,
            String systemPromptOverride,
            String projectInstructionsOverride,
            List<@NotBlank String> skillIds,
            List<@NotBlank String> mcpServerIds,
            List<@NotBlank String> subagentIds,
            @Min(1) @Max(20) Integer topK,
            Boolean rerankEnabled,
            @DecimalMin("0.0") @DecimalMax("1.0") Double scoreThreshold,
            EvalToolExecutionMode toolExecutionMode,
            String runAsUserId,
            String graphVersionId,
            String promptVersionId,
            CompactionPolicyOverride compactionPolicy,
            Map<String, Object> statePatch,
            String targetNodeOverride,
            Boolean crossVersionCompatibleConfirmed,
            IsolatedEnvironmentConfig isolatedEnvironment) {

        public static final ExecutionOverrides EMPTY =
                new ExecutionOverrides(
                        null, null, null, null, null, null, null, null, null, null, null, null,
                        null, null, null, null, null, null, null, null, null, null);

        public ExecutionOverrides(
                String modelProfileId,
                Double temperature,
                Double topP,
                Integer maxTokens,
                ReasoningEffort reasoningEffort,
                String systemPromptOverride,
                String projectInstructionsOverride,
                List<String> skillIds,
                List<String> mcpServerIds,
                List<String> subagentIds,
                Integer topK,
                Boolean rerankEnabled,
                Double scoreThreshold,
                EvalToolExecutionMode toolExecutionMode,
                String runAsUserId,
                String graphVersionId,
                String promptVersionId,
                CompactionPolicyOverride compactionPolicy,
                Map<String, Object> statePatch,
                String targetNodeOverride,
                Boolean crossVersionCompatibleConfirmed) {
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
                    toolExecutionMode,
                    runAsUserId,
                    graphVersionId,
                    promptVersionId,
                    compactionPolicy,
                    statePatch,
                    targetNodeOverride,
                    crossVersionCompatibleConfirmed,
                    null);
        }

        public ExecutionOverrides(
                String modelProfileId,
                Double temperature,
                Double topP,
                Integer maxTokens,
                ReasoningEffort reasoningEffort,
                String systemPromptOverride,
                String projectInstructionsOverride,
                List<String> skillIds,
                List<String> mcpServerIds,
                List<String> subagentIds,
                Integer topK,
                Boolean rerankEnabled,
                Double scoreThreshold,
                EvalToolExecutionMode toolExecutionMode,
                String runAsUserId) {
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
                    toolExecutionMode,
                    runAsUserId,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null);
        }

        public ExecutionOverrides(
                String modelProfileId,
                Double temperature,
                Double topP,
                Integer maxTokens,
                ReasoningEffort reasoningEffort,
                String systemPromptOverride,
                String projectInstructionsOverride,
                List<String> skillIds,
                List<String> mcpServerIds,
                List<String> subagentIds,
                Integer topK,
                Boolean rerankEnabled,
                Double scoreThreshold,
                EvalToolExecutionMode toolExecutionMode) {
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
                    toolExecutionMode,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null);
        }

        public ExecutionOverrides {
            modelProfileId = CommonUtils.trimToNull(modelProfileId);
            skillIds = CommonUtils.copyNullableList(skillIds);
            mcpServerIds = CommonUtils.copyNullableList(mcpServerIds);
            subagentIds = CommonUtils.copyNullableList(subagentIds);
            runAsUserId = CommonUtils.trimToNull(runAsUserId);
            graphVersionId = CommonUtils.trimToNull(graphVersionId);
            promptVersionId = CommonUtils.trimToNull(promptVersionId);
            targetNodeOverride = CommonUtils.trimToNull(targetNodeOverride);
            statePatch =
                    statePatch == null || statePatch.isEmpty()
                            ? null
                            : Map.copyOf(new LinkedHashMap<>(statePatch));
        }
    }

    /** 评测裁判全局默认配置（映射 judge_config_json）。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record JudgeConfig(String modelProfileId) {

        public static final JudgeConfig EMPTY = new JudgeConfig(null);

        public JudgeConfig {
            modelProfileId = CommonUtils.trimToNull(modelProfileId);
        }
    }

    /** 评测预算与运行上限配置（映射 budget_config_json）。 */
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
    }

    /** 评测任务聚合统计指标（映射 summary_metrics_json）。 */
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
            BigDecimal totalCostUsd,
            Integer humanReviewedCount,
            Double judgeHumanAgreementRate) {

        public static final RunSummaryMetrics EMPTY =
                new RunSummaryMetrics(
                        null, null, null, null, null, null, null, null, null, null, null, null,
                        null, null, null, null, null);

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
                    null,
                    null,
                    null);
        }
    }
}
