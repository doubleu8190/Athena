package com.athena.run.model;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.http.HttpStatus;

import com.athena.common.Hashes;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunEventEntity;
import com.athena.run.entity.RunInputRequestEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.ApprovalDecision;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunInputRequestStatus;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.enums.ToolKind;
import com.athena.run.model.RunSnapshotModels.RunSkillSnapshot;
import com.athena.run.model.RunSnapshotModels.RunUsage;
import com.athena.tool.model.ToolModels;
import com.athena.tool.model.ToolModels.ApprovalCardProjection;
import com.athena.web.DomainException;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Run 领域常量、请求/响应 DTO 与游标/指纹工具。
 */
public final class RunModels {

    public static final RunStatus STATUS_QUEUED = RunStatus.QUEUED;
    public static final RunStatus STATUS_RUNNING = RunStatus.RUNNING;
    public static final RunStatus STATUS_WAITING_FOR_INPUT = RunStatus.WAITING_FOR_INPUT;
    public static final RunStatus STATUS_WAITING_FOR_APPROVAL = RunStatus.WAITING_FOR_APPROVAL;
    public static final RunStatus STATUS_WAITING_FOR_SUBAGENTS = RunStatus.WAITING_FOR_SUBAGENTS;
    public static final RunStatus STATUS_CANCELLING = RunStatus.CANCELLING;
    public static final RunStatus STATUS_COMPLETED = RunStatus.COMPLETED;
    public static final RunStatus STATUS_FAILED = RunStatus.FAILED;
    public static final RunStatus STATUS_CANCELLED = RunStatus.CANCELLED;

    public static final Set<RunStatus> TERMINAL_STATUSES = Set.of(STATUS_COMPLETED, STATUS_FAILED, STATUS_CANCELLED);

