package com.athena.eval.model;

import com.athena.eval.entity.EvalCaseDraftEntity;
import com.athena.eval.entity.EvalDatasetEntity;
import com.athena.eval.entity.EvalDatasetVersionEntity;
import com.athena.eval.entity.EvalGraderResultEntity;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 评测模块请求、响应与内部传输模型（遵循全局 SNAKE_CASE JSON 序列化规范）。
 */
public final class EvalModels {

    private EvalModels() {}

    public record DatasetCreateRequest(
            String slug, String name, String description, List<String> tags) {}

    public record DatasetUpdateRequest(
            String name, String description, List<String> tags) {}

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
                    entity.getTagsJson() != null ? entity.getTagsJson() : List.of(),
                    entity.getCreatedBy(),
                    entity.getCreatedAt(),
                    entity.getUpdatedAt());
        }
    }

    public record DatasetListResponse(
            List<DatasetResponse> items, long total, int page, int pageSize) {}

    public record DatasetPublishRequest(String changelog) {}

    public record DatasetVersionResponse(
            String id,
            String datasetId,
            Integer versionNo,
            String snapshotHash,
            Integer caseCount,
            String changelog,
            String createdBy,
            Instant createdAt) {
        public static DatasetVersionResponse fromEntity(EvalDatasetVersionEntity entity) {
            return new DatasetVersionResponse(
                    entity.getId(),
                    entity.getDatasetId(),
                    entity.getVersionNo(),
                    entity.getSnapshotHash(),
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
            String severity,
            Boolean enabled,
            Map<String, Object> contextSetup,
            List<Object> turns,
            List<Object> toolMocks,
            Map<String, Object> approvalPolicy,
            List<Object> graders,
            Integer sortOrder) {}

    public record CaseUpdateRequest(
            String caseKey,
            String title,
            String category,
            String severity,
            Boolean enabled,
            Map<String, Object> contextSetup,
            List<Object> turns,
            List<Object> toolMocks,
            Map<String, Object> approvalPolicy,
            List<Object> graders,
            Integer sortOrder) {}

    public record CaseResponse(
            String id,
            String datasetId,
            String caseKey,
            String title,
            String category,
            String severity,
            Boolean enabled,
            Map<String, Object> contextSetup,
            List<Object> turns,
            List<Object> toolMocks,
            Map<String, Object> approvalPolicy,
            List<Object> graders,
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
                    entity.getContextSetupJson() != null ? entity.getContextSetupJson() : Map.of(),
                    entity.getTurnsJson() != null ? entity.getTurnsJson() : List.of(),
                    entity.getToolMocksJson() != null ? entity.getToolMocksJson() : List.of(),
                    entity.getApprovalPolicyJson() != null
                            ? entity.getApprovalPolicyJson()
                            : Map.of(),
                    entity.getGradersJson() != null ? entity.getGradersJson() : List.of(),
                    entity.getSourceSessionId(),
                    entity.getSortOrder(),
                    entity.getCreatedAt(),
                    entity.getUpdatedAt());
        }
    }

    public record CaseListResponse(List<CaseResponse> items, long total) {}

    public record EvalRunCreateRequest(
            String datasetId,
            String datasetVersionId,
            String name,
            String baselineRunId,
            Map<String, Object> targetConfig,
            Map<String, Object> judgeConfig,
            Integer trialsPerCase,
            Map<String, Object> budgetConfig,
            String gitCommit) {}

    public record EvalRunResponse(
            String id,
            String name,
            String datasetId,
            String datasetVersionId,
            String baselineRunId,
            Boolean isBaseline,
            Map<String, Object> targetConfig,
            Map<String, Object> judgeConfig,
            Integer trialsPerCase,
            Map<String, Object> budgetConfig,
            String status,
            Map<String, Object> summaryMetrics,
            String triggerSource,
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
                    entity.getIsBaseline(),
                    entity.getTargetConfigJson() != null ? entity.getTargetConfigJson() : Map.of(),
                    entity.getJudgeConfigJson() != null ? entity.getJudgeConfigJson() : Map.of(),
                    entity.getTrialsPerCase(),
                    entity.getBudgetConfigJson() != null ? entity.getBudgetConfigJson() : Map.of(),
                    entity.getStatus(),
                    entity.getSummaryMetricsJson() != null
                            ? entity.getSummaryMetricsJson()
                            : Map.of(),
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
            List<EvalRunResponse> items, long total, int page, int pageSize) {}

    public record GraderResultResponse(
            String id,
            String trialId,
            String graderName,
            String graderType,
            BigDecimal score,
            BigDecimal maxScore,
            Boolean passed,
            String reasoning,
            Map<String, Object> evidence,
            String judgeModelId,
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
                    entity.getEvidenceJson() != null ? entity.getEvidenceJson() : Map.of(),
                    entity.getJudgeModelId(),
                    entity.getReviewerId(),
                    entity.getCreatedAt());
        }
    }

    public record EvalTrialResponse(
            String id,
            String evalRunId,
            String caseId,
            String caseKey,
            String caseTitle,
            String versionCaseId,
            Integer trialIndex,
            String sessionId,
            List<String> runIds,
            String status,
            Long latencyMs,
            Integer inputTokens,
            Integer outputTokens,
            BigDecimal totalCostUsd,
            Map<String, Object> trajectorySummary,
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
                    entity.getCaseId(),
                    caseKey,
                    caseTitle,
                    entity.getVersionCaseId(),
                    entity.getTrialIndex(),
                    entity.getSessionId(),
                    entity.getRunIdsJson() != null ? entity.getRunIdsJson() : List.of(),
                    entity.getStatus(),
                    entity.getLatencyMs(),
                    entity.getInputTokens(),
                    entity.getOutputTokens(),
                    entity.getTotalCostUsd(),
                    entity.getTrajectorySummaryJson() != null
                            ? entity.getTrajectorySummaryJson()
                            : Map.of(),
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
            List<EvalTrialResponse> items, long total, int page, int pageSize) {}

    public record TrialMessageView(
            String id, String role, String content, Long sequence, Instant createdAt) {}

    public record TrialToolCallView(
            String id,
            String toolId,
            String modelName,
            String status,
            Boolean mocked,
            Map<String, Object> outcome,
            Instant startedAt,
            Instant finishedAt) {}

    public record EvalTrialDetailResponse(
            EvalTrialResponse trial,
            List<TrialMessageView> messages,
            List<TrialToolCallView> toolCalls,
            List<GraderResultResponse> graderResults) {}

    public record HumanReviewRequest(BigDecimal score, Boolean passed, String reasoning) {}

    public record RedactionHit(String type, String placeholder, int count) {}

    public record SessionImportPreviewRequest(String sessionId) {}

    public record SessionImportPreviewResponse(
            String sessionId,
            String suggestedCaseKey,
            String suggestedTitle,
            Map<String, Object> contextSetup,
            List<Object> turns,
            List<Object> suggestedGraders,
            List<TrialMessageView> previewMessages,
            List<String> observedTools,
            List<RedactionHit> redactions) {}

    public record SessionImportRequest(
            String sessionId,
            String caseKey,
            String title,
            String category,
            String severity,
            Map<String, Object> contextSetup,
            List<Object> turns,
            List<Object> toolMocks,
            Map<String, Object> approvalPolicy,
            List<Object> graders,
            Boolean applyRedaction) {}

    public record SessionImportResponse(CaseResponse evalCase, List<RedactionHit> redactions) {}

    public record EvalCostDailyPoint(
            String date,
            int runCount,
            int trialCount,
            long inputTokens,
            long outputTokens,
            BigDecimal totalCostUsd,
            double passRate) {}

    public record EvalCostDatasetBreakdown(
            String datasetId,
            String datasetName,
            int runCount,
            int trialCount,
            long inputTokens,
            long outputTokens,
            BigDecimal totalCostUsd) {}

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
            List<EvalCostDatasetBreakdown> byDataset) {}
}
