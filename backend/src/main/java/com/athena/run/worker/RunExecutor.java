package com.athena.run.worker;

import com.athena.common.Ids;
import com.athena.config.AthenaProperties;
import com.athena.config.JacksonConfig;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.service.ModelProfileService;
import com.athena.llm.client.OpenAiStreamingClient;
import com.athena.llm.client.OpenAiStreamingClient.ChatCompletionRequest;
import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.llm.client.OpenAiStreamingClient.LlmClientException;
import com.athena.llm.client.OpenAiStreamingClient.MergedToolCall;
import com.athena.llm.client.OpenAiStreamingClient.StreamListener;
import com.athena.llm.client.OpenAiStreamingClient.StreamResult;
import com.athena.llm.client.OpenAiStreamingClient.UsageInfo;
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.model.MessageModels;
import com.athena.message.model.MessagePart;
import com.athena.message.model.MessagePart.OpenAiToolCall;
import com.athena.message.service.ExecutionMessageWriter;
import com.athena.run.worker.RunExecutionOptions.ToolOptions;
import com.athena.run.worker.ToolExecutionBridge.ToolCallInspection;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionContext;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionResult;
import com.athena.run.worker.ToolExecutionBridge.ToolInterceptor;
import com.athena.tool.runtime.ToolRetryPolicy;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels;
import com.athena.run.model.RunSnapshotModels.RunUsage;
import com.athena.run.service.AutoTitleService;
import com.athena.run.service.RunEventPublisher;
import com.athena.run.service.RunMidCompactionCheckpointStore;
import com.athena.run.service.RunReasoningService;
import com.athena.run.worker.RunContextAssembler.CompressionEventListener;
import com.athena.run.worker.SubagentRunCoordinator.DispatchOutcome;
import com.athena.run.worker.SubagentRunCoordinator.DispatchStatus;
import com.athena.run.worker.SubagentRunCoordinator.PendingSubagentDispatch;
import com.athena.run.worker.SubagentRunCoordinator.PreparedSubagentDispatch;
import com.athena.run.worker.SubagentRunCoordinator.RejectedDispatchMessage;
import com.athena.subagent.model.SubagentModels;
import com.athena.web.DomainException;

/**
 * Run 单次异步执行引擎：组装系统提示词、上下文预算检查与压缩、OpenAI 流式推流、工具桥接及结果落库。
 */
@Component
public class RunExecutor {

    private static final Logger log = LoggerFactory.getLogger(RunExecutor.class);
    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE_REF = new TypeReference<>() {
    };

    private final RunMapper runMapper;
    private final RunToolCallMapper runToolCallMapper;
    private final SessionMapper sessionMapper;
    private final ConversationMessageMapper conversationMessageMapper;
    private final ExecutionMessageWriter executionMessageWriter;
    private final ModelProfileService modelProfileService;
    private final OpenAiStreamingClient llmClient;
    private final ToolExecutionBridge toolBridge;
    private final RunEventPublisher eventPublisher;
    private final AutoTitleService autoTitleService;
    private final Clock clock;
    private final Duration cancelPollInterval;
    private final SubagentRunCoordinator subagentRunCoordinator;
    private final RunContextAssembler contextAssembler;
    private final RunReasoningService reasoningService;
    private final ToolRetryPolicy toolRetryPolicy;
    private final int toolConcurrency;

    @Autowired
    public RunExecutor(
            RunMapper runMapper,
            RunToolCallMapper runToolCallMapper,
            SessionMapper sessionMapper,
            ConversationMessageMapper conversationMessageMapper,
            ExecutionMessageWriter executionMessageWriter,
            ModelProfileService modelProfileService,
            OpenAiStreamingClient llmClient,
            ToolExecutionBridge toolBridge,
            RunEventPublisher eventPublisher,
            AutoTitleService autoTitleService,
            Clock clock,
            AthenaProperties properties,
            SubagentRunCoordinator subagentRunCoordinator,
            RunContextAssembler contextAssembler,
            RunReasoningService reasoningService) {
        this.runMapper = runMapper;
        this.runToolCallMapper = runToolCallMapper;
        this.sessionMapper = sessionMapper;
        this.conversationMessageMapper = conversationMessageMapper;
        this.executionMessageWriter = executionMessageWriter;
        this.modelProfileService = modelProfileService;
        this.llmClient = llmClient;
        this.toolBridge = toolBridge;
        this.eventPublisher = eventPublisher;
        this.autoTitleService = autoTitleService;
        this.clock = clock;
        this.cancelPollInterval = resolveCancelPollInterval(properties);
        this.subagentRunCoordinator = subagentRunCoordinator;
        this.contextAssembler = contextAssembler;
        this.reasoningService = reasoningService;
        this.toolRetryPolicy = ToolRetryPolicy.from(properties);
        this.toolConcurrency = resolveToolConcurrency(properties);
    }

    private static int resolveToolConcurrency(AthenaProperties properties) {
        if (properties == null
                || properties.getWorkers() == null
                || properties.getWorkers().getRun() == null) {
            return 4;
        }
        return Math.max(1, properties.getWorkers().getRun().getToolConcurrency());
    }

    private static Duration resolveCancelPollInterval(AthenaProperties properties) {
        if (properties == null
                || properties.getWorkers() == null
                || properties.getWorkers().getRun() == null) {
            return OpenAiStreamingClient.DEFAULT_CANCEL_POLL_INTERVAL;
        }
        return properties.getWorkers().getRun().resolveCancelPollInterval();
    }

    /**
     * 执行已抢占的 Run，直到完成、等待人工交互/审批、等待子智能体、取消或失败。
     */
    public void execute(RunEntity run) {
        execute(run, false);
    }

    /**
     * Executes a claimed Run, with ephemeral streaming enabled only after
     * successful epoch registration.
     */
    public void execute(RunEntity run, boolean streamAllowed) {
        execute(run, streamAllowed, RunExecutionOptions.DEFAULT);
    }

