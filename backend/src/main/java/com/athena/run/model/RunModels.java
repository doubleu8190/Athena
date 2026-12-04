package com.athena.run.model;

import com.athena.common.Hashes;
import com.athena.web.DomainException;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunEventEntity;
import com.athena.run.entity.RunInputRequestEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.tool.model.ToolModels;
import com.athena.tool.model.ToolModels.ApprovalCardProjection;

/**
 * Run 领域常量、请求/响应 DTO 与游标/指纹工具。
 */
public final class RunModels {

    public static final String STATUS_QUEUED = "queued";
    public static final String STATUS_RUNNING = "running";
    public static final String STATUS_WAITING_FOR_INPUT = "waiting_for_input";
    public static final String STATUS_WAITING_FOR_APPROVAL = "waiting_for_approval";
    public static final String STATUS_WAITING_FOR_SUBAGENTS = "waiting_for_subagents";
    public static final String STATUS_CANCELLING = "cancelling";
    public static final String STATUS_COMPLETED = "completed";
    public static final String STATUS_FAILED = "failed";
    public static final String STATUS_CANCELLED = "cancelled";

    public static final Set<String> TERMINAL_STATUSES =
            Set.of(STATUS_COMPLETED, STATUS_FAILED, STATUS_CANCELLED);

    public static final Set<String> ACTIVE_STATUSES =
            Set.of(
                    STATUS_QUEUED,
                    STATUS_RUNNING,
                    STATUS_WAITING_FOR_INPUT,
                    STATUS_WAITING_FOR_APPROVAL,
                    STATUS_WAITING_FOR_SUBAGENTS,
                    STATUS_CANCELLING);

    public static final int MAX_TEXT_LENGTH = 32_000;
    public static final int MAX_LIST_LIMIT = 100;
    public static final int MAX_TOOL_CALL_ID_LENGTH = 256;
    public static final int MAX_LLM_REQUESTS_PER_RUN = 50;
    public static final String ERROR_MAX_LLM_REQUESTS_EXCEEDED = "run_max_llm_requests_exceeded";

    private RunModels() {}

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record RunSubmitRequest(
            String requestId,
            String text,
            List<String> skillIds,
            List<String> inputFileIds,
            List<String> knowledgeBaseIds,
            String modelProfileId) {}

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record RunAnswerRequest(String requestId, String text, List<String> inputFileIds) {}

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record RunRetryRequest(String requestId, Boolean confirmUnknown) {}

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record RunToolApprovalRequest(
            String requestId, String decision, String expectedScriptSha256) {

        public RunToolApprovalRequest(String requestId, String decision) {
            this(requestId, decision, null);
        }
    }

    public record RunModelSnapshotResponse(
            String id,
            String name,
            String model,
            String scenarioLabel,
            boolean supportsVision,
            int version) {

        public static RunModelSnapshotResponse fromMap(Map<String, Object> map) {
            if (map == null) {
                return new RunModelSnapshotResponse("", "", "", null, false, 1);
            }
            return new RunModelSnapshotResponse(
                    asString(map.get("id"), ""),
                    asString(map.get("name"), ""),
                    asString(map.get("model"), ""),
                    asString(map.get("scenario_label"), null),
                    Boolean.TRUE.equals(map.get("supports_vision")),
                    map.get("version") instanceof Number n ? n.intValue() : 1);
        }
    }

    public record RunUsageResponse(
            Integer inputTokens,
            Integer outputTokens,
            Integer totalTokens,
            boolean complete,
            List<Map<String, Object>> attempts,
            Integer answerTokens,
            Integer compressionTokens) {

        public static RunUsageResponse fromMap(Map<String, Object> map) {
            return fromMap(map, true);
        }

        @SuppressWarnings("unchecked")
        public static RunUsageResponse fromMap(Map<String, Object> map, boolean finalized) {
            if (map == null || map.isEmpty()) {
                return new RunUsageResponse(null, null, null, false, List.of(), null, null);
            }
            List<Map<String, Object>> attempts =
                    map.get("attempts") instanceof List<?> list
                            ? (List<Map<String, Object>>) list
                            : List.of();
            return new RunUsageResponse(
                    asInt(map.get("input_tokens")),
                    asInt(map.get("output_tokens")),
                    asInt(map.get("total_tokens")),
                    finalized && Boolean.TRUE.equals(map.get("complete")),
                    attempts,
                    asInt(map.get("answer_tokens")),
                    asInt(map.get("compression_tokens")));
        }
    }

