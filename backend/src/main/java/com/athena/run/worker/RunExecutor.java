package com.athena.run.worker;

import com.athena.message.enums.ConversationMessageStatus;
import com.athena.message.enums.ConversationMessageRole;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunStatus;
import com.athena.common.Ids;
import com.athena.config.AthenaProperties;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.service.ModelProfileService;
import com.athena.llm.client.OpenAiStreamingClient;
import com.athena.llm.client.OpenAiStreamingClient.ChatCompletionRequest;
import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.llm.client.OpenAiStreamingClient.LlmClientException;
import com.athena.llm.client.OpenAiStreamingClient.StreamListener;
import com.athena.llm.client.OpenAiStreamingClient.StreamResult;
import com.athena.llm.client.OpenAiStreamingClient.UsageInfo;
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.model.MessageModels;
import com.athena.message.model.MessagePart;
import com.athena.message.service.ExecutionMessageWriter;
import com.athena.run.worker.RunExecutionOptions.ToolOptions;
import com.athena.run.worker.SubagentRunCoordinator.FinalizeDispatchOutcome;
import com.athena.run.worker.SubagentRunCoordinator.FinalizeDispatchStatus;
import com.athena.run.worker.ToolRoundCoordinator.ToolRoundOutcome;
import com.athena.tool.runtime.ToolRetryPolicy;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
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
import com.athena.web.DomainException;

/**
 * Run 单次异步执行引擎：组装系统提示词、上下文预算检查与压缩、OpenAI 流式推流、工具桥接及结果落库。
 */
@Component
public class RunExecutor {

    private static final Logger log = LoggerFactory.getLogger(RunExecutor.class);

