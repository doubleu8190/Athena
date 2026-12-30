package com.athena.run.service;

import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.entity.InterruptTicketEntity;
import com.athena.graph.checkpoint.entity.ThreadEntity;
import com.athena.graph.checkpoint.mapper.GraphRunMapper;
import com.athena.graph.checkpoint.mapper.GraphRunMapper.SessionBranchRunCursorQuery;
import com.athena.graph.checkpoint.mapper.InterruptTicketMapper;
import com.athena.graph.checkpoint.mapper.ThreadMapper;
import com.athena.graph.projection.ToolCallAuditEntity;
import com.athena.graph.projection.ToolCallAuditMapper;
import com.athena.run.enums.ToolKind;
import com.athena.run.model.RunModels;
import com.athena.run.model.RunModels.DecodedCursor;
import com.athena.run.model.RunModels.RunListQuery;
import com.athena.run.model.RunModels.RunListResponse;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunModels.RunToolCallDetailResponse;
import com.athena.run.model.RunModels.RunToolCallListResponse;
import com.athena.run.model.RunModels.RunToolCallSummaryResponse;
import com.athena.web.DomainException;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;

@Service
public class RunQueryService {

    private final GraphRunMapper graphRunMapper;
    private final ThreadMapper threadMapper;
    private final InterruptTicketMapper interruptTicketMapper;
    private final ToolCallAuditMapper toolCallAuditMapper;
    private final GraphArtifactStore artifactStore;

    @Autowired
    public RunQueryService(
            GraphRunMapper graphRunMapper,
            ThreadMapper threadMapper,
            InterruptTicketMapper interruptTicketMapper,
            ToolCallAuditMapper toolCallAuditMapper,
            GraphArtifactStore artifactStore) {
        this.graphRunMapper = graphRunMapper;
        this.threadMapper = threadMapper;
        this.interruptTicketMapper = interruptTicketMapper;
        this.toolCallAuditMapper = toolCallAuditMapper;
        this.artifactStore = artifactStore;
    }

    public RunListResponse listRuns(
            String sessionId, String ownerId, @Nullable String cursor, int limit) {
        return listRuns(new RunListQuery(sessionId, ownerId, null, cursor, limit));
    }

    public RunListResponse listRuns(RunListQuery query) {
        DecodedCursor decoded = RunModels.decodeCursor(query.cursor());
        Instant cursorCreatedAt = decoded != null ? decoded.createdAt() : null;
        String cursorId = decoded != null ? decoded.id() : null;
        String effectiveBranchId =
                query.branchId() == null || query.branchId().isBlank()
                        ? null
                        : query.branchId().trim();
        if (effectiveBranchId == null) {
            ThreadEntity thread = threadMapper.selectBySessionId(query.sessionId());
            effectiveBranchId = thread != null ? thread.getActiveBranchId() : null;
        }
        int limit = query.limit();
        List<GraphRunEntity> rows =
                effectiveBranchId != null
                        ? graphRunMapper.listBySessionAndBranchCursor(
                                new SessionBranchRunCursorQuery(
                                        query.sessionId(),
                                        query.ownerId(),
                                        effectiveBranchId,
                                        cursorCreatedAt,
                                        cursorId,
                                        limit + 1))
                        : graphRunMapper.listBySessionCursor(
                                query.sessionId(),
                                query.ownerId(),
                                cursorCreatedAt,
                                cursorId,
                                limit + 1);
        boolean hasMore = rows.size() > limit;
        List<GraphRunEntity> page = hasMore ? rows.subList(0, limit) : rows;
        String nextCursor =
                hasMore && !page.isEmpty()
                        ? RunModels.encodeCursor(
                                page.getLast().getCreatedAt(), page.getLast().getId())
                        : null;
        List<RunResponse> items =
                page.stream()
                        .map(run -> RunResponse.fromGraphRun(run, loadPendingTickets(run)))
                        .toList();
        return new RunListResponse(items, nextCursor);
    }

    public RunToolCallListResponse listToolCalls(String runId, long afterOrdinal, int limit) {
        int safeLimit = Math.max(1, Math.min(RunModels.MAX_LIST_LIMIT, limit));
        List<ToolCallAuditEntity> fetched =
                toolCallAuditMapper.listByRunAfterOrdinal(runId, afterOrdinal, safeLimit + 1);
        boolean hasMore = fetched.size() > safeLimit;
        List<ToolCallAuditEntity> page = hasMore ? fetched.subList(0, safeLimit) : fetched;
        List<RunToolCallSummaryResponse> items =
                page.stream().map(RunToolCallSummaryResponse::fromAudit).toList();
        Long nextAfter = hasMore && !page.isEmpty() ? page.getLast().getOrdinal() : null;
        return new RunToolCallListResponse(items, nextAfter);
    }

    public RunToolCallDetailResponse getToolCall(String runId, String callId) {
        ToolCallAuditEntity audit = toolCallAuditMapper.selectByRunAndCallId(runId, callId);
        if (audit == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "tool_call_not_found");
        }
        String fullOutput = audit.getOutputText();
        if (audit.getResultArtifactId() != null && audit.getThreadId() != null) {
            fullOutput =
                    artifactStore
                            .readText(audit.getThreadId(), audit.getResultArtifactId())
                            .orElse(fullOutput);
        }
        return new RunToolCallDetailResponse(
                audit.getId(),
                audit.getRunId(),
                audit.getProtocolToolCallId() != null
                        ? audit.getProtocolToolCallId()
                        : audit.getId(),
                audit.getOrdinal() == null ? 0L : audit.getOrdinal(),
                audit.getToolId(),
                audit.getFunctionName() != null ? audit.getFunctionName() : audit.getToolId(),
                "mcp".equalsIgnoreCase(audit.getToolKind()) ? ToolKind.MCP : ToolKind.BUILTIN,
                RunModels.mapToolCallStatus(audit.getStatus()),
                audit.getProposedArguments(),
                audit.getApprovedArguments(),
                audit.getApprovedBy(),
                audit.getApprovedAt(),
                audit.getSummaryText(),
                fullOutput,
                audit.getResultArtifactId(),
                audit.getErrorCode(),
                audit.getDurationMs(),
                audit.getCreatedAt());
    }

    public List<InterruptTicketEntity> loadPendingTickets(GraphRunEntity run) {
        if (run == null) {
            return List.of();
        }
        return interruptTicketMapper.selectPendingByRunId(run.getId());
    }
}
