package com.athena.run.service;

import com.athena.common.CommonUtils;
import com.athena.common.Hashes;
import com.athena.common.Ids;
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
import com.athena.graph.checkpoint.model.GraphRunUsage;
import com.athena.graph.core.InterruptType;
import com.athena.graph.timetravel.ForkReason;
import com.athena.graph.timetravel.GraphVersionBindingResolver;
import com.athena.graph.timetravel.TimeTravelModels.ForkRequest;
import com.athena.graph.timetravel.TimeTravelModels.ForkResult;
import com.athena.graph.timetravel.TimeTravelService;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.llm.service.ModelProfileService;
import com.athena.run.entity.RunRequestEntity;
import com.athena.run.entity.RunRequestResult;
import com.athena.run.enums.ApprovalDecision;
import com.athena.run.enums.RunRequestOperation;
import com.athena.run.mapper.RunRequestMapper;
import com.athena.run.model.RunModels;
import com.athena.run.model.RunModels.RunEventListResponse;
import com.athena.run.model.RunModels.RunInteractionsSubmitRequest;
import com.athena.run.model.RunModels.RunListQuery;
import com.athena.run.model.RunModels.RunListResponse;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunModels.RunRetryRequest;
import com.athena.run.model.RunModels.RunSubmitRequest;
import com.athena.run.model.RunModels.RunToolCallDetailResponse;
import com.athena.run.model.RunModels.RunToolCallListResponse;
import com.athena.run.model.RunModels.ToolApprovalDecisionItem;
import com.athena.run.model.RunModels.UserInputAnswerItem;
import com.athena.session.entity.SessionEntity;
import com.athena.session.enums.SessionOrigin;
import com.athena.session.service.SessionAccessService;
import com.athena.systemprompt.entity.SystemPromptSettingEntity;
import com.athena.systemprompt.enums.SystemPromptKind;
import com.athena.systemprompt.mapper.SystemPromptSettingMapper;
import com.athena.web.DomainException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Service
public class RunService {

    private static final Logger log = LoggerFactory.getLogger(RunService.class);

    private static final String RUN_ID_PREFIX = "run";
    private static final String RUN_REQUEST_ID_PREFIX = "rreq";
    private static final String THREAD_ID_PREFIX = "thr";
    private static final String BRANCH_ID_PREFIX = "br";
    private static final String DEFAULT_BRANCH_NAME = "main";
    private static final String ORIGIN_USER = "user";
    private static final String ORIGIN_EVAL = "eval";
    private static final String APPROVAL_MODE_ALL = "ALL";
    private static final int DEFAULT_MAX_ATTEMPTS = 3;
    private static final String ERROR_BRANCH_NOT_FOUND = "branch_not_found";
    private static final String ERROR_BRANCH_NOT_ACTIVE = "branch_not_active";

    private record IdempotencyKey(
            String ownerId,
            String sessionId,
            RunRequestOperation operation,
            String requestId,
            String fingerprint) {}

    private record RetryTriggerSpec(
            GraphRunTriggerType triggerType,
            String startCheckpointId,
            Map<String, Object> triggerPayload) {}

    // 统一维护一次交互提交产生的恢复载荷与命名空间映射，避免在多个方法间传递双 Map 输出参数
    private static final class InteractionBatch {
        private final Map<String, Object> resumePayloads = new LinkedHashMap<>();
        private final Map<String, String> interruptNamespaces = new LinkedHashMap<>();
        private int resolvedCount;

        void recordDecision(InterruptTicketEntity ticket, Map<String, Object> decisionPayload) {
            resumePayloads.put(ticket.getId(), decisionPayload);
            interruptNamespaces.put(
                    ticket.getId(),
                    ticket.getCheckpointNs() == null ? "" : ticket.getCheckpointNs());
            resolvedCount++;
        }

        int resolvedCount() {
            return resolvedCount;
        }

        Map<String, Object> resumePayloads() {
            return resumePayloads;
        }

