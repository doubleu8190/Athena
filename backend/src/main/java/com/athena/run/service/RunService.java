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
import com.athena.graph.checkpoint.enums.ThreadBranchStatus;
import com.athena.graph.checkpoint.mapper.GraphRunMapper;
import com.athena.graph.checkpoint.mapper.InterruptTicketMapper;
import com.athena.graph.checkpoint.mapper.ThreadBranchMapper;
import com.athena.graph.checkpoint.mapper.ThreadMapper;
import com.athena.graph.checkpoint.model.GraphRunUsage;
import com.athena.graph.core.RunStreamNotifier;
import com.athena.graph.timetravel.ForkReason;
import com.athena.graph.timetravel.GraphVersionBindingResolver;
import com.athena.graph.timetravel.TimeTravelModels.ForkRequest;
import com.athena.graph.timetravel.TimeTravelModels.ForkResult;
import com.athena.graph.timetravel.TimeTravelService;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.llm.service.ModelProfileService;
import com.athena.run.entity.RunRequestEntity;
import com.athena.run.entity.RunRequestResult;
import com.athena.run.enums.RunRequestOperation;
import com.athena.run.mapper.RunRequestMapper;
import com.athena.run.model.RunModels;
import com.athena.run.model.RunModels.RunInteractionsSubmitRequest;
import com.athena.run.model.RunModels.RunInterruptDecisionRequest;
import com.athena.run.model.RunModels.RunInterruptDecisionResponse;
import com.athena.run.model.RunModels.RunInterruptTarget;
import com.athena.run.model.RunModels.RunListQuery;
import com.athena.run.model.RunModels.RunListResponse;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunModels.RunRetryRequest;
import com.athena.run.model.RunModels.RunSubmitRequest;
import com.athena.run.model.RunModels.RunToolCallDetailResponse;
import com.athena.run.model.RunModels.RunToolCallListResponse;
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
    private final RunInterruptSupport runInterruptSupport;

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
            Clock clock,
            RunStreamNotifier runStreamNotifier) {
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
        this.runInterruptSupport =
                new RunInterruptSupport(
                        graphRunMapper,
                        interruptTicketMapper,
                        clock,
                        Objects.requireNonNull(runStreamNotifier, "runStreamNotifier"));
    }

    @Transactional(rollbackFor = Exception.class)
    public RunResponse createRun(String sessionId, String ownerId, RunSubmitRequest req) {
        return createRunInternal(sessionId, ownerId, req, SessionOrigin.USER, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public RunResponse createEvalRun(
            String sessionId, String ownerId, String evalTrialId, RunSubmitRequest req) {
        return createRunInternal(sessionId, ownerId, req, SessionOrigin.EVAL, evalTrialId);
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
            String sessionId, String ownerId, String runId, RunRetryRequest req) {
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

    /**
     * 提交单条中断审批票据的决策（批准、改参批准或驳回），并在所有待处理票据解决后唤醒 Run。
     *
     * @param target 目标会话、操作人、Run 与票据标识
     * @param request 审批决策请求体
     * @return 票据及 Run 最新状态与剩余待处理票据数量
     * @throws DomainException 会话/Run/票据不可见、状态冲突或参数不合法时抛出
     */
    @Transactional(rollbackFor = Exception.class)
    public RunInterruptDecisionResponse submitInterruptDecision(
            RunInterruptTarget target, RunInterruptDecisionRequest request) {
        GraphRunEntity run =
                requireVisibleRun(target.sessionId(), target.ownerId(), target.runId());
        return runInterruptSupport.submitDecision(run, target, request);
    }

    @Transactional(rollbackFor = Exception.class)
    public RunResponse submitInteractions(
            String sessionId, String ownerId, String runId, RunInteractionsSubmitRequest req) {
        requireRequestId(req == null ? null : req.requestId());
        GraphRunEntity run = requireVisibleRun(sessionId, ownerId, runId);
        return runInterruptSupport.submitInteractions(run, ownerId, req);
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
