package com.athena.run.service;

import com.athena.run.enums.RunEventType;
import com.athena.common.Ids;
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.llm.service.ModelProfileService;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.enums.ConversationMessageRole;
import com.athena.message.enums.ConversationMessageStatus;
import com.athena.message.enums.ExecutionMessageRole;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.model.MessagePart;
import com.athena.message.service.ExecutionMessageWriter;
import com.athena.project.entity.ProjectEntity;
import com.athena.project.mapper.ProjectMapper;
import com.athena.run.enums.ApprovalDecision;
import com.athena.run.enums.RunInputRequestStatus;
import com.athena.run.enums.RunRequestOperation;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.session.enums.SessionOrigin;
import com.athena.systemprompt.enums.SystemPromptKind;
import com.athena.run.model.RunModels.DecodedCursor;
import com.athena.run.model.RunModels.RunAnswerRequest;
import com.athena.run.model.RunModels.RunEventListResponse;
import com.athena.run.model.RunModels.RunEventResponse;
import com.athena.run.model.RunModels.RunInputInteractionResponse;
import com.athena.run.model.RunModels.RunListResponse;
import com.athena.run.model.RunModels.RunPendingToolApprovalResponse;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunModels.RunRetryRequest;
import com.athena.run.model.RunModels.RunSubmitRequest;
import com.athena.run.model.RunModels.RunToolApprovalRequest;
import com.athena.run.model.RunModels.RunToolCallDetailResponse;
import com.athena.run.model.RunModels.RunToolCallListResponse;
import com.athena.run.model.RunModels.RunToolCallSummaryResponse;
import com.athena.run.model.RunSnapshotModels.RunSkillSnapshot;
import com.athena.run.model.RunSnapshotModels.SkillSnapshotItem;
import com.athena.run.service.SubagentProjectionService.SubagentProjectionBundle;
import com.athena.run.worker.SubagentRunCoordinator;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.skill.entity.SkillEntity;
import com.athena.skill.entity.SkillVersionEntity;
import com.athena.skill.model.SkillModels.SkillManifest;
import com.athena.skill.service.SkillService;
import com.athena.systemprompt.entity.SystemPromptSettingEntity;
import com.athena.systemprompt.mapper.SystemPromptSettingMapper;
import com.athena.tool.model.ToolModels;
import com.athena.tool.model.ToolModels.ApprovalCardProjection;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunEventEntity;
import com.athena.run.entity.RunInputRequestEntity;
import com.athena.run.entity.RunRequestEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.mapper.RunEventMapper;
import com.athena.run.mapper.RunInputRequestMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunRequestMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels;

/**
 * Run 生命周期管理、幂等防重放与审批控制服务（SSE 推流职责已拆分至 {@link RunStreamService}）。
 */
@Service
public class RunService {

    private final SessionMapper sessionMapper;
    private final RunMapper runMapper;
    private final RunRequestMapper runRequestMapper;
    private final RunEventMapper runEventMapper;
    private final RunInputRequestMapper runInputRequestMapper;
    private final RunToolCallMapper runToolCallMapper;
    private final ConversationMessageMapper conversationMessageMapper;
    private final ExecutionMessageWriter executionMessageWriter;
    private final SystemPromptSettingMapper systemPromptSettingMapper;
    private final ModelProfileService modelProfileService;
    private final RunEventPublisher eventPublisher;
    private final Clock clock;
    private final ToolCallProjectionHelper toolCallProjectionHelper;
    private final SubagentProjectionService subagentProjectionService;
    private final SubagentRunCoordinator subagentRunCoordinator;
    private final SkillService skillService;
    private final ProjectMapper projectMapper;
    private final RunSnapshotService runSnapshotService;
    private final RunContextSnapshotStore snapshotStore;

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
        this.runRequestMapper = runRequestMapper;
        this.runEventMapper = runEventMapper;
        this.runInputRequestMapper = runInputRequestMapper;
        this.runToolCallMapper = runToolCallMapper;
        this.conversationMessageMapper = conversationMessageMapper;
        this.executionMessageWriter = executionMessageWriter;
        this.systemPromptSettingMapper = systemPromptSettingMapper;
        this.modelProfileService = modelProfileService;
        this.eventPublisher = eventPublisher;
        this.clock = clock;
        this.toolCallProjectionHelper = toolCallProjectionHelper;
        this.subagentProjectionService = subagentProjectionService;
        this.subagentRunCoordinator = subagentRunCoordinator;
        this.skillService = skillService;
        this.projectMapper = projectMapper;
        this.runSnapshotService = runSnapshotService;
        this.snapshotStore = snapshotStore;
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

