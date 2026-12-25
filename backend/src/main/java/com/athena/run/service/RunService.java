package com.athena.run.service;

import com.athena.common.CommonUtils;
import com.athena.common.Hashes;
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
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunEventEntity;
import com.athena.run.entity.RunInputRequestEntity;
import com.athena.run.entity.RunRequestEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.ApprovalDecision;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunInputRequestStatus;
import com.athena.run.enums.RunRequestOperation;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.mapper.RunEventMapper;
import com.athena.run.mapper.RunInputRequestMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunRequestMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels;
import com.athena.run.model.RunModels.DecodedCursor;
import com.athena.run.model.RunModels.RunEventListResponse;
import com.athena.run.model.RunModels.RunEventResponse;
import com.athena.run.model.RunModels.RunInputInteractionResponse;
import com.athena.run.model.RunModels.RunInteractionsSubmitRequest;
import com.athena.run.model.RunModels.RunListResponse;
import com.athena.run.model.RunModels.RunPendingInteractionResponse;
import com.athena.run.model.RunModels.RunPendingToolApprovalResponse;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunModels.RunRetryRequest;
import com.athena.run.model.RunModels.RunSubmitRequest;
import com.athena.run.model.RunModels.RunToolCallDetailResponse;
import com.athena.run.model.RunModels.RunToolCallListResponse;
import com.athena.run.model.RunModels.RunToolCallSummaryResponse;
import com.athena.run.model.RunModels.ToolApprovalDecisionItem;
import com.athena.run.model.RunModels.UserInputAnswerItem;
import com.athena.message.model.MessageModels;
import com.athena.run.model.RunSnapshotModels.RunSkillSnapshot;
import com.athena.run.model.RunSnapshotModels.SkillSnapshotItem;
import com.athena.run.service.SubagentProjectionService.SubagentProjectionBundle;
import com.athena.run.worker.SubagentRunCoordinator;
import com.athena.session.entity.SessionEntity;
import com.athena.session.enums.SessionOrigin;
import com.athena.session.mapper.SessionMapper;
import com.athena.skill.entity.SkillEntity;
import com.athena.skill.entity.SkillVersionEntity;
import com.athena.skill.model.SkillModels.SkillManifest;
import com.athena.skill.service.SkillService;
import com.athena.systemprompt.entity.SystemPromptSettingEntity;
import com.athena.systemprompt.enums.SystemPromptKind;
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
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Run 生命周期管理、幂等防重放与审批控制服务（SSE 推流职责已拆分至 {@link RunStreamService}）。
 */
@Service
public class RunService {