    private final RunMapper runMapper;
    private final RunToolCallMapper runToolCallMapper;
    private final SessionMapper sessionMapper;
    private final ConversationMessageMapper conversationMessageMapper;
    private final ExecutionMessageWriter executionMessageWriter;
    private final ModelProfileService modelProfileService;
    private final OpenAiStreamingClient llmClient;
    private final ToolExecutionBridge toolBridge;
    private final ToolRoundCoordinator toolRoundCoordinator;
    private final RunEventPublisher eventPublisher;
    private final AutoTitleService autoTitleService;
    private final Clock clock;
    private final Duration cancelPollInterval;
    private final SubagentRunCoordinator subagentRunCoordinator;
    private final RunContextAssembler contextAssembler;
    private final RunReasoningService reasoningService;
    private final ToolRetryPolicy toolRetryPolicy;
    private final TransactionTemplate transactionTemplate;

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
            ToolRoundCoordinator toolRoundCoordinator,
            RunEventPublisher eventPublisher,
            AutoTitleService autoTitleService,
            Clock clock,
            AthenaProperties properties,
            SubagentRunCoordinator subagentRunCoordinator,
            RunContextAssembler contextAssembler,
            RunReasoningService reasoningService,
            TransactionTemplate transactionTemplate) {
        this.runMapper = runMapper;
        this.runToolCallMapper = runToolCallMapper;
        this.sessionMapper = sessionMapper;
        this.conversationMessageMapper = conversationMessageMapper;
        this.executionMessageWriter = executionMessageWriter;
        this.modelProfileService = modelProfileService;
        this.llmClient = llmClient;
        this.toolBridge = toolBridge;
        this.toolRoundCoordinator = toolRoundCoordinator;
        this.eventPublisher = eventPublisher;
        this.autoTitleService = autoTitleService;
        this.clock = clock;
        this.cancelPollInterval = resolveCancelPollInterval(properties);
        this.subagentRunCoordinator = subagentRunCoordinator;
        this.contextAssembler = contextAssembler;
        this.reasoningService = reasoningService;
        this.toolRetryPolicy = ToolRetryPolicy.from(properties);
        this.transactionTemplate = transactionTemplate;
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
                    RunEventType.RUN_STARTED,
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
                    .resolveRuntimeCredentials(run.getModelProfileId());
            SessionEntity session = subagentRun ? null : sessionMapper.selectById(sessionId);

            if (epoch > 1L) {
                subagentRunCoordinator.recoverInterruptedTools(run, epoch);
            }

            List<RunToolCallEntity> approvedPending = runToolCallMapper.selectApprovedCalls(runId);
            if (!approvedPending.isEmpty()) {
                ToolRoundOutcome approvedOutcome = toolRoundCoordinator.executeApprovedTools(run, approvedPending,
                        toolOptions);
                if (approvedOutcome == ToolRoundOutcome.CANCELLED) {
                    markCancelled(run);
                    return;
                }
                if (approvedOutcome == ToolRoundOutcome.WAITING_FOR_SUBAGENTS
                        || approvedOutcome == ToolRoundOutcome.LEASE_LOST) {
                    return;
                }
            }

            // Worker 崩溃恢复兜底：若存在已前置派发但尚未收敛的 executing 子智能体委派或活跃子 Run，先执行汇合判定
            List<RunToolCallEntity> executingDispatches = runToolCallMapper.selectExecutingDispatchCalls(runId);
            boolean hasExecutingDispatches = executingDispatches != null && !executingDispatches.isEmpty();
            if (hasExecutingDispatches || runMapper.countActiveChildrenByParentRunId(runId) > 0L) {
                List<String> executingCallIds = hasExecutingDispatches
                        ? executingDispatches.stream()
                                .map(RunToolCallEntity::getProtocolToolCallId)
                                .filter(Objects::nonNull)
                                .toList()
                        : List.of();
                FinalizeDispatchOutcome recoveryOutcome = subagentRunCoordinator.suspendParentOrCollectCompleted(
                        run, epoch, executingCallIds, List.of());
                if (recoveryOutcome == null
                        || recoveryOutcome.status() == FinalizeDispatchStatus.LEASE_LOST_OR_CANCELLED) {
                    if (isRunOrParentCancelled(run)) {
                        subagentRunCoordinator.cascadeCancelChildren(run, clock.instant());
                        markCancelled(run);
                    }
                    return;
                }
                if (recoveryOutcome.status() == FinalizeDispatchStatus.SUSPENDED) {
                    return;
                }
            }

            List<Map<String, Object>> tools = toolBridge.listToolsForRun(run, toolOptions);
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
                    tools, contextAssembler.getTokenCounter(), modelProfile.tokenizerEncoding().value());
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
                Boolean parallelToolCalls = tools != null && !tools.isEmpty()
                        && modelProfile.supportsParallelToolCalls()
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
                ToolRoundOutcome roundOutcome = toolRoundCoordinator.executeRound(
                        run, result, messages, round, toolOptions, circuitBreaker);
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

    private boolean isRunOrParentCancelled(RunEntity run) {
        if (isCancellingOrCancelled(run.getId())) {
            return true;
        }
        if (!isSubagentRun(run) || run.getParentRunId() == null) {
            return false;
        }
        RunStatus parentStatus = runMapper.selectStatusById(run.getParentRunId());
        return parentStatus == RunStatus.FAILED
                || parentStatus == RunStatus.CANCELLING
                || parentStatus == RunStatus.CANCELLED;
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
            convMsg.setRole(ConversationMessageRole.ASSISTANT);
            convMsg.setStatus(ConversationMessageStatus.COMPLETED);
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
                        "response_message_id",
                        assistantMsgId)
                : Map.of("run_id", runId, "status", RunModels.STATUS_COMPLETED);
        eventPublisher.publish(runId, sessionId, RunEventType.RUN_COMPLETED, completedPayload);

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
                        run.getOwnerId(), sessionId, run.getModelProfileId(), userText);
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
                RunEventType.RUN_CANCELLED,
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
        boolean marked = Boolean.TRUE.equals(transactionTemplate.execute(status -> {
            int updated = runMapper.markFailedIfOwner(
                    run.getId(), run.getWorkerId(), epoch, safeCode, now);
            if (updated > 0 && !isSubagentRun(run)) {
                subagentRunCoordinator.stopChildrenAfterParentFailure(run, now);
            }
            return updated > 0;
        }));
        if (!marked) {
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
                RunEventType.RUN_FAILED,
                Map.of(
                        "run_id",
                        run.getId(),
                        "status",
                        RunModels.STATUS_FAILED,
                        "error_code",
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
        RunStatus status = runMapper.selectStatusById(runId);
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
                        RunEventType.CONTEXT_COMPRESSION_STARTED,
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
                        RunEventType.CONTEXT_COMPRESSION_COMPLETED,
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