    public void execute(RunEntity run, boolean streamAllowed, RunExecutionOptions options) {
        String runId = run.getId();
        String sessionId = run.getSessionId();
        boolean subagentRun = isSubagentRun(run);
        String workerId = run.getWorkerId();
        long epoch = run.getExecutionEpoch() != null ? run.getExecutionEpoch() : 1L;
        long usedRounds = resolveUsedRounds(run);
        UsageAccumulator usage = UsageAccumulator.fromRun(run, usedRounds);
        boolean llmCallInFlight = false;
        final long[] deltaSequence = { 0L };
        final boolean[] streamOpen = { !subagentRun && streamAllowed };
        try {
            eventPublisher.publish(
                    runId,
                    sessionId,
                    "run_started",
                    Map.of(
                            "run_id",
                            runId,
                            "execution_epoch",
                            epoch));

            if (isRunOrParentCancelled(run)) {
                markCancelled(run);
                return;
            }
            int maxRounds = resolveMaxRounds(run);
            int remainingRounds = (int) Math.max(0L, maxRounds - usedRounds);
            if (remainingRounds <= 0) {
                log.warn(
                        "run_max_llm_requests_exceeded_on_resume run_id={} used={} max={}",
                        runId,
                        usedRounds,
                        maxRounds);
                markFailed(run, RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED);
                return;
            }
            if (subagentRun) {
                subagentRunCoordinator.notifyParentSubagentStatusChanged(run, RunModels.STATUS_RUNNING);
            }

            var modelOptions = options.model();
            ToolOptions toolOptions = options.tools();
            RuntimeModelProfile modelProfile = modelProfileService
                    .resolveRuntimeCredentials(run.getModelConfigVersionId());
            SessionEntity session = subagentRun ? null : sessionMapper.selectById(sessionId);

            // 检查已批准待执行的工具调用（审批恢复场景）
            List<RunToolCallEntity> approvedPending = runToolCallMapper.selectApprovedCalls(runId);
            if (!approvedPending.isEmpty()) {
                ToolRoundOutcome approvedOutcome = executeApprovedTools(run, approvedPending, toolOptions);
                if (approvedOutcome == ToolRoundOutcome.CANCELLED) {
                    markCancelled(run);
                    return;
                }
                if (approvedOutcome == ToolRoundOutcome.WAITING_FOR_SUBAGENTS
                        || approvedOutcome == ToolRoundOutcome.LEASE_LOST) {
                    return;
                }
            }

            // 先解析本次 Run 的有效工具列表，以便将工具 Schema Token 纳入上下文预算统计
            List<Map<String, Object>> tools = toolOptions == ToolOptions.DEFAULT
                    ? toolBridge.listToolsForRun(run)
                    : toolBridge.listToolsForRun(run, toolOptions);
            CompressionEventListener compressionListener = buildCompressionEventListener(run, subagentRun);

            // 构建历史上下文（主 Run 过滤 depth=0 并检查压缩，子 Run 仅使用自身系统提示与执行轨迹）
            List<ChatMessage> messages = contextAssembler.buildInitialMessages(
                    run,
                    modelProfile,
                    session,
                    options.prompts(),
                    tools,
                    compressionListener);
            int executionPrefixEndIndex = resolveExecutionPrefixEndIndex(messages);
            int toolsTokens = ContextBudgetCalculator.countToolsTokens(
                    tools, contextAssembler.getTokenCounter(), modelProfile.tokenizerEncoding());
            LlmCompressionPolicyVersionEntity compressionPolicy = contextAssembler.getModelProfileService() != null
                    ? contextAssembler.getModelProfileService()
                            .getCompressionPolicyEntity(run.getCompressionPolicyVersionId())
                    : null;
            ToolFailureCircuitBreaker circuitBreaker = ToolFailureCircuitBreaker.from(toolRetryPolicy);

            String finalAnswerText = "";
            boolean completedWithAnswer = false;
            for (int i = 0; i < remainingRounds; i++) {
                int round = (int) usedRounds;
                if (isRunOrParentCancelled(run)) {
                    flushUsageIfDirtySafely(run, workerId, epoch, usage);
                    markCancelled(run);
                    return;
                }

                // 高水位检查并按需执行 Run 内两级压缩（Tier 1 零成本折叠 -> Tier 2 执行态摘要 + Redis 检查点 -> 分层兜底）
                MidRunContextCompactor.compactIfNeeded(
                        run,
                        modelProfile,
                        compressionPolicy,
                        messages,
                        executionPrefixEndIndex,
                        tools,
                        toolsTokens,
                        contextAssembler.getTokenCounter(),
                        contextAssembler,
                        contextAssembler.getCheckpointStore(),
                        clock,
                        compressionListener);

                // 带 worker_id + execution_epoch 条件的局部 UPDATE，防止并发取消被覆盖或租约丢失后脑裂脏写
                int updatedCount = runMapper.incrementLlmRequestCountIfOwner(
                        runId, workerId, epoch, clock.instant());
                if (updatedCount == 0) {
                    log.warn(
                            "run_lease_lost_or_cancelled_before_llm run_id={} worker_id={} epoch={}",
                            runId,
                            workerId,
                            epoch);
                    return;
                }
                usedRounds++;
                run.setLlmRequestCount(usedRounds);

                // 拆分单块空闲超时（requestTimeoutSeconds）与总超时（受 executionTimeoutSeconds 与任务剩余截止时间封顶）
                int readTimeoutSec = Math.max(1, modelProfile.requestTimeoutSeconds());
                int totalTimeoutSec = resolveStreamTotalTimeoutSeconds(run, modelProfile);
                Boolean parallelToolCalls =
                        tools != null && !tools.isEmpty() && modelProfile.supportsParallelToolCalls()
                                ? Boolean.TRUE
                                : null;
                ChatCompletionRequest req = new ChatCompletionRequest(
                        messages,
                        tools,
                        tools != null && !tools.isEmpty() ? "auto" : null,
                        modelOptions.maxTokens() != null ? modelOptions.maxTokens() : modelProfile.maxOutputTokens(),
                        modelOptions.temperature() != null ? modelOptions.temperature() : modelProfile.temperature(),
                        readTimeoutSec,
                        totalTimeoutSec,
                        modelOptions.topP(),
                        modelOptions.reasoningEffort(),
                        parallelToolCalls);

                StreamListener listener = subagentRun || !streamAllowed
                        ? new StreamListener() {
                        }
                        : new StreamListener() {
                            @Override
                            public void onContentDelta(String delta) {
                                if (!streamOpen[0] || delta == null || delta.isEmpty()) {
                                    return;
                                }
                                long seq = ++deltaSequence[0];
                                if (!eventPublisher.publishEphemeral(
                                        runId, epoch, round + 1, seq, "text_delta", delta)) {
                                    streamOpen[0] = false;
                                }
                            }

                            @Override
                            public void onReasoningDelta(String delta) {
                                if (!streamOpen[0] || delta == null || delta.isEmpty()) {
                                    return;
                                }
                                long seq = ++deltaSequence[0];
                                if (!eventPublisher.publishEphemeral(
                                        runId,
                                        epoch,
                                        round + 1,
                                        seq,
                                        "reasoning_delta",
                                        delta)) {
                                    streamOpen[0] = false;
                                }
                            }
                        };

                llmCallInFlight = true;
                StreamResult result = llmClient.stream(
                        modelProfile,
                        req,
                        listener,
                        () -> isRunOrParentCancelled(run),
                        cancelPollInterval);
                llmCallInFlight = false;

                usage.record(result.usage());
                run.setUsage(usage.toRunUsage());

                // 在任何工具调用、挂起或终态之前保存已结束的主 Run 思考轮次。
                if (!subagentRun && result.reasoningContent() != null
                        && !result.reasoningContent().isBlank()
                        && !reasoningService.saveRound(runId, workerId, epoch, round + 1, result.reasoningContent())) {
                    if (isRunOrParentCancelled(run)) {
                        flushUsageIfDirtySafely(run, workerId, epoch, usage);
                        markCancelled(run);
                    }
                    return;
                }

                if (result.toolCalls() == null || result.toolCalls().isEmpty()) {
                    finalAnswerText = result.content() != null ? result.content() : "";
                    completedWithAnswer = true;
                    break;
                }

                // 非终态轮次（工具调用/挂起/触及上限）立即持久化累计用量，避免挂起或异常后丢失前段消耗
                if (!persistUsageCheckpoint(run, workerId, epoch, usage)) {
                    return;
                }

                if (usedRounds >= maxRounds) {
                    log.warn(
                            "run_max_llm_requests_exceeded run_id={} used={} max={}",
                            runId,
                            usedRounds,
                            maxRounds);
                    markFailed(run, RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED);
                    return;
                }

                if (!options.allowToolBatch().test(result.toolCalls().size())) {
                    markFailed(run, "run_max_tool_calls_exceeded");
                    return;
                }

                // 处理工具调用轮次
                ToolRoundOutcome roundOutcome =
                        handleToolCallRound(run, result, messages, round, toolOptions, circuitBreaker);
                if (roundOutcome == ToolRoundOutcome.WAITING_FOR_APPROVAL
                        || roundOutcome == ToolRoundOutcome.WAITING_FOR_SUBAGENTS
                        || roundOutcome == ToolRoundOutcome.LEASE_LOST) {
                    return;
                }
                if (roundOutcome == ToolRoundOutcome.CANCELLED) {
                    markCancelled(run);
                    return;
                }
            }

            if (isRunOrParentCancelled(run)) {
                flushUsageIfDirtySafely(run, workerId, epoch, usage);
                markCancelled(run);
                return;
            }
            if (!completedWithAnswer) {
                log.warn(
                        "run_max_llm_requests_exceeded run_id={} used={} max={}",
                        runId,
                        usedRounds,
                        maxRounds);
                flushUsageIfDirtySafely(run, workerId, epoch, usage);
                markFailed(run, RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED);
                return;
            }

            // 落库助手最终回复到 conversation_messages（仅主 Run）与 execution_messages
            completeRunWithAnswer(run, session, finalAnswerText, usage);

        } catch (LlmClientException e) {
            if ("llm_interrupted".equals(e.getErrorCode())) {
                // 在访问 DB 与 Redis 发布取消事件前必须先清除线程中断标志，避免 Lettuce/JDBC 触发二次中断异常而误走 markFailed
                Thread.interrupted();
                if (isRunOrParentCancelled(run)) {
                    log.info("run_llm_cancelled_after_interrupt run_id={}", runId);
                    if (llmCallInFlight) {
                        usage.markIncompleteIfRecorded();
                    }
                    flushUsageIfDirtySafely(run, workerId, epoch, usage);
                    markCancelled(run);
                } else {
                    // 非取消场景的中断（如心跳发现租约丢失并主动中断工作线程）：直接退出，严禁 markFailed 覆盖新 owner
                    log.warn(
                            "run_llm_interrupted_abort run_id={} worker_id={} epoch={}",
                            runId,
                            workerId,
                            epoch);
                }
                return;
            }
            if (llmCallInFlight) {
                usage.markIncompleteIfRecorded();
            }
            flushUsageIfDirtySafely(run, workerId, epoch, usage);
            if ("llm_cancelled".equals(e.getErrorCode())) {
                // 流中命中取消请求：按 owner 条件落库 cancelled 终态
                log.info("run_llm_cancelled run_id={} code={}", runId, e.getErrorCode());
                markCancelled(run);
                return;
            }
            log.warn("run_llm_failed run_id={} code={}", runId, e.getErrorCode());
            markFailed(run, e.getErrorCode());
        } catch (DomainException de) {
            if (llmCallInFlight) {
                usage.markIncompleteIfRecorded();
            }
            flushUsageIfDirtySafely(run, workerId, epoch, usage);
            log.warn("run_domain_failed run_id={} code={}", runId, de.getCode());
            markFailed(run, de.getCode());
        } catch (Exception e) {
            if (llmCallInFlight) {
                usage.markIncompleteIfRecorded();
            }
            flushUsageIfDirtySafely(run, workerId, epoch, usage);
            log.error("run_execution_unexpected_error run_id={}", runId, e);
            markFailed(run, "run_execution_failed");
        }
    }