    private record AppendedUserMessage(String messageId, long sequence, List<MessagePart> parts) {
    }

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
        PageSlice<RunEntity> slice = slicePage(rows, limit);
        String nextCursor = slice.hasMore() && !slice.page().isEmpty()
                ? RunModels.encodeCursor(slice.page().getLast().getCreatedAt(), slice.page().getLast().getId())
                : null;
        runSnapshotService.hydrateAll(slice.page());
        List<RunResponse> items = slice.page().stream().map(r -> toRunResponse(r, false)).toList();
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
        boolean isRootRun = !run.isSubagent();
        if (status == RunStatus.RUNNING) {
            markRunCancelling(run, sessionId, ownerId, isRootRun, now);
        } else {
            markRunCancelledImmediately(run, sessionId, ownerId, isRootRun, now);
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
        String fingerprint = Hashes.sha256Hex("retry|" + runId + "|" + confirmUnknown);
        RunResponse replay = findIdempotentReplay(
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

        return toRunResponse(runMapper.selectByIdSessionOwner(newRunId, sessionId, ownerId), false);
    }

    /**
     * 统一批量提交当前批次的全部工具审批决策与用户输入应答，单事务原子校验落库并一次性将 Run 置为 QUEUED。
     */
    @Transactional(rollbackFor = Exception.class)
    public RunResponse submitInteractions(
            String sessionId,
            String ownerId,
            String runId,
            RunInteractionsSubmitRequest req) {
        ValidatedInteractions validated = validateInteractionsRequest(req);

        SessionEntity session = sessionMapper.selectActiveByIdAndOwnerForUpdate(sessionId, ownerId);
        if (session == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_not_found");
        }

        String fingerprint = buildInteractionsFingerprint(runId, validated);
        RunResponse replay = findIdempotentReplay(
                ownerId,
                sessionId,
                RunRequestOperation.SUBMIT_INTERACTIONS,
                req.requestId(),
                fingerprint,
                runId);
        if (replay != null) {
            return replay;
        }

        RunEntity run = requireRunInStatusForUpdate(
                runId,
                sessionId,
                ownerId,
                RunStatus.WAITING_FOR_USER_ACTION,
                "run_not_waiting_for_user_action");

        List<RunToolCallEntity> pendingApprovals = runToolCallMapper.selectPendingApprovalsForUpdate(runId, sessionId);
        List<RunInputRequestEntity> pendingInputs = runInputRequestMapper.listPendingByRunIdForUpdate(runId, sessionId);
        verifyInteractionsBatchCoverage(pendingApprovals, pendingInputs, validated);

        Instant now = clock.instant();
        applyBatchApprovals(run, pendingApprovals, validated.approvalsByCallId(), now);
        Long nextContextCutoff = applyBatchInputs(session, run, pendingInputs, validated.inputsById(), now);

        updateRunFields(runId, sessionId, ownerId, w -> {
            w.set("status", RunStatus.QUEUED.value())
                    .set("queued_at", now)
                    .set("updated_at", now);
            if (nextContextCutoff != null) {
                w.set("context_cutoff_sequence", nextContextCutoff);
            }
        });

        recordRunRequest(
                ownerId,
                sessionId,
                RunRequestOperation.SUBMIT_INTERACTIONS,
                req.requestId(),
                fingerprint,
                Map.of("run_id", runId),
                now);
        eventPublisher.publish(
                runId,
                sessionId,
                RunEventType.RUN_QUEUED,
                Map.of("run_id", runId, "status", RunStatus.QUEUED.value()));
        if (run.isSubagent() && run.getParentRunId() != null && !run.getParentRunId().isBlank()) {
            CommonUtils.runAfterCommit(
                    () -> subagentRunCoordinator.notifyParentSubagentStatusChanged(run, RunStatus.QUEUED));
        }

        return toRunResponse(runMapper.selectByIdSessionOwner(runId, sessionId, ownerId), false);
    }

    private void verifyInteractionsBatchCoverage(
            List<RunToolCallEntity> pendingApprovals,
            List<RunInputRequestEntity> pendingInputs,
            ValidatedInteractions validated) {
        Set<String> expectedApprovalIds = pendingApprovals.stream()
                .map(RunToolCallEntity::getProtocolToolCallId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        Set<String> expectedInputIds = pendingInputs.stream()
                .map(RunInputRequestEntity::getId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (!expectedApprovalIds.equals(validated.approvalsByCallId().keySet())
                || !expectedInputIds.equals(validated.inputsById().keySet())) {
            throw new DomainException(HttpStatus.BAD_REQUEST, "run_interactions_batch_mismatch");
        }
    }

    private void applyBatchApprovals(
            RunEntity run,
            List<RunToolCallEntity> pendingApprovals,
            Map<String, ToolApprovalDecisionItem> approvalsByCallId,
            Instant now) {
        for (RunToolCallEntity call : pendingApprovals) {
            ToolApprovalDecisionItem decisionItem = approvalsByCallId.get(call.getProtocolToolCallId());
            String expectedScriptSha = decisionItem.expectedScriptSha256() != null
                    ? decisionItem.expectedScriptSha256().trim().toLowerCase(Locale.ROOT)
                    : "";
            applyToolApprovalDecision(run, call, decisionItem.decision(), expectedScriptSha, now);
            eventPublisher.publish(
                    run.getId(),
                    run.getSessionId(),
                    RunEventType.TOOL_APPROVAL_DECIDED,
                    Map.of(
                            "call_id", call.getProtocolToolCallId(),
                            "decision", decisionItem.decision().value()));
        }
    }

    private Long applyBatchInputs(
            SessionEntity session,
            RunEntity run,
            List<RunInputRequestEntity> pendingInputs,
            Map<String, UserInputAnswerItem> inputsById,
            Instant now) {
        boolean isSubagent = run.isSubagent();
        Long nextContextCutoff = null;
        for (RunInputRequestEntity inputReq : pendingInputs) {
            UserInputAnswerItem answerItem = inputsById.get(inputReq.getId());
            AppendedUserMessage answerMsg = appendSessionUserMessage(
                    session,
                    run.getId(),
                    answerItem.text(),
                    inputReq.getQuestionMessageId(),
                    run.getTriggerMessageId(),
                    now);
            String answerMsgId = answerMsg.messageId();
            inputReq.setStatus(RunInputRequestStatus.ANSWERED);
            inputReq.setAnswerMessageId(answerMsgId);
            inputReq.setAnsweredAt(now);
            runInputRequestMapper.updateById(inputReq);

            completeInputToolCall(run, inputReq, answerMsg, answerItem.text(), now);
            if (!isSubagent) {
                nextContextCutoff = answerMsg.sequence();
            }
            eventPublisher.publish(
                    run.getId(),
                    run.getSessionId(),
                    RunEventType.INPUT_REQUEST_ANSWERED,
                    Map.of("input_request_id", inputReq.getId(), "answer_message_id", answerMsgId));
        }
        return nextContextCutoff;
    }

    private void completeInputToolCall(
            RunEntity run,
            RunInputRequestEntity inputReq,
            AppendedUserMessage answerMsg,
            String answerText,
            Instant now) {
        String protocolToolCallId = inputReq.getProtocolToolCallId();
        if (protocolToolCallId != null && !protocolToolCallId.isBlank()) {
            String resultMsgId = executionMessageWriter.writeToolResult(
                    null, run.getSessionId(), run.getId(), protocolToolCallId, answerText, now);
            RunToolCallEntity inputCall = runToolCallMapper.selectByRunAndCallIdForUpdate(
                    run.getId(), run.getSessionId(), protocolToolCallId);
            if (inputCall != null) {
                String summary = answerText.length() > 300 ? answerText.substring(0, 300) : answerText;
                inputCall.setStatus(RunToolCallStatus.COMPLETED);
                inputCall.setFinishedAt(now);
                inputCall.setResultMessageId(resultMsgId);
                inputCall.setOutcome(Map.of("status", "ok", "summary", summary, "truncated", false));
                runToolCallMapper.updateById(inputCall);
            }
            return;
        }
        if (run.isSubagent()) {
            executionMessageWriter.writeParts(
                    null, run.getSessionId(), run.getId(), ExecutionMessageRole.USER,
                    answerMsg.parts(), null, answerMsg.messageId(), now);
        }
    }

    private record ValidatedInteractions(
            Map<String, ToolApprovalDecisionItem> approvalsByCallId,
            Map<String, UserInputAnswerItem> inputsById) {
    }

    private static ValidatedInteractions validateInteractionsRequest(RunInteractionsSubmitRequest req) {
        if (req == null
                || req.requestId() == null
                || req.requestId().isBlank()
                || req.requestId().length() > 128) {
            throw new DomainException(HttpStatus.BAD_REQUEST, "run_interactions_invalid");
        }
        List<ToolApprovalDecisionItem> approvals = req.approvals() != null ? req.approvals() : List.of();
        List<UserInputAnswerItem> inputs = req.inputs() != null ? req.inputs() : List.of();
        if (approvals.isEmpty() && inputs.isEmpty()) {
            throw new DomainException(HttpStatus.BAD_REQUEST, "run_interactions_empty");
        }
        return new ValidatedInteractions(
                validateApprovalItems(approvals),
                validateInputItems(inputs));
    }

    private static Map<String, ToolApprovalDecisionItem> validateApprovalItems(
            List<ToolApprovalDecisionItem> approvals) {
        Map<String, ToolApprovalDecisionItem> approvalsByCallId = new LinkedHashMap<>();
        for (ToolApprovalDecisionItem item : approvals) {
            if (item == null || item.callId() == null || item.callId().isBlank() || item.decision() == null) {
                throw new DomainException(HttpStatus.BAD_REQUEST, "run_interactions_invalid");
            }
            if (approvalsByCallId.put(item.callId().trim(), item) != null) {
                throw new DomainException(HttpStatus.BAD_REQUEST, "run_interactions_duplicate_item");
            }
        }
        return approvalsByCallId;
    }

    private static Map<String, UserInputAnswerItem> validateInputItems(List<UserInputAnswerItem> inputs) {
        Map<String, UserInputAnswerItem> inputsById = new LinkedHashMap<>();
        for (UserInputAnswerItem item : inputs) {
            if (item == null
                    || item.inputRequestId() == null
                    || item.inputRequestId().isBlank()
                    || item.text() == null
                    || item.text().isBlank()
                    || item.text().length() > RunModels.MAX_TEXT_LENGTH) {
                throw new DomainException(HttpStatus.BAD_REQUEST, "run_interactions_invalid");
            }
            if (inputsById.put(item.inputRequestId().trim(), item) != null) {
                throw new DomainException(HttpStatus.BAD_REQUEST, "run_interactions_duplicate_item");
            }
        }
        return inputsById;
    }

    private static String buildInteractionsFingerprint(String runId, ValidatedInteractions validated) {
        StringBuilder sb = new StringBuilder("interactions|").append(runId);
        validated.approvalsByCallId().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> {
                    ToolApprovalDecisionItem item = entry.getValue();
                    String sha = item.expectedScriptSha256() != null
                            ? item.expectedScriptSha256().trim().toLowerCase(Locale.ROOT)
                            : "";
                    sb.append("|apv:").append(entry.getKey()).append('=').append(item.decision().value());
                    if (!sha.isEmpty()) {
                        sb.append(':').append(sha);
                    }
                });
        validated.inputsById().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> sb.append("|inp:").append(entry.getKey()).append('=').append(entry.getValue().text()));
        return Hashes.sha256Hex(sb.toString());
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
        PageSlice<RunEventEntity> slice = slicePage(
                runEventMapper.listAfterSequence(runId, sessionId, afterSequence, limit + 1), limit);
        Long nextAfter = slice.hasMore() && !slice.page().isEmpty() ? slice.page().getLast().getSequence() : null;
        List<RunEventResponse> items = slice.page().stream().map(RunEventResponse::fromEntity).toList();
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
        PageSlice<RunToolCallEntity> slice = slicePage(
                runToolCallMapper.listAfterOrdinal(runId, sessionId, afterOrdinal, limit + 1), limit);
        Long nextAfter = slice.hasMore() && !slice.page().isEmpty() ? slice.page().getLast().getOrdinal() : null;
        List<RunToolCallSummaryResponse> items = slice.page().stream().map(RunToolCallSummaryResponse::fromEntity)
                .toList();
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



    private RunResponse createRunInternal(
            String sessionId,
            String ownerId,
            String authSessionId,
            RunSubmitRequest req,
            SessionOrigin origin,
            String evalTrialId) {
        validateSubmitRequest(req);
        List<String> requestedSkillIds = validateRequestedSkillIds(req.skillIds());

        // 锁定会话行，保证幂等检查、活跃 Run 检查与消息序号递增串行化
        SessionEntity session = sessionMapper.selectActiveByIdAndOwnerForUpdate(sessionId, ownerId);
        if (session == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_not_found");
        }

        String fingerprint = buildSubmitFingerprint(req, requestedSkillIds);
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

        return toRunResponse(runMapper.selectByIdSessionOwner(runId, sessionId, ownerId), false);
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
        return Hashes.sha256Hex(fpRaw.toString());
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

    private RunEntity requireRunInStatusForUpdate(
            String runId, String sessionId, String ownerId, RunStatus expectedStatus, String conflictCode) {
        RunEntity run = runMapper.selectByIdSessionOwnerForUpdate(runId, sessionId, ownerId);
        if (run == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "run_not_found");
        }
        if (run.getStatus() != expectedStatus) {
            throw new DomainException(HttpStatus.CONFLICT, conflictCode);
        }
        return run;
    }



    private void markRunCancelling(
            RunEntity run, String sessionId, String ownerId, boolean isRootRun, Instant now) {
        String runId = run.getId();
        run.setStatus(RunStatus.CANCELLING);
        runMapper.markCancellingById(runId);
        eventPublisher.publish(
                runId,
                sessionId,
                RunEventType.RUN_CANCELLING,
                Map.of("run_id", runId, "status", RunStatus.CANCELLING.value()));
        eventPublisher.publishCancelNotification(runId);
        if (isRootRun) {
            subagentRunCoordinator.cascadeCancelChildren(run, now);
        }
    }

    private void markRunCancelledImmediately(
            RunEntity run, String sessionId, String ownerId, boolean isRootRun, Instant now) {
        String runId = run.getId();
        run.setStatus(RunStatus.CANCELLED);
        runMapper.markCancelledImmediatelyById(runId);
        runInputRequestMapper.closePendingByRunId(runId, now);
        if (isRootRun) {
            subagentRunCoordinator.cascadeCancelChildren(run, now);
        } else {
            runToolCallMapper.cancelToolCalls(
                    runToolCallMapper.selectExecutingUserInputCalls(runId), now, "run_cancelled", "Cancelled by user");
            runToolCallMapper.cancelToolCalls(
                    runToolCallMapper.selectPendingApprovals(runId), now, "run_cancelled", "Cancelled by user");
            runToolCallMapper.cancelToolCalls(
                    runToolCallMapper.selectApprovedCalls(runId), now, "run_cancelled", "Cancelled by user");
        }
        eventPublisher.publish(
                runId,
                sessionId,
                RunEventType.RUN_CANCELLED,
                Map.of("run_id", runId, "status", RunStatus.CANCELLED.value()));
        if (run.getParentRunId() != null && !run.getParentRunId().isBlank()) {
            CommonUtils.runAfterCommit(
                    () -> subagentRunCoordinator.onSubRunTerminal(
                            run, RunStatus.CANCELLED, null, "run_cancelled"));
        }
        CommonUtils.runAfterCommit(() -> snapshotStore.delete(runId));
    }

    private void applyToolApprovalDecision(
            RunEntity run,
            RunToolCallEntity call,
            ApprovalDecision decision,
            String expectedScriptSha,
            Instant now) {
        boolean approved = decision == ApprovalDecision.APPROVE;
        if (approved && ToolCallProjectionHelper.isSandboxExecuteCall(call)) {
            runSnapshotService.hydrate(run);
            String actualSha = toolCallProjectionHelper.computeExpectedSandboxApprovalHash(run, call);
            if (actualSha == null
                    || expectedScriptSha.isEmpty()
                    || !actualSha.equalsIgnoreCase(expectedScriptSha)) {
                throw new DomainException(HttpStatus.CONFLICT, "sandbox_approval_hash_mismatch");
            }
        }
        call.setApprovalDecision(decision);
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
        long nextSeq = (session.getLastMessageSequence() != null ? session.getLastMessageSequence() : 0L) + 1L;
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
        convMsg.setContextTurnId(contextTurnIdOverride != null ? contextTurnIdOverride : messageId);
        convMsg.setCreatedAt(now);
        convMsg.setCompletedAt(now);
        convMsg.setMetadata(Map.of());
        conversationMessageMapper.insert(convMsg);
        return new AppendedUserMessage(messageId, nextSeq, parts);
    }

    record PageSlice<T>(List<T> page, boolean hasMore) {
    }

    static <T> PageSlice<T> slicePage(List<T> rows, int limit) {
        boolean hasMore = rows.size() > limit;
        return new PageSlice<>(hasMore ? rows.subList(0, limit) : rows, hasMore);
    }

    private void updateRunFields(
            String runId, String sessionId, String ownerId, Consumer<UpdateWrapper<RunEntity>> customizer) {
        UpdateWrapper<RunEntity> wrapper = new UpdateWrapper<RunEntity>()
                .eq("id", runId)
                .eq("session_id", sessionId)
                .eq("owner_id", ownerId);
        customizer.accept(wrapper);
        runMapper.update(null, wrapper);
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

        List<String> selectedSkillIds = resolveSelectedSkillIds(session, requestedSkillIds, visibleById);

        List<SkillSnapshotItem> skillEntries = new ArrayList<>(visibleSkills.size());
        for (SkillEntity skill : visibleSkills) {
            skillEntries.add(buildSkillSnapshotItem(skill));
        }

        return new RunSkillSnapshot(1, selectedSkillIds, skillEntries);
    }

    private List<String> resolveSelectedSkillIds(
            SessionEntity session,
            List<String> requestedSkillIds,
            Map<String, SkillEntity> visibleById) {
        if (requestedSkillIds != null && !requestedSkillIds.isEmpty()) {
            for (String reqId : requestedSkillIds) {
                if (!visibleById.containsKey(reqId)) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "run_skill_ids_invalid");
                }
            }
            return requestedSkillIds;
        }
        if (session.getProjectId() == null) {
            return List.of();
        }
        ProjectEntity project = projectMapper.selectById(session.getProjectId());
        if (project == null
                || project.getDeletedAt() != null
                || project.getDefaultSkillIds() == null
                || project.getDefaultSkillIds().isEmpty()) {
            return List.of();
        }
        Set<String> inherited = new LinkedHashSet<>();
        for (String defaultId : project.getDefaultSkillIds()) {
            if (defaultId == null) {
                continue;
            }
            String trimmed = defaultId.trim();
            if (!trimmed.isEmpty() && visibleById.containsKey(trimmed)) {
                inherited.add(trimmed);
            }
        }
        return List.copyOf(inherited);
    }

