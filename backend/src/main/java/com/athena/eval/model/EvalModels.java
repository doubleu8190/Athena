package com.athena.eval.model;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.athena.eval.entity.EvalCaseDraftEntity;
import com.athena.eval.entity.EvalDatasetEntity;
import com.athena.eval.entity.EvalDatasetVersionEntity;
import com.athena.eval.entity.EvalGraderResultEntity;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.enums.EvalCaseSeverity;
import com.athena.eval.enums.EvalGraderType;
import com.athena.eval.enums.EvalRunStatus;
import com.athena.eval.enums.EvalTrialStatus;
import com.athena.eval.enums.EvalTriggerSource;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.athena.eval.model.EvalCaseModels.ContextSetup;
import com.athena.eval.model.EvalCaseModels.EvalTurn;
import com.athena.eval.model.EvalCaseModels.GraderSpec;
import com.athena.eval.model.EvalCaseModels.ToolMockRule;
import com.athena.eval.model.EvalRunModels.BudgetConfig;
import com.athena.eval.model.EvalRunModels.JudgeConfig;
import com.athena.eval.model.EvalRunModels.RunSummaryMetrics;
import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.athena.eval.model.EvalTrialModels.TrajectorySummary;

import jakarta.validation.Valid;

/**
 * 评测模块请求、响应与内部传输模型（遵循全局 SNAKE_CASE JSON 序列化规范）。
 */
public final class EvalModels {

        private EvalModels() {
        }

        public record DatasetCreateRequest(
                        String slug, String name, String description, List<String> tags) {
        }

        public record DatasetUpdateRequest(
                        String name, String description, List<String> tags) {
        }

        public record DatasetResponse(
                        String id,
                        String slug,
                        String name,
                        String description,
                        Integer latestVersionNo,
                        Boolean draftDirty,
                        List<String> tags,
                        String createdBy,
                        Instant createdAt,
                        Instant updatedAt) {
                public static DatasetResponse fromEntity(EvalDatasetEntity entity) {
                        return new DatasetResponse(
                                        entity.getId(),
                                        entity.getSlug(),
                                        entity.getName(),
                                        entity.getDescription(),
                                        entity.getLatestVersionNo(),
                                        entity.getDraftDirty(),
                                        entity.getTags() != null ? entity.getTags() : List.of(),
                                        entity.getCreatedBy(),
                                        entity.getCreatedAt(),
                                        entity.getUpdatedAt());
                }
        }

        public record DatasetListResponse(
                        List<DatasetResponse> items, long total, int page, int pageSize) {
        }

        public record DatasetPublishRequest(String changelog) {
        }

        public record DatasetVersionResponse(
                        String id,
                        String datasetId,
                        Integer versionNo,
                        String snapshotSha256,
                        Integer caseCount,
                        String changelog,
                        String createdBy,
                        Instant createdAt) {
                public static DatasetVersionResponse fromEntity(EvalDatasetVersionEntity entity) {
                        return new DatasetVersionResponse(
                                        entity.getId(),
                                        entity.getDatasetId(),
                                        entity.getVersionNo(),
                                        entity.getSnapshotSha256(),
                                        entity.getCaseCount(),
                                        entity.getChangelog(),
                                        entity.getCreatedBy(),
                                        entity.getCreatedAt());
                }
        }

        public record CaseCreateRequest(
                        String caseKey,
                        String title,
                        String category,
                        EvalCaseSeverity severity,
                        Boolean enabled,
                        @Valid ContextSetup contextSetup,
                        List<@Valid EvalTurn> turns,
                        List<@Valid ToolMockRule> toolMocks,
                        @Valid ApprovalPolicy approvalPolicy,
                        List<@Valid GraderSpec> graders,
                        Integer sortOrder) {
        }

        public record CaseUpdateRequest(
                        String caseKey,
                        String title,
                        String category,
                        EvalCaseSeverity severity,
                        Boolean enabled,
                        @Valid ContextSetup contextSetup,
                        List<@Valid EvalTurn> turns,
                        List<@Valid ToolMockRule> toolMocks,
                        @Valid ApprovalPolicy approvalPolicy,
                        List<@Valid GraderSpec> graders,
                        Integer sortOrder) {
        }

        public record CaseResponse(
                        String id,
                        String datasetId,
                        String caseKey,
                        String title,
                        String category,
                        EvalCaseSeverity severity,
                        Boolean enabled,
                        ContextSetup contextSetup,
                        List<EvalTurn> turns,
                        List<ToolMockRule> toolMocks,
                        ApprovalPolicy approvalPolicy,
                        List<GraderSpec> graders,
                        String sourceSessionId,
                        Integer sortOrder,
                        Instant createdAt,
                        Instant updatedAt) {
                public static CaseResponse fromEntity(EvalCaseDraftEntity entity) {
                        return new CaseResponse(
                                        entity.getId(),
                                        entity.getDatasetId(),
                                        entity.getCaseKey(),
                                        entity.getTitle(),
                                        entity.getCategory(),
                                        entity.getSeverity(),
                                        entity.getEnabled(),
                                        entity.getContextSetup() != null
                                                        ? entity.getContextSetup()
                                                        : ContextSetup.EMPTY,
                                        entity.getTurns() != null ? entity.getTurns() : List.of(),
                                        entity.getToolMocks() != null ? entity.getToolMocks() : List.of(),
                                        entity.getApprovalPolicy() != null
                                                        ? entity.getApprovalPolicy()
                                                        : ApprovalPolicy.EMPTY,
                                        entity.getGraders() != null ? entity.getGraders() : List.of(),
                                        entity.getSourceSessionId(),
                                        entity.getSortOrder(),
                                        entity.getCreatedAt(),
                                        entity.getUpdatedAt());
                }
        }

