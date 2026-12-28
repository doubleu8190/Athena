package com.athena.graph.timetravel;

import com.athena.graph.checkpoint.entity.ThreadBranchEntity;
import com.athena.graph.projection.ConversationMessageViewEntity;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class TimeTravelModels {

    private TimeTravelModels() {
    }

    public record ForkRequest(
            String threadId,
            String targetCheckpointId,
            String sourceBranchId,
            String branchName,
            ForkReason forkReason,
            Map<String, Object> statePatch,
            String overrideModelProfileId,
            String overrideGraphVersionId,
            boolean resumeImmediately,
            Map<String, Object> newUserInput,
            boolean activateBranch,
            String evalTrialId,
            Map<String, Object> metadata,
            String checkpointNs,
            String overridePromptVersionId,
            boolean confirmGraphMigration) {

        public ForkRequest(
                String threadId,
                String targetCheckpointId,
                String sourceBranchId,
                String branchName,
                ForkReason forkReason,
                Map<String, Object> statePatch,
                String overrideModelProfileId,
                String overrideGraphVersionId,
                boolean resumeImmediately,
                Map<String, Object> newUserInput,
                boolean activateBranch,
                String evalTrialId,
                Map<String, Object> metadata,
                String checkpointNs,
                String overridePromptVersionId) {
            this(
                    threadId,
                    targetCheckpointId,
                    sourceBranchId,
                    branchName,
                    forkReason,
                    statePatch,
                    overrideModelProfileId,
                    overrideGraphVersionId,
                    resumeImmediately,
                    newUserInput,
                    activateBranch,
                    evalTrialId,
                    metadata,
                    checkpointNs,
                    overridePromptVersionId,
                    false);
        }

        public ForkRequest(
                String threadId,
                String targetCheckpointId,
                String sourceBranchId,
                String branchName,
                ForkReason forkReason,
                Map<String, Object> statePatch,
                String overrideModelProfileId,
                String overrideGraphVersionId,
                boolean resumeImmediately,
                Map<String, Object> newUserInput,
                boolean activateBranch,
                String evalTrialId,
                Map<String, Object> metadata) {
            this(
                    threadId,
                    targetCheckpointId,
                    sourceBranchId,
                    branchName,
                    forkReason,
                    statePatch,
                    overrideModelProfileId,
                    overrideGraphVersionId,
                    resumeImmediately,
                    newUserInput,
                    activateBranch,
                    evalTrialId,
                    metadata,
                    "",
                    null,
                    false);
        }
    }

    public record ForkResult(
            @JsonProperty("thread_id") String threadId,
            @JsonProperty("branch_id") String branchId,
            @JsonProperty("branch_name") String branchName,
            @JsonProperty("fork_checkpoint_id") String forkCheckpointId,
            @JsonProperty("head_checkpoint_id") String headCheckpointId,
            @JsonProperty("fork_after_sequence") Long forkAfterSequence,
            @JsonProperty("fork_reason") String forkReason,
            @JsonProperty("active_branch_id") String activeBranchId,
            @JsonProperty("run_id") String runId,
            @JsonProperty("run_status") String runStatus) {
    }

    public record SiblingBranchRef(
            @JsonProperty("branch_id") String branchId,
            @JsonProperty("branch_name") String branchName,
            @JsonProperty("fork_reason") String forkReason,
            @JsonProperty("is_active") boolean isActive,
            @JsonProperty("head_checkpoint_id") String headCheckpointId) {
    }

    public record BranchSummary(
            @JsonProperty("id") String id,
            @JsonProperty("thread_id") String threadId,
            @JsonProperty("name") String name,
            @JsonProperty("fork_checkpoint_id") String forkCheckpointId,
            @JsonProperty("head_checkpoint_id") String headCheckpointId,
            @JsonProperty("created_from_branch_id") String createdFromBranchId,
            @JsonProperty("fork_after_sequence") Long forkAfterSequence,
            @JsonProperty("fork_reason") String forkReason,
            @JsonProperty("graph_version_id") String graphVersionId,
            @JsonProperty("status") String status,
            @JsonProperty("is_active") boolean isActive,
            @JsonProperty("created_at") Instant createdAt,
            @JsonProperty("updated_at") Instant updatedAt) {

        public static BranchSummary fromEntity(ThreadBranchEntity entity, String activeBranchId) {
            return fromEntity(entity, activeBranchId, null);
        }

        public static BranchSummary fromEntity(
                ThreadBranchEntity entity, String activeBranchId, String fallbackGraphVersionId) {
            String effectiveGraphVersionId = entity.getGraphVersionId() != null && !entity.getGraphVersionId().isBlank()
                    ? entity.getGraphVersionId()
                    : fallbackGraphVersionId;
            return new BranchSummary(
                    entity.getId(),
                    entity.getThreadId(),
                    entity.getName(),
                    entity.getForkCheckpointId(),
                    entity.getHeadCheckpointId(),
                    entity.getCreatedFromBranchId(),
                    entity.getForkAfterSequence(),
                    entity.getForkReason() == null ? ForkReason.ROOT.value() : entity.getForkReason(),
                    effectiveGraphVersionId,
                    entity.getStatus() == null ? "ACTIVE" : entity.getStatus().value(),
                    entity.getId().equals(activeBranchId),
                    entity.getCreatedAt(),
                    entity.getUpdatedAt());
        }
    }

    public record BranchTreeResponse(
            @JsonProperty("thread_id") String threadId,
            @JsonProperty("active_branch_id") String activeBranchId,
            @JsonProperty("branches") List<BranchSummary> branches) {
    }

    public record BranchMessageItem(
            @JsonProperty("id") String id,
            @JsonProperty("thread_id") String threadId,
            @JsonProperty("branch_id") String branchId,
            @JsonProperty("run_id") String runId,
            @JsonProperty("checkpoint_id") String checkpointId,
            @JsonProperty("sequence") long sequence,
            @JsonProperty("role") String role,
            @JsonProperty("status") String status,
            @JsonProperty("parts") List<Map<String, Object>> parts,
            @JsonProperty("metadata") Map<String, Object> metadata,
            @JsonProperty("created_at") Instant createdAt,
            @JsonProperty("completed_at") Instant completedAt,
            @JsonProperty("sibling_branches") List<SiblingBranchRef> siblingBranches) {

        public static BranchMessageItem fromEntity(
                ConversationMessageViewEntity entity,
                List<SiblingBranchRef> siblingBranches) {
            return new BranchMessageItem(
                    entity.getId(),
                    entity.getThreadId(),
                    entity.getBranchId(),
                    entity.getRunId(),
                    entity.getCheckpointId(),
                    entity.getSequence(),
                    entity.getRole(),
                    entity.getStatus(),
                    entity.getParts() == null
                            ? List.of()
                            : entity.getParts().stream().map(com.athena.graph.projection.MessagePart::toMap).toList(),
                    entity.getMetadata() == null ? Map.of() : entity.getMetadata(),
                    entity.getCreatedAt(),
                    entity.getCompletedAt(),
                    siblingBranches == null ? List.of() : siblingBranches);
        }
    }

    public record BranchMessagesResponse(
            @JsonProperty("thread_id") String threadId,
            @JsonProperty("branch_id") String branchId,
            @JsonProperty("active_branch_id") String activeBranchId,
            @JsonProperty("messages") List<BranchMessageItem> messages) {
    }

    public record ActivateBranchResponse(
            @JsonProperty("thread_id") String threadId,
            @JsonProperty("active_branch_id") String activeBranchId,
            @JsonProperty("head_checkpoint_id") String headCheckpointId,
            @JsonProperty("messages") List<BranchMessageItem> messages,
            @JsonProperty("active_run_id") String activeRunId,
            @JsonProperty("active_run_status") String activeRunStatus) {
    }
}