        Map<String, String> interruptNamespaces() {
            return interruptNamespaces;
        }
    }

    private final SessionAccessService sessionAccessService;
    private final ThreadMapper threadMapper;
    private final ThreadBranchMapper threadBranchMapper;
    private final GraphRunMapper graphRunMapper;
    private final InterruptTicketMapper interruptTicketMapper;
    private final RunRequestMapper runRequestMapper;
    private final SystemPromptSettingMapper systemPromptSettingMapper;
    private final ModelProfileService modelProfileService;
    private final AutoTitleService autoTitleService;
    private final StringRedisTemplate redisTemplate;
    private final TimeTravelService timeTravelService;
    private final RunQueryService runQueryService;
    private final GraphVersionBindingResolver graphVersionBindingResolver;
    private final Clock clock;

    @Autowired
    public RunService(
            SessionAccessService sessionAccessService,
            ThreadMapper threadMapper,
            ThreadBranchMapper threadBranchMapper,
            GraphRunMapper graphRunMapper,
            InterruptTicketMapper interruptTicketMapper,
            RunRequestMapper runRequestMapper,
            SystemPromptSettingMapper systemPromptSettingMapper,
            ModelProfileService modelProfileService,
            AutoTitleService autoTitleService,
            @Nullable StringRedisTemplate redisTemplate,
            TimeTravelService timeTravelService,
            RunQueryService runQueryService,
            GraphVersionBindingResolver graphVersionBindingResolver,
            Clock clock) {
        this.sessionAccessService = sessionAccessService;
        this.threadMapper = threadMapper;
        this.threadBranchMapper = threadBranchMapper;
        this.graphRunMapper = graphRunMapper;
        this.interruptTicketMapper = interruptTicketMapper;
        this.runRequestMapper = runRequestMapper;
        this.systemPromptSettingMapper = systemPromptSettingMapper;
        this.modelProfileService = modelProfileService;
        this.autoTitleService = autoTitleService;
        this.redisTemplate = redisTemplate;
        this.timeTravelService = timeTravelService;
        this.runQueryService = runQueryService;
        this.graphVersionBindingResolver = graphVersionBindingResolver;
        this.clock = clock;
    }

    @Transactional(rollbackFor = Exception.class)
    public RunResponse createRun(
            String sessionId, String ownerId, String authSessionId, RunSubmitRequest req) {
        return createRunInternal(sessionId, ownerId, req, SessionOrigin.USER, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public RunResponse createEvalRun(
            String sessionId, String ownerId, String evalTrialId, RunSubmitRequest req) {
        return createRunInternal(sessionId, ownerId, req, SessionOrigin.EVAL, evalTrialId);
    }

    public RunListResponse listRuns(
            String sessionId, String ownerId, @Nullable String cursor, int limit) {
        return listRuns(new RunListQuery(sessionId, ownerId, null, cursor, limit));
    }

    public RunListResponse listRuns(RunListQuery query) {
        if (query.limit() < 1 || query.limit() > RunModels.MAX_LIST_LIMIT) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "run_limit_invalid");
        }
        requireVisibleSession(query.sessionId(), query.ownerId());
        String effectiveBranchId = normalizeOptionalId(query.branchId());
        if (effectiveBranchId != null) {
            ThreadEntity thread = threadMapper.selectBySessionId(query.sessionId());
            if (thread == null
                    || threadBranchMapper.selectByIdAndThread(effectiveBranchId, thread.getId())
                            == null) {
                throw new DomainException(HttpStatus.NOT_FOUND, ERROR_BRANCH_NOT_FOUND);
            }
        }
        return runQueryService.listRuns(
                new RunListQuery(
                        query.sessionId(),
                        query.ownerId(),
                        effectiveBranchId,
                        query.cursor(),
                        query.limit()));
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
        String requestId = requireRequestId(req == null ? null : req.requestId());
        lockActiveSession(sessionId, ownerId);
        GraphRunEntity original = requireVisibleRun(sessionId, ownerId, runId);
        String fingerprint =
                Hashes.sha256Hex(sessionId + "|" + ownerId + "|retry|" + original.getId());
        IdempotencyKey idempotencyKey =
                new IdempotencyKey(
                        ownerId, sessionId, RunRequestOperation.RETRY, requestId, fingerprint);

        RunResponse existingResponse = checkIdempotentOperation(idempotencyKey);
        if (existingResponse != null) {
            return existingResponse;
        }
        Instant now = clock.instant();
        RunResponse forkedResponse = tryForkRetry(original, idempotencyKey, now);
        if (forkedResponse != null) {
            return forkedResponse;
        }
        if (graphRunMapper.countActiveByBranchId(original.getBranchId()) > 0) {
            throw new DomainException(HttpStatus.CONFLICT, "session_has_active_run");
        }
        RetryTriggerSpec triggerSpec = resolveRetryTrigger(original);
        GraphRunEntity retry = buildRetryGraphRun(original, sessionId, ownerId, triggerSpec, now);
        graphRunMapper.insert(retry);
        insertIdempotencyRecord(idempotencyKey, retry.getId(), now);
        return RunResponse.fromGraphRun(retry, List.of());
    }

