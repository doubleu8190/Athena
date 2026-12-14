package com.athena.run.service;

import com.athena.common.Ids;
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.llm.service.ModelProfileService;
import com.athena.message.enums.ExecutionMessageRole;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.service.ExecutionMessageWriter;
import com.athena.project.mapper.ProjectMapper;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunEventEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunRequestOperation;
import com.athena.run.enums.RunStatus;
import com.athena.run.mapper.RunEventMapper;
import com.athena.run.mapper.RunInputRequestMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunRequestMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels;
import com.athena.run.model.RunModels.DecodedCursor;
import com.athena.run.model.RunModels.RunAnswerRequest;
import com.athena.run.model.RunModels.RunEventListResponse;
import com.athena.run.model.RunModels.RunEventResponse;
import com.athena.run.model.RunModels.RunListResponse;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunModels.RunRetryRequest;
import com.athena.run.model.RunModels.RunSubmitRequest;
import com.athena.run.model.RunModels.RunToolApprovalRequest;
import com.athena.run.model.RunModels.RunToolCallDetailResponse;
import com.athena.run.model.RunModels.RunToolCallListResponse;
import com.athena.run.model.RunModels.RunToolCallSummaryResponse;
import com.athena.run.model.RunSnapshotModels.RunSkillSnapshot;
import com.athena.run.service.RunSubmissionSupport.AppendedUserMessage;
import com.athena.run.worker.SubagentRunCoordinator;
import com.athena.session.entity.SessionEntity;
import com.athena.session.enums.SessionOrigin;
import com.athena.session.mapper.SessionMapper;
import com.athena.skill.service.SkillService;
import com.athena.systemprompt.enums.SystemPromptKind;
import com.athena.systemprompt.mapper.SystemPromptSettingMapper;
import com.athena.web.DomainException;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Run 生命周期管理、幂等防重放与审批控制服务（SSE 推流职责已拆分至 {@link RunStreamService}）。
 */
@Service
public class RunService {

    private final SessionMapper sessionMapper;
    private final RunMapper runMapper;
    private final RunEventMapper runEventMapper;
    private final RunToolCallMapper runToolCallMapper;
    private final ExecutionMessageWriter executionMessageWriter;
    private final ModelProfileService modelProfileService;
    private final RunEventPublisher eventPublisher;
    private final Clock clock;
    private final RunSnapshotService runSnapshotService;
    private final RunResponseProjector responseProjector;
    private final RunSubmissionSupport submissionSupport;
    private final RunInteractionSupport interactionSupport;

    public RunService(
            SessionMapper sessionMapper,
            RunMapper runMapper,
            RunRequestMapper runRequestMapper,
            RunEventMapper runEventMapper,
            RunInputRequestMapper runInputRequestMapper,
            RunToolCallMapper runToolCallMapper,
            ConversationMessageMapper conversationMessageMapper,
            ExecutionMessageWriter executionMessageWriter,
            SystemPromptSettingMapper systemPromptSettingMapper,
            ModelProfileService modelProfileService,
            RunEventPublisher eventPublisher,
            Clock clock,
            ToolCallProjectionHelper toolCallProjectionHelper,
            SubagentProjectionService subagentProjectionService,
            SubagentRunCoordinator subagentRunCoordinator,
            SkillService skillService,
            ProjectMapper projectMapper,
            RunSnapshotService runSnapshotService) {
        this(
                sessionMapper,
                runMapper,
                runRequestMapper,
                runEventMapper,
                runInputRequestMapper,
                runToolCallMapper,
                conversationMessageMapper,
                executionMessageWriter,
                systemPromptSettingMapper,
                modelProfileService,
                eventPublisher,
                clock,
                toolCallProjectionHelper,
                subagentProjectionService,
                subagentRunCoordinator,
                skillService,
                projectMapper,
                runSnapshotService,
                (RunContextSnapshotStore) null);
    }

