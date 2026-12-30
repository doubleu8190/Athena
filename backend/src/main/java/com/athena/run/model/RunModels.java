package com.athena.run.model;

import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.entity.InterruptTicketEntity;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.checkpoint.model.GraphRunUsage;
import com.athena.graph.core.InterruptType;
import com.athena.graph.projection.ToolCallAuditEntity;
import com.athena.run.enums.ApprovalDecision;
import com.athena.run.enums.PendingInteractionType;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.enums.ToolKind;
import com.athena.web.DomainException;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class RunModels {

    public static final int MAX_TEXT_LENGTH = 32_000;
    public static final int MAX_LIST_LIMIT = 100;
    public static final int MAX_LLM_REQUESTS_PER_RUN = 50;
    public static final String ERROR_MAX_LLM_REQUESTS_EXCEEDED = "run_max_llm_requests_exceeded";

    private RunModels() {}

    /** 按会话与可选分支分页查询 Run 列表的参数对象。 */
    public record RunListQuery(
            String sessionId,
            String ownerId,
            @Nullable String branchId,
            @Nullable String cursor,
            int limit) {}

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record RunSubmitRequest(
            String requestId,
            String text,
            List<String> skillIds,
            List<String> inputFileIds,
            List<String> knowledgeBaseIds,
            String modelProfileId,
            @Nullable @Size(max = 64) String branchId) {}

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record RunRetryRequest(String requestId, Boolean confirmUnknown) {}

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record ToolApprovalDecisionItem(
            String callId, ApprovalDecision decision, String expectedScriptSha256) {}

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record UserInputAnswerItem(String inputRequestId, String text) {}

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record RunInteractionsSubmitRequest(
            String requestId,
            List<ToolApprovalDecisionItem> approvals,
            List<UserInputAnswerItem> inputs) {}

    public record RunUsageResponse(
            Integer inputTokens,
            Integer outputTokens,
            Integer totalTokens,
            boolean complete,
            Integer cachedInputTokens) {

        public static RunUsageResponse fromUsage(GraphRunUsage usage, boolean finalized) {
            if (usage == null || usage.isEmpty()) {
                return new RunUsageResponse(null, null, null, false, null);
            }
            return new RunUsageResponse(
                    usage.inputTokens(),
                    usage.outputTokens(),
                    usage.totalTokens(),
                    finalized && Boolean.TRUE.equals(usage.complete()),
                    usage.cachedInputTokens());
        }
    }

    public record PendingInputPayload(
            String inputRequestId,
            String questionText,
            List<String> options,
            boolean allowMultiple,
            Instant createdAt) {

        public PendingInputPayload {
            options = options != null ? List.copyOf(options) : List.of();
        }
    }

    /**
     * 单条中断审批票据的目标定位信息。
     *
     * @param sessionId 会话标识
     * @param ownerId 操作用户标识
     * @param runId 运行标识
     * @param ticketId 中断票据标识
     */
    public record RunInterruptTarget(
            String sessionId, String ownerId, String runId, String ticketId) {}

    /**
     * 单条中断审批票据的决策请求体。
     *
     * @param action 审批动作（APPROVE / EDIT_APPROVE / REJECT）
     * @param editedPayload 改参批准时提交的可编辑字段键值
     * @param comment 可选审批备注
     * @param answer USER_INPUT 场景下的用户输入回答
     * @param expectedScriptSha256 沙盒脚本审批时的预期 SHA-256 哈希
     */
    public record RunInterruptDecisionRequest(
            @NotBlank String action,
            @Nullable Map<String, Object> editedPayload,
            @Nullable String comment,
            @Nullable String answer,
            @Nullable String expectedScriptSha256) {}

    /**
     * 单条中断审批票据决策提交后的响应体。
     *
     * @param ticketId 票据标识
     * @param runId 运行标识
     * @param ticketStatus 票据最新状态
     * @param runStatus Run 最新状态
     * @param remainingPendingCount 当前 Run 剩余待处理票据数量
     */
    public record RunInterruptDecisionResponse(
            String ticketId,
            String runId,
            String ticketStatus,
            @Nullable String runStatus,
            int remainingPendingCount) {}

    public record RunPendingToolApprovalResponse(
            String callId,
            String ticketId,
            long ordinal,
            String functionName,
            ToolKind toolKind,
            Map<String, Object> proposedArguments,
            Map<String, Object> editableSchema,
            String scriptSha256,
            Instant createdAt) {}

    public record RunPendingInteractionResponse(
            String id,
            PendingInteractionType type,
            @Nullable String interruptType,
            @Nullable String protocolToolCallId,
            String toolName,
            Map<String, Object> payload,
            Map<String, Object> editableSchema,
            @Nullable RunPendingToolApprovalResponse approvalPayload,
            @Nullable PendingInputPayload inputPayload) {

        public static RunPendingInteractionResponse fromTicket(InterruptTicketEntity ticket) {
            Map<String, Object> payload =
                    ticket.getPayload() == null ? Map.of() : ticket.getPayload();
            String protoId = stringOrDefault(payload, "protocol_tool_call_id", ticket.getId());
            if (ticket.getInterruptType() == InterruptType.USER_INPUT) {
                return userInputInteraction(ticket, payload, protoId);
            }
            return toolApprovalInteraction(ticket, payload, protoId);
        }

        private static RunPendingInteractionResponse userInputInteraction(
                InterruptTicketEntity ticket, Map<String, Object> payload, String protoId) {
            String question = stringOrDefault(payload, "question", "");
            List<String> options =
                    payload.get("options") instanceof List<?> list
                            ? list.stream().map(String::valueOf).toList()
                            : List.of();
            boolean allowMultiple = Boolean.TRUE.equals(payload.get("allow_multiple"));
            Instant createdAt =
                    ticket.getCreatedAt() == null ? Instant.EPOCH : ticket.getCreatedAt();
            return new RunPendingInteractionResponse(
                    ticket.getId(),
                    PendingInteractionType.USER_INPUT,
                    ticket.getInterruptType() == null ? null : ticket.getInterruptType().value(),
                    protoId,
                    "request_user_input",
                    payload,
                    ticket.getEditableSchema() == null ? Map.of() : ticket.getEditableSchema(),
                    null,
                    new PendingInputPayload(
                            ticket.getId(), question, options, allowMultiple, createdAt));
        }

        @SuppressWarnings("unchecked")
        private static RunPendingInteractionResponse toolApprovalInteraction(
                InterruptTicketEntity ticket, Map<String, Object> payload, String protoId) {
            String fnName = resolveApprovalDisplayName(ticket, payload);
            long ordinal = payload.get("ordinal") instanceof Number n ? n.longValue() : 0L;
            ToolKind kind =
                    "mcp".equalsIgnoreCase(stringOrDefault(payload, "tool_kind", "builtin"))
                            ? ToolKind.MCP
                            : ToolKind.BUILTIN;
            Map<String, Object> proposed =
                    payload.get("proposed_arguments") instanceof Map<?, ?> m
                            ? (Map<String, Object>) m
                            : Map.of();
            Map<String, Object> editableSchema =
                    ticket.getEditableSchema() == null ? Map.of() : ticket.getEditableSchema();
            String sha = payload.get("script_sha256") instanceof String s ? s : null;
            Instant createdAt =
                    ticket.getCreatedAt() == null ? Instant.EPOCH : ticket.getCreatedAt();
            return new RunPendingInteractionResponse(
                    ticket.getId(),
                    PendingInteractionType.TOOL_APPROVAL,
                    ticket.getInterruptType() == null ? null : ticket.getInterruptType().value(),
                    protoId,
                    fnName,
                    payload,
                    editableSchema,
                    new RunPendingToolApprovalResponse(
                            protoId,
                            ticket.getId(),
                            ordinal,
                            fnName,
                            kind,
                            proposed,
                            editableSchema,
                            sha,
                            createdAt),
                    null);
        }

        private static String resolveApprovalDisplayName(
                InterruptTicketEntity ticket, Map<String, Object> payload) {
            String fnName = nonBlankString(payload, "function_name");
            if (fnName != null) {
                return fnName;
            }
            String title = nonBlankString(payload, "title");
            if (title != null) {
                return title;
            }
            InterruptType type = ticket.getInterruptType();
            if (type == InterruptType.PLAN_REVIEW) {
                return "执行计划审阅";
            }
            if (type == InterruptType.HUMAN_TASK) {
                return "人工审阅";
            }
            String nodeId = nonBlankString(payload, "node_id");
            return nodeId != null ? nodeId : "人工审批";
        }

        private static String nonBlankString(Map<String, Object> map, String key) {
            if (map.get(key) instanceof String s) {
                String trimmed = s.trim();
                return trimmed.isEmpty() ? null : trimmed;
            }
            return null;
        }

        private static String stringOrDefault(
                Map<String, Object> map, String key, String fallback) {
            return map.get(key) instanceof String s ? s : fallback;
        }
    }

    public record RunResponse(
            String id,
            String sessionId,
            String threadId,
            String branchId,
            String graphVersionId,
            String startCheckpointId,
            String headCheckpointId,
            RunStatus status,
            String errorCode,
            String modelProfileId,
            RunUsageResponse usage,
            List<RunPendingInteractionResponse> pendingInteractions,
            Instant queuedAt,
            Instant startedAt,
            Instant finishedAt,
            Instant createdAt,
            Instant updatedAt) {

        public static RunResponse fromGraphRun(
                GraphRunEntity entity, List<InterruptTicketEntity> pendingTickets) {
            RunStatus status = mapStatus(entity.getStatus());
            boolean finalized =
                    status == RunStatus.COMPLETED
                            || status == RunStatus.FAILED
                            || status == RunStatus.CANCELLED;
            List<RunPendingInteractionResponse> interactions =
                    pendingTickets == null
                            ? List.of()
                            : pendingTickets.stream()
                                    .map(RunPendingInteractionResponse::fromTicket)
                                    .toList();
            return new RunResponse(
                    entity.getId(),
                    entity.getSessionId(),
                    entity.getThreadId(),
                    entity.getBranchId(),
                    entity.getGraphVersionId(),
                    entity.getStartCheckpointId(),
                    entity.getHeadCheckpointId(),
                    status,
                    entity.getErrorCode(),
                    entity.getModelProfileId(),
                    RunUsageResponse.fromUsage(entity.getUsage(), finalized),
                    interactions,
                    entity.getQueuedAt(),
                    entity.getStartedAt(),
                    entity.getFinishedAt(),
                    entity.getCreatedAt(),
                    entity.getUpdatedAt());
        }
    }

    public record RunListResponse(List<RunResponse> items, String nextCursor) {}

    public record RunToolCallSummaryResponse(
            String id,
            String runId,
            String protocolToolCallId,
            long ordinal,
            String toolId,
            String functionName,
            ToolKind toolKind,
            RunToolCallStatus status,
            String summary,
            String errorCode,
            Long durationMs,
            String resultArtifactId,
            Instant createdAt) {

        public static RunToolCallSummaryResponse fromAudit(ToolCallAuditEntity entity) {
            return new RunToolCallSummaryResponse(
                    entity.getId(),
                    entity.getRunId(),
                    entity.getProtocolToolCallId() != null
                            ? entity.getProtocolToolCallId()
                            : entity.getId(),
                    entity.getOrdinal() == null ? 0L : entity.getOrdinal(),
                    entity.getToolId(),
                    entity.getFunctionName() != null
                            ? entity.getFunctionName()
                            : entity.getToolId(),
                    "mcp".equalsIgnoreCase(entity.getToolKind()) ? ToolKind.MCP : ToolKind.BUILTIN,
                    mapToolCallStatus(entity.getStatus()),
                    entity.getSummaryText(),
                    entity.getErrorCode(),
                    entity.getDurationMs(),
                    entity.getResultArtifactId(),
                    entity.getCreatedAt());
        }
    }

    public record RunToolCallDetailResponse(
            String id,
            String runId,
            String protocolToolCallId,
            long ordinal,
            String toolId,
            String functionName,
            ToolKind toolKind,
            RunToolCallStatus status,
            Map<String, Object> proposedArguments,
            Map<String, Object> approvedArguments,
            String approvedBy,
            Instant approvedAt,
            String summary,
            String outputText,
            String resultArtifactId,
            String errorCode,
            Long durationMs,
            Instant createdAt) {}

    public record RunToolCallListResponse(
            List<RunToolCallSummaryResponse> items, Long nextAfterOrdinal) {}

    public record DecodedCursor(Instant createdAt, String id) {}

    public static RunStatus mapStatus(GraphRunStatus status) {
        if (status == null) {
            return RunStatus.QUEUED;
        }
        return switch (status) {
            case QUEUED -> RunStatus.QUEUED;
            case RUNNING -> RunStatus.RUNNING;
            case WAITING_FOR_INTERACTION -> RunStatus.WAITING_FOR_USER_ACTION;
            case CANCELLING -> RunStatus.CANCELLING;
            case COMPLETED -> RunStatus.COMPLETED;
            case FAILED -> RunStatus.FAILED;
            case CANCELLED -> RunStatus.CANCELLED;
        };
    }

    public static RunToolCallStatus mapToolCallStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            return RunToolCallStatus.EXECUTING;
        }
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "PENDING_APPROVAL" -> RunToolCallStatus.PENDING_APPROVAL;
            case "COMPLETED" -> RunToolCallStatus.COMPLETED;
            case "REJECTED", "CANCELLED" -> RunToolCallStatus.CANCELLED;
            case "UNKNOWN" -> RunToolCallStatus.UNKNOWN;
            case "FAILED" -> RunToolCallStatus.FAILED;
            default -> RunToolCallStatus.EXECUTING;
        };
    }

    public static String encodeCursor(Instant createdAt, String id) {
        String raw = createdAt.toString() + "|" + id;
        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    public static DecodedCursor decodeCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return null;
        }
        try {
            String decoded =
                    new String(
                            Base64.getUrlDecoder().decode(cursor.trim()), StandardCharsets.UTF_8);
            int sep = decoded.lastIndexOf('|');
            if (sep <= 0 || sep >= decoded.length() - 1) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "run_cursor_invalid");
            }
            return new DecodedCursor(
                    Instant.parse(decoded.substring(0, sep)), decoded.substring(sep + 1));
        } catch (IllegalArgumentException e) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "run_cursor_invalid");
        }
    }

    private static Integer toInt(Object raw) {
        if (raw instanceof Number n) {
            return n.intValue();
        }
        return null;
    }
}