    private enum ToolRoundOutcome {
        CONTINUE,
        WAITING_FOR_APPROVAL,
        WAITING_FOR_SUBAGENTS,
        LEASE_LOST,
        CANCELLED
    }

    private record RunnableToolTask(
            int slotIndex,
            RunToolCallEntity entity,
            String functionName,
            String argumentsJson,
            boolean insertBeforeExecute) {}

    private record BatchExecutionResult(
            ToolRoundOutcome outcome,
            Map<Integer, ToolExecutionResult> resultsBySlot) {}

    private ToolRoundOutcome handleToolCallRound(
            RunEntity run,
            StreamResult result,
            List<ChatMessage> messages,
            int round,
            ToolOptions options,
            ToolFailureCircuitBreaker circuitBreaker) {
        String runId = run.getId();
        String sessionId = run.getSessionId();
        Instant now = clock.instant();
        long epoch = run.getExecutionEpoch() != null ? run.getExecutionEpoch() : 1L;

        List<OpenAiToolCall> toolCallItems = new ArrayList<>(result.toolCalls().size());
        List<Map<String, Object>> serializedToolCalls = new ArrayList<>(result.toolCalls().size());
        for (MergedToolCall tc : result.toolCalls()) {
            OpenAiToolCall item = OpenAiToolCall.function(tc.id(), tc.name(), tc.arguments());
            toolCallItems.add(item);
            serializedToolCalls.add(item.toMap());
        }

        String callMsgId = executionMessageWriter.writeParts(
                null,
                sessionId,
                runId,
                "assistant",
                List.of(MessagePart.toolCalls(toolCallItems)),
                null,
                null,
                now);

        messages.add(
                new ChatMessage(
                        "assistant",
                        result.content() != null ? result.content() : "",
                        null,
                        serializedToolCalls));

        long nextOrdinal = runToolCallMapper.selectMaxOrdinal(runId) + 1L;
        boolean waitingApproval = false;
        List<PendingSubagentDispatch> pendingSubagentDispatches = new ArrayList<>();
        int totalCalls = result.toolCalls().size();
        ChatMessage[] slotMessages = new ChatMessage[totalCalls];
        List<RunnableToolTask> runnableTasks = new ArrayList<>();

        // Phase 1: 串行预检、分配 ordinal 与分类（熔断 / 校验失败 / 子智能体委派 / 审批 / 可并行执行）
        for (int i = 0; i < totalCalls; i++) {
            MergedToolCall tc = result.toolCalls().get(i);
            if (isRunOrParentCancelled(run)) {
                subagentRunCoordinator.cancelPendingDispatches(pendingSubagentDispatches);
                return ToolRoundOutcome.CANCELLED;
            }
            var tripped = circuitBreaker.checkTripped(tc.name(), tc.arguments());
            if (tripped.isPresent()) {
                var trip = tripped.get();
                RunToolCallEntity trippedEntity = new RunToolCallEntity();
                trippedEntity.setId(Ids.newId("rtcall"));
                trippedEntity.setRunId(runId);
                trippedEntity.setSessionId(sessionId);
                trippedEntity.setToolCallId(tc.id());
                trippedEntity.setOrdinal(nextOrdinal++);
                trippedEntity.setToolKind("builtin");
                trippedEntity.setFunctionName(tc.name());
                trippedEntity.setExecutionEpoch(epoch);
                trippedEntity.setCallMessageId(callMsgId);
                trippedEntity.setRequiresApproval(false);
                trippedEntity.setRound((long) round);
                String llmMsg =
                        ToolRetryPolicy.formatStructuredErrorForLlm(
                                "tool_retry_circuit_open",
                                trip.message(),
                                1,
                                false,
                                true);
                Map<String, Object> outcome =
                        ToolRetryPolicy.enrichOutcomeWithRetryMetadata(
                                Map.of("status", "error", "summary", trip.message(), "truncated", false),
                                1,
                                false,
                                true);
                ToolExecutionResult circuitFailure =
                        new ToolExecutionResult(
                                false, llmMsg, "tool_retry_circuit_open", outcome, false);
                recordImmediateFailedToolCall(run, trippedEntity, circuitFailure, true, null);
                slotMessages[i] = ChatMessage.ofToolResult(tc.id(), llmMsg);
                continue;
            }
            ToolExecutionContext toolCtx =
                    new ToolExecutionContext(
                            runId, sessionId, run.getOwnerId(), tc.id(), tc.name(), tc.arguments(), null, null, options);
            ToolCallInspection rawInspection = toolBridge.inspectToolCall(run, toolCtx);
            ToolCallInspection inspection = rawInspection != null
                    ? rawInspection
                    : ToolCallInspection.ok(null, "builtin", false);
            boolean needsApproval = inspection.requiresApproval();
            RunToolCallEntity entity = new RunToolCallEntity();
            entity.setId(Ids.newId("rtcall"));
            entity.setRunId(runId);
            entity.setSessionId(sessionId);
            entity.setToolCallId(tc.id());
            entity.setOrdinal(nextOrdinal++);
            entity.setToolId(inspection.toolId());
            entity.setToolKind(
                    inspection.toolKind() != null ? inspection.toolKind() : "builtin");
            entity.setFunctionName(tc.name());
            entity.setExecutionEpoch(epoch);
            entity.setCallMessageId(callMsgId);
            entity.setRequiresApproval(needsApproval);
            entity.setRound((long) round);
            if (inspection.safeSkillProjection() != null) {
                entity.setSafeSkillProjection(inspection.safeSkillProjection());
            }

            if (isDispatchSubagentsCall(tc.name(), inspection.toolId())) {
                List<ChatMessage> subagentImmediateMessages = new ArrayList<>(1);
                stageSubagentDispatch(
                        run,
                        entity,
                        tc.arguments(),
                        inspection,
                        true,
                        subagentImmediateMessages,
                        pendingSubagentDispatches,
                        options);
                if (!subagentImmediateMessages.isEmpty()) {
                    slotMessages[i] = subagentImmediateMessages.get(0);
                }
                continue;
            }

            if (!inspection.isValid()) {
                // 参数/权限预检失败时直接标记 failed 并回传错误给模型重试，避免触发无效审批或无意义执行
                circuitBreaker.recordFailure(tc.name(), tc.arguments());
                ToolExecutionResult failedRes = formatFailedResultForLlm(inspection.validationError());
                recordImmediateFailedToolCall(
                        run,
                        entity,
                        failedRes,
                        true,
                        null);
                slotMessages[i] = ChatMessage.ofToolResult(
                        tc.id(), failedRes.outputText() != null ? failedRes.outputText() : "");
                continue;
            }

            if (needsApproval) {
                // 需要审批的工具调用此时先落库为 pending_approval 状态，等待人工审批后再执行
                entity.setStatus("pending_approval");
                entity.setRequestedAt(now);
                runToolCallMapper.insert(entity);
                waitingApproval = true;
                continue;
            }

            runnableTasks.add(new RunnableToolTask(i, entity, tc.name(), tc.arguments(), true));
        }

        // Phase 2: 并发执行所有可运行工具
        BatchExecutionResult batchResult = executeToolBatch(run, runnableTasks, options);
        if (batchResult.outcome() == ToolRoundOutcome.CANCELLED) {
            subagentRunCoordinator.cancelPendingDispatches(pendingSubagentDispatches);
            return ToolRoundOutcome.CANCELLED;
        }
        if (batchResult.outcome() == ToolRoundOutcome.LEASE_LOST) {
            return ToolRoundOutcome.LEASE_LOST;
        }

        if (isRunOrParentCancelled(run)) {
            subagentRunCoordinator.cancelPendingDispatches(pendingSubagentDispatches);
            return ToolRoundOutcome.CANCELLED;
        }

        // Phase 3: 按原始槽位顺序汇总消息并更新熔断器状态
        for (RunnableToolTask task : runnableTasks) {
            ToolExecutionResult toolRes = batchResult.resultsBySlot().get(task.slotIndex());
            if (toolRes == null) {
                continue;
            }
            if (toolRes.success()) {
                circuitBreaker.recordSuccess(task.functionName(), task.argumentsJson());
            } else {
                circuitBreaker.recordFailure(task.functionName(), task.argumentsJson());
            }
            slotMessages[task.slotIndex()] = ChatMessage.ofToolResult(
                    task.entity().getToolCallId(),
                    toolRes.outputText() != null ? toolRes.outputText() : "");
        }
        for (ChatMessage msg : slotMessages) {
            if (msg != null) {
                messages.add(msg);
            }
        }

        if (waitingApproval) {
            // 同轮混合需审批工具与子智能体委派时，暂缓子智能体派发并直接落库为 approved，待审批恢复后统一派发
            for (PendingSubagentDispatch pendingDispatch : pendingSubagentDispatches) {
                RunToolCallEntity call = pendingDispatch.toolCall();
                call.setStatus("approved");
                call.setStartedAt(null);
                if (pendingDispatch.persistedBeforeDispatch()) {
                    runToolCallMapper.updateById(call);
                } else {
                    runToolCallMapper.insert(call);
                }
            }
            int updated = runMapper.markWaitingForApprovalIfOwner(
                    runId, run.getWorkerId(), epoch, clock.instant());
            if (updated == 0) {
                log.warn(
                        "run_lease_lost_before_waiting_approval run_id={} worker_id={} epoch={}",
                        runId,
                        run.getWorkerId(),
                        epoch);
                return ToolRoundOutcome.WAITING_FOR_APPROVAL;
            }
            eventPublisher.publish(
                    runId,
                    sessionId,
                    "run_waiting_for_approval",
                    Map.of("run_id", runId, "status", RunModels.STATUS_WAITING_FOR_APPROVAL));
            if (isSubagentRun(run)) {
                subagentRunCoordinator.notifyParentSubagentStatusChanged(
                        run, RunModels.STATUS_WAITING_FOR_APPROVAL);
            } else {
                eventPublisher.applyTerminalRetention(runId);
            }
            return ToolRoundOutcome.WAITING_FOR_APPROVAL;
        }

        return dispatchPendingSubagentsOrContinue(
                run,
                epoch,
                pendingSubagentDispatches,
                messages,
                "run_lease_lost_before_waiting_subagents");
    }

