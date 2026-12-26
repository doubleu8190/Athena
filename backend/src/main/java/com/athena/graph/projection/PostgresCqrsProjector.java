package com.athena.graph.projection;

import com.athena.common.Ids;
import com.athena.graph.checkpoint.entity.ThreadBranchEntity;
import com.athena.graph.checkpoint.mapper.ThreadBranchMapper;
import com.athena.graph.checkpoint.model.InterruptCommitRequest;
import com.athena.graph.checkpoint.model.SuperstepCommitRequest;
import com.athena.graph.context.CanonicalHistoryEntry;
import com.athena.graph.core.GraphConstants;
import com.athena.graph.middleware.NodeStepMetricRecord;
import com.athena.graph.middleware.ToolAuditRecord;
import com.athena.graph.runtime.ExecutionRuntimeContext;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

@Component
public class PostgresCqrsProjector implements CqrsProjectionHook {

    private final ConversationMessageViewMapper messageViewMapper;
    private final ToolCallAuditMapper toolCallAuditMapper;
    private final RunStepMetricMapper runStepMetricMapper;
    private final ThreadBranchMapper threadBranchMapper;

    public PostgresCqrsProjector(
            ConversationMessageViewMapper messageViewMapper,
            ToolCallAuditMapper toolCallAuditMapper,
            RunStepMetricMapper runStepMetricMapper) {
        this(messageViewMapper, toolCallAuditMapper, runStepMetricMapper, null);
    }

    @Autowired
    public PostgresCqrsProjector(
            ConversationMessageViewMapper messageViewMapper,
            ToolCallAuditMapper toolCallAuditMapper,
            RunStepMetricMapper runStepMetricMapper,
            @Nullable ThreadBranchMapper threadBranchMapper) {
        this.messageViewMapper = Objects.requireNonNull(messageViewMapper, "messageViewMapper");
        this.toolCallAuditMapper = Objects.requireNonNull(toolCallAuditMapper, "toolCallAuditMapper");
        this.runStepMetricMapper = Objects.requireNonNull(runStepMetricMapper, "runStepMetricMapper");
        this.threadBranchMapper = threadBranchMapper;
    }

    @Override
    public void projectSuperstep(ExecutionRuntimeContext ctx, SuperstepCommitRequest request) {
        Instant now = Instant.now();
        insertStepMetrics(
                ctx, request.threadId(), request.branchId(), request.checkpointId(), request.stepMetrics(), now);
        insertToolAudits(
                ctx, request.threadId(), request.branchId(), request.checkpointId(), request.toolAudits(), now);
        if (GraphConstants.ROOT_NAMESPACE.equals(request.checkpointNs())) {
            insertMessages(
                    ctx, request.threadId(), request.branchId(), request.checkpointId(), request.projectedMessages(), now);
        }
    }

    @Override
    public void projectInterrupt(ExecutionRuntimeContext ctx, InterruptCommitRequest request) {
        Instant now = Instant.now();
        insertStepMetrics(
                ctx, request.threadId(), request.branchId(), request.checkpointId(), request.stepMetrics(), now);
        insertToolAudits(
                ctx, request.threadId(), request.branchId(), request.checkpointId(), request.toolAudits(), now);
        insertInterruptCards(
                ctx, request.threadId(), request.branchId(), request.checkpointId(), request.interrupts(), now);
    }

    private void insertInterruptCards(
            ExecutionRuntimeContext ctx,
            String threadId,
            String branchId,
            String checkpointId,
            List<com.athena.graph.checkpoint.model.BubbledInterrupt> interrupts,
            Instant now) {
        if (interrupts == null || interrupts.isEmpty()) {
            return;
        }
        long branchMax = messageViewMapper.selectMaxSequenceForBranch(branchId);
        long forkBase = 0L;
        if (threadBranchMapper != null) {
            ThreadBranchEntity branch = threadBranchMapper.selectByIdAndThread(branchId, threadId);
            if (branch != null && branch.getForkAfterSequence() != null) {
                forkBase = branch.getForkAfterSequence();
            }
        }
        long nextSeq = Math.max(branchMax, forkBase) + 1L;
        for (com.athena.graph.checkpoint.model.BubbledInterrupt interrupt : interrupts) {
            var spec = interrupt.spec();
            if (spec == null) {
                continue;
            }
            Map<String, Object> cardPart = new java.util.LinkedHashMap<>();
            cardPart.put("type", "interaction_card");
            cardPart.put("interrupt_id", spec.interruptId());
            cardPart.put("interrupt_type", spec.type().value());
            cardPart.put("payload", spec.payload());
            cardPart.put("editable_schema", spec.editableSchema());

            Map<String, Object> meta = new java.util.LinkedHashMap<>();
            meta.put("interrupt_id", spec.interruptId());
            meta.put("interrupt_type", spec.type().value());
            meta.put("checkpoint_ns", interrupt.checkpointNs());
            meta.put("task_id", interrupt.taskId());

            ConversationMessageViewEntity view = new ConversationMessageViewEntity();
            view.setId(Ids.newId("cmv"));
            view.setThreadId(threadId);
            view.setBranchId(branchId);
            view.setRunId(ctx.runId());
            view.setSessionId(ctx.sessionId());
            view.setCheckpointId(checkpointId);
            view.setSequence(nextSeq++);
            view.setRole("INTERACTION");
            view.setStatus("PENDING");
            view.setParts(List.of(cardPart));
            view.setMetadata(meta);
            view.setCreatedAt(now);
            view.setCompletedAt(null);
            messageViewMapper.insert(view);
        }
    }

