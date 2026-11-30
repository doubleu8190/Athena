package com.athena.run.service;

import com.athena.common.Ids;
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;
import com.athena.llm.model.LlmModels;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.llm.service.ModelProfileService;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.entity.ExecutionMessageEntity;
import com.athena.message.mapper.ExecutionMessageMapper;
import com.athena.message.model.MessageModels;
import com.athena.run.model.RunModels.DecodedCursor;
import com.athena.run.model.RunModels.RunAnswerRequest;
import com.athena.run.model.RunModels.RunEventListResponse;
import com.athena.run.model.RunModels.RunEventResponse;
import com.athena.run.model.RunModels.RunListResponse;
import com.athena.run.model.RunModels.RunPendingToolApprovalResponse;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunModels.RunRetryRequest;
import com.athena.run.model.RunModels.RunSubmitRequest;
import com.athena.run.model.RunModels.RunToolApprovalRequest;
import com.athena.run.model.RunModels.RunToolCallDetailResponse;
import com.athena.run.model.RunModels.RunToolCallListResponse;
import com.athena.run.model.RunModels.RunToolCallSummaryResponse;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.systemprompt.entity.SystemPromptSettingEntity;
import com.athena.systemprompt.mapper.SystemPromptSettingMapper;
import com.athena.tool.service.ToolApprovalFormatter;
import com.athena.tool.model.ToolModels.ApprovalCardProjection;
import com.athena.tool.model.ToolModels.FormattedToolArgument;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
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
import com.athena.run.worker.RunExecutor;

/**
 * Run 生命周期管理、幂等防重放、审批控制与 SSE 流式推流服务。
 */
@Service
public class RunService {

    private static final Logger log = LoggerFactory.getLogger(RunService.class);
    private static final long SSE_HEARTBEAT_INTERVAL_MS = 10_000L;
    private static final long SSE_DB_POLL_INTERVAL_MS = 300L;

    private final SessionMapper sessionMapper;
    private final RunMapper runMapper;
    private final RunRequestMapper runRequestMapper;
    private final RunEventMapper runEventMapper;
    private final RunInputRequestMapper runInputRequestMapper;
    private final RunToolCallMapper runToolCallMapper;
    private final ConversationMessageMapper conversationMessageMapper;
    private final ExecutionMessageMapper executionMessageMapper;
    private final SystemPromptSettingMapper systemPromptSettingMapper;
    private final ModelProfileService modelProfileService;
    private final RunEventPublisher eventPublisher;
    private final RedisConnectionFactory redisConnectionFactory;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final ToolApprovalFormatter toolApprovalFormatter;
    private final McpToolMapper mcpToolMapper;

    @Autowired
    public RunService(
            SessionMapper sessionMapper,
            RunMapper runMapper,
            RunRequestMapper runRequestMapper,
            RunEventMapper runEventMapper,
            RunInputRequestMapper runInputRequestMapper,
            RunToolCallMapper runToolCallMapper,
            ConversationMessageMapper conversationMessageMapper,
            ExecutionMessageMapper executionMessageMapper,
            SystemPromptSettingMapper systemPromptSettingMapper,
            ModelProfileService modelProfileService,
            RunEventPublisher eventPublisher,
            ObjectProvider<RedisConnectionFactory> redisConnectionFactoryProvider,
            ObjectMapper objectMapper,
            ObjectProvider<ToolApprovalFormatter> approvalFormatterProvider,
            ObjectProvider<McpToolMapper> mcpToolMapperProvider) {
        this(
                sessionMapper,
                runMapper,
                runRequestMapper,
                runEventMapper,
                runInputRequestMapper,
                runToolCallMapper,
                conversationMessageMapper,
                executionMessageMapper,
                systemPromptSettingMapper,
                modelProfileService,
                eventPublisher,
                redisConnectionFactoryProvider.getIfAvailable(),
                objectMapper,
                Clock.systemUTC(),
                approvalFormatterProvider.getIfAvailable(ToolApprovalFormatter::new),
                mcpToolMapperProvider.getIfAvailable());
    }

    RunService(
            SessionMapper sessionMapper,
            RunMapper runMapper,
            RunRequestMapper runRequestMapper,
            RunEventMapper runEventMapper,
            RunInputRequestMapper runInputRequestMapper,
            RunToolCallMapper runToolCallMapper,
            ConversationMessageMapper conversationMessageMapper,
            ExecutionMessageMapper executionMessageMapper,
            SystemPromptSettingMapper systemPromptSettingMapper,
            ModelProfileService modelProfileService,
            RunEventPublisher eventPublisher,
            RedisConnectionFactory redisConnectionFactory,
            ObjectMapper objectMapper,
            Clock clock) {
        this(
                sessionMapper,
                runMapper,
                runRequestMapper,
                runEventMapper,
                runInputRequestMapper,
                runToolCallMapper,
                conversationMessageMapper,
                executionMessageMapper,
                systemPromptSettingMapper,
                modelProfileService,
                eventPublisher,
                redisConnectionFactory,
                objectMapper,
                clock,
                new ToolApprovalFormatter(),
                null);
    }

    RunService(
            SessionMapper sessionMapper,
            RunMapper runMapper,
            RunRequestMapper runRequestMapper,
            RunEventMapper runEventMapper,
            RunInputRequestMapper runInputRequestMapper,
            RunToolCallMapper runToolCallMapper,
            ConversationMessageMapper conversationMessageMapper,
            ExecutionMessageMapper executionMessageMapper,
            SystemPromptSettingMapper systemPromptSettingMapper,
            ModelProfileService modelProfileService,
            RunEventPublisher eventPublisher,
            RedisConnectionFactory redisConnectionFactory,
            ObjectMapper objectMapper,
            Clock clock,
            ToolApprovalFormatter toolApprovalFormatter,
            McpToolMapper mcpToolMapper) {
        this.sessionMapper = sessionMapper;
        this.runMapper = runMapper;
        this.runRequestMapper = runRequestMapper;
        this.runEventMapper = runEventMapper;
        this.runInputRequestMapper = runInputRequestMapper;
        this.runToolCallMapper = runToolCallMapper;
        this.conversationMessageMapper = conversationMessageMapper;
        this.executionMessageMapper = executionMessageMapper;
        this.systemPromptSettingMapper = systemPromptSettingMapper;
        this.modelProfileService = modelProfileService;
        this.eventPublisher = eventPublisher;
        this.redisConnectionFactory = redisConnectionFactory;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.toolApprovalFormatter =
                toolApprovalFormatter != null ? toolApprovalFormatter : new ToolApprovalFormatter();
        this.mcpToolMapper = mcpToolMapper;
    }