    private ToolRoundOutcome executeApprovedTools(RunEntity run, List<RunToolCallEntity> approved,
            ToolOptions options) {
        long epoch = run.getExecutionEpoch() != null ? run.getExecutionEpoch() : 1L;
        List<PendingSubagentDispatch> pendingSubagentDispatches = new ArrayList<>();
        List<RunnableToolTask> runnableTasks = new ArrayList<>();
        for (int i = 0; i < approved.size(); i++) {
            RunToolCallEntity entity = approved.get(i);
            if (isRunOrParentCancelled(run)) {
                subagentRunCoordinator.cancelPendingDispatches(pendingSubagentDispatches);
                return ToolRoundOutcome.CANCELLED;
            }
            String argumentsJson = contextAssembler.resolveCallArgumentsJson(entity);
            if (isDispatchSubagentsCall(entity.getFunctionName(), entity.getToolId())) {
                stageSubagentDispatch(
                        run,
                        entity,
                        argumentsJson,
                        null,
                        false,
                        null,
                        pendingSubagentDispatches, options);
                continue;
            }

            if (com.athena.sandbox.SandboxModels.isSandboxExecuteCall(
                    entity.getToolId(), entity.getFunctionName())
                    && (entity.getApprovedPayloadSha256() == null
                            || entity.getApprovedPayloadSha256().isBlank())) {
                recordImmediateFailedToolCall(
                        run,
                        entity,
                        ToolExecutionResult.error(
                                "sandbox_approval_hash_mismatch",
                                "待执行脚本缺少有效审批签名，已拒绝执行。"),
                        false,
                        null);
                continue;
            }

            runnableTasks.add(new RunnableToolTask(i, entity, entity.getFunctionName(), argumentsJson, false));
        }

        BatchExecutionResult batchResult = executeToolBatch(run, runnableTasks, options);
        if (batchResult.outcome() == ToolRoundOutcome.CANCELLED) {
            subagentRunCoordinator.cancelPendingDispatches(pendingSubagentDispatches);
            return ToolRoundOutcome.CANCELLED;
        }
        if (batchResult.outcome() == ToolRoundOutcome.LEASE_LOST) {
            return ToolRoundOutcome.LEASE_LOST;
        }

        if (isRunOrParentCancelled(run)) {
            subagentRunCoordinator.cancelPendingDispatches(pendingSubagentDispatches);
            return ToolRoundOutcome.CANCELLED;
        }
        return dispatchPendingSubagentsOrContinue(
                run,
                epoch,
                pendingSubagentDispatches,
                null,
                "run_lease_lost_before_waiting_subagents_after_approval");
    }