    public static final Set<RunStatus> ACTIVE_STATUSES = Set.of(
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

    private RunModels() {
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record RunSubmitRequest(
            String requestId,
            String text,
            List<String> skillIds,
            List<String> inputFileIds,
            List<String> knowledgeBaseIds,
            String modelProfileId) {
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record RunAnswerRequest(String requestId, String text, List<String> inputFileIds) {
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record RunRetryRequest(String requestId, Boolean confirmUnknown) {
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record RunToolApprovalRequest(
            String requestId, ApprovalDecision decision, String expectedScriptSha256) {

        public RunToolApprovalRequest(String requestId, ApprovalDecision decision) {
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

        public static RunModelSnapshotResponse fromSnapshot(ModelSnapshot snapshot) {
            if (snapshot == null) {
                return new RunModelSnapshotResponse("", "", "", null, false, 1);
            }
            return new RunModelSnapshotResponse(
                    snapshot.id() != null ? snapshot.id() : "",
                    snapshot.name() != null ? snapshot.name() : "",
                    snapshot.model() != null ? snapshot.model() : "",
                    snapshot.scenarioLabel(),
                    snapshot.supportsVision(),
                    snapshot.version() > 0 ? snapshot.version() : 1);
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

        public static RunUsageResponse fromUsage(RunUsage usage) {
            return fromUsage(usage, true);
        }

        public static RunUsageResponse fromUsage(RunUsage usage, boolean finalized) {
            if (usage == null || usage.isEmpty()) {
                return new RunUsageResponse(null, null, null, false, List.of(), null, null);
            }
            List<Map<String, Object>> attempts = usage.attempts() != null ? usage.attempts() : List.of();
            return new RunUsageResponse(
                    toInt(usage.inputTokens()),
                    toInt(usage.outputTokens()),
                    toInt(usage.totalTokens()),
                    finalized && Boolean.TRUE.equals(usage.complete()),
                    attempts,
                    toInt(usage.answerTokens()),
                    toInt(usage.compressionTokens()));
        }
    }

    public record RunInputRequestResponse(
            String id, String questionMessageId, RunInputRequestStatus status, Instant createdAt) {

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
            String functionName,
            ToolKind toolKind,
            Instant approvalRequestedAt,
            Map<String, Object> safeSkillProjection,
            Map<String, Object> safeSandboxProjection,
            String displayName,
            String approvalSummary,
            List<Map<String, Object>> formattedArguments,
            int hiddenArgumentCount) {

        public static RunPendingToolApprovalResponse fromEntity(
                RunToolCallEntity entity, ApprovalCardProjection projection) {
            String displayName = projection != null && projection.displayName() != null
                    ? projection.displayName()
                    : entity.getFunctionName();
            String approvalSummary = projection != null ? projection.approvalSummary() : null;
            List<Map<String, Object>> formattedArgs = projection != null
                    ? ToolModels.toFormattedArgumentMaps(projection.formattedArguments())
                    : List.of();
            int hiddenCount = projection != null ? projection.hiddenArgumentCount() : 0;
            Map<String, Object> safeSandbox = projection != null ? projection.safeSandboxProjection() : null;
            return new RunPendingToolApprovalResponse(
                    entity.getProtocolToolCallId(),
                    entity.getCallMessageId(),
                    entity.getOrdinal() != null ? entity.getOrdinal() : 0L,
                    entity.getFunctionName(),
                    entity.getToolKind(),
                    entity.getApprovalRequestedAt() != null ? entity.getApprovalRequestedAt() : Instant.EPOCH,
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
            String parentProtocolToolCallId,
            String subagentProfileId,
            String subagentSlug,
            String subagentName,
            int taskIndex,
            String taskSummary,
            RunStatus status,
            String errorCode,
            Instant createdAt,
            Instant firstStartedAt,
            Instant finishedAt) {
    }

    public record PendingSubagentInputResponse(
            String subRunId,
            String subagentSlug,
            String subagentName,
            int taskIndex,
            String taskSummary,
            String inputRequestId,
            String questionMessageId,
            String questionText,
            Instant createdAt) {
    }

    public record PendingSubagentApprovalResponse(
            String subRunId,
            String subagentSlug,
            String subagentName,
            int taskIndex,
            String taskSummary,
            String callId,
            String batchMessageId,
            long ordinal,
            String functionName,
            String displayName,
            String approvalSummary,
            List<Map<String, Object>> formattedArguments,
            int hiddenArgumentCount,
            ToolKind toolKind,
            Instant approvalRequestedAt,
            Map<String, Object> safeSkillProjection,
            Map<String, Object> safeSandboxProjection) {
    }

    public record RunInputInteractionResponse(
            String inputRequestId,
            RunInputRequestStatus status,
            String questionText,
            String answerText,
            Instant createdAt,
            Instant answeredAt) {
    }

    public record RunResponse(
            String id,
            String sessionId,
            RunStatus status,
            String triggerMessageId,
            long contextCutoffSequence,
            String retryOfRunId,
            String modelProfileId,
            RunModelSnapshotResponse modelSnapshot,
            long eventSequence,
            long executionEpoch,
            Instant queuedAt,
            Instant firstStartedAt,
            Instant finishedAt,
            Instant createdAt,
            Instant updatedAt,
            Instant cancelRequestedAt,
            String errorCode,
            String responseMessageId,
            String assistantMessageId,
            RunUsageResponse usage,
            RunSkillSnapshot skillSnapshot,
            List<String> inputFileIds,
            List<String> knowledgeBaseIds,
            RunInputRequestResponse pendingInput,
            List<RunPendingToolApprovalResponse> pendingApprovals,
            String parentRunId,
            String rootRunId,
            String parentProtocolToolCallId,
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
                    row.getModelProfileId(),
                    RunModelSnapshotResponse.fromSnapshot(row.getModelSnapshot()),
                    row.getEventSequence() != null ? row.getEventSequence() : 0L,
                    row.getExecutionEpoch() != null ? row.getExecutionEpoch() : 0L,
                    row.getQueuedAt(),
                    row.getFirstStartedAt(),
                    row.getFinishedAt(),
                    row.getCreatedAt(),
                    row.getUpdatedAt(),
                    row.getCancelRequestedAt(),
                    row.getErrorCode(),
                    row.getResponseMessageId(),
                    row.getResponseMessageId(),
                    RunUsageResponse.fromUsage(
                            row.getUsage(),
                            row.getStatus() != null && !ACTIVE_STATUSES.contains(row.getStatus())),
                    row.getSkillSnapshot(),
                    row.getInputFileIds() != null ? row.getInputFileIds() : List.of(),
                    row.getKnowledgeBaseIds(),
                    RunInputRequestResponse.fromEntity(pendingInput),
                    pendingApprovals != null ? pendingApprovals : List.of(),
                    row.getParentRunId(),
                    row.getRootRunId(),
                    row.getParentProtocolToolCallId(),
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

    public record RunListResponse(List<RunResponse> items, String nextCursor) {
    }

    public record RunEventResponse(
            String id, String runId, long sequence, RunEventType type, Instant createdAt, Map<String, Object> payload) {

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

    public record RunEventListResponse(List<RunEventResponse> items, Long nextAfterSequence) {
    }

    public record RunToolCallSummaryResponse(
            String id,
            String protocolToolCallId,
            long ordinal,
            int roundNo,
            String toolId,
            ToolKind toolKind,
            String functionName,
            String displayName,
            RunToolCallStatus status,
            Instant startedAt,
            Instant finishedAt,
            Long durationMs,
            String errorCode,
            boolean truncated) {

        public static RunToolCallSummaryResponse fromEntity(RunToolCallEntity row) {
            Long durationMs = null;
            if (row.getStartedAt() != null && row.getFinishedAt() != null) {
                durationMs = Math.max(0L, row.getFinishedAt().toEpochMilli() - row.getStartedAt().toEpochMilli());
            }
            boolean truncated = row.getOutcome() != null && Boolean.TRUE.equals(row.getOutcome().get("truncated"));
            int roundNo = (row.getRoundNo() != null && row.getRoundNo() >= 0 ? row.getRoundNo().intValue() : 0) + 1;
            return new RunToolCallSummaryResponse(
                    row.getId(),
                    row.getProtocolToolCallId(),
                    row.getOrdinal() != null ? row.getOrdinal() : 0L,
                    roundNo,
                    row.getToolId(),
                    row.getToolKind(),
                    row.getFunctionName(),
                    row.getFunctionName(),
                    row.getStatus(),
                    row.getStartedAt(),
                    row.getFinishedAt(),
                    durationMs,
                    row.getErrorCode(),
                    truncated);
        }
    }

    public record RunToolCallDetailResponse(
            String id,
            String protocolToolCallId,
            long ordinal,
            int roundNo,
            String toolId,
            ToolKind toolKind,
            String functionName,
            String displayName,
            RunToolCallStatus status,
            Instant startedAt,
            Instant finishedAt,
            Long durationMs,
            String errorCode,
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
            String displayName = card != null && card.displayName() != null
                    ? card.displayName()
                    : base.displayName();
            return new RunToolCallDetailResponse(
                    base.id(),
                    base.protocolToolCallId(),
                    base.ordinal(),
                    base.roundNo(),
                    base.toolId(),
                    base.toolKind(),
                    base.functionName(),
                    displayName,
                    base.status(),
                    base.startedAt(),
                    base.finishedAt(),
                    base.durationMs(),
                    base.errorCode(),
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
            List<RunToolCallSummaryResponse> items, Long nextAfterOrdinal) {
    }

    public static String sha256Hex(String input) {
        return Hashes.sha256Hex(input);
    }

    public static String encodeCursor(Instant createdAt, String id) {
        String raw = createdAt.toString() + "|" + id;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    public record DecodedCursor(Instant createdAt, String id) {
    }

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

    private static Integer toInt(Long val) {
        return val != null ? val.intValue() : null;
    }
}