    private SkillSnapshotItem buildSkillSnapshotItem(SkillEntity skill) {
        SkillVersionEntity ver = skill.getCurrentVersionId() != null
                ? skillService.getVersionEntity(skill.getCurrentVersionId())
                : null;
        SkillManifest manifest = ver != null ? ver.getManifest() : null;
        String name = manifest != null && !manifest.name().isBlank()
                ? manifest.name().trim()
                : skill.getSlug();
        String description = manifest != null ? manifest.description().trim() : "";
        String versionId = ver != null
                ? ver.getId()
                : (skill.getCurrentVersionId() != null ? skill.getCurrentVersionId() : "");
        int ordinal = ver != null && ver.getOrdinal() != null ? ver.getOrdinal() : 1;
        String versionLabel = ver != null && ver.getLabel() != null && !ver.getLabel().isBlank()
                ? ver.getLabel().trim()
                : "v" + ordinal;
        return new SkillSnapshotItem(
                skill.getId(),
                skill.getSlug(),
                name,
                description,
                skill.getVisibilityScope(),
                versionId,
                versionLabel,
                Boolean.TRUE.equals(skill.getScriptRequiresApproval()));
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
        boolean waitingUserAction = run.getStatus() == RunStatus.WAITING_FOR_USER_ACTION;
        List<RunInputRequestEntity> pendingInputs = waitingUserAction
                ? runInputRequestMapper.listPendingByRunId(run.getId())
                : List.of();
        RunInputRequestEntity pendingInput = !pendingInputs.isEmpty() ? pendingInputs.get(0) : null;
        List<RunToolCallEntity> pendingApprovals = waitingUserAction
                ? runToolCallMapper.selectPendingApprovals(run.getId())
                : List.of();
        List<RunPendingToolApprovalResponse> projected = pendingApprovals.stream()
                .map(call -> projectPendingApproval(run, call))
                .toList();
        List<RunPendingInteractionResponse> pendingInteractions = new ArrayList<>(projected.size() + pendingInputs.size());
        for (RunPendingToolApprovalResponse approval : projected) {
            pendingInteractions.add(RunPendingInteractionResponse.forToolApproval(approval));
        }
        for (RunInputRequestEntity inputReq : pendingInputs) {
            String questionText = extractConversationMessageText(inputReq.getQuestionMessageId());
            pendingInteractions.add(RunPendingInteractionResponse.forUserInput(inputReq, questionText));
        }
        SubagentProjectionBundle subagentBundle = subagentProjectionService.projectForParentRun(run);
        List<RunInputInteractionResponse> inputInteractions = subagentProjectionService
                .projectInputInteractions(run.getId());
        String finalOutputText = subagentProjectionService.resolveSubagentFinalOutputText(run);
        return RunResponse.fromEntityProjected(
                run,
                pendingInput,
                projected,
                pendingInteractions,
                subagentBundle.subagentTasks(),
                subagentBundle.pendingSubagentInputs(),
                subagentBundle.pendingSubagentApprovals(),
                inputInteractions,
                replayed,
                finalOutputText);
    }

