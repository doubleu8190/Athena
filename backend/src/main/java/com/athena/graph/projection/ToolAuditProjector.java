package com.athena.graph.projection;

import com.athena.common.Ids;
import com.athena.graph.checkpoint.CheckpointCommitListener;
import com.athena.graph.checkpoint.model.InterruptCommitRequest;
import com.athena.graph.checkpoint.model.SuperstepCommitRequest;
import com.athena.graph.middleware.ToolAuditRecord;
import com.athena.graph.runtime.ExecutionIdentity;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/** 监听检查点提交事件，将工具调用审计记录写入持久化审计表。 */
@Component
public class ToolAuditProjector implements CheckpointCommitListener {

    private final ToolCallAuditMapper toolCallAuditMapper;

    @Autowired
    public ToolAuditProjector(ToolCallAuditMapper toolCallAuditMapper) {
        this.toolCallAuditMapper =
                Objects.requireNonNull(toolCallAuditMapper, "toolCallAuditMapper");
    }

    @Override
    public void onSuperstepCommitted(ExecutionIdentity identity, SuperstepCommitRequest request) {
        insertToolAudits(
                identity,
                request.threadId(),
                request.branchId(),
                request.checkpointId(),
                request.toolAudits(),
                Instant.now());
    }

    @Override
    public void onInterruptCommitted(ExecutionIdentity identity, InterruptCommitRequest request) {
        insertToolAudits(
                identity,
                request.threadId(),
                request.branchId(),
                request.checkpointId(),
                request.toolAudits(),
                Instant.now());
    }

    void insertToolAudits(
            ExecutionIdentity identity,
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
            entity.setId(
                    audit.auditId() != null && !audit.auditId().isBlank()
                            ? audit.auditId()
                            : Ids.newId("tca"));
            entity.setThreadId(threadId);
            entity.setBranchId(branchId);
            entity.setRunId(identity.runId());
            entity.setSessionId(identity.sessionId());
            entity.setCheckpointNs(audit.checkpointNs());
            entity.setCheckpointId(checkpointId);
            entity.setToolId(audit.toolId());
            entity.setProtocolToolCallId(audit.protocolToolCallId());
            entity.setFunctionName(
                    audit.functionName() != null ? audit.functionName() : audit.toolId());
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
}