    private BatchExecutionResult executeToolBatch(
            RunEntity run, List<RunnableToolTask> tasks, ToolOptions options) {
        if (tasks.isEmpty()) {
            return new BatchExecutionResult(ToolRoundOutcome.CONTINUE, Map.of());
        }
        if (tasks.size() == 1) {
            RunnableToolTask single = tasks.get(0);
            ToolExecutionResult singleRes = executeAndRecordToolCall(
                    run, single.entity(), single.argumentsJson(), single.insertBeforeExecute(), options, null);
            if (Thread.currentThread().isInterrupted()) {
                Thread.interrupted();
                return new BatchExecutionResult(
                        isRunOrParentCancelled(run) ? ToolRoundOutcome.CANCELLED : ToolRoundOutcome.LEASE_LOST,
                        Map.of());
            }
            Map<Integer, ToolExecutionResult> map = new LinkedHashMap<>(1);
            map.put(single.slotIndex(), singleRes);
            return new BatchExecutionResult(ToolRoundOutcome.CONTINUE, map);
        }

        boolean suppressRealtime = RunEventPublisher.isRealtimeSuppressed();
        Semaphore concurrencyLimiter = new Semaphore(toolConcurrency);
        AtomicBoolean batchAborted = new AtomicBoolean(false);
        CountDownLatch doneLatch = new CountDownLatch(tasks.size());
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        List<Future<ToolExecutionResult>> futures = new ArrayList<>(tasks.size());
        try {
            for (RunnableToolTask task : tasks) {
                futures.add(executor.submit(() -> {
                    AutoCloseable realtimeGuard = suppressRealtime
                            ? RunEventPublisher.suppressRealtimeForCurrentThread()
                            : null;
                    try {
                        if (batchAborted.get() || Thread.currentThread().isInterrupted()) {
                            return null;
                        }
                        concurrencyLimiter.acquire();
                        try {
                            if (batchAborted.get() || Thread.currentThread().isInterrupted()) {
                                return null;
                            }
                            if (isRunOrParentCancelled(run)) {
                                batchAborted.set(true);
                                return null;
                            }
                            return executeAndRecordToolCall(
                                    run,
                                    task.entity(),
                                    task.argumentsJson(),
                                    task.insertBeforeExecute(),
                                    options,
                                    batchAborted);
                        } catch (Exception ex) {
                            if (batchAborted.get() || Thread.currentThread().isInterrupted()) {
                                return null;
                            }
                            log.warn(
                                    "tool_parallel_execution_unexpected_error run_id={} tool_call_id={} err={}",
                                    run.getId(),
                                    task.entity().getToolCallId(),
                                    ex.getMessage());
                            ToolExecutionResult fallbackFailure = formatFailedResultForLlm(
                                    ToolExecutionResult.error(
                                            "tool_execution_failed",
                                            "工具执行异常: " + (ex.getMessage() != null ? ex.getMessage() : "unknown")));
                            recordImmediateFailedToolCall(
                                    run,
                                    task.entity(),
                                    fallbackFailure,
                                    false,
                                    null);
                            return fallbackFailure;
                        } finally {
                            concurrencyLimiter.release();
                        }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return null;
                    } finally {
                        if (realtimeGuard != null) {
                            try {
                                realtimeGuard.close();
                            } catch (Exception ignored) {
                            }
                        }
                        doneLatch.countDown();
                    }
                }));
            }

            long pollMs = Math.max(20L, cancelPollInterval.toMillis());
            while (!doneLatch.await(pollMs, TimeUnit.MILLISECONDS)) {
                if (isRunOrParentCancelled(run)) {
                    abortBatch(batchAborted, futures, executor);
                    return new BatchExecutionResult(ToolRoundOutcome.CANCELLED, Map.of());
                }
            }

            Map<Integer, ToolExecutionResult> resultsBySlot = new LinkedHashMap<>(tasks.size());
            for (int i = 0; i < tasks.size(); i++) {
                RunnableToolTask task = tasks.get(i);
                try {
                    ToolExecutionResult res = futures.get(i).get();
                    if (res != null) {
                        resultsBySlot.put(task.slotIndex(), res);
                    }
                } catch (ExecutionException ee) {
                    Throwable cause = ee.getCause();
                    log.warn(
                            "tool_parallel_future_failed run_id={} tool_call_id={} err={}",
                            run.getId(),
                            task.entity().getToolCallId(),
                            cause != null ? cause.getMessage() : ee.getMessage());
                    ToolExecutionResult fallbackFailure = formatFailedResultForLlm(
                            ToolExecutionResult.error("tool_execution_failed", "工具并行执行失败。"));
                    resultsBySlot.put(task.slotIndex(), fallbackFailure);
                }
            }
            return new BatchExecutionResult(ToolRoundOutcome.CONTINUE, resultsBySlot);
        } catch (InterruptedException ie) {
            abortBatch(batchAborted, futures, executor);
            Thread.interrupted();
            return new BatchExecutionResult(
                    isRunOrParentCancelled(run) ? ToolRoundOutcome.CANCELLED : ToolRoundOutcome.LEASE_LOST,
                    Map.of());
        } finally {
            if (!batchAborted.get()) {
                executor.shutdown();
            }
        }
    }

    private static void abortBatch(
            AtomicBoolean batchAborted, List<Future<ToolExecutionResult>> futures, ExecutorService executor) {
        batchAborted.set(true);
        for (Future<ToolExecutionResult> f : futures) {
            f.cancel(true);
        }
        executor.shutdownNow();
    }