    private RetryTriggerSpec resolveRetryTrigger(GraphRunEntity original) {
        GraphRunTriggerType triggerType = GraphRunTriggerType.USER_MESSAGE;
        String startCheckpointId = original.getStartCheckpointId();
        Map<String, Object> triggerPayload =
                original.getTriggerPayload() == null ? Map.of() : original.getTriggerPayload();
        if (original.getStatus() == GraphRunStatus.FAILED
                && original.getStartCheckpointId() == null) {
            ThreadBranchEntity branch = threadBranchMapper.selectById(original.getBranchId());
            if (branch != null && branch.getHeadCheckpointId() != null) {
                triggerType = GraphRunTriggerType.FORK_RETRY;
                startCheckpointId = branch.getHeadCheckpointId();
                triggerPayload = Map.of("state_patch", Map.of());
            }
        }
        return new RetryTriggerSpec(triggerType, startCheckpointId, triggerPayload);
    }

    private static GraphRunEntity buildRetryGraphRun(
            GraphRunEntity original,
            String sessionId,
            String ownerId,
            RetryTriggerSpec triggerSpec,
            Instant now) {
        GraphRunEntity retry = new GraphRunEntity();
        retry.setId(Ids.newId(RUN_ID_PREFIX));
        retry.setThreadId(original.getThreadId());
        retry.setBranchId(original.getBranchId());
        retry.setGraphVersionId(original.getGraphVersionId());
        retry.setSessionId(sessionId);
        retry.setOwnerId(ownerId);
        retry.setOrigin(original.getOrigin() == null ? ORIGIN_USER : original.getOrigin());
        retry.setEvalTrialId(original.getEvalTrialId());
        retry.setModelProfileId(original.getModelProfileId());
        retry.setRetryOfRunId(original.getId());
        retry.setMetadata(
                original.getMetadata() == null
                        ? Map.of()
                        : new LinkedHashMap<>(original.getMetadata()));
        retry.setTriggerType(triggerSpec.triggerType());
        retry.setTriggerPayload(triggerSpec.triggerPayload());
        retry.setStartCheckpointId(triggerSpec.startCheckpointId());
        initQueuedRunDefaults(retry, now);
        return retry;
    }