    @Autowired
    public RunService(
            SessionMapper sessionMapper,
            RunMapper runMapper,
            RunRequestMapper runRequestMapper,
            RunEventMapper runEventMapper,
            RunInputRequestMapper runInputRequestMapper,
            RunToolCallMapper runToolCallMapper,
            ConversationMessageMapper conversationMessageMapper,
            ExecutionMessageWriter executionMessageWriter,
            SystemPromptSettingMapper systemPromptSettingMapper,
            ModelProfileService modelProfileService,
            RunEventPublisher eventPublisher,
            Clock clock,
            ToolCallProjectionHelper toolCallProjectionHelper,
            SubagentProjectionService subagentProjectionService,
            SubagentRunCoordinator subagentRunCoordinator,
            SkillService skillService,
            ProjectMapper projectMapper,
            RunSnapshotService runSnapshotService,
            ObjectProvider<RunContextSnapshotStore> snapshotStoreProvider) {
        this(
                sessionMapper,
                runMapper,
                runRequestMapper,
                runEventMapper,
                runInputRequestMapper,
                runToolCallMapper,
                conversationMessageMapper,
                executionMessageWriter,
                systemPromptSettingMapper,
                modelProfileService,
                eventPublisher,
                clock,
                toolCallProjectionHelper,
                subagentProjectionService,
                subagentRunCoordinator,
                skillService,
                projectMapper,
                runSnapshotService,
                snapshotStoreProvider != null ? snapshotStoreProvider.getIfAvailable() : null);
    }

    public RunService(
            SessionMapper sessionMapper,
            RunMapper runMapper,
            RunRequestMapper runRequestMapper,
            RunEventMapper runEventMapper,
            RunInputRequestMapper runInputRequestMapper,
            RunToolCallMapper runToolCallMapper,
            ConversationMessageMapper conversationMessageMapper,
            ExecutionMessageWriter executionMessageWriter,
            SystemPromptSettingMapper systemPromptSettingMapper,
            ModelProfileService modelProfileService,
            RunEventPublisher eventPublisher,
            Clock clock,
            ToolCallProjectionHelper toolCallProjectionHelper,
            SubagentProjectionService subagentProjectionService,
            SubagentRunCoordinator subagentRunCoordinator,
            SkillService skillService,
            ProjectMapper projectMapper,
            RunSnapshotService runSnapshotService,
            RunContextSnapshotStore snapshotStore) {
        this.sessionMapper = sessionMapper;
        this.runMapper = runMapper;
        this.runEventMapper = runEventMapper;
        this.runToolCallMapper = runToolCallMapper;
        this.executionMessageWriter = executionMessageWriter;
        this.modelProfileService = modelProfileService;
        this.eventPublisher = eventPublisher;
        this.clock = clock;
        this.runSnapshotService = runSnapshotService;
        this.responseProjector = new RunResponseProjector(
                runInputRequestMapper,
                runToolCallMapper,
                toolCallProjectionHelper,
                subagentProjectionService,
                runSnapshotService);
        this.submissionSupport = new RunSubmissionSupport(
                sessionMapper,
                runMapper,
                runRequestMapper,
                runToolCallMapper,
                conversationMessageMapper,
                systemPromptSettingMapper,
                skillService,
                projectMapper,
                this.responseProjector);
        this.interactionSupport = new RunInteractionSupport(
                sessionMapper,
                runMapper,
                runInputRequestMapper,
                runToolCallMapper,
                executionMessageWriter,
                eventPublisher,
                clock,
                toolCallProjectionHelper,
                subagentRunCoordinator,
                snapshotStore,
                runSnapshotService,
                this.responseProjector,
                this.submissionSupport);
    }

    /**
     * 提交新 Run：校验幂等键、检测会话活跃 Run 冲突、固化脱敏模型与技能快照并落库消息与入队。
     */
    @Transactional(rollbackFor = Exception.class)
    public RunResponse createRun(
            String sessionId,
            String ownerId,
            String authSessionId,
            RunSubmitRequest req) {
        return createRunInternal(sessionId, ownerId, authSessionId, req, SessionOrigin.USER, null);
    }

    /**
     * 为评测 Trial 创建逻辑隔离的 Run（origin = 'eval'，不会被线上 RunWorkerScheduler 抢占）。
     */
    @Transactional(rollbackFor = Exception.class)
    public RunResponse createEvalRun(
            String sessionId,
            String ownerId,
            String evalTrialId,
            RunSubmitRequest req) {
        return createRunInternal(sessionId, ownerId, null, req, SessionOrigin.EVAL, evalTrialId);
    }