    private ToolExecutionResult executeAndRecordToolCall(
            RunEntity run,
            RunToolCallEntity entity,
            String argumentsJson,
            boolean insertBeforeExecute,
            ToolOptions options,
            AtomicBoolean batchAborted) {
        if ((batchAborted != null && batchAborted.get()) || Thread.currentThread().isInterrupted()) {
            return null;
        }
        entity.setStatus("executing");
        entity.setStartedAt(clock.instant());
        if (insertBeforeExecute) {
            runToolCallMapper.insert(entity);
        } else {
            runToolCallMapper.updateById(entity);
        }
        if (!isSubagentRun(run) && (batchAborted == null || !batchAborted.get())) {
            eventPublisher.publish(
                    run.getId(),
                    run.getSessionId(),
                    "tool_call_started",
                    buildToolCallEventPayload(run.getId(), entity, null));
        }

        ToolExecutionContext context =
                new ToolExecutionContext(
                        run.getId(),
                        run.getSessionId(),
                        run.getOwnerId(),
                        entity.getToolCallId(),
                        entity.getFunctionName(),
                        argumentsJson,
                        entity.getId(),
                        entity.getApprovedPayloadSha256(),
                        options);
        ToolExecutionResult rawRes = toolBridge.executeToolCall(context);
        if ((batchAborted != null && batchAborted.get()) || Thread.currentThread().isInterrupted()) {
            return null;
        }
        ToolExecutionResult toolRes =
                rawRes.success() ? rawRes : formatFailedResultForLlm(rawRes);
        Instant finishedAt = clock.instant();
        String resultMsgId = executionMessageWriter.writeToolResult(
                null,
                run.getSessionId(),
                run.getId(),
                entity.getToolCallId(),
                toolRes.outputText(),
                finishedAt);

        String finalStatus = toolRes.success() ? "completed" : "failed";
        entity.setResultMessageId(resultMsgId);
        entity.setFinishedAt(finishedAt);
        entity.setStatus(finalStatus);
        entity.setSafeErrorCode(toolRes.errorCode());
        entity.setOutcome(toolRes.outcome());
        entity.setMocked(toolRes.mocked());
        runToolCallMapper.updateById(entity);
        if (!isSubagentRun(run) && (batchAborted == null || !batchAborted.get())) {
            eventPublisher.publish(
                    run.getId(),
                    run.getSessionId(),
                    "tool_call_finished",
                    buildToolCallEventPayload(run.getId(), entity, finalStatus));
        }
        return toolRes;
    }