    public record RunInputRequestResponse(
            String id, String questionMessageId, String status, Instant createdAt) {

        public static RunInputRequestResponse fromEntity(RunInputRequestEntity entity) {
            if (entity == null) {
                return null;
            }
            return new RunInputRequestResponse(
                    entity.getId(),
                    entity.getQuestionMessageId(),
                    entity.getStatus(),
                    entity.getCreatedAt());
        }
    }

    public record RunPendingToolApprovalResponse(
            String callId,
            String batchMessageId,
            long ordinal,
            String modelName,
            String toolKind,
            Instant requestedAt,
            Map<String, Object> safeSkillProjection,
            Map<String, Object> safeSandboxProjection,
            String displayName,
            String approvalSummary,
            List<Map<String, Object>> formattedArguments,
            int hiddenArgumentCount) {

        public static RunPendingToolApprovalResponse fromEntity(
                RunToolCallEntity entity, ApprovalCardProjection projection) {
            String displayName =
                    projection != null && projection.displayName() != null
                            ? projection.displayName()
                            : entity.getModelName();
            String approvalSummary =
                    projection != null ? projection.approvalSummary() : null;
            List<Map<String, Object>> formattedArgs =
                    projection != null
                            ? ToolModels.toFormattedArgumentMaps(projection.formattedArguments())
                            : List.of();
            int hiddenCount = projection != null ? projection.hiddenArgumentCount() : 0;
            Map<String, Object> safeSandbox =
                    projection != null ? projection.safeSandboxProjection() : null;
            return new RunPendingToolApprovalResponse(
                    entity.getToolCallId(),
                    entity.getCallMessageId(),
                    entity.getOrdinal() != null ? entity.getOrdinal() : 0L,
                    entity.getModelName(),
                    entity.getToolKind(),
                    entity.getRequestedAt() != null ? entity.getRequestedAt() : Instant.EPOCH,
                    entity.getSafeSkillProjection(),
                    safeSandbox,
                    displayName,
                    approvalSummary,
                    formattedArgs,
                    hiddenCount);
        }
    }

    public record SubagentTaskResponse(
            String subRunId,
            String parentToolCallId,
            String subagentProfileId,
            String subagentSlug,
            String subagentName,
            int taskIndex,
            String taskSummary,
            String status,
            String safeErrorCode,
            Instant createdAt,
            Instant firstStartedAt,
            Instant finishedAt) {}

    public record PendingSubagentInputResponse(
            String subRunId,
            String subagentSlug,
            String subagentName,
            int taskIndex,
            String taskSummary,
            String inputRequestId,
            String questionMessageId,
            String questionText,
            Instant createdAt) {}

    public record PendingSubagentApprovalResponse(
            String subRunId,
            String subagentSlug,
            String subagentName,
            int taskIndex,
            String taskSummary,
            String callId,
            String batchMessageId,
            long ordinal,
            String modelName,
            String displayName,
            String approvalSummary,
            List<Map<String, Object>> formattedArguments,
            int hiddenArgumentCount,
            String toolKind,
            Instant requestedAt,
            Map<String, Object> safeSkillProjection,
            Map<String, Object> safeSandboxProjection) {}

    public record RunInputInteractionResponse(
            String inputRequestId,
            String status,
            String questionText,
            String answerText,
            Instant createdAt,
            Instant answeredAt) {}

