package com.athena.run.service;

import com.athena.common.CommonUtils;
import com.athena.common.Hashes;
import com.athena.common.Ids;
import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.entity.InterruptTicketEntity;
import com.athena.graph.checkpoint.entity.ThreadBranchEntity;
import com.athena.graph.checkpoint.entity.ThreadEntity;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.checkpoint.enums.GraphRunTriggerType;
import com.athena.graph.checkpoint.enums.InterruptTicketStatus;
import com.athena.graph.checkpoint.enums.ThreadBranchStatus;
import com.athena.graph.checkpoint.mapper.GraphRunMapper;
import com.athena.graph.checkpoint.mapper.InterruptTicketMapper;
import com.athena.graph.checkpoint.mapper.ThreadBranchMapper;
import com.athena.graph.checkpoint.mapper.ThreadMapper;
import com.athena.graph.core.InterruptType;
import com.athena.graph.projection.RunStepMetricEntity;
import com.athena.graph.projection.RunStepMetricMapper;
import com.athena.graph.projection.ToolCallAuditEntity;
import com.athena.graph.projection.ToolCallAuditMapper;
import com.athena.graph.timetravel.ForkReason;
import com.athena.graph.timetravel.TimeTravelModels.ForkRequest;
import com.athena.graph.timetravel.TimeTravelModels.ForkResult;
import com.athena.graph.timetravel.TimeTravelService;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.llm.service.ModelProfileService;
import com.athena.run.entity.RunRequestEntity;
import com.athena.run.enums.ApprovalDecision;
import com.athena.run.enums.RunRequestOperation;
import com.athena.run.graph.AthenaGraphRunRuntimeFactory;
import com.athena.run.mapper.RunRequestMapper;
import com.athena.run.model.RunModels;
import com.athena.run.model.RunModels.DecodedCursor;
import com.athena.run.model.RunModels.RunEventListResponse;
import com.athena.run.model.RunModels.RunEventResponse;
import com.athena.run.model.RunModels.RunInteractionsSubmitRequest;
import com.athena.run.model.RunModels.RunListResponse;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunModels.RunRetryRequest;
import com.athena.run.model.RunModels.RunSubmitRequest;
import com.athena.run.model.RunModels.RunToolCallDetailResponse;
import com.athena.run.model.RunModels.RunToolCallListResponse;
import com.athena.run.model.RunModels.RunToolCallSummaryResponse;
import com.athena.run.model.RunModels.ToolApprovalDecisionItem;
import com.athena.run.model.RunModels.UserInputAnswerItem;
import com.athena.session.entity.SessionEntity;
import com.athena.session.enums.SessionOrigin;
import com.athena.session.mapper.SessionMapper;
import com.athena.systemprompt.entity.SystemPromptSettingEntity;
import com.athena.systemprompt.enums.SystemPromptKind;
import com.athena.systemprompt.mapper.SystemPromptSettingMapper;
import com.athena.web.DomainException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RunService {

    private final SessionMapper sessionMapper;
    private final ThreadMapper threadMapper;
    private final ThreadBranchMapper threadBranchMapper;
    private final GraphRunMapper graphRunMapper;
    private final InterruptTicketMapper interruptTicketMapper;
    private final ToolCallAuditMapper toolCallAuditMapper;
    private final RunStepMetricMapper runStepMetricMapper;
    private final RunRequestMapper runRequestMapper;
    private final SystemPromptSettingMapper systemPromptSettingMapper;
    private final ModelProfileService modelProfileService;
    private final GraphArtifactStore artifactStore;
    private final AutoTitleService autoTitleService;
    private final StringRedisTemplate redisTemplate;
    private final TimeTravelService timeTravelService;
    private final Clock clock;

    public RunService(
            SessionMapper sessionMapper,
            ThreadMapper threadMapper,
            ThreadBranchMapper threadBranchMapper,
            GraphRunMapper graphRunMapper,
            InterruptTicketMapper interruptTicketMapper,
            ToolCallAuditMapper toolCallAuditMapper,
            RunStepMetricMapper runStepMetricMapper,
            RunRequestMapper runRequestMapper,
            SystemPromptSettingMapper systemPromptSettingMapper,
            ModelProfileService modelProfileService,
            @Nullable GraphArtifactStore artifactStore,
            @Nullable AutoTitleService autoTitleService,
            @Nullable StringRedisTemplate redisTemplate,
            Clock clock) {
        this(
                sessionMapper,
                threadMapper,
                threadBranchMapper,
                graphRunMapper,
                interruptTicketMapper,
                toolCallAuditMapper,
                runStepMetricMapper,
                runRequestMapper,
                systemPromptSettingMapper,
                modelProfileService,
                artifactStore,
                autoTitleService,
                redisTemplate,
                null,
                clock);
    }

    @Autowired
    public RunService(
            SessionMapper sessionMapper,
            ThreadMapper threadMapper,
            ThreadBranchMapper threadBranchMapper,
            GraphRunMapper graphRunMapper,
            InterruptTicketMapper interruptTicketMapper,
            ToolCallAuditMapper toolCallAuditMapper,
            RunStepMetricMapper runStepMetricMapper,
            RunRequestMapper runRequestMapper,
            SystemPromptSettingMapper systemPromptSettingMapper,
            ModelProfileService modelProfileService,
            @Nullable GraphArtifactStore artifactStore,
            @Nullable AutoTitleService autoTitleService,
            @Nullable StringRedisTemplate redisTemplate,
            @Nullable TimeTravelService timeTravelService,
            Clock clock) {
        this.sessionMapper = sessionMapper;
        this.threadMapper = threadMapper;
        this.threadBranchMapper = threadBranchMapper;
        this.graphRunMapper = graphRunMapper;
        this.interruptTicketMapper = interruptTicketMapper;
        this.toolCallAuditMapper = toolCallAuditMapper;
        this.runStepMetricMapper = runStepMetricMapper;
        this.runRequestMapper = runRequestMapper;
        this.systemPromptSettingMapper = systemPromptSettingMapper;
        this.modelProfileService = modelProfileService;
        this.artifactStore = artifactStore;
        this.autoTitleService = autoTitleService;
        this.redisTemplate = redisTemplate;
        this.timeTravelService = timeTravelService;
        this.clock = clock;
    }

    @Transactional(rollbackFor = Exception.class)
    public RunResponse createRun(
            String sessionId,
            String ownerId,
            String authSessionId,
            RunSubmitRequest req) {
        return createRunInternal(sessionId, ownerId, req, SessionOrigin.USER, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public RunResponse createEvalRun(
            String sessionId,
            String ownerId,
            String evalTrialId,
            RunSubmitRequest req) {
        return createRunInternal(sessionId, ownerId, req, SessionOrigin.EVAL, evalTrialId);
    }

    public RunListResponse listRuns(String sessionId, String ownerId, String cursor, int limit) {
        if (limit < 1 || limit > RunModels.MAX_LIST_LIMIT) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "run_limit_invalid");
        }
        requireVisibleSession(sessionId, ownerId);
        DecodedCursor decoded = RunModels.decodeCursor(cursor);
        List<GraphRunEntity> rows = graphRunMapper.listBySessionCursor(
                sessionId,
                ownerId,
                decoded != null ? decoded.createdAt() : null,
                decoded != null ? decoded.id() : null,
                limit + 1);
        boolean hasMore = rows.size() > limit;
        List<GraphRunEntity> page = hasMore ? rows.subList(0, limit) : rows;
        String nextCursor = hasMore && !page.isEmpty()
                ? RunModels.encodeCursor(page.getLast().getCreatedAt(), page.getLast().getId())
                : null;
        List<RunResponse> items = page.stream()
                .map(run -> RunResponse.fromGraphRun(run, loadPendingTickets(run)))
                .toList();
        return new RunListResponse(items, nextCursor);
    }

    public RunResponse getRun(String sessionId, String ownerId, String runId) {
        GraphRunEntity run = requireVisibleRun(sessionId, ownerId, runId);
        return RunResponse.fromGraphRun(run, loadPendingTickets(run));
    }

    @Transactional(rollbackFor = Exception.class)
    public RunResponse cancelRun(String sessionId, String ownerId, String runId) {
        GraphRunEntity run = requireVisibleRun(sessionId, ownerId, runId);
        Instant now = clock.instant();
        if (run.getStatus() == GraphRunStatus.QUEUED
                || run.getStatus() == GraphRunStatus.WAITING_FOR_INTERACTION) {
            interruptTicketMapper.cancelPendingByRunId(run.getId(), now);
            run.setStatus(GraphRunStatus.CANCELLED);
            run.setErrorCode("run_cancelled");
            run.setFinishedAt(now);
            run.setUpdatedAt(now);
            graphRunMapper.updateById(run);
            return RunResponse.fromGraphRun(run, List.of());
        }
        if (run.getStatus() == GraphRunStatus.RUNNING) {
            graphRunMapper.requestCancel(run.getId(), now);
            CommonUtils.runAfterCommit(() -> publishCancelSignal(run.getId()));
        }
        GraphRunEntity refreshed = graphRunMapper.selectById(run.getId());
        return RunResponse.fromGraphRun(refreshed, loadPendingTickets(refreshed));
    }

    @Transactional(rollbackFor = Exception.class)
    public RunResponse retryRun(
            String sessionId,
            String ownerId,
            String runId,
            String authSessionId,
            RunRetryRequest req) {
        if (req == null || req.requestId() == null || req.requestId().isBlank()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "run_request_id_required");
        }
        SessionEntity session = sessionMapper.selectActiveByIdAndOwnerForUpdate(sessionId, ownerId);
        if (session == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_not_found");
        }
        GraphRunEntity original = requireVisibleRun(sessionId, ownerId, runId);
        String requestId = req.requestId().trim();
        String fingerprint = Hashes.sha256Hex(sessionId + "|" + ownerId + "|retry|" + original.getId());
        RunResponse existingResponse = checkIdempotentOperation(
                ownerId, sessionId, RunRequestOperation.RETRY, requestId, fingerprint);
        if (existingResponse != null) {
            return existingResponse;
        }
        Instant now = clock.instant();
        RunResponse forkedResponse = tryForkRetry(
                original, sessionId, ownerId, requestId, fingerprint, now);
        if (forkedResponse != null) {
            return forkedResponse;
        }
        if (graphRunMapper.countActiveByBranchId(original.getBranchId()) > 0) {
            throw new DomainException(HttpStatus.CONFLICT, "session_has_active_run");
        }
        GraphRunTriggerType triggerType = GraphRunTriggerType.USER_MESSAGE;
        String baseCheckpointId = original.getBaseCheckpointId();
        Map<String, Object> triggerPayload =
                original.getTriggerPayload() == null ? Map.of() : original.getTriggerPayload();
        if (original.getStatus() == GraphRunStatus.FAILED && original.getBaseCheckpointId() == null) {
            ThreadBranchEntity branch = threadBranchMapper.selectById(original.getBranchId());
            if (branch != null && branch.getHeadCheckpointId() != null) {
                triggerType = GraphRunTriggerType.FORK_RETRY;
                baseCheckpointId = branch.getHeadCheckpointId();
                triggerPayload = Map.of("state_patch", Map.of());
            }
        }
        GraphRunEntity retry = new GraphRunEntity();
        retry.setId(Ids.newId("run"));
        retry.setThreadId(original.getThreadId());
        retry.setBranchId(original.getBranchId());
        retry.setGraphVersionId(original.getGraphVersionId());
        retry.setSessionId(sessionId);
        retry.setOwnerId(ownerId);
        retry.setOrigin(original.getOrigin() == null ? "user" : original.getOrigin());
        retry.setEvalTrialId(original.getEvalTrialId());
        retry.setModelProfileId(original.getModelProfileId());
        retry.setRetryOfRunId(original.getId());
        retry.setMetadata(original.getMetadata() == null ? Map.of() : new LinkedHashMap<>(original.getMetadata()));
        retry.setTriggerType(triggerType);
        retry.setTriggerPayload(triggerPayload);
        retry.setBaseCheckpointId(baseCheckpointId);
        retry.setStatus(GraphRunStatus.QUEUED);
        retry.setExecutionEpoch(0L);
        retry.setMaxAttempts(3);
        retry.setUsage(Map.of());
        retry.setQueuedAt(now);
        retry.setCreatedAt(now);
        retry.setUpdatedAt(now);
        graphRunMapper.insert(retry);
        insertIdempotencyRecord(
                ownerId, sessionId, RunRequestOperation.RETRY, requestId, fingerprint, retry.getId(), now);
        return RunResponse.fromGraphRun(retry, List.of());
    }

    private RunResponse tryForkRetry(
            GraphRunEntity original,
            String sessionId,
            String ownerId,
            String requestId,
            String fingerprint,
            Instant now) {
        if (timeTravelService == null || original.getBaseCheckpointId() == null) {
            return null;
        }
        ForkResult forked = timeTravelService.forkAndResume(
                ownerId,
                false,
                new ForkRequest(
                        original.getThreadId(),
                        original.getBaseCheckpointId(),
                        original.getBranchId(),
                        null,
                        ForkReason.USER_RETRY,
                        Map.of(),
                        original.getModelProfileId(),
                        null,
                        true,
                        original.getTriggerPayload(),
                        true,
                        original.getEvalTrialId(),
                        original.getMetadata()));
        GraphRunEntity forkedRun = graphRunMapper.selectById(forked.runId());
        if (forkedRun == null) {
            return null;
        }
        forkedRun.setRetryOfRunId(original.getId());
        graphRunMapper.updateById(forkedRun);
        insertIdempotencyRecord(
                ownerId, sessionId, RunRequestOperation.RETRY, requestId, fingerprint, forkedRun.getId(), now);
        return RunResponse.fromGraphRun(forkedRun, List.of());
    }

    @Transactional(rollbackFor = Exception.class)
    public RunResponse submitInteractions(
            String sessionId,
            String ownerId,
            String runId,
            RunInteractionsSubmitRequest req) {
        if (req == null || req.requestId() == null || req.requestId().isBlank()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "run_request_id_required");
        }
        GraphRunEntity run = requireVisibleRun(sessionId, ownerId, runId);
        if (run.getStatus() != GraphRunStatus.WAITING_FOR_INTERACTION) {
            throw new DomainException(HttpStatus.CONFLICT, "run_not_waiting_for_interaction");
        }
        List<InterruptTicketEntity> pending = interruptTicketMapper.selectPendingByRunIdForUpdate(run.getId());
        if (pending.isEmpty()) {
            throw new DomainException(HttpStatus.CONFLICT, "no_pending_interactions");
        }

        Instant now = clock.instant();
        Map<String, Object> resumePayloads = new LinkedHashMap<>();
        Map<String, String> interruptNamespaces = new LinkedHashMap<>();
        int resolvedCount = resolveApprovalItems(
                pending, ownerId, req.approvals(), now, resumePayloads, interruptNamespaces);
        resolvedCount += resolveInputItems(
                pending, ownerId, req.inputs(), now, resumePayloads, interruptNamespaces);

        if (resolvedCount == 0) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "no_interactions_submitted");
        }

        List<InterruptTicketEntity> remaining = interruptTicketMapper.selectPendingByRunId(run.getId());
        if (remaining.isEmpty()) {
            resumeRunWithAllDecisions(run.getId(), resumePayloads, interruptNamespaces, now);
        }
        GraphRunEntity refreshed = graphRunMapper.selectById(run.getId());
        return RunResponse.fromGraphRun(refreshed, remaining);
    }

    private int resolveApprovalItems(
            List<InterruptTicketEntity> pending,
            String ownerId,
            List<ToolApprovalDecisionItem> items,
            Instant now,
            Map<String, Object> resumePayloads,
            Map<String, String> interruptNamespaces) {
        if (items == null || items.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (ToolApprovalDecisionItem item : items) {
            InterruptTicketEntity ticket = findMatchingApprovalTicket(pending, item.callId());
            if (ticket == null) {
                throw new DomainException(HttpStatus.NOT_FOUND, "interaction_ticket_not_found");
            }
            requireActorCanApproveTicket(ticket, ownerId);
            validateSandboxHashIfRequired(ticket, item);
            boolean approve = item.decision() == ApprovalDecision.APPROVE;
            InterruptTicketStatus status = approve ? InterruptTicketStatus.APPROVED : InterruptTicketStatus.REJECTED;
            Map<String, Object> decisionPayload = Map.of(
                    "decision", approve ? "approved" : "rejected",
                    "approved_by", ownerId,
                    "resolved_at", now.toString());
            interruptTicketMapper.resolveTicket(ticket.getId(), status.value(), ownerId, decisionPayload, now);
            resumePayloads.put(ticket.getId(), decisionPayload);
            interruptNamespaces.put(ticket.getId(), ticket.getCheckpointNs() == null ? "" : ticket.getCheckpointNs());
            count++;
        }
        return count;
    }

    private void requireActorCanApproveTicket(InterruptTicketEntity ticket, String actorId) {
        if ("ALL".equalsIgnoreCase(ticket.getApprovalMode())) {
            throw new DomainException(HttpStatus.FORBIDDEN, "cross_role_approval_required");
        }
        List<String> assignedActors = ticket.getAssignedActorIds();
        List<String> assignedRoles = ticket.getAssignedRoleIds();
        boolean hasActorRestriction = assignedActors != null && !assignedActors.isEmpty();
        boolean hasRoleRestriction = assignedRoles != null && !assignedRoles.isEmpty();
        if (!hasActorRestriction && !hasRoleRestriction) {
            return;
        }
        if (hasActorRestriction && actorId != null && assignedActors.contains(actorId)) {
            return;
        }
        throw new DomainException(HttpStatus.FORBIDDEN, "approval_actor_forbidden");
    }

    private int resolveInputItems(
            List<InterruptTicketEntity> pending,
            String ownerId,
            List<UserInputAnswerItem> items,
            Instant now,
            Map<String, Object> resumePayloads,
            Map<String, String> interruptNamespaces) {
        if (items == null || items.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (UserInputAnswerItem item : items) {
            InterruptTicketEntity ticket = findMatchingInputTicket(pending, item.inputRequestId());
            if (ticket == null) {
                throw new DomainException(HttpStatus.NOT_FOUND, "interaction_ticket_not_found");
            }
            String text = item.text() == null ? "" : item.text().trim();
            if (text.isEmpty()) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "user_input_answer_empty");
            }
            Map<String, Object> decisionPayload = Map.of(
                    "answer", text,
                    "text", text,
                    "resolved_by", ownerId,
                    "resolved_at", now.toString());
            interruptTicketMapper.resolveTicket(
                    ticket.getId(), InterruptTicketStatus.APPROVED.value(), ownerId, decisionPayload, now);
            resumePayloads.put(ticket.getId(), decisionPayload);
            interruptNamespaces.put(ticket.getId(), ticket.getCheckpointNs() == null ? "" : ticket.getCheckpointNs());
            count++;
        }
        return count;
    }

    private void resumeRunWithAllDecisions(
            String runId,
            Map<String, Object> latestPayloads,
            Map<String, String> latestNamespaces,
            Instant now) {
        Map<String, Object> allResumePayloads = new LinkedHashMap<>();
        Map<String, String> allInterruptNamespaces = new LinkedHashMap<>();
        for (InterruptTicketEntity ticket : interruptTicketMapper.selectByRunId(runId)) {
            if (ticket.getDecision() != null && !ticket.getDecision().isEmpty()) {
                allResumePayloads.put(ticket.getId(), ticket.getDecision());
                allInterruptNamespaces.put(
                        ticket.getId(),
                        ticket.getCheckpointNs() == null ? "" : ticket.getCheckpointNs());
            }
        }
        allResumePayloads.putAll(latestPayloads);
        allInterruptNamespaces.putAll(latestNamespaces);
        Map<String, Object> triggerPayload = new LinkedHashMap<>();
        triggerPayload.put("resume_payloads", allResumePayloads);
        triggerPayload.put("interrupt_namespaces", allInterruptNamespaces);
        graphRunMapper.resumeWaitingRun(runId, triggerPayload, now);
    }

    public RunEventListResponse listEvents(
            String sessionId, String ownerId, String runId, long afterSequence, int limit) {
        requireVisibleRun(sessionId, ownerId, runId);
        List<RunStepMetricEntity> metrics = runStepMetricMapper.listByRunId(runId);
        List<RunEventResponse> items = new ArrayList<>();
        long seq = 0L;
        for (RunStepMetricEntity metric : metrics) {
            seq++;
            if (seq <= afterSequence) {
                continue;
            }
            if (items.size() >= limit) {
                break;
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("checkpoint_ns", metric.getCheckpointNs());
            payload.put("checkpoint_id", metric.getCheckpointId());
            payload.put("superstep", metric.getSuperstep());
            payload.put("node_id", metric.getNodeId());
            payload.put("status", metric.getStatus());
            payload.put("duration_ms", metric.getDurationMs());
            items.add(new RunEventResponse(
                    metric.getId(),
                    runId,
                    seq,
                    "node_" + metric.getStatus().toLowerCase(),
                    payload,
                    metric.getCreatedAt()));
        }
        Long nextAfter = items.size() >= limit && !items.isEmpty() ? items.getLast().sequence() : null;
        return new RunEventListResponse(items, nextAfter);
    }

    public RunToolCallListResponse listToolCalls(
            String sessionId, String ownerId, String runId, long afterOrdinal, int limit) {
        requireVisibleRun(sessionId, ownerId, runId);
        int safeLimit = Math.max(1, Math.min(RunModels.MAX_LIST_LIMIT, limit));
        List<ToolCallAuditEntity> fetched = toolCallAuditMapper.listByRunAfterOrdinal(
                runId, afterOrdinal, safeLimit + 1);
        boolean hasMore = fetched.size() > safeLimit;
        List<ToolCallAuditEntity> page = hasMore ? fetched.subList(0, safeLimit) : fetched;
        List<RunToolCallSummaryResponse> items = page.stream()
                .map(RunToolCallSummaryResponse::fromAudit)
                .toList();
        Long nextAfter = hasMore && !page.isEmpty() ? page.getLast().getOrdinal() : null;
        return new RunToolCallListResponse(items, nextAfter);
    }

    public RunToolCallDetailResponse getToolCall(
            String sessionId, String ownerId, String runId, String callId) {
        requireVisibleRun(sessionId, ownerId, runId);
        ToolCallAuditEntity audit = toolCallAuditMapper.selectByRunAndCallId(runId, callId);
        if (audit == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "tool_call_not_found");
        }
        String fullOutput = audit.getOutputText();
        if (audit.getResultArtifactId() != null && artifactStore != null && audit.getThreadId() != null) {
            fullOutput = artifactStore.readText(audit.getThreadId(), audit.getResultArtifactId())
                    .orElse(fullOutput);
        }
        return new RunToolCallDetailResponse(
                audit.getId(),
                audit.getRunId(),
                audit.getProtocolToolCallId() != null ? audit.getProtocolToolCallId() : audit.getId(),
                audit.getOrdinal() == null ? 0L : audit.getOrdinal(),
                audit.getToolId(),
                audit.getFunctionName() != null ? audit.getFunctionName() : audit.getToolId(),
                "mcp".equalsIgnoreCase(audit.getToolKind())
                        ? com.athena.run.enums.ToolKind.MCP
                        : com.athena.run.enums.ToolKind.BUILTIN,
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

    private RunResponse createRunInternal(
            String sessionId,
            String ownerId,
            RunSubmitRequest req,
            SessionOrigin origin,
            String evalTrialId) {
        if (req == null || req.requestId() == null || req.requestId().isBlank()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "run_request_id_required");
        }
        String text = req.text() == null ? "" : req.text().trim();
        if (text.isEmpty() || text.length() > RunModels.MAX_TEXT_LENGTH) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "run_text_invalid");
        }

        SessionEntity session = sessionMapper.selectActiveByIdAndOwnerForUpdate(sessionId, ownerId);
        if (session == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_not_found");
        }

        String fingerprint = Hashes.sha256Hex(
                sessionId + "|" + ownerId + "|" + text + "|" + Objects.toString(req.modelProfileId(), ""));
        RunResponse existingResponse = checkIdempotentOperation(
                ownerId, sessionId, RunRequestOperation.SUBMIT, req.requestId().trim(), fingerprint);
        if (existingResponse != null) {
            return existingResponse;
        }
        Instant now = clock.instant();
        ThreadEntity thread = getOrCreateThread(sessionId, ownerId, now);
        ThreadBranchEntity branch = getOrCreateMainBranch(thread, now);
        if (graphRunMapper.countActiveByBranchId(branch.getId()) > 0) {
            throw new DomainException(HttpStatus.CONFLICT, "session_has_active_run");
        }
        ModelSnapshot modelSnapshot = modelProfileService.buildModelSnapshot(req.modelProfileId());
        String modelProfileId = modelSnapshot != null ? modelSnapshot.id() : req.modelProfileId();
        Map<String, Object> metadata = buildRunMetadata(req);

        GraphRunEntity run = buildQueuedGraphRun(
                thread, branch, sessionId, ownerId, origin, evalTrialId, modelProfileId, metadata, text, now);
        graphRunMapper.insert(run);
        insertIdempotencyRecord(
                ownerId, sessionId, RunRequestOperation.SUBMIT, req.requestId().trim(), fingerprint, run.getId(), now);

        if (origin == SessionOrigin.USER && autoTitleService != null && session.getTitle() == null) {
            CommonUtils.runAfterCommit(() ->
                    autoTitleService.scheduleAutoTitleIfEmpty(ownerId, sessionId, modelProfileId, text));
        }
        return RunResponse.fromGraphRun(run, List.of());
    }

    private RunResponse checkIdempotentOperation(
            String ownerId,
            String sessionId,
            RunRequestOperation operation,
            String requestId,
            String fingerprint) {
        RunRequestEntity existing = runRequestMapper.selectByScopeKey(
                ownerId, sessionId, operation.value(), requestId);
        if (existing == null) {
            return null;
        }
        if (!fingerprint.equals(existing.getRequestFingerprint())) {
            throw new DomainException(HttpStatus.CONFLICT, "idempotency_key_conflict");
        }
        Object existingRunId = existing.getResult() == null ? null : existing.getResult().get("run_id");
        if (existingRunId instanceof String rid) {
            GraphRunEntity found = graphRunMapper.selectById(rid);
            if (found != null) {
                return RunResponse.fromGraphRun(found, loadPendingTickets(found));
            }
        }
        return null;
    }

    private Map<String, Object> buildRunMetadata(RunSubmitRequest req) {
        SystemPromptSettingEntity mainPromptSetting =
                systemPromptSettingMapper.selectById(SystemPromptKind.MAIN.value());
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (mainPromptSetting != null && mainPromptSetting.getCurrentVersionId() != null) {
            metadata.put("main_prompt_version_id", mainPromptSetting.getCurrentVersionId());
        }
        if (req.skillIds() != null && !req.skillIds().isEmpty()) {
            metadata.put("selected_skill_ids", req.skillIds());
        }
        if (req.inputFileIds() != null && !req.inputFileIds().isEmpty()) {
            metadata.put("input_file_ids", req.inputFileIds());
        }
        if (req.knowledgeBaseIds() != null) {
            metadata.put("knowledge_base_ids", req.knowledgeBaseIds());
        }
        return metadata;
    }

    private GraphRunEntity buildQueuedGraphRun(
            ThreadEntity thread,
            ThreadBranchEntity branch,
            String sessionId,
            String ownerId,
            SessionOrigin origin,
            String evalTrialId,
            String modelProfileId,
            Map<String, Object> metadata,
            String text,
            Instant now) {
        GraphRunEntity run = new GraphRunEntity();
        run.setId(Ids.newId("run"));
        run.setThreadId(thread.getId());
        run.setBranchId(branch.getId());
        run.setGraphVersionId(AthenaGraphRunRuntimeFactory.CONVERSATION_GRAPH_VERSION_ID);
        run.setSessionId(sessionId);
        run.setOwnerId(ownerId);
        run.setOrigin(origin == SessionOrigin.EVAL ? "eval" : "user");
        run.setEvalTrialId(evalTrialId);
        run.setModelProfileId(modelProfileId);
        run.setMetadata(metadata);
        run.setTriggerType(GraphRunTriggerType.USER_MESSAGE);
        run.setTriggerPayload(Map.of("user_text", text));
        run.setBaseCheckpointId(branch.getHeadCheckpointId());
        run.setStatus(GraphRunStatus.QUEUED);
        run.setExecutionEpoch(0L);
        run.setMaxAttempts(3);
        run.setUsage(Map.of());
        run.setQueuedAt(now);
        run.setCreatedAt(now);
        run.setUpdatedAt(now);
        return run;
    }

    private void insertIdempotencyRecord(
            String ownerId,
            String sessionId,
            RunRequestOperation operation,
            String requestId,
            String fingerprint,
            String runId,
            Instant now) {
        RunRequestEntity idempotency = new RunRequestEntity();
        idempotency.setId(Ids.newId("rreq"));
        idempotency.setOwnerId(ownerId);
        idempotency.setSessionId(sessionId);
        idempotency.setOperation(operation);
        idempotency.setIdempotencyKey(requestId);
        idempotency.setRequestFingerprint(fingerprint);
        idempotency.setResult(Map.of("run_id", runId));
        idempotency.setCreatedAt(now);
        runRequestMapper.insert(idempotency);
    }

    private ThreadEntity getOrCreateThread(String sessionId, String ownerId, Instant now) {
        ThreadEntity existing = threadMapper.selectBySessionIdForUpdate(sessionId);
        if (existing != null) {
            return existing;
        }
        ThreadEntity thread = new ThreadEntity();
        thread.setId(Ids.newId("thr"));
        thread.setSessionId(sessionId);
        thread.setOwnerId(ownerId);
        thread.setDefaultGraphVersionId(AthenaGraphRunRuntimeFactory.CONVERSATION_GRAPH_VERSION_ID);
        thread.setCreatedAt(now);
        thread.setUpdatedAt(now);
        threadMapper.insert(thread);
        return thread;
    }

    private ThreadBranchEntity getOrCreateMainBranch(ThreadEntity thread, Instant now) {
        if (thread.getActiveBranchId() != null) {
            ThreadBranchEntity active = threadBranchMapper.selectById(thread.getActiveBranchId());
            if (active != null) {
                return active;
            }
        }
        ThreadBranchEntity branch = new ThreadBranchEntity();
        branch.setId(Ids.newId("br"));
        branch.setThreadId(thread.getId());
        branch.setName("main");
        branch.setStatus(ThreadBranchStatus.ACTIVE);
        branch.setCreatedAt(now);
        branch.setUpdatedAt(now);
        threadBranchMapper.insert(branch);

        thread.setActiveBranchId(branch.getId());
        thread.setUpdatedAt(now);
        threadMapper.updateById(thread);
        return branch;
    }

    private SessionEntity requireVisibleSession(String sessionId, String ownerId) {
        SessionEntity session = sessionMapper.selectById(sessionId);
        if (session == null || !ownerId.equals(session.getOwnerId()) || session.getDeletedAt() != null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_not_found");
        }
        return session;
    }

    private GraphRunEntity requireVisibleRun(String sessionId, String ownerId, String runId) {
        requireVisibleSession(sessionId, ownerId);
        GraphRunEntity run = graphRunMapper.selectById(runId);
        if (run == null || !sessionId.equals(run.getSessionId()) || !ownerId.equals(run.getOwnerId())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "run_not_found");
        }
        return run;
    }

    private List<InterruptTicketEntity> loadPendingTickets(GraphRunEntity run) {
        if (run == null || run.getStatus() != GraphRunStatus.WAITING_FOR_INTERACTION) {
            return List.of();
        }
        return interruptTicketMapper.selectPendingByRunId(run.getId());
    }

    private static InterruptTicketEntity findMatchingApprovalTicket(
            List<InterruptTicketEntity> pending, String callId) {
        for (InterruptTicketEntity ticket : pending) {
            if (ticket.getInterruptType() == InterruptType.USER_INPUT) {
                continue;
            }
            if (Objects.equals(ticket.getId(), callId)) {
                return ticket;
            }
            Object protoId = ticket.getPayload() == null ? null : ticket.getPayload().get("protocol_tool_call_id");
            if (Objects.equals(protoId, callId)) {
                return ticket;
            }
        }
        return null;
    }

    private static InterruptTicketEntity findMatchingInputTicket(
            List<InterruptTicketEntity> pending, String inputRequestId) {
        for (InterruptTicketEntity ticket : pending) {
            if (ticket.getInterruptType() != InterruptType.USER_INPUT) {
                continue;
            }
            if (Objects.equals(ticket.getId(), inputRequestId)) {
                return ticket;
            }
        }
        return null;
    }

    private static void validateSandboxHashIfRequired(
            InterruptTicketEntity ticket, ToolApprovalDecisionItem item) {
        if (item.decision() != ApprovalDecision.APPROVE || ticket.getPayload() == null) {
            return;
        }
        Object expected = ticket.getPayload().get("script_sha256");
        if (expected instanceof String sha && !sha.isBlank()) {
            if (item.expectedScriptSha256() == null || !sha.equalsIgnoreCase(item.expectedScriptSha256().trim())) {
                throw new DomainException(HttpStatus.CONFLICT, "sandbox_script_hash_mismatch");
            }
        }
    }

    private void publishCancelSignal(String runId) {
        if (redisTemplate == null) {
            return;
        }
        try {
            redisTemplate.convertAndSend(
                    RunStreamProtocol.NOTIFY_CHANNEL, RunStreamProtocol.formatCancelNotifyPayload(runId));
        } catch (Exception ignored) {
        }
    }
}