    private RunResponse createRunInternal(
            String sessionId,
            String ownerId,
            String authSessionId,
            RunSubmitRequest req,
            SessionOrigin origin,
            String evalTrialId) {
        if (req == null
                || req.requestId() == null
                || req.requestId().isBlank()
                || req.requestId().length() > 128
                || req.text() == null
                || req.text().isBlank()
                || req.text().length() > RunModels.MAX_TEXT_LENGTH) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "run_input_invalid");
        }
        List<String> requestedSkillIds = validateRequestedSkillIds(req.skillIds());

        // 锁定会话行，保证幂等检查、活跃 Run 检查与消息序号递增串行化
        SessionEntity session = sessionMapper.selectActiveByIdAndOwnerForUpdate(sessionId, ownerId);
        if (session == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_not_found");
        }

        StringBuilder fpRaw = new StringBuilder("submit|")
                .append(req.text())
                .append('|')
                .append(req.modelProfileId() != null ? req.modelProfileId() : "")
                .append('|')
                .append(req.inputFileIds() != null ? req.inputFileIds() : List.of());
        if (!requestedSkillIds.isEmpty()) {
            fpRaw.append("|skills=").append(requestedSkillIds);
        }
        String fingerprint = RunModels.sha256Hex(fpRaw.toString());

        RunResponse replay = findIdempotentReplay(
                ownerId, sessionId, RunRequestOperation.SUBMIT, req.requestId(), fingerprint, null);
        if (replay != null) {
            return replay;
        }

        // 同一会话只允许存在一个未结束的主 Run
        if (sessionMapper.countActiveRuns(sessionId) > 0) {
            throw new DomainException(HttpStatus.CONFLICT, "session_has_active_run");
        }

        RunSkillSnapshot skillSnapshot = buildSkillSnapshot(ownerId, session, requestedSkillIds);

        // 固化脱敏模型快照（绝不含 api_key）
        ModelSnapshot modelSnapshot = modelProfileService.buildModelSnapshot(req.modelProfileId());
        String mainPromptVersionId = resolvePromptVersionId(SystemPromptKind.MAIN);
        String compressionPromptVersionId = resolvePromptVersionId(SystemPromptKind.COMPRESSION);
        LlmCompressionPolicyVersionEntity compressionPolicy = modelProfileService.getCurrentCompressionPolicyEntity();

        Instant now = clock.instant();
        String runId = Ids.newId("run");
        AppendedUserMessage userMsg = appendSessionUserMessage(session, runId, req.text(), null, null, now);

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

        recordRunRequest(
                ownerId, sessionId, RunRequestOperation.SUBMIT, req.requestId(), fingerprint, Map.of("run_id", runId),
                now);

        eventPublisher.publish(
                runId,
                sessionId,
                RunEventType.RUN_QUEUED,
                Map.of("run_id", runId, "status", RunStatus.QUEUED.value()));

        return toRunResponse(runMapper.selectByIdSessionOwner(runId, sessionId, ownerId), false);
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
        List<RunResponse> items = page.stream().map(r -> toRunResponse(r, false)).toList();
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
        return toRunResponse(run, false);
    }

    /**
     * 请求取消 Run（幂等）：排队/等待态直接置为 cancelled；执行中置为 cancelling 等待工作线程协作退出。
     */
    @Transactional(rollbackFor = Exception.class)
    public RunResponse cancelRun(String sessionId, String ownerId, String runId) {
        RunEntity run = runMapper.selectByIdSessionOwnerForUpdate(runId, sessionId, ownerId);
        if (run == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "run_not_found");
        }
        RunStatus status = run.getStatus();
        if (status != null && (status.isTerminal() || status == RunStatus.CANCELLING)) {
            return toRunResponse(run, false);
        }

        Instant now = clock.instant();
        boolean isRootRun = run.getDepth() == null || run.getDepth() == 0;
        if (status == RunStatus.RUNNING) {
            run.setStatus(RunStatus.CANCELLING);
            run.setCancelRequestedAt(now);
            run.setUpdatedAt(now);
            // 仅局部更新状态字段，严禁回写内存旧 event_sequence 覆盖原子递增结果
            runMapper.update(
                    null,
                    new UpdateWrapper<RunEntity>()
                            .eq("id", runId)
                            .eq("session_id", sessionId)
                            .eq("owner_id", ownerId)
                            .set("status", RunStatus.CANCELLING.value())
                            .set("cancel_requested_at", now)
                            .set("updated_at", now));
            eventPublisher.publish(
                    runId,
                    sessionId,
                    RunEventType.RUN_CANCELLING,
                    Map.of("run_id", runId, "status", RunStatus.CANCELLING.value()));
            if (isRootRun) {
                subagentRunCoordinator.cascadeCancelChildren(run, now);
            }
        } else {
            run.setStatus(RunStatus.CANCELLED);
            run.setCancelRequestedAt(now);
            run.setFinishedAt(now);
            run.setUpdatedAt(now);
            runMapper.update(
                    null,
                    new UpdateWrapper<RunEntity>()
                            .eq("id", runId)
                            .eq("session_id", sessionId)
                            .eq("owner_id", ownerId)
                            .set("status", RunStatus.CANCELLED.value())
                            .set("cancel_requested_at", now)
                            .set("finished_at", now)
                            .set("updated_at", now));
            runInputRequestMapper.closePendingByRunId(runId, now);
            if (isRootRun) {
                subagentRunCoordinator.cascadeCancelChildren(run, now);
            } else {
                cancelToolCalls(runToolCallMapper.selectPendingApprovals(runId), now);
                cancelToolCalls(runToolCallMapper.selectApprovedCalls(runId), now);
            }
            eventPublisher.publish(
                    runId,
                    sessionId,
                    RunEventType.RUN_CANCELLED,
                    Map.of("run_id", runId, "status", RunStatus.CANCELLED.value()));
            if (run.getParentRunId() != null && !run.getParentRunId().isBlank()) {
                runAfterCommit(
                        () -> subagentRunCoordinator.onSubRunTerminal(
                                run, RunStatus.CANCELLED, null, "run_cancelled"));
            }
            if (snapshotStore != null) {
                runAfterCommit(() -> snapshotStore.delete(runId));
            }
        }
        return toRunResponse(runMapper.selectByIdSessionOwner(runId, sessionId, ownerId), false);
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
        RunResponse replay = findIdempotentReplay(
                ownerId, sessionId, RunRequestOperation.RETRY, req.requestId(), fingerprint, null);
        if (replay != null) {
            return replay;
        }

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

        recordRunRequest(
                ownerId, sessionId, RunRequestOperation.RETRY, req.requestId(), fingerprint, Map.of("run_id", newRunId),
                now);

        eventPublisher.publish(
                newRunId,
                sessionId,
                RunEventType.RUN_QUEUED,
                Map.of("run_id", newRunId, "status", RunStatus.QUEUED.value()));

        return toRunResponse(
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
        if (req == null
                || req.requestId() == null
                || req.requestId().isBlank()
                || req.text() == null
                || req.text().isBlank()
                || req.text().length() > RunModels.MAX_TEXT_LENGTH) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "run_input_invalid");
        }

        SessionEntity session = sessionMapper.selectActiveByIdAndOwnerForUpdate(sessionId, ownerId);
        if (session == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_not_found");
        }

        String fingerprint = RunModels.sha256Hex("answer|" + runId + "|" + inputRequestId + "|" + req.text());
        RunResponse replay = findIdempotentReplay(
                ownerId, sessionId, RunRequestOperation.ANSWER, req.requestId(), fingerprint, runId);
        if (replay != null) {
            return replay;
        }

        RunEntity run = runMapper.selectByIdSessionOwnerForUpdate(runId, sessionId, ownerId);
        if (run == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "run_not_found");
        }
        if (run.getStatus() != RunStatus.WAITING_FOR_INPUT) {
            throw new DomainException(HttpStatus.CONFLICT, "run_not_waiting_for_input");
        }

        RunInputRequestEntity inputReq = runInputRequestMapper.selectByIdAndRunForUpdate(inputRequestId, runId,
                sessionId);
        if (inputReq == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "input_request_not_found");
        }
        if (inputReq.getStatus() != RunInputRequestStatus.PENDING) {
            throw new DomainException(HttpStatus.CONFLICT, "input_request_not_pending");
        }

        Instant now = clock.instant();
        AppendedUserMessage answerMsg = appendSessionUserMessage(
                session,
                runId,
                req.text(),
                inputReq.getQuestionMessageId(),
                run.getTriggerMessageId(),
                now);
        String answerMsgId = answerMsg.messageId();

        inputReq.setStatus(RunInputRequestStatus.ANSWERED);
        inputReq.setAnswerMessageId(answerMsgId);
        inputReq.setAnsweredAt(now);
        runInputRequestMapper.updateById(inputReq);

        boolean isSubagent = run.getDepth() != null && run.getDepth() > 0;
        if (isSubagent) {
            executionMessageWriter.writeParts(
                    null, sessionId, runId, ExecutionMessageRole.USER, answerMsg.parts(), null, answerMsgId, now);
        }

        // 仅局部更新入队与上下文截断字段，避免全字段 updateById 覆盖 event_sequence
        runMapper.update(
                null,
                new UpdateWrapper<RunEntity>()
                        .eq("id", runId)
                        .eq("session_id", sessionId)
                        .eq("owner_id", ownerId)
                        .set("status", RunStatus.QUEUED.value())
                        .set("context_cutoff_sequence", answerMsg.sequence())
                        .set("queued_at", now)
                        .set("updated_at", now));

        recordRunRequest(
                ownerId, sessionId, RunRequestOperation.ANSWER, req.requestId(), fingerprint, Map.of("run_id", runId),
                now);

        eventPublisher.publish(
                runId,
                sessionId,
                RunEventType.INPUT_REQUEST_ANSWERED,
                Map.of("input_request_id", inputRequestId, "answer_message_id", answerMsgId));
        eventPublisher.publish(
                runId,
                sessionId,
                RunEventType.RUN_QUEUED,
                Map.of("run_id", runId, "status", RunStatus.QUEUED.value()));
        if (isSubagent
                && run.getParentRunId() != null
                && !run.getParentRunId().isBlank()) {
            runAfterCommit(
                    () -> subagentRunCoordinator.notifyParentSubagentStatusChanged(
                            run, RunStatus.QUEUED));
        }

        return toRunResponse(runMapper.selectByIdSessionOwner(runId, sessionId, ownerId), false);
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
        return projectToolCallDetail(run, call);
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
        if (req == null
                || req.requestId() == null
                || req.requestId().isBlank()
                || req.decision() == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "run_approval_invalid");
        }

        String expectedScriptSha = req.expectedScriptSha256() != null
                ? req.expectedScriptSha256().trim().toLowerCase(java.util.Locale.ROOT)
                : "";
        String fingerprint = RunModels.sha256Hex(
                "approval|"
                        + runId
                        + "|"
                        + callId
                        + "|"
                        + req.decision().value()
                        + (expectedScriptSha.isEmpty() ? "" : "|" + expectedScriptSha));
        RunResponse replay = findIdempotentReplay(
                ownerId,
                sessionId,
                RunRequestOperation.DECIDE_TOOL_APPROVAL,
                req.requestId(),
                fingerprint,
                runId);
        if (replay != null) {
            return replay;
        }

        RunEntity run = runMapper.selectByIdSessionOwnerForUpdate(runId, sessionId, ownerId);
        if (run == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "run_not_found");
        }
        if (run.getStatus() != RunStatus.WAITING_FOR_APPROVAL) {
            throw new DomainException(HttpStatus.CONFLICT, "run_not_waiting_for_approval");
        }

        RunToolCallEntity call = runToolCallMapper.selectByRunAndCallIdForUpdate(runId, sessionId, callId);
        if (call == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "tool_call_not_found");
        }
        if (call.getStatus() != RunToolCallStatus.PENDING_APPROVAL) {
            throw new DomainException(HttpStatus.CONFLICT, "tool_call_not_pending_approval");
        }

        Instant now = clock.instant();
        boolean approved = req.decision() == ApprovalDecision.APPROVE;
        if (approved && ToolCallProjectionHelper.isSandboxExecuteCall(call)) {
            String actualSha = toolCallProjectionHelper.computeExpectedSandboxApprovalHash(run, call);
            if (actualSha == null
                    || expectedScriptSha.isEmpty()
                    || !actualSha.equalsIgnoreCase(expectedScriptSha)) {
                throw new DomainException(HttpStatus.CONFLICT, "sandbox_approval_hash_mismatch");
            }
        }
        call.setApprovalDecision(req.decision());
        call.setApprovalDecidedAt(now);
        call.setStatus(approved ? RunToolCallStatus.APPROVED : RunToolCallStatus.CANCELLED);
        if (!approved) {
            call.setFinishedAt(now);
            call.setErrorCode("tool_approval_rejected");
            // 统一工具 outcome.status 枚举为前端可识别的 cancelled（数据库 run_tool_calls.status 仍为
            // cancelled）
            call.setOutcome(
                    Map.of("status", "cancelled", "summary", "Rejected by user", "truncated", false));
        }
        runToolCallMapper.updateById(call);

        recordRunRequest(
                ownerId,
                sessionId,
                RunRequestOperation.DECIDE_TOOL_APPROVAL,
                req.requestId(),
                fingerprint,
                Map.of("run_id", runId, "call_id", callId),
                now);

        eventPublisher.publish(
                runId,
                sessionId,
                RunEventType.TOOL_APPROVAL_DECIDED,
                Map.of("call_id", callId, "decision", req.decision().value()));

        List<RunToolCallEntity> remaining = runToolCallMapper.selectPendingApprovals(runId);
        if (remaining.isEmpty()) {
            run.setStatus(RunStatus.QUEUED);
            run.setQueuedAt(now);
            run.setUpdatedAt(now);
            // 仅局部更新状态与入队时间，严禁在 eventPublisher.publish 之后调用 updateById(run) 回退
            // event_sequence
            runMapper.update(
                    null,
                    new UpdateWrapper<RunEntity>()
                            .eq("id", runId)
                            .eq("session_id", sessionId)
                            .eq("owner_id", ownerId)
                            .set("status", RunStatus.QUEUED.value())
                            .set("queued_at", now)
                            .set("updated_at", now));
            eventPublisher.publish(
                    runId,
                    sessionId,
                    RunEventType.RUN_QUEUED,
                    Map.of("run_id", runId, "status", RunStatus.QUEUED.value()));
        }

        if (run.getParentRunId() != null && !run.getParentRunId().isBlank()) {
            RunStatus nextChildStatus = remaining.isEmpty()
                    ? RunStatus.QUEUED
                    : RunStatus.WAITING_FOR_APPROVAL;
            runAfterCommit(
                    () -> subagentRunCoordinator.notifyParentSubagentStatusChanged(
                            run, nextChildStatus));
        }

        return toRunResponse(runMapper.selectByIdSessionOwner(runId, sessionId, ownerId), false);
    }

    private record AppendedUserMessage(String messageId, long sequence, List<MessagePart> parts) {
    }

    private RunResponse findIdempotentReplay(
            String ownerId,
            String sessionId,
            RunRequestOperation operation,
            String requestId,
            String fingerprint,
            String fallbackRunId) {
        RunRequestEntity existingReq = runRequestMapper.selectByScopeKey(
                ownerId, sessionId, operation.value(), requestId);
        if (existingReq == null) {
            return null;
        }
        if (!fingerprint.equals(existingReq.getRequestFingerprint())) {
            throw new DomainException(HttpStatus.CONFLICT, "run_request_conflict");
        }
        String targetRunId = fallbackRunId != null
                ? fallbackRunId
                : (existingReq.getResult() != null
                        ? (String) existingReq.getResult().get("run_id")
                        : null);
        if (targetRunId == null) {
            return null;
        }
        RunEntity existingRun = runMapper.selectByIdSessionOwner(targetRunId, sessionId, ownerId);
        return existingRun != null ? toRunResponse(existingRun, true) : null;
    }

    private void recordRunRequest(
            String ownerId,
            String sessionId,
            RunRequestOperation operation,
            String requestId,
            String fingerprint,
            Map<String, Object> result,
            Instant now) {
        RunRequestEntity reqRecord = new RunRequestEntity();
        reqRecord.setId(Ids.newId("rreq"));
        reqRecord.setOwnerId(ownerId);
        reqRecord.setSessionId(sessionId);
        reqRecord.setOperation(operation);
        reqRecord.setIdempotencyKey(requestId);
        reqRecord.setRequestFingerprint(fingerprint);
        reqRecord.setResult(result);
        reqRecord.setCreatedAt(now);
        runRequestMapper.insert(reqRecord);
    }

    private AppendedUserMessage appendSessionUserMessage(
            SessionEntity session,
            String runId,
            String text,
            String replyToMessageId,
            String contextTurnIdOverride,
            Instant now) {
        long nextSeq = (session.getLastMessageSequence() != null ? session.getLastMessageSequence() : 0L)
                + 1L;
        session.setLastMessageSequence(nextSeq);
        session.setUpdatedAt(now);
        sessionMapper.updateById(session);

        String messageId = Ids.newId("msg");
        List<MessagePart> parts = MessagePart.textParts(text);
        ConversationMessageEntity convMsg = new ConversationMessageEntity();
        convMsg.setId(messageId);
        convMsg.setSessionId(session.getId());
        convMsg.setRole(ConversationMessageRole.USER);
        convMsg.setStatus(ConversationMessageStatus.COMPLETED);
        convMsg.setSequence(nextSeq);
        convMsg.setParts(parts);
        convMsg.setReplyToMessageId(replyToMessageId);
        convMsg.setRunId(runId);
        convMsg.setContextTurnId(
                contextTurnIdOverride != null ? contextTurnIdOverride : messageId);
        convMsg.setCreatedAt(now);
        convMsg.setCompletedAt(now);
        convMsg.setMetadata(Map.of());
        conversationMessageMapper.insert(convMsg);
        return new AppendedUserMessage(messageId, nextSeq, parts);
    }

    private void cancelToolCalls(List<RunToolCallEntity> calls, Instant now) {
        if (calls == null || calls.isEmpty()) {
            return;
        }
        for (RunToolCallEntity call : calls) {
            call.setStatus(RunToolCallStatus.CANCELLED);
            call.setFinishedAt(now);
            call.setErrorCode("run_cancelled");
            call.setOutcome(
                    Map.of(
                            "status",
                            "cancelled",
                            "summary",
                            "Cancelled by user",
                            "truncated",
                            false));
            runToolCallMapper.updateById(call);
        }
    }

    private static void runAfterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            action.run();
                        }
                    });
        } else {
            action.run();
        }
    }

    private static List<String> validateRequestedSkillIds(List<String> rawSkillIds) {
        if (rawSkillIds == null || rawSkillIds.isEmpty()) {
            return List.of();
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String raw : rawSkillIds) {
            if (raw == null || raw.isBlank() || !seen.add(raw.trim())) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "run_skill_ids_invalid");
            }
        }
        return List.copyOf(seen);
    }

    @SuppressWarnings("null")
    private RunSkillSnapshot buildSkillSnapshot(
            String ownerId, SessionEntity session, List<String> requestedSkillIds) {
        List<SkillEntity> visibleSkills = skillService.listEnabledSkillsForUser(ownerId);
        Map<String, SkillEntity> visibleById = visibleSkills.stream()
                .collect(
                        Collectors.toMap(
                                SkillEntity::getId,
                                s -> s,
                                (left, right) -> left,
                                LinkedHashMap::new));

        List<String> selectedSkillIds;
        if (requestedSkillIds != null && !requestedSkillIds.isEmpty()) {
            for (String reqId : requestedSkillIds) {
                if (!visibleById.containsKey(reqId)) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "run_skill_ids_invalid");
                }
            }
            selectedSkillIds = requestedSkillIds;
        } else if (session.getProjectId() != null) {
            ProjectEntity project = projectMapper.selectById(session.getProjectId());
            if (project != null
                    && project.getDeletedAt() == null
                    && project.getDefaultSkillIds() != null
                    && !project.getDefaultSkillIds().isEmpty()) {
                Set<String> inherited = new LinkedHashSet<>();
                for (String defaultId : project.getDefaultSkillIds()) {
                    if (defaultId != null) {
                        String trimmed = defaultId.trim();
                        if (!trimmed.isEmpty() && visibleById.containsKey(trimmed)) {
                            inherited.add(trimmed);
                        }
                    }
                }
                selectedSkillIds = List.copyOf(inherited);
            } else {
                selectedSkillIds = List.of();
            }
        } else {
            selectedSkillIds = List.of();
        }

        List<SkillSnapshotItem> skillEntries = new ArrayList<>(visibleSkills.size());
        for (SkillEntity s : visibleSkills) {
            SkillVersionEntity ver = s.getCurrentVersionId() != null
                    ? skillService.getVersionEntity(s.getCurrentVersionId())
                    : null;
            SkillManifest manifest = ver != null ? ver.getManifest() : null;
            String name = manifest != null && !manifest.name().isBlank()
                    ? manifest.name().trim()
                    : s.getSlug();
            String description = manifest != null ? manifest.description().trim() : "";
            String versionId = ver != null
                    ? ver.getId()
                    : (s.getCurrentVersionId() != null ? s.getCurrentVersionId() : "");
            int ordinal = ver != null && ver.getOrdinal() != null ? ver.getOrdinal() : 1;
            String versionLabel = ver != null && ver.getLabel() != null && !ver.getLabel().isBlank()
                    ? ver.getLabel().trim()
                    : "v" + ordinal;

            skillEntries.add(
                    new SkillSnapshotItem(
                            s.getId(),
                            s.getSlug(),
                            name,
                            description,
                            s.getVisibilityScope(),
                            versionId,
                            versionLabel,
                            Boolean.TRUE.equals(s.getScriptRequiresApproval())));
        }

        return new RunSkillSnapshot(1, selectedSkillIds, skillEntries);
    }

    private String resolvePromptVersionId(SystemPromptKind kind) {
        SystemPromptSettingEntity setting = systemPromptSettingMapper.selectById(kind);
        if (setting == null || setting.getCurrentVersionId() == null) {
            throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "system_prompt_unavailable");
        }
        return setting.getCurrentVersionId();
    }

    private RunResponse toRunResponse(RunEntity run, boolean replayed) {
        if (run != null && run.getModelSnapshot() == null) {
            runSnapshotService.hydrate(run);
        }
        RunInputRequestEntity pendingInput = runInputRequestMapper.selectPendingByRunId(run.getId());
        List<RunToolCallEntity> pendingApprovals = run.getStatus() == RunStatus.WAITING_FOR_APPROVAL
                ? runToolCallMapper.selectPendingApprovals(run.getId())
                : List.of();
        List<RunPendingToolApprovalResponse> projected = pendingApprovals.stream()
                .map(call -> projectPendingApproval(run, call)).toList();
        SubagentProjectionBundle subagentBundle = subagentProjectionService.projectForParentRun(run);
        List<RunInputInteractionResponse> inputInteractions = subagentProjectionService
                .projectInputInteractions(run.getId());
        return RunResponse.fromEntityProjected(
                run,
                pendingInput,
                projected,
                subagentBundle.subagentTasks(),
                subagentBundle.pendingSubagentInputs(),
                subagentBundle.pendingSubagentApprovals(),
                inputInteractions,
                replayed);
    }

    /**
     * 通过 ToolApprovalFormatter 为待审批工具调用投影中文展示名称、摘要与可读参数。
     */
    private RunPendingToolApprovalResponse projectPendingApproval(
            RunEntity run, RunToolCallEntity call) {
        ApprovalCardProjection card = toolCallProjectionHelper.buildToolCardProjection(
                run, call, toolCallProjectionHelper.loadMcpToolMeta(call));
        return RunPendingToolApprovalResponse.fromEntity(call, card);
    }

    /**
     * 构建单条工具调用详情响应，为 MCP 工具补充白名单参数与结果投影。
     */
    private RunToolCallDetailResponse projectToolCallDetail(
            RunEntity run, RunToolCallEntity call) {
        McpToolEntity mcpTool = toolCallProjectionHelper.loadMcpToolMeta(call);
        ApprovalCardProjection card = toolCallProjectionHelper.buildToolCardProjection(run, call, mcpTool);
        List<Map<String, Object>> formattedArgs = ToolModels.toFormattedArgumentMaps(card.formattedArguments());

        Map<String, Object> enrichedOutcome = call.getOutcome();
        if (mcpTool != null && enrichedOutcome != null) {
            List<Map<String, Object>> formattedResults = toolCallProjectionHelper
                    .projectWhitelistedResults(enrichedOutcome, mcpTool);
            Map<String, Object> copy = new LinkedHashMap<>(enrichedOutcome);
            copy.put("formatted_results", formattedResults);
            enrichedOutcome = copy;
        }

        return RunToolCallDetailResponse.fromEntityProjected(
                call, card, formattedArgs, enrichedOutcome);
    }
}