    public record RunResponse(
            String id,
            String sessionId,
            String status,
            String triggerMessageId,
            long contextCutoffSequence,
            String retryOfRunId,
            String modelConfigVersionId,
            RunModelSnapshotResponse modelSnapshot,
            long eventSequence,
            long executionEpoch,
            Instant queuedAt,
            Instant firstStartedAt,
            Instant finishedAt,
            Instant createdAt,
            Instant updatedAt,
            Instant cancelRequestedAt,
            String safeErrorCode,
            String reportMessageId,
            String assistantMessageId,
            RunUsageResponse usage,
            Map<String, Object> skillSnapshot,
            List<String> inputFileIds,
            List<String> knowledgeBaseIds,
            RunInputRequestResponse pendingInput,
            List<RunPendingToolApprovalResponse> pendingApprovals,
            String parentRunId,
            String rootRunId,
            String parentToolCallId,
            int depth,
            String subagentProfileId,
            String subagentSlug,
            String subagentName,
            List<SubagentTaskResponse> subagentTasks,
            List<PendingSubagentInputResponse> pendingSubagentInputs,
            List<PendingSubagentApprovalResponse> pendingSubagentApprovals,
            List<RunInputInteractionResponse> inputInteractions,
            boolean replayed,
            String retryWarning,
            boolean hasReasoning) {

        public static RunResponse fromEntityProjected(
                RunEntity row,
                RunInputRequestEntity pendingInput,
                List<RunPendingToolApprovalResponse> pendingApprovals,
                List<SubagentTaskResponse> subagentTasks,
                List<PendingSubagentInputResponse> pendingSubagentInputs,
                List<PendingSubagentApprovalResponse> pendingSubagentApprovals,
                List<RunInputInteractionResponse> inputInteractions,
                boolean replayed) {
            return new RunResponse(
                    row.getId(),
                    row.getSessionId(),
                    row.getStatus(),
                    row.getTriggerMessageId(),
                    row.getContextCutoffSequence() != null ? row.getContextCutoffSequence() : 0L,
                    row.getRetryOfRunId(),
                    row.getModelConfigVersionId(),
                    RunModelSnapshotResponse.fromMap(row.getModelSnapshotJson()),
                    row.getEventSequence() != null ? row.getEventSequence() : 0L,
                    row.getExecutionEpoch() != null ? row.getExecutionEpoch() : 0L,
                    row.getQueuedAt(),
                    row.getFirstStartedAt(),
                    row.getFinishedAt(),
                    row.getCreatedAt(),
                    row.getUpdatedAt(),
                    row.getCancelRequestedAt(),
                    row.getSafeErrorCode(),
                    row.getReportMessageId(),
                    row.getReportMessageId(),
                    RunUsageResponse.fromMap(
                            row.getUsage(),
                            row.getStatus() != null && !ACTIVE_STATUSES.contains(row.getStatus())),
                    row.getSkillSnapshot(),
                    row.getInputFileIds() != null ? row.getInputFileIds() : List.of(),
                    row.getKnowledgeBaseIds(),
                    RunInputRequestResponse.fromEntity(pendingInput),
                    pendingApprovals != null ? pendingApprovals : List.of(),
                    row.getParentRunId(),
                    row.getRootRunId(),
                    row.getParentToolCallId(),
                    row.getDepth() != null ? row.getDepth() : 0,
                    row.getSubagentProfileId(),
                    row.getSubagentSlug(),
                    row.getSubagentName(),
                    subagentTasks != null ? subagentTasks : List.of(),
                    pendingSubagentInputs != null ? pendingSubagentInputs : List.of(),
                    pendingSubagentApprovals != null ? pendingSubagentApprovals : List.of(),
                    inputInteractions != null ? inputInteractions : List.of(),
                    replayed,
                    null,
                    row.getHasReasoning());
        }
    }

    public record RunListResponse(List<RunResponse> items, String nextCursor) {}

    public record RunEventResponse(
            String id, String runId, long sequence, String type, Instant createdAt, Map<String, Object> payload) {

        public static RunEventResponse fromEntity(RunEventEntity row) {
            return new RunEventResponse(
                    row.getId(),
                    row.getRunId(),
                    row.getSequence() != null ? row.getSequence() : 0L,
                    row.getType(),
                    row.getCreatedAt(),
                    row.getPayload() != null ? row.getPayload() : Map.of());
        }
    }

    public record RunEventListResponse(List<RunEventResponse> items, Long nextAfterSequence) {}