    private RunResponse tryForkRetry(
            GraphRunEntity original, IdempotencyKey idempotencyKey, Instant now) {
        if (timeTravelService == null || original.getStartCheckpointId() == null) {
            return null;
        }
        ForkResult forked =
                timeTravelService.forkAndResume(
                        idempotencyKey.ownerId(),
                        false,
                        new ForkRequest(
                                original.getThreadId(),
                                original.getStartCheckpointId(),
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
        insertIdempotencyRecord(idempotencyKey, forkedRun.getId(), now);
        return RunResponse.fromGraphRun(forkedRun, List.of());
    }

    @Transactional(rollbackFor = Exception.class)
    public RunResponse submitInteractions(
            String sessionId, String ownerId, String runId, RunInteractionsSubmitRequest req) {
        requireRequestId(req == null ? null : req.requestId());
        GraphRunEntity run = requireVisibleRun(sessionId, ownerId, runId);
        if (run.getStatus() != GraphRunStatus.WAITING_FOR_INTERACTION) {
            throw new DomainException(HttpStatus.CONFLICT, "run_not_waiting_for_interaction");
        }
        List<InterruptTicketEntity> pending =
                interruptTicketMapper.selectPendingByRunIdForUpdate(run.getId());
        if (pending.isEmpty()) {
            throw new DomainException(HttpStatus.CONFLICT, "no_pending_interactions");
        }

        Instant now = clock.instant();
        InteractionBatch batch = new InteractionBatch();
        resolveApprovalItems(pending, ownerId, req.approvals(), now, batch);
        resolveInputItems(pending, ownerId, req.inputs(), now, batch);

        if (batch.resolvedCount() == 0) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "no_interactions_submitted");
        }

        List<InterruptTicketEntity> remaining =
                interruptTicketMapper.selectPendingByRunId(run.getId());
        if (remaining.isEmpty()) {
            resumeRunWithAllDecisions(run.getId(), batch, now);
        }
        GraphRunEntity refreshed = graphRunMapper.selectById(run.getId());
        return RunResponse.fromGraphRun(refreshed, remaining);
    }

    private void resolveApprovalItems(
            List<InterruptTicketEntity> pending,
            String ownerId,
            List<ToolApprovalDecisionItem> items,
            Instant now,
            InteractionBatch batch) {
        if (items == null || items.isEmpty()) {
            return;
        }
        for (ToolApprovalDecisionItem item : items) {
            InterruptTicketEntity ticket = findMatchingApprovalTicket(pending, item.callId());
            if (ticket == null) {
                throw new DomainException(HttpStatus.NOT_FOUND, "interaction_ticket_not_found");
            }
            requireActorCanApproveTicket(ticket, ownerId);
            validateSandboxHashIfRequired(ticket, item);
            boolean approve = item.decision() == ApprovalDecision.APPROVE;
            InterruptTicketStatus status =
                    approve ? InterruptTicketStatus.APPROVED : InterruptTicketStatus.REJECTED;
            Map<String, Object> decisionPayload =
                    Map.of(
                            "decision",
                            approve ? "approved" : "rejected",
                            "approved_by",
                            ownerId,
                            "resolved_at",
                            now.toString());
            interruptTicketMapper.resolveTicket(
                    ticket.getId(), status.value(), ownerId, decisionPayload, now);
            batch.recordDecision(ticket, decisionPayload);
        }
    }

    private void requireActorCanApproveTicket(InterruptTicketEntity ticket, String actorId) {
        if (APPROVAL_MODE_ALL.equalsIgnoreCase(ticket.getApprovalMode())) {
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

    private void resolveInputItems(
            List<InterruptTicketEntity> pending,
            String ownerId,
            List<UserInputAnswerItem> items,
            Instant now,
            InteractionBatch batch) {
        if (items == null || items.isEmpty()) {
            return;
        }
        for (UserInputAnswerItem item : items) {
            InterruptTicketEntity ticket = findMatchingInputTicket(pending, item.inputRequestId());
            if (ticket == null) {
                throw new DomainException(HttpStatus.NOT_FOUND, "interaction_ticket_not_found");
            }
            String text = item.text() == null ? "" : item.text().trim();
            if (text.isEmpty()) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "user_input_answer_empty");
            }
            Map<String, Object> decisionPayload =
                    Map.of(
                            "answer", text,
                            "text", text,
                            "resolved_by", ownerId,
                            "resolved_at", now.toString());
            interruptTicketMapper.resolveTicket(
                    ticket.getId(),
                    InterruptTicketStatus.APPROVED.value(),
                    ownerId,
                    decisionPayload,
                    now);
            batch.recordDecision(ticket, decisionPayload);
        }
    }