        public record CaseListResponse(List<CaseResponse> items, long total) {
        }

        public record BaselineRequest(boolean enabled) {
        }

        public record RunComparison(String runId, String baselineRunId, List<CaseComparison> cases) {
        }

        public record CaseComparison(String caseId, String change, CaseMetrics baseline, CaseMetrics current) {
        }

        public record CaseMetrics(
                        String caseKey, String title, int samples, double passRate, boolean passAtK,
                        boolean passPowK, double meanScore, long meanLatencyMs, long meanTokens) {
        }

        public record EvalRunCreateRequest(
                        String datasetId,
                        String datasetVersionId,
                        String name,
                        String baselineRunId,
                        @Valid ExecutionOverrides executionOverrides,
                        @Valid JudgeConfig judgeConfig,
                        Integer trialsPerCase,
                        @Valid BudgetConfig budgetConfig,
                        String gitCommit) {
        }

        public record EvalRunResponse(
                        String id,
                        String name,
                        String datasetId,
                        String datasetVersionId,
                        String baselineRunId,
                        Boolean baseline,
                        ExecutionOverrides executionOverrides,
                        JudgeConfig judgeConfig,
                        Integer trialsPerCase,
                        BudgetConfig budgetConfig,
                        EvalRunStatus status,
                        RunSummaryMetrics summaryMetrics,
                        EvalTriggerSource triggerSource,
                        String gitCommit,
                        String triggeredBy,
                        Instant startedAt,
                        Instant finishedAt,
                        Instant createdAt,
                        Instant updatedAt) {
                public static EvalRunResponse fromEntity(EvalRunEntity entity) {
                        return new EvalRunResponse(
                                        entity.getId(),
                                        entity.getName(),
                                        entity.getDatasetId(),
                                        entity.getDatasetVersionId(),
                                        entity.getBaselineRunId(),
                                        entity.getBaseline(),
                                        entity.getExecutionOverrides() != null
                                                        ? entity.getExecutionOverrides()
                                                        : ExecutionOverrides.EMPTY,
                                        entity.getJudgeConfig() != null
                                                        ? entity.getJudgeConfig()
                                                        : JudgeConfig.EMPTY,
                                        entity.getTrialsPerCase(),
                                        entity.getBudgetConfig() != null
                                                        ? entity.getBudgetConfig()
                                                        : BudgetConfig.EMPTY,
                                        entity.getStatus(),
                                        entity.getSummaryMetrics() != null
                                                        ? entity.getSummaryMetrics()
                                                        : RunSummaryMetrics.EMPTY,
                                        entity.getTriggerSource(),
                                        entity.getGitCommit(),
                                        entity.getTriggeredBy(),
                                        entity.getStartedAt(),
                                        entity.getFinishedAt(),
                                        entity.getCreatedAt(),
                                        entity.getUpdatedAt());
                }
        }

        public record EvalRunListResponse(
                        List<EvalRunResponse> items,
                        long total,
                        int page,
                        int pageSize,
                        EvalRunResponse recommendedBaseline) {
                public EvalRunListResponse(
                                List<EvalRunResponse> items, long total, int page, int pageSize) {
                        this(items, total, page, pageSize, null);
                }
        }

        public record GraderResultResponse(
                        String id,
                        String trialId,
                        String graderName,
                        EvalGraderType graderType,
                        BigDecimal score,
                        BigDecimal maxScore,
                        Boolean passed,
                        String reasoning,
                        GraderEvidence evidence,
                        String judgeModelProfileId,
                        String reviewerId,
                        Instant createdAt) {
                public static GraderResultResponse fromEntity(EvalGraderResultEntity entity) {
                        return new GraderResultResponse(
                                        entity.getId(),
                                        entity.getTrialId(),
                                        entity.getGraderName(),
                                        entity.getGraderType(),
                                        entity.getScore(),
                                        entity.getMaxScore(),
                                        entity.getPassed(),
                                        entity.getReasoning(),
                                        entity.getEvidence() != null ? entity.getEvidence() : GraderEvidence.EMPTY,
                                        entity.getJudgeModelProfileId(),
                                        entity.getReviewerId(),
                                        entity.getCreatedAt());
                }
        }