    /**
     * 游标分页查询会话下的主 Run 列表。
     */
    public RunListResponse listRuns(String sessionId, String ownerId, String cursor, int limit) {
        if (limit < 1 || limit > RunModels.MAX_LIST_LIMIT) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "run_limit_invalid");
        }
        SessionEntity session = sessionMapper.selectById(sessionId);
        if (session == null || !ownerId.equals(session.getOwnerId()) || session.getDeletedAt() != null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_not_found");
        }
        DecodedCursor decoded = RunModels.decodeCursor(cursor);
        List<RunEntity> rows = runMapper.listRunsCursor(
                sessionId,
                ownerId,
                decoded != null ? decoded.createdAt() : null,
                decoded != null ? decoded.id() : null,
                limit + 1);
        boolean hasMore = rows.size() > limit;
        List<RunEntity> page = hasMore ? rows.subList(0, limit) : rows;
        String nextCursor = null;
        if (hasMore && !page.isEmpty()) {
            RunEntity last = page.get(page.size() - 1);
            nextCursor = RunModels.encodeCursor(last.getCreatedAt(), last.getId());
        }
        runSnapshotService.hydrateAll(page);
        List<RunResponse> items = page.stream().map(r -> responseProjector.toRunResponse(r, false)).toList();
        return new RunListResponse(items, nextCursor);
    }

    /**
     * 查询单条 Run 详情。
     */
    public RunResponse getRun(String sessionId, String ownerId, String runId) {
        RunEntity run = runMapper.selectByIdSessionOwner(runId, sessionId, ownerId);
        if (run == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "run_not_found");
        }
        return responseProjector.toRunResponse(run, false);
    }

    /**
     * 请求取消 Run（幂等）：排队/等待态直接置为 cancelled；执行中置为 cancelling 等待工作线程协作退出。
     */
    @Transactional(rollbackFor = Exception.class)
    public RunResponse cancelRun(String sessionId, String ownerId, String runId) {
        return interactionSupport.cancelRun(sessionId, ownerId, runId);
    }

    /**
     * 仅为会话最新一条失败主 Run 创建从头执行的新尝试。
     */
    @Transactional(rollbackFor = Exception.class)
    public RunResponse retryRun(
            String sessionId,
            String ownerId,
            String runId,
            String authSessionId,
            RunRetryRequest req) {
        if (req == null
                || req.requestId() == null
                || req.requestId().isBlank()
                || req.requestId().length() > 128) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "run_input_invalid");
        }

        SessionEntity session = sessionMapper.selectActiveByIdAndOwnerForUpdate(sessionId, ownerId);
        if (session == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_not_found");
        }

        boolean confirmUnknown = Boolean.TRUE.equals(req.confirmUnknown());
        String fingerprint = RunModels.sha256Hex("retry|" + runId + "|" + confirmUnknown);
        RunResponse replay = submissionSupport.findIdempotentReplay(
                ownerId, sessionId, RunRequestOperation.RETRY, req.requestId(), fingerprint, null);
        if (replay != null) {
            return replay;
        }

        RunEntity source = validateRetrySource(sessionId, ownerId, runId, confirmUnknown);
        ModelSnapshot modelSnapshot = modelProfileService.buildModelSnapshot(source.getModelProfileId());
        Instant now = clock.instant();
        String newRunId = Ids.newId("run");

        RunEntity newRun = RunEntity.newQueued(
                newRunId,
                sessionId,
                ownerId,
                source.getTriggerMessageId(),
                source.getContextCutoffSequence(),
                modelSnapshot.id(),
                modelSnapshot,
                source.getMainPromptVersionId(),
                source.getCompressionPromptVersionId(),
                source.getCompressionPolicyVersionId(),
                source.getInputFileIds(),
                source.getKnowledgeBaseIds(),
                authSessionId,
                newRunId,
                0,
                now);
        newRun.setRetryOfRunId(source.getId());
        newRun.setSkillSnapshot(source.getSkillSnapshot());
        runMapper.insert(newRun);
        runSnapshotService.saveSnapshot(newRun);

        submissionSupport.recordRunRequest(
                ownerId,
                sessionId,
                RunRequestOperation.RETRY,
                req.requestId(),
                fingerprint,
                Map.of("run_id", newRunId),
                now);
        eventPublisher.publish(
                newRunId,
                sessionId,
                RunEventType.RUN_QUEUED,
                Map.of("run_id", newRunId, "status", RunStatus.QUEUED.value()));

        return responseProjector.toRunResponse(
                runMapper.selectByIdSessionOwner(newRunId, sessionId, ownerId), false);
    }

    /**
     * 回答 Run 的补充输入请求并重新入队恢复执行。
     */
    @Transactional(rollbackFor = Exception.class)
    public RunResponse answerInputRequest(
            String sessionId,
            String ownerId,
            String runId,
            String inputRequestId,
            RunAnswerRequest req) {
        return interactionSupport.answerInputRequest(sessionId, ownerId, runId, inputRequestId, req);
    }

    /**
     * 按序号升序读取 Run 事件分页。
     */
    public RunEventListResponse listEvents(
            String sessionId, String ownerId, String runId, long afterSequence, int limit) {
        if (afterSequence < 0 || limit < 1 || limit > RunModels.MAX_LIST_LIMIT) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "run_events_query_invalid");
        }
        RunEntity run = runMapper.selectByIdSessionOwner(runId, sessionId, ownerId);
        if (run == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "run_not_found");
        }
        List<RunEventEntity> rows = runEventMapper.listAfterSequence(runId, sessionId, afterSequence, limit + 1);
        boolean hasMore = rows.size() > limit;
        List<RunEventEntity> page = hasMore ? rows.subList(0, limit) : rows;
        Long nextAfter = hasMore && !page.isEmpty() ? page.get(page.size() - 1).getSequence() : null;
        List<RunEventResponse> items = page.stream().map(RunEventResponse::fromEntity).toList();
        return new RunEventListResponse(items, nextAfter);
    }

    /**
     * 按序号升序读取 Run 工具调用分页。
     */
    public RunToolCallListResponse listToolCalls(
            String sessionId, String ownerId, String runId, long afterOrdinal, int limit) {
        if (afterOrdinal < 0 || limit < 1 || limit > RunModels.MAX_LIST_LIMIT) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "run_tool_calls_query_invalid");
        }
        RunEntity run = runMapper.selectByIdSessionOwner(runId, sessionId, ownerId);
        if (run == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "run_not_found");
        }
        List<RunToolCallEntity> rows = runToolCallMapper.listAfterOrdinal(runId, sessionId, afterOrdinal, limit + 1);
        boolean hasMore = rows.size() > limit;
        List<RunToolCallEntity> page = hasMore ? rows.subList(0, limit) : rows;
        Long nextAfter = hasMore && !page.isEmpty() ? page.getLast().getOrdinal() : null;
        List<RunToolCallSummaryResponse> items = page.stream().map(RunToolCallSummaryResponse::fromEntity).toList();
        return new RunToolCallListResponse(items, nextAfter);
    }

    /**
     * 查询单条工具调用详情（附带中文审批参数、摘要与 MCP 白名单结果投影）。
     */
    public RunToolCallDetailResponse getToolCall(
            String sessionId, String ownerId, String runId, String callId) {
        RunEntity run = runMapper.selectByIdSessionOwner(runId, sessionId, ownerId);
        if (run == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "run_not_found");
        }
        RunToolCallEntity call = runToolCallMapper.selectByRunAndCallId(runId, sessionId, callId);
        if (call == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "tool_call_not_found");
        }
        return responseProjector.projectToolCallDetail(run, call);
    }

    /**
     * 提交工具调用审批决定（approve / reject），全部待审批完成后自动恢复 Run 入队执行。
     */
    @Transactional(rollbackFor = Exception.class)
    public RunResponse approveOrRejectToolCall(
            String sessionId,
            String ownerId,
            String runId,
            String callId,
            RunToolApprovalRequest req) {
        return interactionSupport.approveOrRejectToolCall(sessionId, ownerId, runId, callId, req);
    }

    private RunResponse createRunInternal(
            String sessionId,
            String ownerId,
            String authSessionId,
            RunSubmitRequest req,
            SessionOrigin origin,
            String evalTrialId) {
        validateSubmitRequest(req);
        List<String> requestedSkillIds = RunSubmissionSupport.validateRequestedSkillIds(req.skillIds());

        // 锁定会话行，保证幂等检查、活跃 Run 检查与消息序号递增串行化
        SessionEntity session = sessionMapper.selectActiveByIdAndOwnerForUpdate(sessionId, ownerId);
        if (session == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_not_found");
        }

        String fingerprint = buildSubmitFingerprint(req, requestedSkillIds);
        RunResponse replay = submissionSupport.findIdempotentReplay(
                ownerId, sessionId, RunRequestOperation.SUBMIT, req.requestId(), fingerprint, null);
        if (replay != null) {
            return replay;
        }

        // 同一会话只允许存在一个未结束的主 Run
        if (sessionMapper.countActiveRuns(sessionId) > 0) {
            throw new DomainException(HttpStatus.CONFLICT, "session_has_active_run");
        }

        RunSkillSnapshot skillSnapshot = submissionSupport.buildSkillSnapshot(ownerId, session, requestedSkillIds);

        // 固化脱敏模型快照（绝不含 api_key）
        ModelSnapshot modelSnapshot = modelProfileService.buildModelSnapshot(req.modelProfileId());
        String mainPromptVersionId = submissionSupport.resolvePromptVersionId(SystemPromptKind.MAIN);
        String compressionPromptVersionId = submissionSupport.resolvePromptVersionId(SystemPromptKind.COMPRESSION);
        LlmCompressionPolicyVersionEntity compressionPolicy = modelProfileService.getCurrentCompressionPolicyEntity();

        Instant now = clock.instant();
        String runId = Ids.newId("run");
        AppendedUserMessage userMsg = submissionSupport.appendSessionUserMessage(session, runId, req.text(), null, null,
                now);
        executionMessageWriter.writeParts(
                null, sessionId, runId, ExecutionMessageRole.USER, userMsg.parts(), null, userMsg.messageId(), now);

        RunEntity run = RunEntity.newQueued(
                runId,
                sessionId,
                ownerId,
                userMsg.messageId(),
                userMsg.sequence(),
                modelSnapshot.id(),
                modelSnapshot,
                mainPromptVersionId,
                compressionPromptVersionId,
                compressionPolicy != null ? compressionPolicy.getId() : null,
                req.inputFileIds(),
                req.knowledgeBaseIds(),
                authSessionId,
                runId,
                0,
                now);
        run.setSkillSnapshot(skillSnapshot);
        run.setOrigin(origin);
        run.setEvalTrialId(evalTrialId);
        runMapper.insert(run);
        runSnapshotService.saveSnapshot(run);

        submissionSupport.recordRunRequest(
                ownerId,
                sessionId,
                RunRequestOperation.SUBMIT,
                req.requestId(),
                fingerprint,
                Map.of("run_id", runId),
                now);
        eventPublisher.publish(
                runId,
                sessionId,
                RunEventType.RUN_QUEUED,
                Map.of("run_id", runId, "status", RunStatus.QUEUED.value()));

        return responseProjector.toRunResponse(
                runMapper.selectByIdSessionOwner(runId, sessionId, ownerId), false);
    }

    private static void validateSubmitRequest(RunSubmitRequest req) {
        if (req == null
                || req.requestId() == null
                || req.requestId().isBlank()
                || req.requestId().length() > 128
                || req.text() == null
                || req.text().isBlank()
                || req.text().length() > RunModels.MAX_TEXT_LENGTH) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "run_input_invalid");
        }
    }

    private static String buildSubmitFingerprint(RunSubmitRequest req, List<String> requestedSkillIds) {
        StringBuilder fpRaw = new StringBuilder("submit|")
                .append(req.text())
                .append('|')
                .append(req.modelProfileId() != null ? req.modelProfileId() : "")
                .append('|')
                .append(req.inputFileIds() != null ? req.inputFileIds() : List.of());
        if (!requestedSkillIds.isEmpty()) {
            fpRaw.append("|skills=").append(requestedSkillIds);
        }
        return RunModels.sha256Hex(fpRaw.toString());
    }

    private RunEntity validateRetrySource(
            String sessionId, String ownerId, String runId, boolean confirmUnknown) {
        RunEntity source = runMapper.selectByIdSessionOwnerForUpdate(runId, sessionId, ownerId);
        if (source == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "run_not_found");
        }
        runSnapshotService.hydrate(source);
        RunEntity latest = runMapper.selectLatestMainRun(sessionId, ownerId);
        if (latest == null || !runId.equals(latest.getId())) {
            throw new DomainException(HttpStatus.CONFLICT, "run_not_latest");
        }
        if (source.getStatus() != RunStatus.FAILED) {
            throw new DomainException(HttpStatus.CONFLICT, "run_not_failed");
        }
        if (sessionMapper.countActiveRuns(sessionId) > 0) {
            throw new DomainException(HttpStatus.CONFLICT, "session_has_active_run");
        }
        if (!confirmUnknown && runToolCallMapper.countUnknownCalls(runId) > 0) {
            throw new DomainException(HttpStatus.CONFLICT, "tool_retry_confirmation_required");
        }
        return source;
    }
}