    /**
     * 提交新 Run：校验幂等键、检测会话活跃 Run 冲突、固化脱敏模型快照并落库消息与入队。
     */
    @Transactional(rollbackFor = Exception.class)
    public RunResponse createRun(
            String sessionId,
            String ownerId,
            String authSessionId,
            RunSubmitRequest req) {
        if (req == null
                || req.requestId() == null
                || req.requestId().isBlank()
                || req.requestId().length() > 128
                || req.text() == null
                || req.text().isBlank()
                || req.text().length() > RunModels.MAX_TEXT_LENGTH) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "run_input_invalid");
        }

        // 锁定会话行，保证幂等检查、活跃 Run 检查与消息序号递增串行化
        SessionEntity session = sessionMapper.selectActiveByIdAndOwnerForUpdate(sessionId, ownerId);
        if (session == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_not_found");
        }

        String fingerprint =
                RunModels.sha256Hex(
                        "submit|"
                                + req.text()
                                + "|"
                                + (req.modelProfileId() != null ? req.modelProfileId() : "")
                                + "|"
                                + (req.inputFileIds() != null ? req.inputFileIds() : List.of()));

        RunRequestEntity existingReq =
                runRequestMapper.selectByScopeKey(ownerId, sessionId, "submit", req.requestId());
        if (existingReq != null) {
            if (!fingerprint.equals(existingReq.getFingerprint())) {
                throw new DomainException(HttpStatus.CONFLICT, "run_request_conflict");
            }
            String existingRunId =
                    existingReq.getResult() != null
                            ? (String) existingReq.getResult().get("run_id")
                            : null;
            if (existingRunId != null) {
                RunEntity existingRun =
                        runMapper.selectByIdSessionOwner(existingRunId, sessionId, ownerId);
                if (existingRun != null) {
                    return toRunResponse(existingRun, true);
                }
            }
        }

        // 同一会话只允许存在一个未结束的主 Run
        if (sessionMapper.countActiveRuns(sessionId) > 0) {
            throw new DomainException(HttpStatus.CONFLICT, "session_has_active_run");
        }

        // 固化脱敏模型快照（绝不含 api_key）
        ModelSnapshot modelSnapshot = modelProfileService.buildModelSnapshot(req.modelProfileId());
        String mainPromptVersionId = resolvePromptVersionId("main");
        String compressionPromptVersionId = resolvePromptVersionId("compression");
        LlmCompressionPolicyVersionEntity compressionPolicy =
                modelProfileService.getCurrentCompressionPolicyEntity();

        Instant now = clock.instant();
        long nextSeq =
                (session.getLastMessageSequence() != null ? session.getLastMessageSequence() : 0L)
                        + 1L;
        session.setLastMessageSequence(nextSeq);
        session.setUpdatedAt(now);
        sessionMapper.updateById(session);

        String runId = Ids.newId("run");
        String triggerMsgId = Ids.newId("msg");
        String execMsgId = Ids.newId("emsg");
        List<Object> userParts = List.of(Map.of("type", "text", "text", req.text()));

        ConversationMessageEntity convMsg = new ConversationMessageEntity();
        convMsg.setId(triggerMsgId);
        convMsg.setSessionId(sessionId);
        convMsg.setRole("user");
        convMsg.setStatus("completed");
        convMsg.setSequence(nextSeq);
        convMsg.setParts(userParts);
        convMsg.setRunId(runId);
        convMsg.setContextTurnId(triggerMsgId);
        convMsg.setCreatedAt(now);
        convMsg.setCompletedAt(now);
        convMsg.setMetadata(Map.of());
        conversationMessageMapper.insert(convMsg);

        ExecutionMessageEntity execMsg = new ExecutionMessageEntity();
        execMsg.setId(execMsgId);
        execMsg.setSessionId(sessionId);
        execMsg.setRunId(runId);
        execMsg.setThreadId(runId);
        execMsg.setSequence(1L);
        execMsg.setRole("user");
        execMsg.setParts(userParts);
        execMsg.setSourceMessageId(triggerMsgId);
        execMsg.setCreatedAt(now);
        execMsg.setMetadata(Map.of());
        executionMessageMapper.insert(execMsg);

        RunEntity run = new RunEntity();
        run.setId(runId);
        run.setSessionId(sessionId);
        run.setOwnerId(ownerId);
        run.setStatus(RunModels.STATUS_QUEUED);
        run.setTriggerMessageId(triggerMsgId);
        run.setContextCutoffSequence(nextSeq);
        run.setModelConfigVersionId(modelSnapshot.id());
        run.setModelSnapshotJson(LlmModels.snapshotToMap(modelSnapshot));
        run.setMainPromptVersionId(mainPromptVersionId);
        run.setCompressionPromptVersionId(compressionPromptVersionId);
        run.setCompressionPolicyVersionId(
                compressionPolicy != null ? compressionPolicy.getId() : null);
        run.setInputFileIds(req.inputFileIds() != null ? req.inputFileIds() : List.of());
        run.setKnowledgeBaseIds(req.knowledgeBaseIds());
        run.setAuthSessionId(authSessionId);
        run.setLlmRequestCount(0L);
        run.setEventSequence(0L);
        run.setExecutionEpoch(0L);
        run.setQueuedAt(now);
        run.setCreatedAt(now);
        run.setUpdatedAt(now);
        run.setUsage(Map.of());
        run.setRootRunId(runId);
        run.setDepth(0);
        runMapper.insert(run);

        RunRequestEntity reqRecord = new RunRequestEntity();
        reqRecord.setId(Ids.newId("rreq"));
        reqRecord.setOwnerId(ownerId);
        reqRecord.setSessionId(sessionId);
        reqRecord.setOperation("submit");
        reqRecord.setRequestId(req.requestId());
        reqRecord.setFingerprint(fingerprint);
        reqRecord.setResult(Map.of("run_id", runId));
        reqRecord.setCreatedAt(now);
        runRequestMapper.insert(reqRecord);

        eventPublisher.publish(
                runId,
                sessionId,
                "run_queued",
                Map.of("run_id", runId, "status", RunModels.STATUS_QUEUED));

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
        if (session == null || !ownerId.equals(session.getOwnerId()) || session.getDeletedTime() != null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_not_found");
        }
        DecodedCursor decoded = RunModels.decodeCursor(cursor);
        List<RunEntity> rows =
                runMapper.listRunsCursor(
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
        String status = run.getStatus();
        if (RunModels.TERMINAL_STATUSES.contains(status)
                || RunModels.STATUS_CANCELLING.equals(status)) {
            return toRunResponse(run, false);
        }

        Instant now = clock.instant();
        if (RunModels.STATUS_RUNNING.equals(status)) {
            run.setStatus(RunModels.STATUS_CANCELLING);
            run.setCancelRequestedAt(now);
            run.setUpdatedAt(now);
            // 仅局部更新状态字段，严禁回写内存旧 event_sequence 覆盖原子递增结果
            runMapper.update(
                    null,
                    new UpdateWrapper<RunEntity>()
                            .eq("id", runId)
                            .eq("session_id", sessionId)
                            .eq("owner_id", ownerId)
                            .set("status", RunModels.STATUS_CANCELLING)
                            .set("cancel_requested_at", now)
                            .set("updated_at", now));
            eventPublisher.publish(
                    runId,
                    sessionId,
                    "run_cancelling",
                    Map.of("run_id", runId, "status", RunModels.STATUS_CANCELLING));
        } else {
            run.setStatus(RunModels.STATUS_CANCELLED);
            run.setCancelRequestedAt(now);
            run.setFinishedAt(now);
            run.setUpdatedAt(now);
            runMapper.update(
                    null,
                    new UpdateWrapper<RunEntity>()
                            .eq("id", runId)
                            .eq("session_id", sessionId)
                            .eq("owner_id", ownerId)
                            .set("status", RunModels.STATUS_CANCELLED)
                            .set("cancel_requested_at", now)
                            .set("finished_at", now)
                            .set("updated_at", now));
            closePendingInputIfExists(runId, now);
            eventPublisher.publish(
                    runId,
                    sessionId,
                    "run_cancelled",
                    Map.of("run_id", runId, "status", RunModels.STATUS_CANCELLED));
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
        RunRequestEntity existingReq =
                runRequestMapper.selectByScopeKey(ownerId, sessionId, "retry", req.requestId());
        if (existingReq != null) {
            if (!fingerprint.equals(existingReq.getFingerprint())) {
                throw new DomainException(HttpStatus.CONFLICT, "run_request_conflict");
            }
            String existingRunId =
                    existingReq.getResult() != null
                            ? (String) existingReq.getResult().get("run_id")
                            : null;
            if (existingRunId != null) {
                RunEntity existingRun =
                        runMapper.selectByIdSessionOwner(existingRunId, sessionId, ownerId);
                if (existingRun != null) {
                    return toRunResponse(existingRun, true);
                }
            }
        }

        RunEntity source = runMapper.selectByIdSessionOwnerForUpdate(runId, sessionId, ownerId);
        if (source == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "run_not_found");
        }
        RunEntity latest = runMapper.selectLatestMainRun(sessionId, ownerId);
        if (latest == null || !runId.equals(latest.getId())) {
            throw new DomainException(HttpStatus.CONFLICT, "run_not_latest");
        }
        if (!RunModels.STATUS_FAILED.equals(source.getStatus())) {
            throw new DomainException(HttpStatus.CONFLICT, "run_not_failed");
        }
        if (sessionMapper.countActiveRuns(sessionId) > 0) {
            throw new DomainException(HttpStatus.CONFLICT, "session_has_active_run");
        }
        if (!confirmUnknown && runToolCallMapper.countUnknownCalls(runId) > 0) {
            throw new DomainException(HttpStatus.CONFLICT, "tool_retry_confirmation_required");
        }

        ModelSnapshot modelSnapshot =
                modelProfileService.buildModelSnapshot(source.getModelConfigVersionId());
        Instant now = clock.instant();
        String newRunId = Ids.newId("run");

        RunEntity newRun = new RunEntity();
        newRun.setId(newRunId);
        newRun.setSessionId(sessionId);
        newRun.setOwnerId(ownerId);
        newRun.setStatus(RunModels.STATUS_QUEUED);
        newRun.setTriggerMessageId(source.getTriggerMessageId());
        newRun.setContextCutoffSequence(source.getContextCutoffSequence());
        newRun.setRetryOfRunId(source.getId());
        newRun.setModelConfigVersionId(modelSnapshot.id());
        newRun.setModelSnapshotJson(LlmModels.snapshotToMap(modelSnapshot));
        newRun.setMainPromptVersionId(source.getMainPromptVersionId());
        newRun.setCompressionPromptVersionId(source.getCompressionPromptVersionId());
        newRun.setCompressionPolicyVersionId(source.getCompressionPolicyVersionId());
        newRun.setSkillSnapshot(source.getSkillSnapshot());
        newRun.setInputFileIds(
                source.getInputFileIds() != null ? source.getInputFileIds() : List.of());
        newRun.setKnowledgeBaseIds(source.getKnowledgeBaseIds());
        newRun.setAuthSessionId(authSessionId);
        newRun.setLlmRequestCount(0L);
        newRun.setEventSequence(0L);
        newRun.setExecutionEpoch(0L);
        newRun.setQueuedAt(now);
        newRun.setCreatedAt(now);
        newRun.setUpdatedAt(now);
        newRun.setUsage(Map.of());
        newRun.setRootRunId(newRunId);
        newRun.setDepth(0);
        runMapper.insert(newRun);

        RunRequestEntity reqRecord = new RunRequestEntity();
        reqRecord.setId(Ids.newId("rreq"));
        reqRecord.setOwnerId(ownerId);
        reqRecord.setSessionId(sessionId);
        reqRecord.setOperation("retry");
        reqRecord.setRequestId(req.requestId());
        reqRecord.setFingerprint(fingerprint);
        reqRecord.setResult(Map.of("run_id", newRunId));
        reqRecord.setCreatedAt(now);
        runRequestMapper.insert(reqRecord);

        eventPublisher.publish(
                newRunId,
                sessionId,
                "run_queued",
                Map.of("run_id", newRunId, "status", RunModels.STATUS_QUEUED));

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

        String fingerprint =
                RunModels.sha256Hex("answer|" + runId + "|" + inputRequestId + "|" + req.text());
        RunRequestEntity existingReq =
                runRequestMapper.selectByScopeKey(ownerId, sessionId, "answer", req.requestId());
        if (existingReq != null) {
            if (!fingerprint.equals(existingReq.getFingerprint())) {
                throw new DomainException(HttpStatus.CONFLICT, "run_request_conflict");
            }
            RunEntity existingRun = runMapper.selectByIdSessionOwner(runId, sessionId, ownerId);
            if (existingRun != null) {
                return toRunResponse(existingRun, true);
            }
        }

        RunEntity run = runMapper.selectByIdSessionOwnerForUpdate(runId, sessionId, ownerId);
        if (run == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "run_not_found");
        }
        if (!RunModels.STATUS_WAITING_FOR_INPUT.equals(run.getStatus())) {
            throw new DomainException(HttpStatus.CONFLICT, "run_not_waiting_for_input");
        }

        RunInputRequestEntity inputReq =
                runInputRequestMapper.selectByIdAndRunForUpdate(inputRequestId, runId, sessionId);
        if (inputReq == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "input_request_not_found");
        }
        if (!"pending".equals(inputReq.getStatus())) {
            throw new DomainException(HttpStatus.CONFLICT, "input_request_not_pending");
        }

        Instant now = clock.instant();
        long nextSeq =
                (session.getLastMessageSequence() != null ? session.getLastMessageSequence() : 0L)
                        + 1L;
        session.setLastMessageSequence(nextSeq);
        session.setUpdatedAt(now);
        sessionMapper.updateById(session);

        String answerMsgId = Ids.newId("msg");
        List<Object> parts = List.of(Map.of("type", "text", "text", req.text()));
        ConversationMessageEntity answerMsg = new ConversationMessageEntity();
        answerMsg.setId(answerMsgId);
        answerMsg.setSessionId(sessionId);
        answerMsg.setRole("user");
        answerMsg.setStatus("completed");
        answerMsg.setSequence(nextSeq);
        answerMsg.setParts(parts);
        answerMsg.setReplyToMessageId(inputReq.getQuestionMessageId());
        answerMsg.setRunId(runId);
        answerMsg.setContextTurnId(run.getTriggerMessageId());
        answerMsg.setCreatedAt(now);
        answerMsg.setCompletedAt(now);
        answerMsg.setMetadata(Map.of());
        conversationMessageMapper.insert(answerMsg);

        inputReq.setStatus("answered");
        inputReq.setAnswerMessageId(answerMsgId);
        inputReq.setAnsweredAt(now);
        runInputRequestMapper.updateById(inputReq);

        // 仅局部更新入队与上下文截断字段，避免全字段 updateById 覆盖 event_sequence
        runMapper.update(
                null,
                new UpdateWrapper<RunEntity>()
                        .eq("id", runId)
                        .eq("session_id", sessionId)
                        .eq("owner_id", ownerId)
                        .set("status", RunModels.STATUS_QUEUED)
                        .set("context_cutoff_sequence", nextSeq)
                        .set("queued_at", now)
                        .set("updated_at", now));

        RunRequestEntity reqRecord = new RunRequestEntity();
        reqRecord.setId(Ids.newId("rreq"));
        reqRecord.setOwnerId(ownerId);
        reqRecord.setSessionId(sessionId);
        reqRecord.setOperation("answer");
        reqRecord.setRequestId(req.requestId());
        reqRecord.setFingerprint(fingerprint);
        reqRecord.setResult(Map.of("run_id", runId));
        reqRecord.setCreatedAt(now);
        runRequestMapper.insert(reqRecord);

        eventPublisher.publish(
                runId,
                sessionId,
                "input_request_answered",
                Map.of("input_request_id", inputRequestId, "answer_message_id", answerMsgId));
        eventPublisher.publish(
                runId,
                sessionId,
                "run_queued",
                Map.of("run_id", runId, "status", RunModels.STATUS_QUEUED));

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
        List<RunEventEntity> rows =
                runEventMapper.listAfterSequence(runId, sessionId, afterSequence, limit + 1);
        boolean hasMore = rows.size() > limit;
        List<RunEventEntity> page = hasMore ? rows.subList(0, limit) : rows;
        Long nextAfter =
                hasMore && !page.isEmpty() ? page.get(page.size() - 1).getSequence() : null;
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
        List<RunToolCallEntity> rows =
                runToolCallMapper.listAfterOrdinal(runId, sessionId, afterOrdinal, limit + 1);
        boolean hasMore = rows.size() > limit;
        List<RunToolCallEntity> page = hasMore ? rows.subList(0, limit) : rows;
        Long nextAfter =
                hasMore && !page.isEmpty() ? page.getLast().getOrdinal() : null;
        List<RunToolCallSummaryResponse> items =
                page.stream().map(RunToolCallSummaryResponse::fromEntity).toList();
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
        return projectToolCallDetail(call);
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
                || (!"approve".equals(req.decision()) && !"reject".equals(req.decision()))) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "run_approval_invalid");
        }

        String fingerprint =
                RunModels.sha256Hex("approval|" + runId + "|" + callId + "|" + req.decision());
        RunRequestEntity existingReq =
                runRequestMapper.selectByScopeKey(
                        ownerId, sessionId, "decide_tool_approval", req.requestId());
        if (existingReq != null) {
            if (!fingerprint.equals(existingReq.getFingerprint())) {
                throw new DomainException(HttpStatus.CONFLICT, "run_request_conflict");
            }
            RunEntity existingRun = runMapper.selectByIdSessionOwner(runId, sessionId, ownerId);
            if (existingRun != null) {
                return toRunResponse(existingRun, true);
            }
        }

        RunEntity run = runMapper.selectByIdSessionOwnerForUpdate(runId, sessionId, ownerId);
        if (run == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "run_not_found");
        }
        if (!RunModels.STATUS_WAITING_FOR_APPROVAL.equals(run.getStatus())) {
            throw new DomainException(HttpStatus.CONFLICT, "run_not_waiting_for_approval");
        }

        RunToolCallEntity call =
                runToolCallMapper.selectByRunAndCallIdForUpdate(runId, sessionId, callId);
        if (call == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "tool_call_not_found");
        }
        if (!"pending_approval".equals(call.getStatus())) {
            throw new DomainException(HttpStatus.CONFLICT, "tool_call_not_pending_approval");
        }

        Instant now = clock.instant();
        boolean approved = "approve".equals(req.decision());
        call.setApprovalDecision(req.decision());
        call.setApprovalDecidedAt(now);
        call.setStatus(approved ? "approved" : "cancelled");
        if (!approved) {
            call.setFinishedAt(now);
            call.setSafeErrorCode("tool_approval_rejected");
            call.setOutcome(
                    Map.of("status", "rejected", "summary", "Rejected by user", "truncated", false));
        }
        runToolCallMapper.updateById(call);

        RunRequestEntity reqRecord = new RunRequestEntity();
        reqRecord.setId(Ids.newId("rreq"));
        reqRecord.setOwnerId(ownerId);
        reqRecord.setSessionId(sessionId);
        reqRecord.setOperation("decide_tool_approval");
        reqRecord.setRequestId(req.requestId());
        reqRecord.setFingerprint(fingerprint);
        reqRecord.setResult(Map.of("run_id", runId, "call_id", callId));
        reqRecord.setCreatedAt(now);
        runRequestMapper.insert(reqRecord);

        eventPublisher.publish(
                runId,
                sessionId,
                "tool_approval_decided",
                Map.of("call_id", callId, "decision", req.decision()));

        List<RunToolCallEntity> remaining = runToolCallMapper.selectPendingApprovals(runId);
        if (remaining.isEmpty()) {
            run.setStatus(RunModels.STATUS_QUEUED);
            run.setQueuedAt(now);
            run.setUpdatedAt(now);
            // 仅局部更新状态与入队时间，严禁在 eventPublisher.publish 之后调用 updateById(run) 回退 event_sequence
            runMapper.update(
                    null,
                    new UpdateWrapper<RunEntity>()
                            .eq("id", runId)
                            .eq("session_id", sessionId)
                            .eq("owner_id", ownerId)
                            .set("status", RunModels.STATUS_QUEUED)
                            .set("queued_at", now)
                            .set("updated_at", now));
            eventPublisher.publish(
                    runId,
                    sessionId,
                    "run_queued",
                    Map.of("run_id", runId, "status", RunModels.STATUS_QUEUED));
        }

        return toRunResponse(runMapper.selectByIdSessionOwner(runId, sessionId, ownerId), false);
    }

    /**
     * SSE 流式订阅 Run 事件：先从 afterSeq 补放历史 run_events，再通过 Redis Pub/Sub（无 Redis 时轮询 DB）推流。
     */
    public SseEmitter streamRun(String sessionId, String ownerId, String runId, long afterSeq) {
        RunEntity run = runMapper.selectByIdSessionOwner(runId, sessionId, ownerId);
        if (run == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "run_not_found");
        }

        SseEmitter emitter = new SseEmitter(0L);
        AtomicBoolean closed = new AtomicBoolean(false);
        emitter.onCompletion(() -> closed.set(true));
        emitter.onTimeout(
                () -> {
                    closed.set(true);
                    emitter.complete();
                });
        emitter.onError(ex -> closed.set(true));

        Thread.ofVirtual()
                .name("athena-sse-", 0)
                .start(
                        () ->
                                pumpSseEvents(
                                        emitter, closed, sessionId, ownerId, runId, afterSeq));
        return emitter;
    }

    private static final Set<String> TERMINAL_OR_WAITING_STATUSES = Set.of(
            RunModels.STATUS_COMPLETED,
            RunModels.STATUS_FAILED,
            RunModels.STATUS_CANCELLED,
            RunModels.STATUS_WAITING_FOR_INPUT,
            RunModels.STATUS_WAITING_FOR_APPROVAL);

    private void pumpSseEvents(
            SseEmitter emitter,
            AtomicBoolean closed,
            String sessionId,
            String ownerId,
            String runId,
            long initialAfterSeq) {
        long cursor = Math.max(0L, initialAfterSeq);
        AtomicLong streamSequence = new AtomicLong(0L);
        RedisMessageListenerContainer container = null;
        BlockingQueue<String> pubsubQueue = new LinkedBlockingQueue<>();

        try {
            // 1. 先订阅 Redis Pub/Sub（若可用），再读取权威快照，防止订阅窗口期漏掉增量事件
            if (redisConnectionFactory != null) {
                try {
                    container = new RedisMessageListenerContainer();
                    container.setConnectionFactory(redisConnectionFactory);
                    container.afterPropertiesSet();
                    MessageListener listener =
                            (msg, pattern) ->
                                    pubsubQueue.offer(
                                            new String(
                                                    msg.getBody(),
                                                    java.nio.charset.StandardCharsets.UTF_8));
                    container.addMessageListener(
                            listener, new ChannelTopic(RunEventPublisher.channelForRun(runId)));
                    container.start();
                } catch (Exception e) {
                    log.warn("sse_redis_subscribe_failed run_id={} fallback_to_db_poll", runId);
                    stopContainerQuietly(container);
                    container = null;
                }
            }

            // 2. 首帧必须下发权威 snapshot（前端凭此初始化或直接优雅收敛终态/等待态）
            RunEntity latest = runMapper.selectByIdSessionOwner(runId, sessionId, ownerId);
            if (latest == null) {
                sendSseFrame(
                        emitter,
                        "stream_interrupted",
                        runId,
                        0L,
                        streamSequence.getAndIncrement(),
                        Map.of("reason", "stream_gap"),
                        null);
                emitter.complete();
                return;
            }
            long executionEpoch = executionEpochOf(latest);
            String lastStatus = latest.getStatus();
            sendSseFrame(
                    emitter,
                    "snapshot",
                    runId,
                    executionEpoch,
                    streamSequence.getAndIncrement(),
                    buildSnapshotPayload(latest, sessionId),
                    null);
            long snapshotEventSeq =
                    latest.getEventSequence() != null ? latest.getEventSequence() : 0L;
            if (snapshotEventSeq > cursor) {
                cursor = snapshotEventSeq;
            }

            // 若建连时已处于终态或人工等待态，首帧 snapshot 已完成状态同步，直接优雅关闭
            if (TERMINAL_OR_WAITING_STATUSES.contains(lastStatus)) {
                emitter.complete();
                return;
            }

            // 3. 实时推送 text_delta / run_event / heartbeat，并在状态变更或进入终态/等待态时下发权威 snapshot
            long lastHeartbeatAt = System.currentTimeMillis();
            while (!closed.get()) {
                if (container != null) {
                    String rawMsg =
                            pubsubQueue.poll(SSE_DB_POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
                    if (rawMsg != null) {
                        cursor =
                                handlePubSubMessage(
                                        emitter,
                                        rawMsg,
                                        runId,
                                        executionEpoch,
                                        streamSequence,
                                        cursor);
                        while ((rawMsg = pubsubQueue.poll()) != null) {
                            cursor =
                                    handlePubSubMessage(
                                            emitter,
                                            rawMsg,
                                            runId,
                                            executionEpoch,
                                            streamSequence,
                                            cursor);
                        }
                    }
                } else {
                    Thread.sleep(SSE_DB_POLL_INTERVAL_MS);
                    cursor =
                            replayPersistedEvents(
                                    emitter,
                                    sessionId,
                                    runId,
                                    executionEpoch,
                                    streamSequence,
                                    cursor);
                }

                long nowMs = System.currentTimeMillis();
                if (nowMs - lastHeartbeatAt >= SSE_HEARTBEAT_INTERVAL_MS) {
                    sendSseFrame(
                            emitter,
                            "heartbeat",
                            runId,
                            executionEpoch,
                            streamSequence.getAndIncrement(),
                            Map.of("at", clock.instant().toString()),
                            null);
                    lastHeartbeatAt = nowMs;
                }

                latest = runMapper.selectByIdSessionOwner(runId, sessionId, ownerId);
                if (latest == null) {
                    sendSseFrame(
                            emitter,
                            "stream_interrupted",
                            runId,
                            executionEpoch,
                            streamSequence.getAndIncrement(),
                            Map.of("reason", "stream_gap"),
                            null);
                    emitter.complete();
                    return;
                }
                executionEpoch = executionEpochOf(latest);
                String currentStatus = latest.getStatus();
                if (TERMINAL_OR_WAITING_STATUSES.contains(currentStatus)) {
                    // 终态/等待态退出前先补放未发出的持久事件，再发送终态权威 snapshot，最后优雅关闭
                    cursor =
                            replayPersistedEvents(
                                    emitter,
                                    sessionId,
                                    runId,
                                    executionEpoch,
                                    streamSequence,
                                    cursor);
                    sendSseFrame(
                            emitter,
                            "snapshot",
                            runId,
                            executionEpoch,
                            streamSequence.getAndIncrement(),
                            buildSnapshotPayload(latest, sessionId),
                            null);
                    emitter.complete();
                    return;
                }
                if (!currentStatus.equals(lastStatus)) {
                    lastStatus = currentStatus;
                    sendSseFrame(
                            emitter,
                            "snapshot",
                            runId,
                            executionEpoch,
                            streamSequence.getAndIncrement(),
                            buildSnapshotPayload(latest, sessionId),
                            null);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            emitter.complete();
        } catch (IOException e) {
            // 客户端断开连接
            closed.set(true);
            emitter.complete();
        } catch (Exception e) {
            log.debug("sse_stream_ended run_id={} err={}", runId, e.getMessage());
            emitter.completeWithError(e);
        } finally {
            stopContainerQuietly(container);
        }
    }

    private long replayPersistedEvents(
            SseEmitter emitter,
            String sessionId,
            String runId,
            long executionEpoch,
            AtomicLong streamSequence,
            long cursor)
            throws IOException {
        long current = cursor;
        while (true) {
            List<RunEventEntity> events =
                    runEventMapper.listAfterSequence(runId, sessionId, current, 100);
            if (events.isEmpty()) {
                break;
            }
            for (RunEventEntity ev : events) {
                RunEventResponse eventDto = RunEventResponse.fromEntity(ev);
                sendSseFrame(
                        emitter,
                        "run_event",
                        runId,
                        executionEpoch,
                        streamSequence.getAndIncrement(),
                        Map.of("event", eventDto),
                        String.valueOf(ev.getSequence()));
                current = ev.getSequence();
            }
            if (events.size() < 100) {
                break;
            }
        }
        return current;
    }

    private long handlePubSubMessage(
            SseEmitter emitter,
            String rawJson,
            String runId,
            long executionEpoch,
            AtomicLong streamSequence,
            long cursor)
            throws IOException {
        Map<?, ?> envelope = objectMapper.readValue(rawJson, Map.class);
        boolean ephemeral = Boolean.TRUE.equals(envelope.get("ephemeral"));
        String type = String.valueOf(envelope.get("type"));
        if (ephemeral) {
            if ("text_delta".equals(type) && envelope.get("payload") instanceof Map<?, ?> p) {
                Object rawText = p.get("text") != null ? p.get("text") : p.get("delta");
                if (rawText instanceof String text && !text.isEmpty()) {
                    sendSseFrame(
                            emitter,
                            "text_delta",
                            runId,
                            executionEpoch,
                            streamSequence.getAndIncrement(),
                            Map.of("text", text),
                            null);
                }
            }
            return cursor;
        }
        long seq =
                envelope.get("sequence") instanceof Number n ? n.longValue() : cursor;
        if (seq <= cursor) {
            return cursor;
        }
        Map<String, Object> eventMap = new LinkedHashMap<>();
        eventMap.put("id", envelope.get("id"));
        eventMap.put("run_id", envelope.get("run_id"));
        eventMap.put("sequence", seq);
        eventMap.put("type", type);
        eventMap.put("payload", envelope.get("payload") != null ? envelope.get("payload") : Map.of());
        eventMap.put("created_at", envelope.get("created_at"));
        sendSseFrame(
                emitter,
                "run_event",
                runId,
                executionEpoch,
                streamSequence.getAndIncrement(),
                Map.of("event", eventMap),
                String.valueOf(seq));
        return seq;
    }

    private void sendSseFrame(
            SseEmitter emitter,
            String eventName,
            String runId,
            long executionEpoch,
            long streamSeq,
            Object payload,
            String eventId)
            throws IOException {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("run_id", runId);
        frame.put("execution_epoch", executionEpoch);
        frame.put("stream_sequence", streamSeq);
        frame.put("payload", payload != null ? payload : Map.of());
        String json = objectMapper.writeValueAsString(frame);
        SseEmitter.SseEventBuilder builder = SseEmitter.event().name(eventName).data(json);
        if (eventId != null) {
            builder.id(eventId);
        }
        emitter.send(builder);
    }

    private Map<String, Object> buildSnapshotPayload(RunEntity run, String sessionId) {
        List<ConversationMessageEntity> descMessages =
                conversationMessageMapper.listMainRunMessages(sessionId, null, 200);
        List<ConversationMessageEntity> ascMessages = new ArrayList<>(descMessages);
        Collections.reverse(ascMessages);

        List<Map<String, Object>> messageDtos = new ArrayList<>(ascMessages.size());
        String assistantMessageId = null;
        for (ConversationMessageEntity msg : ascMessages) {
            List<Map<String, Object>> projectedParts = MessageModels.projectParts(msg.getParts());
            StringBuilder textBuilder = new StringBuilder();
            for (Map<String, Object> part : projectedParts) {
                if ("text".equals(part.get("type")) && part.get("text") instanceof String t) {
                    textBuilder.append(t);
                }
            }
            Map<String, Object> dto = new LinkedHashMap<>();
            dto.put("id", msg.getId());
            dto.put("session_id", msg.getSessionId());
            dto.put("role", msg.getRole());
            dto.put("status", msg.getStatus());
            dto.put("sequence", msg.getSequence() != null ? msg.getSequence() : 0L);
            dto.put("text", textBuilder.toString());
            dto.put("parts", projectedParts);
            dto.put("reply_to_message_id", msg.getReplyToMessageId());
            dto.put("run_id", msg.getRunId());
            dto.put("created_at", msg.getCreatedAt() != null ? msg.getCreatedAt().toString() : null);
            dto.put(
                    "completed_at",
                    msg.getCompletedAt() != null ? msg.getCompletedAt().toString() : null);
            messageDtos.add(dto);

            if ("assistant".equals(msg.getRole()) && run.getId().equals(msg.getRunId())) {
                assistantMessageId = msg.getId();
            }
        }

        List<RunEventEntity> rawEvents =
                runEventMapper.listAfterSequence(run.getId(), sessionId, 0L, 500);
        List<RunEventResponse> eventDtos =
                rawEvents.stream().map(RunEventResponse::fromEntity).toList();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", run.getStatus());
        payload.put("event_sequence", run.getEventSequence() != null ? run.getEventSequence() : 0L);
        payload.put("report_message_id", null);
        payload.put("assistant_message_id", assistantMessageId);
        payload.put("messages", messageDtos);
        payload.put("events", eventDtos);
        payload.put("messages_complete", true);
        payload.put("events_complete", true);
        payload.put("subagent_tasks", List.of());
        payload.put("pending_subagent_inputs", List.of());
        payload.put("pending_subagent_approvals", List.of());
        return payload;
    }

    private static long executionEpochOf(RunEntity run) {
        return run.getExecutionEpoch() != null ? run.getExecutionEpoch() : 0L;
    }

    private static void stopContainerQuietly(RedisMessageListenerContainer container) {
        if (container != null) {
            try {
                container.stop();
                container.destroy();
            } catch (Exception ignored) {
                // 忽略关闭异常
            }
        }
    }

    private void closePendingInputIfExists(String runId, Instant now) {
        RunInputRequestEntity pending = runInputRequestMapper.selectPendingByRunId(runId);
        if (pending != null) {
            pending.setStatus("closed");
            pending.setClosedAt(now);
            runInputRequestMapper.updateById(pending);
        }
    }

    private String resolvePromptVersionId(String kind) {
        SystemPromptSettingEntity setting = systemPromptSettingMapper.selectById(kind);
        if (setting == null || setting.getCurrentVersionId() == null) {
            throw new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "system_prompt_unavailable");
        }
        return setting.getCurrentVersionId();
    }

    private RunResponse toRunResponse(RunEntity run, boolean replayed) {
        RunInputRequestEntity pendingInput = runInputRequestMapper.selectPendingByRunId(run.getId());
        List<RunToolCallEntity> pendingApprovals =
                RunModels.STATUS_WAITING_FOR_APPROVAL.equals(run.getStatus())
                        ? runToolCallMapper.selectPendingApprovals(run.getId())
                        : List.of();
        List<RunPendingToolApprovalResponse> projected =
                pendingApprovals.stream().map(this::projectPendingApproval).toList();
        return RunResponse.fromEntityProjected(run, pendingInput, projected, replayed);
    }

    /**
     * 通过 ToolApprovalFormatter 为待审批工具调用投影中文展示名称、摘要与可读参数。
     */
    private RunPendingToolApprovalResponse projectPendingApproval(RunToolCallEntity call) {
        ApprovalCardProjection card = buildToolCardProjection(call, loadMcpToolMeta(call));
        return RunPendingToolApprovalResponse.fromEntity(call, card);
    }

    /**
     * 构建单条工具调用详情响应，为 MCP 工具补充白名单参数与结果投影。
     */
    private RunToolCallDetailResponse projectToolCallDetail(RunToolCallEntity call) {
        McpToolEntity mcpTool = loadMcpToolMeta(call);
        ApprovalCardProjection card = buildToolCardProjection(call, mcpTool);
        RunToolCallDetailResponse base = RunToolCallDetailResponse.fromEntity(call);

        List<Map<String, Object>> formattedArgs =
                card.formattedArguments().stream()
                        .map(
                                item -> {
                                    Map<String, Object> m = new LinkedHashMap<>();
                                    m.put("key", item.key());
                                    m.put("label", item.label());
                                    m.put("value", item.value());
                                    return m;
                                })
                        .toList();

        Map<String, Object> enrichedOutcome = base.outcome();
        if (mcpTool != null && base.outcome() != null) {
            List<FormattedToolArgument> resultItems =
                    toolApprovalFormatter.projectWhitelistedResults(
                            base.outcome(), toStringMap(mcpTool.getResultLabelsJson()));
            List<Map<String, Object>> formattedResults =
                    resultItems.stream()
                            .map(
                                    item -> {
                                        Map<String, Object> m = new LinkedHashMap<>();
                                        m.put("key", item.key());
                                        m.put("label", item.label());
                                        m.put("value", item.value());
                                        return m;
                                    })
                            .toList();
            Map<String, Object> copy = new LinkedHashMap<>(base.outcome());
            copy.put("formatted_results", formattedResults);
            enrichedOutcome = copy;
        }

        String displayName =
                card.displayName() != null ? card.displayName() : base.displayName();
        return new RunToolCallDetailResponse(
                base.id(),
                base.toolCallId(),
                base.ordinal(),
                base.toolId(),
                base.toolKind(),
                base.modelName(),
                displayName,
                base.status(),
                base.startedAt(),
                base.finishedAt(),
                base.durationMs(),
                base.safeErrorCode(),
                base.truncated(),
                card.approvalSummary(),
                formattedArgs,
                card.hiddenArgumentCount(),
                enrichedOutcome,
                base.artifacts(),
                base.safeSkillProjection());
    }

    private McpToolEntity loadMcpToolMeta(RunToolCallEntity call) {
        if ("mcp".equalsIgnoreCase(call.getToolKind())
                && mcpToolMapper != null
                && call.getToolId() != null) {
            return mcpToolMapper.selectById(call.getToolId());
        }
        return null;
    }

    private ApprovalCardProjection buildToolCardProjection(
            RunToolCallEntity call, McpToolEntity mcpTool) {
        Map<String, Object> arguments = extractCallArguments(call);
        String metaDisplayName = mcpTool != null ? mcpTool.getDisplayName() : null;
        String summaryTemplate = mcpTool != null ? mcpTool.getApprovalSummaryTemplate() : null;
        Map<String, String> parameterLabels =
                mcpTool != null ? toStringMap(mcpTool.getParameterLabelsJson()) : Map.of();
        return toolApprovalFormatter.formatApprovalCard(
                call.getToolId(),
                call.getToolKind(),
                call.getModelName(),
                metaDisplayName,
                summaryTemplate,
                parameterLabels,
                arguments);
    }

    private Map<String, Object> extractCallArguments(RunToolCallEntity call) {
        if (call.getCallMessageId() == null || call.getToolCallId() == null) {
            return Map.of();
        }
        ExecutionMessageEntity msg = executionMessageMapper.selectById(call.getCallMessageId());
        if (msg == null || msg.getParts() == null) {
            return Map.of();
        }
        for (Object rawPart : msg.getParts()) {
            if (!(rawPart instanceof Map<?, ?> part)) {
                continue;
            }
            Object type = part.get("type");
            // 兼容 RunExecutor 持久化的 {"type":"tool_calls","tool_calls":[...]} 批量结构
            if ("tool_calls".equals(type) && part.get("tool_calls") instanceof List<?> toolCalls) {
                for (Object item : toolCalls) {
                    if (!(item instanceof Map<?, ?> tcMap)) {
                        continue;
                    }
                    if (!call.getToolCallId().equals(tcMap.get("id"))) {
                        continue;
                    }
                    Object rawArgs =
                            tcMap.get("function") instanceof Map<?, ?> fn
                                    ? fn.get("arguments")
                                    : tcMap.get("arguments");
                    return parseArgumentsValue(rawArgs);
                }
            }
        }
        return Map.of();
    }

    private Map<String, Object> parseArgumentsValue(Object rawArgs) {
        if (rawArgs instanceof String json && !json.isBlank()) {
            try {
                Map<String, Object> parsed =
                        objectMapper.readValue(json, new TypeReference<>() {});
                return parsed != null ? parsed : Map.of();
            } catch (Exception ignored) {
                return Map.of();
            }
        }
        if (rawArgs instanceof Map<?, ?> rawMap) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : rawMap.entrySet()) {
                if (e.getKey() instanceof String k) {
                    copy.put(k, e.getValue());
                }
            }
            return copy;
        }
        return Map.of();
    }

    private static Map<String, String> toStringMap(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : raw.entrySet()) {
            if (entry.getValue() instanceof String s) {
                result.put(entry.getKey(), s);
            }
        }
        return result;
    }
}
