package com.athena.graph.interrupt;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class ApprovalModels {

    private ApprovalModels() {
    }

    public record ApprovalActionItem(
            @JsonProperty("id") String id,
            @JsonProperty("ticket_id") String ticketId,
            @JsonProperty("actor_id") String actorId,
            @JsonProperty("action_type") String actionType,
            @JsonProperty("edited_payload") Map<String, Object> editedPayload,
            @JsonProperty("target_actor_id") String targetActorId,
            @JsonProperty("comment") String comment,
            @JsonProperty("created_at") Instant createdAt) {
    }

    public record ApprovalTicketSummary(
            @JsonProperty("id") String id,
            @JsonProperty("thread_id") String threadId,
            @JsonProperty("run_id") String runId,
            @JsonProperty("checkpoint_ns") String checkpointNs,
            @JsonProperty("checkpoint_id") String checkpointId,
            @JsonProperty("initiator_id") String initiatorId,
            @JsonProperty("interrupt_type") String interruptType,
            @JsonProperty("status") String status,
            @JsonProperty("approval_mode") String approvalMode,
            @JsonProperty("summary_for_initiator") String summaryForInitiator,
            @JsonProperty("is_self_actionable") boolean isSelfActionable,
            @JsonProperty("tool_name") String toolName,
            @JsonProperty("expires_at") Instant expiresAt,
            @JsonProperty("resolved_by") String resolvedBy,
            @JsonProperty("resolved_at") Instant resolvedAt,
            @JsonProperty("created_at") Instant createdAt) {
    }

    public record ApprovalTicketDetail(
            @JsonProperty("id") String id,
            @JsonProperty("thread_id") String threadId,
            @JsonProperty("run_id") String runId,
            @JsonProperty("checkpoint_ns") String checkpointNs,
            @JsonProperty("checkpoint_id") String checkpointId,
            @JsonProperty("initiator_id") String initiatorId,
            @JsonProperty("interrupt_type") String interruptType,
            @JsonProperty("status") String status,
            @JsonProperty("approval_mode") String approvalMode,
            @JsonProperty("assigned_actor_ids") List<String> assignedActorIds,
            @JsonProperty("assigned_role_ids") List<String> assignedRoleIds,
            @JsonProperty("required_actor_ids") List<String> requiredActorIds,
            @JsonProperty("approved_actor_ids") List<String> approvedActorIds,
            @JsonProperty("summary_for_initiator") String summaryForInitiator,
            @JsonProperty("is_self_actionable") boolean isSelfActionable,
            @JsonProperty("payload") Map<String, Object> payload,
            @JsonProperty("editable_schema") Map<String, Object> editableSchema,
            @JsonProperty("decision") Map<String, Object> decision,
            @JsonProperty("timeout_action") String timeoutAction,
            @JsonProperty("expires_at") Instant expiresAt,
            @JsonProperty("resolved_by") String resolvedBy,
            @JsonProperty("resolved_at") Instant resolvedAt,
            @JsonProperty("created_at") Instant createdAt,
            @JsonProperty("actions") List<ApprovalActionItem> actions) {
    }

    public record ApprovalInboxResponse(
            @JsonProperty("pending_count") long pendingCount,
            @JsonProperty("items") List<ApprovalTicketSummary> items) {
    }

    public record ApprovalDecisionRequest(
            @JsonProperty("request_id") String requestId,
            @JsonProperty("action") String action,
            @JsonProperty("edited_payload") Map<String, Object> editedPayload,
            @JsonProperty("target_actor_id") String targetActorId,
            @JsonProperty("comment") String comment,
            @JsonProperty("answer") String answer) {
    }

    public record ApprovalDecisionResponse(
            @JsonProperty("ticket_id") String ticketId,
            @JsonProperty("run_id") String runId,
            @JsonProperty("ticket_status") String ticketStatus,
            @JsonProperty("run_status") String runStatus,
            @JsonProperty("remaining_pending_count") int remainingPendingCount) {
    }
}