    private String extractConversationMessageText(String messageId) {
        if (messageId == null || messageId.isBlank()) {
            return "";
        }
        ConversationMessageEntity msg = conversationMessageMapper.selectById(messageId);
        return msg != null ? MessageModels.extractText(msg.getParts()) : "";
    }

    /**
     * 通过 ToolApprovalFormatter 为待审批工具调用投影中文展示名称、摘要与可读参数。
     */
    private RunPendingToolApprovalResponse projectPendingApproval(RunEntity run, RunToolCallEntity call) {
        ApprovalCardProjection card = toolCallProjectionHelper.buildToolCardProjection(
                run, call, toolCallProjectionHelper.loadMcpToolMeta(call));
        return RunPendingToolApprovalResponse.fromEntity(call, card);
    }

    /**
     * 构建单条工具调用详情响应，为 MCP 工具补充白名单参数与结果投影。
     */
    private RunToolCallDetailResponse projectToolCallDetail(RunEntity run, RunToolCallEntity call) {
        McpToolEntity mcpTool = toolCallProjectionHelper.loadMcpToolMeta(call);
        ApprovalCardProjection card = toolCallProjectionHelper.buildToolCardProjection(run, call, mcpTool);
        List<Map<String, Object>> formattedArgs = ToolModels.toFormattedArgumentMaps(card.formattedArguments());

        Map<String, Object> enrichedOutcome = call.getOutcome();
        if (mcpTool != null && enrichedOutcome != null) {
            enrichedOutcome = toolCallProjectionHelper.projectMcpOutcome(enrichedOutcome, mcpTool);
        }

        return RunToolCallDetailResponse.fromEntityProjected(
                call, card, formattedArgs, enrichedOutcome);
    }
}