        public record EvalTrialResponse(
                        String id,
                        String evalRunId,
                        String draftCaseId,
                        String caseKey,
                        String caseTitle,
                        String versionCaseId,
                        Integer trialIndex,
                        String sessionId,
                        List<String> runIds,
                        EvalTrialStatus status,
                        Long latencyMs,
                        Long gradingLatencyMs,
                        Integer inputTokens,
                        Integer outputTokens,
                        BigDecimal totalCostUsd,
                        TrajectorySummary trajectorySummary,
                        BigDecimal autoScore,
                        Boolean autoPassed,
                        BigDecimal humanOverrideScore,
                        Boolean humanOverridePassed,
                        Boolean finalPassed,
                        String errorMessage,
                        Instant createdAt,
                        Instant finishedAt) {
                public static EvalTrialResponse fromEntity(
                                EvalTrialEntity entity, String caseKey, String caseTitle) {
                        return new EvalTrialResponse(
                                        entity.getId(),
                                        entity.getEvalRunId(),
                                        entity.getDraftCaseId(),
                                        caseKey,
                                        caseTitle,
                                        entity.getVersionCaseId(),
                                        entity.getTrialIndex(),
                                        entity.getSessionId(),
                                        entity.getRunIds() != null ? entity.getRunIds() : List.of(),
                                        entity.getStatus(),
                                        entity.getLatencyMs(),
                                        entity.getGradingLatencyMs(),
                                        entity.getInputTokens(),
                                        entity.getOutputTokens(),
                                        entity.getTotalCostUsd(),
                                        entity.getTrajectorySummary() != null
                                                        ? entity.getTrajectorySummary()
                                                        : TrajectorySummary.EMPTY,
                                        entity.getAutoScore(),
                                        entity.getAutoPassed(),
                                        entity.getHumanOverrideScore(),
                                        entity.getHumanOverridePassed(),
                                        entity.getFinalPassed(),
                                        entity.getErrorMessage(),
                                        entity.getCreatedAt(),
                                        entity.getFinishedAt());
                }
        }

        public record EvalTrialListResponse(
                        List<EvalTrialResponse> items, long total, int page, int pageSize) {
        }

        public record TrialMessageView(
                        String id, String role, String content, Long sequence, Instant createdAt) {
        }

        public record TrialToolCallView(
                        String id,
                        String toolId,
                        String functionName,
                        RunToolCallStatus status,
                        Boolean mocked,
                        Map<String, Object> outcome,
                        Instant startedAt,
                        Instant finishedAt) {
        }

        public record EvalTrialDetailResponse(
                        EvalTrialResponse trial,
                        List<TrialMessageView> messages,
                        List<TrialToolCallView> toolCalls,
                        List<GraderResultResponse> graderResults) {
        }

        public record HumanReviewRequest(BigDecimal score, Boolean passed, String reasoning) {
        }

        public record RedactionHit(String type, String placeholder, int count) {
        }

        public record SessionImportPreviewRequest(String sessionId) {
        }

        public record SessionImportPreviewResponse(
                        String sessionId,
                        String suggestedCaseKey,
                        String suggestedTitle,
                        Map<String, Object> contextSetup,
                        List<Object> turns,
                        List<Object> suggestedToolMocks,
                        List<Object> suggestedGraders,
                        List<TrialMessageView> previewMessages,
                        List<String> observedTools,
                        List<RedactionHit> redactions) {

                public SessionImportPreviewResponse(
                                String sessionId,
                                String suggestedCaseKey,
                                String suggestedTitle,
                                Map<String, Object> contextSetup,
                                List<Object> turns,
                                List<Object> suggestedGraders,
                                List<TrialMessageView> previewMessages,
                                List<String> observedTools,
                                List<RedactionHit> redactions) {
                        this(
                                        sessionId,
                                        suggestedCaseKey,
                                        suggestedTitle,
                                        contextSetup,
                                        turns,
                                        List.of(),
                                        suggestedGraders,
                                        previewMessages,
                                        observedTools,
                                        redactions);
                }
        }

        public record SessionImportRequest(
                        String sessionId,
                        String caseKey,
                        String title,
                        String category,
                        EvalCaseSeverity severity,
                        Map<String, Object> contextSetup,
                        List<Object> turns,
                        List<Object> toolMocks,
                        Map<String, Object> approvalPolicy,
                        List<Object> graders,
                        Boolean applyRedaction) {
        }

        public record SessionImportResponse(CaseResponse evalCase, List<RedactionHit> redactions) {
        }

        public record EvalCostDailyPoint(
                        String date,
                        int runCount,
                        int trialCount,
                        long inputTokens,
                        long outputTokens,
                        BigDecimal totalCostUsd,
                        double passRate) {
        }

        public record EvalCostDatasetBreakdown(
                        String datasetId,
                        String datasetName,
                        int runCount,
                        int trialCount,
                        long inputTokens,
                        long outputTokens,
                        BigDecimal totalCostUsd) {
        }

        public record EvalCostReportResponse(
                        int days,
                        String datasetId,
                        int runCount,
                        int trialCount,
                        long totalInputTokens,
                        long totalOutputTokens,
                        long totalTokens,
                        BigDecimal totalCostUsd,
                        BigDecimal avgCostPerRunUsd,
                        double avgTokensPerTrial,
                        List<EvalCostDailyPoint> daily,
                        List<EvalCostDatasetBreakdown> byDataset) {
        }
}
