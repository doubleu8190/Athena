package com.athena.eval.experiment;

import com.athena.eval.enums.EvalExperimentMode;
import com.athena.eval.enums.EvalExperimentStatus;
import com.athena.eval.model.EvalCaseModels.GraderSpec;
import com.athena.eval.model.EvalRunModels.BudgetConfig;
import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.athena.eval.model.EvalRunModels.JudgeConfig;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class EvalExperimentModels {

    private EvalExperimentModels() {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record CheckpointSampleInput(
            String snapshotId,
            String threadId,
            String checkpointId,
            String checkpointNs,
            String targetNodeId,
            String caseKey,
            String title,
            Boolean applyRedaction,
            Map<String, Object> customStatePatch) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record VariantSpec(
            String variantKey,
            String label,
            Boolean isControl,
            ExecutionOverrides executionOverrides) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record ForkReplayRequest(
            String name,
            String description,
            List<CheckpointSampleInput> samples,
            List<VariantSpec> variants,
            List<GraderSpec> graders,
            Integer trialsPerCase,
            JudgeConfig judgeConfig,
            BudgetConfig budgetConfig) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record DatasetExperimentCreateRequest(
            String name,
            String description,
            String datasetId,
            String datasetVersionId,
            List<VariantSpec> variants,
            Integer trialsPerCase,
            JudgeConfig judgeConfig,
            BudgetConfig budgetConfig) {
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record VariantSummary(
            String id,
            String variantKey,
            String label,
            boolean isControl,
            String evalRunId,
            String evalRunStatus,
            String overrideGraphVersionId,
            String overrideModelProfileId,
            String overridePromptVersionId,
            int totalTrials,
            int completedTrials,
            int passedTrials,
            double passRate,
            double meanScore,
            long p50LatencyMs,
            long p95LatencyMs,
            double avgSupersteps,
            long totalInputTokens,
            long totalOutputTokens,
            BigDecimal totalCostUsd) {
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record ExperimentResponse(
            String id,
            String name,
            String description,
            EvalExperimentMode mode,
            String datasetId,
            String datasetVersionId,
            String controlVariantId,
            EvalExperimentStatus status,
            List<VariantSummary> variants,
            Map<String, Object> summaryDiff,
            String createdBy,
            Instant createdAt,
            Instant finishedAt) {
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record ExperimentListResponse(
            List<ExperimentResponse> items,
            long total,
            int page,
            int pageSize) {
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record CaseVariantOutcome(
            String variantKey,
            String trialId,
            String status,
            Boolean passed,
            Double score,
            Long latencyMs,
            Double avgSupersteps,
            Integer inputTokens,
            Integer outputTokens,
            BigDecimal costUsd,
            List<String> visitedNodes,
            List<String> addedNodes,
            List<String> removedNodes,
            String branchId,
            String threadId,
            String headCheckpointId) {
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record CaseComparisonRow(
            String caseKey,
            String title,
            String outcomeKind,
            Map<String, CaseVariantOutcome> variants) {
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record VariantDelta(
            String variantKey,
            double passRateDelta,
            double meanScoreDelta,
            long p50LatencyDeltaMs,
            double avgSuperstepsDelta,
            BigDecimal costDeltaUsd,
            int improvedCount,
            int regressedCount,
            int unchangedCount) {
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record ExperimentReportResponse(
            ExperimentResponse experiment,
            List<VariantDelta> deltas,
            List<CaseComparisonRow> cases) {
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record BranchDiffResponse(
            String experimentId,
            String caseKey,
            String controlVariantKey,
            String treatmentVariantKey,
            String controlThreadId,
            String controlBranchId,
            String controlHeadCheckpointId,
            String treatmentThreadId,
            String treatmentBranchId,
            String treatmentHeadCheckpointId,
            List<String> controlNodes,
            List<String> treatmentNodes,
            List<String> addedNodes,
            List<String> removedNodes,
            Integer firstDivergentIndex,
            List<Map<String, Object>> channelDiffs) {
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record AssertionValidateRequest(
            List<GraderSpec> graders) {
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record AssertionValidateResponse(
            boolean valid,
            List<String> errors) {
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record TrialTrajectoryResponse(
            String trialId,
            String threadId,
            String branchId,
            String baseCheckpointId,
            String headCheckpointId,
            String graphVersionId,
            int superstepCount,
            List<String> visitedNodes,
            List<String> visitedSubgraphs,
            List<Map<String, Object>> checkpoints,
            List<Map<String, Object>> stepMetrics,
            List<Map<String, Object>> interrupts) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record PairwiseJudgeRequest(
            String treatmentVariantKey,
            String judgeModelProfileId,
            String rubric) {
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record PairwiseJudgeResponse(
            String experimentId,
            String caseKey,
            String controlVariantKey,
            String treatmentVariantKey,
            String winner,
            String reasoning,
            boolean swapped) {
    }
}