    private static Map<String, Object> buildToolCallEventPayload(
            String runId, RunToolCallEntity entity, String status) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("run_id", runId);
        if (entity.getToolCallId() != null) {
            payload.put("tool_call_id", entity.getToolCallId());
        }
        if (entity.getId() != null) {
            payload.put("record_id", entity.getId());
        }
        if (entity.getFunctionName() != null) {
            payload.put("function_name", entity.getFunctionName());
        }
        if (entity.getOrdinal() != null) {
            payload.put("ordinal", entity.getOrdinal());
        }
        if (status != null) {
            payload.put("status", status);
        }
        return payload;
    }

    private static ToolExecutionResult formatFailedResultForLlm(ToolExecutionResult failure) {
        if (failure == null) {
            return ToolExecutionResult.error("tool_error", "工具调用失败。");
        }
        Map<String, Object> outcome = failure.outcome();
        int attempts =
                outcome != null && outcome.get("attempts") instanceof Number n
                        ? Math.max(1, n.intValue())
                        : 1;
        boolean retryable =
                outcome != null && Boolean.TRUE.equals(outcome.get("retryable"));
        boolean circuitBroken =
                outcome != null && Boolean.TRUE.equals(outcome.get("circuit_broken"));
        Map<String, Object> enrichedOutcome =
                outcome != null && outcome.containsKey("attempts")
                        ? outcome
                        : ToolRetryPolicy.enrichOutcomeWithRetryMetadata(
                                outcome, attempts, retryable, circuitBroken);
        String formattedText =
                ToolRetryPolicy.formatStructuredErrorForLlm(
                        failure.errorCode(),
                        failure.outputText(),
                        attempts,
                        retryable,
                        circuitBroken);
        return new ToolExecutionResult(
                false, formattedText, failure.errorCode(), enrichedOutcome, failure.mocked());
    }

    private void stageSubagentDispatch(
            RunEntity run,
            RunToolCallEntity entity,
            String argumentsJson,
            ToolCallInspection inspection,
            boolean isNewEntity,
            List<ChatMessage> messages,
            List<PendingSubagentDispatch> pendingDispatches, ToolOptions options) {
        if (inspection != null && !inspection.isValid()) {
            recordImmediateFailedToolCall(run, entity, inspection.validationError(), isNewEntity, messages);
            return;
        }
        if (options != null && options.interceptor() != null) {
            ToolExecutionResult intercepted = interceptSubagentDispatch(entity, argumentsJson, options.interceptor());
            if (intercepted != null) {
                recordInterceptedToolCall(run, entity, intercepted, isNewEntity, messages);
                return;
            }
        }
        PreparedSubagentDispatch prep = options == null || options.subagentIds() == null
                ? subagentRunCoordinator.prepareSubagentDispatch(run, argumentsJson)
                : subagentRunCoordinator.prepareSubagentDispatch(run, argumentsJson, options);
        if (!prep.valid()) {
            recordImmediateFailedToolCall(run, entity, prep.failure(), isNewEntity, messages);
            return;
        }
        pendingDispatches.add(new PendingSubagentDispatch(entity, prep, !isNewEntity));
    }

    private ToolExecutionResult interceptSubagentDispatch(
            RunToolCallEntity entity, String argumentsJson, ToolInterceptor interceptor) {
        Map<String, Object> args;
        if (argumentsJson == null || argumentsJson.isBlank()) {
            args = Map.of();
        } else {
            try {
                JsonNode root = JSON_MAPPER.readTree(argumentsJson.trim());
                if (root == null || !root.isObject()) {
                    return null;
                }
                Map<String, Object> parsed = JSON_MAPPER.convertValue(root, MAP_TYPE_REF);
                args = parsed != null ? parsed : Map.of();
            } catch (Exception ignored) {
                return null;
            }
        }
        String functionName = entity.getFunctionName() != null && !entity.getFunctionName().isBlank()
                ? entity.getFunctionName().trim()
                : null;
        String toolId = entity.getToolId() != null && !entity.getToolId().isBlank()
                ? entity.getToolId().trim()
                : null;
        try {
            if (functionName != null) {
                ToolExecutionResult intercepted = interceptor.intercept(functionName, args);
                if (intercepted != null) {
                    return intercepted;
                }
            }
            if (toolId != null && !toolId.equals(functionName)) {
                return interceptor.intercept(toolId, args);
            }
            return null;
        } catch (IllegalArgumentException ex) {
            String code = ex.getMessage() != null && !ex.getMessage().isBlank()
                    ? ex.getMessage()
                    : "tool_interceptor_invalid";
            return ToolExecutionResult.error(code, "工具拦截规则配置无效。");
        }
    }

    private void recordInterceptedToolCall(
            RunEntity run,
            RunToolCallEntity entity,
            ToolExecutionResult toolRes,
            boolean isNewEntity,
            List<ChatMessage> messages) {
        Instant now = clock.instant();
        String resultMsgId = executionMessageWriter.writeToolResult(
                null,
                run.getSessionId(),
                run.getId(),
                entity.getToolCallId(),
                toolRes.outputText(),
                now);
        entity.setStartedAt(now);
        entity.setFinishedAt(now);
        entity.setResultMessageId(resultMsgId);
        entity.setStatus(toolRes.success() ? "completed" : "failed");
        entity.setSafeErrorCode(toolRes.errorCode());
        entity.setOutcome(toolRes.outcome());
        entity.setMocked(toolRes.mocked());
        if (isNewEntity) {
            runToolCallMapper.insert(entity);
        } else {
            runToolCallMapper.updateById(entity);
        }
        if (messages != null) {
            messages.add(
                    ChatMessage.ofToolResult(
                            entity.getToolCallId(),
                            toolRes.outputText() != null ? toolRes.outputText() : ""));
        }
    }

    private ToolRoundOutcome dispatchPendingSubagentsOrContinue(
            RunEntity run,
            long epoch,
            List<PendingSubagentDispatch> pendingDispatches,
            List<ChatMessage> messages,
            String leaseLostLogEvent) {
        if (pendingDispatches.isEmpty()) {
            return ToolRoundOutcome.CONTINUE;
        }
        DispatchOutcome outcome = subagentRunCoordinator.dispatchSubRunsAndSuspendParent(
                run, epoch, pendingDispatches);
        if (outcome == null || outcome.status() == DispatchStatus.LEASE_LOST_OR_CANCELLED) {
            if (isRunOrParentCancelled(run)) {
                subagentRunCoordinator.cancelPendingDispatches(pendingDispatches);
                return ToolRoundOutcome.CANCELLED;
            }
            log.warn(
                    "{} run_id={} worker_id={} epoch={}",
                    leaseLostLogEvent,
                    run.getId(),
                    run.getWorkerId(),
                    epoch);
            return ToolRoundOutcome.LEASE_LOST;
        }
        if (outcome.status() == DispatchStatus.ALL_REJECTED_CONTINUE) {
            if (messages != null) {
                for (RejectedDispatchMessage rejected : outcome.rejectedMessages()) {
                    messages.add(
                            ChatMessage.ofToolResult(
                                    rejected.toolCallId(),
                                    rejected.outputText() != null ? rejected.outputText() : ""));
                }
            }
            return ToolRoundOutcome.CONTINUE;
        }
        return ToolRoundOutcome.WAITING_FOR_SUBAGENTS;
    }

    private void recordImmediateFailedToolCall(
            RunEntity run,
            RunToolCallEntity entity,
            ToolExecutionResult failure,
            boolean isNewEntity,
            List<ChatMessage> messages) {
        Instant failedAt = clock.instant();
        String resultMsgId = executionMessageWriter.writeToolResult(
                null,
                run.getSessionId(),
                run.getId(),
                entity.getToolCallId(),
                failure.outputText(),
                failedAt);
        entity.setStartedAt(failedAt);
        entity.setFinishedAt(failedAt);
        entity.setResultMessageId(resultMsgId);
        entity.setStatus("failed");
        entity.setSafeErrorCode(failure.errorCode());
        entity.setOutcome(failure.outcome());
        if (isNewEntity) {
            runToolCallMapper.insert(entity);
        } else {
            runToolCallMapper.updateById(entity);
        }
        if (messages != null) {
            messages.add(
                    ChatMessage.ofToolResult(
                            entity.getToolCallId(),
                            failure.outputText() != null ? failure.outputText() : ""));
        }
    }

    private boolean isRunOrParentCancelled(RunEntity run) {
        if (isCancellingOrCancelled(run.getId())) {
            return true;
        }
        return isSubagentRun(run)
                && run.getParentRunId() != null
                && isCancellingOrCancelled(run.getParentRunId());
    }

    private static int resolveMaxRounds(RunEntity run) {
        Integer configured = run.getMaxLlmRequests();
        if (configured == null || configured <= 0) {
            return RunModels.MAX_LLM_REQUESTS_PER_RUN;
        }
        return Math.min(configured, RunModels.MAX_LLM_REQUESTS_PER_RUN);
    }

    private static long resolveUsedRounds(RunEntity run) {
        return run.getLlmRequestCount() != null ? Math.max(0L, run.getLlmRequestCount()) : 0L;
    }

    private static boolean isSubagentRun(RunEntity run) {
        return run != null && run.getDepth() != null && run.getDepth() > 0;
    }

    private static boolean isDispatchSubagentsCall(String functionName, String toolId) {
        return SubagentModels.DISPATCH_SUBAGENTS_FUNCTION_NAME.equals(functionName)
                || SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID.equals(functionName)
                || SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID.equals(toolId);
    }

    private boolean persistUsageCheckpoint(
            RunEntity run, String workerId, long epoch, UsageAccumulator usage) {
        RunUsage runUsage = usage.toRunUsage();
        run.setUsage(runUsage);
        int updated = runMapper.updateUsageIfOwner(
                run.getId(), workerId, epoch, runUsage, clock.instant());
        if (updated == 0) {
            log.warn(
                    "run_lease_lost_after_llm run_id={} worker_id={} epoch={}",
                    run.getId(),
                    workerId,
                    epoch);
            return false;
        }
        usage.markPersisted();
        return true;
    }

    private void flushUsageIfDirtySafely(
            RunEntity run, String workerId, long epoch, UsageAccumulator usage) {
        if (usage == null || !usage.isDirty()) {
            return;
        }
        try {
            persistUsageCheckpoint(run, workerId, epoch, usage);
        } catch (Exception e) {
            log.warn(
                    "run_usage_flush_failed run_id={} err={}",
                    run.getId(),
                    e.getMessage());
        }
    }

    private static final class UsageAccumulator {

        private long inputTokens;
        private long outputTokens;
        private boolean complete;
        private boolean hasRecordedUsage;
        private boolean dirty;

        private UsageAccumulator(
                long inputTokens,
                long outputTokens,
                boolean complete,
                boolean hasRecordedUsage) {
            this.inputTokens = inputTokens;
            this.outputTokens = outputTokens;
            this.complete = complete;
            this.hasRecordedUsage = hasRecordedUsage;
            this.dirty = false;
        }

        static UsageAccumulator fromRun(RunEntity run, long usedRounds) {
            RunUsage persisted = run != null ? run.getUsage() : null;
            if (persisted == null || persisted.isEmpty()) {
                return new UsageAccumulator(0L, 0L, usedRounds == 0L, false);
            }
            boolean hasNumbers = persisted.inputTokens() != null && persisted.outputTokens() != null;
            long input = persisted.inputTokens() != null ? Math.max(0L, persisted.inputTokens()) : 0L;
            long output = persisted.outputTokens() != null ? Math.max(0L, persisted.outputTokens()) : 0L;
            boolean complete = hasNumbers && Boolean.TRUE.equals(persisted.complete());
            return new UsageAccumulator(input, output, complete, true);
        }

        void record(UsageInfo usage) {
            if (usage != null && usage.isComplete()) {
                inputTokens += Math.max(0L, usage.inputTokens());
                outputTokens += Math.max(0L, usage.outputTokens());
            } else {
                complete = false;
            }
            hasRecordedUsage = true;
            dirty = true;
        }

        void markIncompleteIfRecorded() {
            if (hasRecordedUsage && complete) {
                complete = false;
                dirty = true;
            }
        }

        boolean isDirty() {
            return dirty;
        }

        void markPersisted() {
            dirty = false;
        }

        RunUsage toRunUsage() {
            return RunUsage.of(inputTokens, outputTokens, complete);
        }
    }

    private void completeRunWithAnswer(
            RunEntity run,
            SessionEntity session,
            String answerText,
            UsageAccumulator usage) {
        Instant now = clock.instant();
        String runId = run.getId();
        String sessionId = run.getSessionId();
        boolean subagentRun = isSubagentRun(run);
        List<MessagePart> parts = MessagePart.textParts(answerText);

        String assistantMsgId = null;
        if (!subagentRun) {
            SessionEntity lockedSession = sessionMapper.selectActiveByIdAndOwnerForUpdate(sessionId, run.getOwnerId());
            long nextConvSeq = (lockedSession != null && lockedSession.getLastMessageSequence() != null
                    ? lockedSession.getLastMessageSequence()
                    : 0L)
                    + 1L;
            if (lockedSession != null) {
                lockedSession.setLastMessageSequence(nextConvSeq);
                lockedSession.setUpdatedAt(now);
                sessionMapper.updateById(lockedSession);
            }

            assistantMsgId = Ids.newId("msg");
            ConversationMessageEntity convMsg = new ConversationMessageEntity();
            convMsg.setId(assistantMsgId);
            convMsg.setSessionId(sessionId);
            convMsg.setRole("assistant");
            convMsg.setStatus("completed");
            convMsg.setSequence(nextConvSeq);
            convMsg.setParts(parts);
            convMsg.setReplyToMessageId(run.getTriggerMessageId());
            convMsg.setRunId(runId);
            convMsg.setContextTurnId(run.getTriggerMessageId());
            convMsg.setCreatedAt(now);
            convMsg.setCompletedAt(now);
            convMsg.setMetadata(Map.of());
            conversationMessageMapper.insert(convMsg);
        }

        executionMessageWriter.writeParts(
                null, sessionId, runId, "assistant", parts, null, assistantMsgId, now);

        RunUsage runUsage = usage.toRunUsage();
        run.setUsage(runUsage);

        long epoch = run.getExecutionEpoch() != null ? run.getExecutionEpoch() : 1L;
        int completedRows = runMapper.markCompletedIfOwner(
                runId, run.getWorkerId(), epoch, assistantMsgId, runUsage, now);
        if (completedRows == 0) {
            log.warn(
                    "run_lease_lost_or_cancelled_before_complete run_id={} worker_id={} epoch={}",
                    runId,
                    run.getWorkerId(),
                    epoch);
            return;
        }
        usage.markPersisted();
        deleteMidCompactionCheckpointSafely(runId);

        Map<String, Object> completedPayload = assistantMsgId != null
                ? Map.of(
                        "run_id",
                        runId,
                        "status",
                        RunModels.STATUS_COMPLETED,
                        "report_message_id",
                        assistantMsgId)
                : Map.of("run_id", runId, "status", RunModels.STATUS_COMPLETED);
        eventPublisher.publish(runId, sessionId, "run_completed", completedPayload);

        if (subagentRun) {
            subagentRunCoordinator.onSubRunTerminal(
                    run, RunModels.STATUS_COMPLETED, answerText, null);
            return;
        }
        eventPublisher.applyTerminalRetention(runId);

        // 仅主 Run 且会话标题为空时触发异步自动标题生成
        if (session != null && session.getTitle() == null) {
            ConversationMessageEntity triggerMsg = conversationMessageMapper.selectById(run.getTriggerMessageId());
            if (triggerMsg != null) {
                String userText = MessageModels.extractText(triggerMsg.getParts());
                autoTitleService.scheduleAutoTitleIfEmpty(
                        run.getOwnerId(), sessionId, run.getModelConfigVersionId(), userText);
            }
        }
    }

    private void markCancelled(RunEntity run) {
        Instant now = clock.instant();
        long epoch = run.getExecutionEpoch() != null ? run.getExecutionEpoch() : 1L;
        int updated = runMapper.markCancelledIfOwner(run.getId(), run.getWorkerId(), epoch, now);
        if (updated == 0) {
            log.warn(
                    "run_lease_lost_before_cancel run_id={} worker_id={} epoch={}",
                    run.getId(),
                    run.getWorkerId(),
                    epoch);
            return;
        }
        deleteMidCompactionCheckpointSafely(run.getId());
        eventPublisher.publish(
                run.getId(),
                run.getSessionId(),
                "run_cancelled",
                Map.of("run_id", run.getId(), "status", RunModels.STATUS_CANCELLED));
        if (isSubagentRun(run)) {
            subagentRunCoordinator.onSubRunTerminal(
                    run, RunModels.STATUS_CANCELLED, null, "run_cancelled");
        } else {
            eventPublisher.applyTerminalRetention(run.getId());
        }
    }

    private void markFailed(RunEntity run, String errorCode) {
        Instant now = clock.instant();
        String safeCode = errorCode != null ? errorCode : "run_execution_failed";
        long epoch = run.getExecutionEpoch() != null ? run.getExecutionEpoch() : 1L;
        int updated = runMapper.markFailedIfOwner(
                run.getId(), run.getWorkerId(), epoch, safeCode, now);
        if (updated == 0) {
            log.warn(
                    "run_lease_lost_before_fail run_id={} worker_id={} epoch={}",
                    run.getId(),
                    run.getWorkerId(),
                    epoch);
            return;
        }
        deleteMidCompactionCheckpointSafely(run.getId());
        eventPublisher.publish(
                run.getId(),
                run.getSessionId(),
                "run_failed",
                Map.of(
                        "run_id",
                        run.getId(),
                        "status",
                        RunModels.STATUS_FAILED,
                        "safe_error_code",
                        safeCode));
        if (isSubagentRun(run)) {
            subagentRunCoordinator.onSubRunTerminal(run, RunModels.STATUS_FAILED, null, safeCode);
        } else {
            eventPublisher.applyTerminalRetention(run.getId());
        }
    }

    private int resolveStreamTotalTimeoutSeconds(RunEntity run, RuntimeModelProfile runtime) {
        int profileCap = Math.max(
                1,
                Math.max(
                        runtime.requestTimeoutSeconds(),
                        runtime.executionTimeoutSeconds()));
        if (run.getExecutionDeadlineAt() == null) {
            return profileCap;
        }
        long remainingSec = Duration.between(clock.instant(), run.getExecutionDeadlineAt()).getSeconds();
        long boundedRemaining = Math.max(1L, remainingSec);
        return (int) Math.min((long) profileCap, boundedRemaining);
    }

    private boolean isCancellingOrCancelled(String runId) {
        String status = runMapper.selectStatusById(runId);
        return RunModels.STATUS_CANCELLING.equals(status)
                || RunModels.STATUS_CANCELLED.equals(status);
    }

    private CompressionEventListener buildCompressionEventListener(RunEntity run, boolean subagentRun) {
        if (subagentRun) {
            return CompressionEventListener.NOOP;
        }
        String runId = run.getId();
        String sessionId = run.getSessionId();
        return new CompressionEventListener() {
            @Override
            public void onCompressionStarted(
                    String scope, String tier, int tokensBefore, int effectiveTrigger) {
                eventPublisher.publish(
                        runId,
                        sessionId,
                        "context_compression_started",
                        Map.of(
                                "scope", scope,
                                "tier", tier,
                                "tokens_before", tokensBefore,
                                "effective_trigger", effectiveTrigger));
            }

            @Override
            public void onCompressionCompleted(
                    String scope,
                    String tier,
                    int tokensBefore,
                    int tokensAfter,
                    long durationMs,
                    boolean fallbackUsed) {
                eventPublisher.publish(
                        runId,
                        sessionId,
                        "context_compression_completed",
                        Map.of(
                                "scope", scope,
                                "tier", tier,
                                "tokens_before", tokensBefore,
                                "tokens_after", tokensAfter,
                                "duration_ms", durationMs,
                                "fallback_used", fallbackUsed));
            }
        };
    }

    private static int resolveExecutionPrefixEndIndex(List<ChatMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return 0;
        }
        for (int i = 0; i < messages.size(); i++) {
            ChatMessage msg = messages.get(i);
            if (msg == null) {
                continue;
            }
            if ("assistant".equals(msg.role()) && msg.toolCalls() != null && !msg.toolCalls().isEmpty()) {
                return i;
            }
            if ("user".equals(msg.role())
                    && msg.content() instanceof String text
                    && text.contains("<run_execution_summary>")) {
                return i;
            }
        }
        return messages.size();
    }

    private void deleteMidCompactionCheckpointSafely(String runId) {
        RunMidCompactionCheckpointStore store = contextAssembler.getCheckpointStore();
        if (store != null) {
            store.delete(runId);
        }
    }
}