    private void insertStepMetrics(
            ExecutionRuntimeContext ctx,
            String threadId,
            String branchId,
            String checkpointId,
            List<NodeStepMetricRecord> metrics,
            Instant now) {
        if (metrics == null || metrics.isEmpty()) {
            return;
        }
        long epoch = Math.max(1L, ctx.executionEpoch());
        for (NodeStepMetricRecord metric : metrics) {
            RunStepMetricEntity entity = new RunStepMetricEntity();
            entity.setId(Ids.newId("rsm"));
            entity.setThreadId(threadId);
            entity.setBranchId(branchId);
            entity.setRunId(ctx.runId());
            entity.setCheckpointNs(metric.checkpointNs());
            entity.setCheckpointId(checkpointId);
            entity.setSuperstep(metric.superstep());
            entity.setNodeId(metric.nodeId());
            entity.setExecutionEpoch(epoch);
            entity.setDurationMs(metric.durationMs());
            entity.setTtftMs(metric.ttftMs());
            entity.setInputTokens(metric.inputTokens());
            entity.setCachedInputTokens(metric.cachedInputTokens());
            entity.setOutputTokens(metric.outputTokens());
            entity.setStatus(metric.status());
            entity.setErrorCode(metric.errorCode());
            entity.setReasoningText(metric.reasoningText());
            entity.setCreatedAt(now);
            runStepMetricMapper.insert(entity);
        }
    }

    private void insertToolAudits(
            ExecutionRuntimeContext ctx,
            String threadId,
            String branchId,
            String checkpointId,
            List<ToolAuditRecord> audits,
            Instant now) {
        if (audits == null || audits.isEmpty()) {
            return;
        }
        for (ToolAuditRecord audit : audits) {
            ToolCallAuditEntity entity = new ToolCallAuditEntity();
            entity.setId(audit.auditId() != null && !audit.auditId().isBlank()
                    ? audit.auditId()
                    : Ids.newId("tca"));
            entity.setThreadId(threadId);
            entity.setBranchId(branchId);
            entity.setRunId(ctx.runId());
            entity.setSessionId(ctx.sessionId());
            entity.setCheckpointNs(audit.checkpointNs());
            entity.setCheckpointId(checkpointId);
            entity.setToolId(audit.toolId());
            entity.setProtocolToolCallId(audit.protocolToolCallId());
            entity.setFunctionName(audit.functionName() != null ? audit.functionName() : audit.toolId());
            entity.setToolKind(audit.toolKind() != null ? audit.toolKind() : "builtin");
            entity.setOrdinal(audit.ordinal());
            entity.setProposedArguments(audit.proposedArguments());
            entity.setApprovedArguments(audit.approvedArguments());
            entity.setApprovedBy(audit.approvedBy());
            entity.setApprovedAt(audit.approvedAt());
            entity.setTicketId(audit.ticketId());
            entity.setResultArtifactId(audit.resultArtifactId());
            entity.setSummaryText(audit.summaryText());
            entity.setOutputText(audit.outputText());
            entity.setStatus(audit.status());
            entity.setDurationMs(audit.durationMs());
            entity.setErrorCode(audit.errorCode());
            entity.setCreatedAt(now);
            if (audit.protocolToolCallId() != null && !audit.protocolToolCallId().isBlank()) {
                toolCallAuditMapper.upsertAudit(entity);
            } else {
                toolCallAuditMapper.insert(entity);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private void insertMessages(
            ExecutionRuntimeContext ctx,
            String threadId,
            String branchId,
            String checkpointId,
            List<CanonicalHistoryEntry> messages,
            Instant now) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        long branchMax = messageViewMapper.selectMaxSequenceForBranch(branchId);
        long forkBase = 0L;
        if (threadBranchMapper != null) {
            ThreadBranchEntity branch = threadBranchMapper.selectByIdAndThread(branchId, threadId);
            if (branch != null && branch.getForkAfterSequence() != null) {
                forkBase = branch.getForkAfterSequence();
            }
        }
        long nextSeq = Math.max(branchMax, forkBase) + 1L;
        for (CanonicalHistoryEntry entry : messages) {
            String mappedRole = mapViewRole(entry);
            if (mappedRole == null) {
                continue;
            }
            ConversationMessageViewEntity view = new ConversationMessageViewEntity();
            view.setId(Ids.newId("cmv"));
            view.setThreadId(threadId);
            view.setBranchId(branchId);
            view.setRunId(ctx.runId());
            view.setSessionId(ctx.sessionId());
            view.setCheckpointId(checkpointId);
            view.setSequence(nextSeq++);
            view.setRole(mappedRole);
            view.setStatus("COMPLETED");
            List<Map<String, Object>> parts = resolveParts(entry);
            view.setParts(parts);
            view.setMetadata(entry.metadata());
            view.setCreatedAt(now);
            view.setCompletedAt(now);
            messageViewMapper.insert(view);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> resolveParts(CanonicalHistoryEntry entry) {
        if (entry.metadata() != null && entry.metadata().get("parts") instanceof List<?> rawParts
                && !rawParts.isEmpty()) {
            return (List<Map<String, Object>>) rawParts;
        }
        return List.of(Map.of(
                "type", "text",
                "text", entry.content() == null ? "" : entry.content()));
    }

    private static String mapViewRole(CanonicalHistoryEntry entry) {
        if (entry == null || entry.role() == null) {
            return null;
        }
        String role = entry.role().trim().toUpperCase(Locale.ROOT);
        if ("USER".equals(role) || "INTERACTION".equals(role)) {
            return role;
        }
        if ("ASSISTANT".equals(role)) {
            boolean hasText = entry.content() != null && !entry.content().isBlank();
            return hasText ? "ASSISTANT" : null;
        }
        return null;
    }
}