    private void resumeRunWithAllDecisions(String runId, InteractionBatch batch, Instant now) {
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
        allResumePayloads.putAll(batch.resumePayloads());
        allInterruptNamespaces.putAll(batch.interruptNamespaces());
        Map<String, Object> triggerPayload = new LinkedHashMap<>();
        triggerPayload.put("resume_payloads", allResumePayloads);
        triggerPayload.put("interrupt_namespaces", allInterruptNamespaces);
        graphRunMapper.resumeWaitingRun(runId, triggerPayload, now);
    }

    public RunEventListResponse listEvents(
            String sessionId, String ownerId, String runId, long afterSequence, int limit) {
        requireVisibleRun(sessionId, ownerId, runId);
        return runQueryService.listEvents(runId, afterSequence, limit);
    }

    public RunToolCallListResponse listToolCalls(
            String sessionId, String ownerId, String runId, long afterOrdinal, int limit) {
        requireVisibleRun(sessionId, ownerId, runId);
        return runQueryService.listToolCalls(runId, afterOrdinal, limit);
    }

    public RunToolCallDetailResponse getToolCall(
            String sessionId, String ownerId, String runId, String callId) {
        requireVisibleRun(sessionId, ownerId, runId);
        return runQueryService.getToolCall(runId, callId);
    }