    public record RunToolCallSummaryResponse(
            String id,
            String toolCallId,
            long ordinal,
            int roundNo,
            String toolId,
            String toolKind,
            String modelName,
            String displayName,
            String status,
            Instant startedAt,
            Instant finishedAt,
            Long durationMs,
            String safeErrorCode,
            boolean truncated) {

        public static RunToolCallSummaryResponse fromEntity(RunToolCallEntity row) {
            Long durationMs = null;
            if (row.getStartedAt() != null && row.getFinishedAt() != null) {
                durationMs = Math.max(0L, row.getFinishedAt().toEpochMilli() - row.getStartedAt().toEpochMilli());
            }
            boolean truncated =
                    row.getOutcome() != null && Boolean.TRUE.equals(row.getOutcome().get("truncated"));
            int roundNo = (row.getRound() != null && row.getRound() >= 0 ? row.getRound().intValue() : 0) + 1;
            return new RunToolCallSummaryResponse(
                    row.getId(),
                    row.getToolCallId(),
                    row.getOrdinal() != null ? row.getOrdinal() : 0L,
                    roundNo,
                    row.getToolId(),
                    row.getToolKind(),
                    row.getModelName(),
                    row.getModelName(),
                    row.getStatus(),
                    row.getStartedAt(),
                    row.getFinishedAt(),
                    durationMs,
                    row.getSafeErrorCode(),
                    truncated);
        }
    }

    public record RunToolCallDetailResponse(
            String id,
            String toolCallId,
            long ordinal,
            int roundNo,
            String toolId,
            String toolKind,
            String modelName,
            String displayName,
            String status,
            Instant startedAt,
            Instant finishedAt,
            Long durationMs,
            String safeErrorCode,
            boolean truncated,
            String businessSummary,
            List<Map<String, Object>> formattedArguments,
            int hiddenArgumentCount,
            Map<String, Object> outcome,
            List<Object> artifacts,
            Map<String, Object> safeSkillProjection,
            Map<String, Object> safeSandboxProjection) {

        public static RunToolCallDetailResponse fromEntityProjected(
                RunToolCallEntity row,
                ApprovalCardProjection card,
                List<Map<String, Object>> formattedArgs,
                Map<String, Object> outcome) {
            RunToolCallSummaryResponse base = RunToolCallSummaryResponse.fromEntity(row);
            String displayName =
                    card != null && card.displayName() != null
                            ? card.displayName()
                            : base.displayName();
            return new RunToolCallDetailResponse(
                    base.id(),
                    base.toolCallId(),
                    base.ordinal(),
                    base.roundNo(),
                    base.toolId(),
                    base.toolKind(),
                    base.modelName(),
                    displayName,
                    base.status(),
                    base.startedAt(),
                    base.finishedAt(),
                    base.durationMs(),
                    base.safeErrorCode(),
                    base.truncated(),
                    card != null ? card.approvalSummary() : null,
                    formattedArgs != null ? formattedArgs : List.of(),
                    card != null ? card.hiddenArgumentCount() : 0,
                    outcome,
                    List.of(),
                    row.getSafeSkillProjection(),
                    card != null ? card.safeSandboxProjection() : null);
        }
    }

    public record RunToolCallListResponse(
            List<RunToolCallSummaryResponse> items, Long nextAfterOrdinal) {}

    public static String sha256Hex(String input) {
        return Hashes.sha256Hex(input);
    }

    public static String encodeCursor(Instant createdAt, String id) {
        String raw = createdAt.toString() + "|" + id;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    public record DecodedCursor(Instant createdAt, String id) {}

    public static DecodedCursor decodeCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return null;
        }
        try {
            String raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            int idx = raw.lastIndexOf('|');
            if (idx <= 0 || idx >= raw.length() - 1) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "run_cursor_invalid");
            }
            return new DecodedCursor(Instant.parse(raw.substring(0, idx)), raw.substring(idx + 1));
        } catch (IllegalArgumentException e) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "run_cursor_invalid");
        }
    }

    private static String asString(Object val, String fallback) {
        return val instanceof String s ? s : fallback;
    }

    private static Integer asInt(Object val) {
        return val instanceof Number n ? n.intValue() : null;
    }
}