    private RunResponse createRunInternal(
            String sessionId,
            String ownerId,
            RunSubmitRequest req,
            SessionOrigin origin,
            String evalTrialId) {
        String requestId = requireRequestId(req == null ? null : req.requestId());
        String text = req.text() == null ? "" : req.text().trim();
        if (text.isEmpty() || text.length() > RunModels.MAX_TEXT_LENGTH) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "run_text_invalid");
        }

        SessionEntity session = lockActiveSession(sessionId, ownerId);
        String requestedBranchId = normalizeOptionalId(req.branchId());
        String fingerprint =
                Hashes.sha256Hex(
                        sessionId
                                + "|"
                                + ownerId
                                + "|"
                                + text
                                + "|"
                                + Objects.toString(req.modelProfileId(), "")
                                + "|"
                                + Objects.toString(requestedBranchId, ""));
        IdempotencyKey idempotencyKey =
                new IdempotencyKey(
                        ownerId, sessionId, RunRequestOperation.SUBMIT, requestId, fingerprint);

        RunResponse existingResponse = checkIdempotentOperation(idempotencyKey);
        if (existingResponse != null) {
            return existingResponse;
        }
        Instant now = clock.instant();
        ThreadEntity thread = getOrCreateThread(sessionId, ownerId, now);
        ThreadBranchEntity branch = resolveTargetBranch(thread, requestedBranchId, now);
        if (graphRunMapper.countActiveByBranchId(branch.getId()) > 0) {
            throw new DomainException(HttpStatus.CONFLICT, "session_has_active_run");
        }
        ModelSnapshot modelSnapshot = modelProfileService.buildModelSnapshot(req.modelProfileId());
        String modelProfileId = modelSnapshot != null ? modelSnapshot.id() : req.modelProfileId();
        Map<String, Object> metadata = buildRunMetadata(req);

        GraphRunEntity run = new GraphRunEntity();
        run.setId(Ids.newId(RUN_ID_PREFIX));
        run.setThreadId(thread.getId());
        run.setBranchId(branch.getId());
        run.setGraphVersionId(graphVersionBindingResolver.resolveForNewRun(thread, branch));
        run.setSessionId(sessionId);
        run.setOwnerId(ownerId);
        run.setOrigin(origin == SessionOrigin.EVAL ? ORIGIN_EVAL : ORIGIN_USER);
        run.setEvalTrialId(evalTrialId);
        run.setModelProfileId(modelProfileId);
        run.setMetadata(metadata);
        run.setTriggerType(GraphRunTriggerType.USER_MESSAGE);
        run.setTriggerPayload(Map.of("user_text", text));
        run.setStartCheckpointId(branch.getHeadCheckpointId());
        initQueuedRunDefaults(run, now);

        graphRunMapper.insert(run);
        insertIdempotencyRecord(idempotencyKey, run.getId(), now);

        if (origin == SessionOrigin.USER && session.getTitle() == null) {
            CommonUtils.runAfterCommit(() ->
                    autoTitleService.scheduleAutoTitleIfEmpty(
                            ownerId, sessionId, modelProfileId, text));
        }
        return RunResponse.fromGraphRun(run, List.of());
    }

    private static void initQueuedRunDefaults(GraphRunEntity run, Instant now) {
        run.setStatus(GraphRunStatus.QUEUED);
        run.setExecutionEpoch(0L);
        run.setMaxAttempts(DEFAULT_MAX_ATTEMPTS);
        run.setUsage(GraphRunUsage.EMPTY);
        run.setQueuedAt(now);
        run.setCreatedAt(now);
        run.setUpdatedAt(now);
    }

    private RunResponse checkIdempotentOperation(IdempotencyKey idempotencyKey) {
        RunRequestEntity existing =
                runRequestMapper.selectByScopeKey(
                        idempotencyKey.ownerId(),
                        idempotencyKey.sessionId(),
                        idempotencyKey.operation().value(),
                        idempotencyKey.requestId());
        if (existing == null) {
            return null;
        }
        if (!idempotencyKey.fingerprint().equals(existing.getRequestFingerprint())) {
            throw new DomainException(HttpStatus.CONFLICT, "idempotency_key_conflict");
        }
        RunRequestResult existingResult = existing.getResult();
        String existingRunId = existingResult == null ? null : existingResult.runId();
        if (existingRunId == null) {
            return null;
        }
        GraphRunEntity found = graphRunMapper.selectById(existingRunId);
        return found == null ? null : RunResponse.fromGraphRun(found, loadPendingTickets(found));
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

    private void insertIdempotencyRecord(IdempotencyKey idempotencyKey, String runId, Instant now) {
        RunRequestEntity idempotency = new RunRequestEntity();
        idempotency.setId(Ids.newId(RUN_REQUEST_ID_PREFIX));
        idempotency.setOwnerId(idempotencyKey.ownerId());
        idempotency.setSessionId(idempotencyKey.sessionId());
        idempotency.setOperation(idempotencyKey.operation());
        idempotency.setIdempotencyKey(idempotencyKey.requestId());
        idempotency.setRequestFingerprint(idempotencyKey.fingerprint());
        idempotency.setResult(new RunRequestResult(runId));
        idempotency.setCreatedAt(now);
        runRequestMapper.insert(idempotency);
    }

    private ThreadEntity getOrCreateThread(String sessionId, String ownerId, Instant now) {
        ThreadEntity existing = threadMapper.selectBySessionIdForUpdate(sessionId);
        if (existing != null) {
            return existing;
        }
        ThreadEntity thread = new ThreadEntity();
        thread.setId(Ids.newId(THREAD_ID_PREFIX));
        thread.setSessionId(sessionId);
        thread.setOwnerId(ownerId);
        thread.setDefaultGraphVersionId(
                graphVersionBindingResolver.resolveDefaultConversationVersionId());
        thread.setCreatedAt(now);
        thread.setUpdatedAt(now);
        threadMapper.insert(thread);
        return thread;
    }

    private ThreadBranchEntity resolveTargetBranch(
            ThreadEntity thread, @Nullable String requestedBranchId, Instant now) {
        if (requestedBranchId != null) {
            ThreadBranchEntity target =
                    threadBranchMapper.selectByIdAndThreadForUpdate(
                            requestedBranchId, thread.getId());
            if (target == null) {
                throw new DomainException(HttpStatus.NOT_FOUND, ERROR_BRANCH_NOT_FOUND);
            }
            if (target.getStatus() == ThreadBranchStatus.ARCHIVED) {
                throw new DomainException(HttpStatus.CONFLICT, ERROR_BRANCH_NOT_ACTIVE);
            }
            return target;
        }
        if (thread.getActiveBranchId() != null) {
            ThreadBranchEntity active =
                    threadBranchMapper.selectByIdForUpdate(thread.getActiveBranchId());
            if (active != null) {
                return active;
            }
        }
        ThreadBranchEntity branch = new ThreadBranchEntity();
        branch.setId(Ids.newId(BRANCH_ID_PREFIX));
        branch.setThreadId(thread.getId());
        branch.setName(DEFAULT_BRANCH_NAME);
        branch.setGraphVersionId(thread.getDefaultGraphVersionId());
        branch.setStatus(ThreadBranchStatus.ACTIVE);
        branch.setCreatedAt(now);
        branch.setUpdatedAt(now);
        threadBranchMapper.insert(branch);

        thread.setActiveBranchId(branch.getId());
        thread.setUpdatedAt(now);
        threadMapper.updateById(thread);
        return branch;
    }

    private static @Nullable String normalizeOptionalId(@Nullable String rawId) {
        if (rawId == null || rawId.isBlank()) {
            return null;
        }
        return rawId.trim();
    }

    private static String requireRequestId(String rawRequestId) {
        if (rawRequestId == null || rawRequestId.isBlank()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "run_request_id_required");
        }
        return rawRequestId.trim();
    }

    private SessionEntity lockActiveSession(String sessionId, String ownerId) {
        SessionEntity session =
                sessionAccessService.lockActiveByIdAndOwnerForUpdate(sessionId, ownerId);
        if (session == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_not_found");
        }
        return session;
    }

    private SessionEntity requireVisibleSession(String sessionId, String ownerId) {
        SessionEntity session = sessionAccessService.findById(sessionId);
        if (session == null
                || !ownerId.equals(session.getOwnerId())
                || session.getDeletedAt() != null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_not_found");
        }
        return session;
    }

    private GraphRunEntity requireVisibleRun(String sessionId, String ownerId, String runId) {
        requireVisibleSession(sessionId, ownerId);
        GraphRunEntity run = graphRunMapper.selectById(runId);
        if (run == null
                || !sessionId.equals(run.getSessionId())
                || !ownerId.equals(run.getOwnerId())) {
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
            Object protoId =
                    ticket.getPayload() == null
                            ? null
                            : ticket.getPayload().get("protocol_tool_call_id");
            if (Objects.equals(protoId, callId)) {
                return ticket;
            }
        }
        return null;
    }

    private static InterruptTicketEntity findMatchingInputTicket(
            List<InterruptTicketEntity> pending, String inputRequestId) {
        for (InterruptTicketEntity ticket : pending) {
            if (ticket.getInterruptType() == InterruptType.USER_INPUT
                    && Objects.equals(ticket.getId(), inputRequestId)) {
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
        if (!(expected instanceof String sha) || sha.isBlank()) {
            return;
        }
        if (item.expectedScriptSha256() == null
                || !sha.equalsIgnoreCase(item.expectedScriptSha256().trim())) {
            throw new DomainException(HttpStatus.CONFLICT, "sandbox_script_hash_mismatch");
        }
    }

    private void publishCancelSignal(String runId) {
        if (redisTemplate == null) {
            return;
        }
        try {
            redisTemplate.convertAndSend(
                    RunStreamProtocol.NOTIFY_CHANNEL,
                    RunStreamProtocol.formatCancelNotifyPayload(runId));
        } catch (Exception ex) {
            log.warn(
                    "run_cancel_signal_publish_failed run_id={} error={}",
                    runId,
                    ex.getMessage(),
                    ex);
        }
    }
}
