package com.athena.run.worker;

import com.athena.common.Ids;
import com.athena.common.execution.ExecutionControl;
import com.athena.common.execution.ExecutionStopReason;
import com.athena.config.properties.LlmProperties;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.config.properties.ToolProperties;
import com.athena.llm.client.LlmClient;
import com.athena.llm.client.LlmClientException;
import com.athena.llm.client.LlmMessage;
import com.athena.llm.client.LlmRequest;
import com.athena.llm.client.LlmRole;
import com.athena.llm.client.LlmStreamListener;
import com.athena.llm.client.LlmStreamResult;
import com.athena.llm.client.LlmToolChoice;
import com.athena.llm.client.LlmToolDefinition;
import com.athena.llm.client.LlmUsage;
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.service.ModelProfileService;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.enums.ConversationMessageRole;
import com.athena.message.enums.ConversationMessageStatus;
import com.athena.message.enums.ExecutionMessageRole;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.model.MessageModels;
import com.athena.message.model.MessagePart;
import com.athena.message.service.ExecutionMessageWriter;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunStatus;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels;
import com.athena.run.model.RunSnapshotModels.RunUsage;
import com.athena.run.service.AutoTitleService;
import com.athena.run.service.RunContextSnapshotStore;
import com.athena.run.service.RunEventPublisher;
import com.athena.run.service.RunReasoningService;
import com.athena.run.worker.RunContextAssembler.AssembledContext;
import com.athena.run.worker.RunContextAssembler.CompressionEventListener;
import com.athena.run.worker.SubagentRunCoordinator.FinalizeDispatchOutcome;
import com.athena.run.worker.SubagentRunCoordinator.FinalizeDispatchStatus;
import com.athena.run.worker.ToolRoundCoordinator.ToolRoundOutcome;
import com.athena.run.worker.compression.CompressionModels.MidRunCompressionState;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.tool.runtime.ToolExecutionBridge;
import com.athena.tool.runtime.ToolOptions;
import com.athena.tool.runtime.ToolRetryPolicy;
import com.athena.web.DomainException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Run 单次异步执行引擎：组装系统提示词、上下文预算检查与压缩、统一 LLM 流式推流、工具桥接及结果落库。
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
    private final LlmClient llmClient;
    private final ToolExecutionBridge toolBridge;
    private final ToolRoundCoordinator toolRoundCoordinator;
    private final RunEventPublisher eventPublisher;
    private final AutoTitleService autoTitleService;
    private final Clock clock;
    private final Duration cancelPollInterval;
    private final LlmProperties llmProperties;
    private final SubagentRunCoordinator subagentRunCoordinator;
    private final RunContextAssembler contextAssembler;
    private final RunReasoningService reasoningService;
    private final ToolRetryPolicy toolRetryPolicy;
    private final TransactionTemplate transactionTemplate;
    private final RunExecutionControlRegistry controlRegistry;

    public RunExecutor(
            RunMapper runMapper,
            RunToolCallMapper runToolCallMapper,
            SessionMapper sessionMapper,
            ConversationMessageMapper conversationMessageMapper,
            ExecutionMessageWriter executionMessageWriter,
            ModelProfileService modelProfileService,
            LlmClient llmClient,
            ToolExecutionBridge toolBridge,
            ToolRoundCoordinator toolRoundCoordinator,
            RunEventPublisher eventPublisher,
            AutoTitleService autoTitleService,
            Clock clock,
            RunWorkerProperties runWorkerProperties,
            LlmProperties llmProperties,
            ToolProperties toolProperties,
            SubagentRunCoordinator subagentRunCoordinator,
            RunContextAssembler contextAssembler,
            RunReasoningService reasoningService,
            TransactionTemplate transactionTemplate) {
        this(
                runMapper,
                runToolCallMapper,
                sessionMapper,
                conversationMessageMapper,
                executionMessageWriter,
                modelProfileService,
                llmClient,
                toolBridge,
                toolRoundCoordinator,
                eventPublisher,
                autoTitleService,
                clock,
                runWorkerProperties,
                llmProperties,
                toolProperties,
                subagentRunCoordinator,
                contextAssembler,
                reasoningService,
                transactionTemplate,
                null);
    }

    @Autowired
    public RunExecutor(
            RunMapper runMapper,
            RunToolCallMapper runToolCallMapper,
            SessionMapper sessionMapper,
            ConversationMessageMapper conversationMessageMapper,
            ExecutionMessageWriter executionMessageWriter,
            ModelProfileService modelProfileService,
            LlmClient llmClient,
            ToolExecutionBridge toolBridge,
            ToolRoundCoordinator toolRoundCoordinator,
            RunEventPublisher eventPublisher,
            AutoTitleService autoTitleService,
            Clock clock,
            RunWorkerProperties runWorkerProperties,
            LlmProperties llmProperties,
            ToolProperties toolProperties,
            SubagentRunCoordinator subagentRunCoordinator,
            RunContextAssembler contextAssembler,
            RunReasoningService reasoningService,
            TransactionTemplate transactionTemplate,
            @Nullable RunExecutionControlRegistry controlRegistry) {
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
        this.llmProperties = llmProperties != null ? llmProperties : LlmProperties.defaults();
        this.cancelPollInterval = RunWorkerProperties.resolveCancelPollInterval(
                runWorkerProperties, this.llmProperties);
        this.subagentRunCoordinator = subagentRunCoordinator;
        this.contextAssembler = contextAssembler;
        this.reasoningService = reasoningService;
        this.toolRetryPolicy = ToolRetryPolicy.from(toolProperties);
        this.transactionTemplate = transactionTemplate;
        this.controlRegistry = controlRegistry;
    }

    /**
     * Executes a claimed Run, with ephemeral streaming enabled only after
     * successful epoch registration.
     */
    public void execute(RunEntity run, boolean streamAllowed) {
        execute(run, streamAllowed, RunExecutionOptions.DEFAULT);
    }

    public void execute(RunEntity run, boolean streamAllowed, RunExecutionOptions options) {
        ExecutionControl control = controlRegistry != null
                ? controlRegistry.getOrNone(run.getId())
                : ExecutionControl.NONE;
        ExecutionState state = ExecutionState.create(run, streamAllowed, control);
        try {
            eventPublisher.publish(
                    state.runId,
                    state.sessionId,
                    RunEventType.RUN_STARTED,
                    Map.of("run_id", state.runId, "execution_epoch", state.epoch));

            if (!checkEntryGuards(run, state)) {
                return;
            }
            RuntimeModelProfile modelProfile = modelProfileService.resolveRuntimeCredentials(run.getModelProfileId());
            SessionEntity session = state.subagentRun ? null : sessionMapper.selectById(state.sessionId);

            if (!recoverPendingStateBeforeLoop(run, state, options.tools())) {
                return;
            }

            List<LlmToolDefinition> tools = RunContextAssembler.toToolDefinitions(
                    toolBridge.listToolsForRun(RunEntityToolRunResolver.from(run), options.tools()));
            CompressionEventListener compressionListener = buildCompressionEventListener(run, state.subagentRun);
            boolean hasRecallTool = MidRunContextCompactor.hasGetToolCallResultTool(tools);

            // 优先复用挂起前缓存的上下文快照并增量拼接，未命中时回退全量构建
            AssembledContext assembled = contextAssembler.assembleInitialContext(
                    run, modelProfile, session, options.prompts(), tools, compressionListener, hasRecallTool);
            state.midRunState = assembled.midRunState() != null
                    ? assembled.midRunState()
                    : MidRunCompressionState.empty();
            ToolFailureCircuitBreaker circuitBreaker = ToolFailureCircuitBreaker.from(toolRetryPolicy);
            MessageTokenCache messageTokenCache = new MessageTokenCache(
                    contextAssembler.getTokenCounter(), ContextBudgetCalculator.resolveEncoding(modelProfile));
            LoopContext loopCtx = new LoopContext(
                    run, modelProfile, assembled.compressionPolicy(), assembled.messages(),
                    assembled.executionPrefixEndIndex(), tools, assembled.toolsTokens(), hasRecallTool,
                    compressionListener, circuitBreaker, messageTokenCache, options);
            LoopOutcome outcome = runLlmRounds(loopCtx, state);
            if (outcome.aborted()) {
                return;
            }
            if (handleStopIfRequested(run, state, true)) {
                return;
            }
            if (!outcome.completedWithAnswer()) {
                if (outcome.errorCode() != null) {
                    log.warn(
                            "run_failed_without_answer run_id={} code={} used={} max={}",
                            state.runId,
                            outcome.errorCode(),
                            state.usedRounds,
                            state.maxRounds);
                    flushUsageIfDirtySafely(run, state.workerId, state.epoch, state.usage);
                    markFailed(run, outcome.errorCode());
                    return;
                }
                log.warn(
                        "run_max_llm_requests_exceeded run_id={} used={} max={}",
                        state.runId,
                        state.usedRounds,
                        state.maxRounds);
                flushUsageIfDirtySafely(run, state.workerId, state.epoch, state.usage);
                markFailed(run, RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED);
                return;
            }

            // 落库助手最终回复到 conversation_messages（仅主 Run）与 execution_messages
            completeRunWithAnswer(run, session, outcome.finalAnswerText(), state.usage);
        } catch (LlmClientException e) {
            handleLlmClientException(run, state, e);
        } catch (DomainException de) {
            if (state.control.isAbortedWithoutUserCancel()) {
                Thread.interrupted();
                log.warn(
                        "run_execution_aborted_without_cancel run_id={} worker_id={} epoch={} reason={}",
                        state.runId,
                        state.workerId,
                        state.epoch,
                        state.control.stopReason());
                return;
            }
            flushAfterException(run, state);
            log.warn("run_domain_failed run_id={} code={}", state.runId, de.getCode());
            markFailed(run, de.getCode());
        } catch (Exception e) {
            if (state.control.isAbortedWithoutUserCancel()) {
                Thread.interrupted();
                log.warn(
                        "run_execution_aborted_without_cancel run_id={} worker_id={} epoch={} reason={}",
                        state.runId,
                        state.workerId,
                        state.epoch,
                        state.control.stopReason());
                return;
            }
            flushAfterException(run, state);
            log.error("run_execution_unexpected_error run_id={}", state.runId, e);
            markFailed(run, "run_execution_failed");
        }
    }

    private ExecutionStopReason resolveStopReason(RunEntity run, ExecutionState state) {
        ExecutionStopReason reason = state.control.stopReason();
        if (reason != ExecutionStopReason.NONE) {
            return reason;
        }
        return runMapper.isRunOrParentCancelled(run)
                ? ExecutionStopReason.USER_CANCELLED
                : ExecutionStopReason.NONE;
    }

    private boolean handleStopIfRequested(RunEntity run, ExecutionState state, boolean flushUsage) {
        ExecutionStopReason reason = resolveStopReason(run, state);
        if (reason == ExecutionStopReason.NONE) {
            return false;
        }
        Thread.interrupted();
        if (reason == ExecutionStopReason.USER_CANCELLED) {
            if (flushUsage) {
                flushUsageIfDirtySafely(run, state.workerId, state.epoch, state.usage);
            }
            markCancelled(run);
            return true;
        }
        log.warn(
                "run_execution_aborted_without_cancel run_id={} worker_id={} epoch={} reason={}",
                state.runId,
                state.workerId,
                state.epoch,
                reason);
        return true;
    }

    private boolean checkEntryGuards(RunEntity run, ExecutionState state) {
        if (handleStopIfRequested(run, state, false)) {
            return false;
        }
        if (state.remainingRounds <= 0) {
            log.warn(
                    "run_max_llm_requests_exceeded_on_resume run_id={} used={} max={}",
                    state.runId,
                    state.usedRounds,
                    state.maxRounds);
            markFailed(run, RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED);
            return false;
        }
        if (state.subagentRun) {
            subagentRunCoordinator.notifyParentSubagentStatusChanged(run, RunStatus.RUNNING);
        }
        return true;
    }

    private boolean recoverPendingStateBeforeLoop(
            RunEntity run, ExecutionState state, ToolOptions toolOptions) {
        List<RunToolCallEntity> approvedPending = runToolCallMapper.selectApprovedCalls(state.runId);
        if (!approvedPending.isEmpty()) {
            ToolRoundOutcome approvedOutcome = toolRoundCoordinator.executeApprovedTools(run, approvedPending,
                    toolOptions);
            if (approvedOutcome == ToolRoundOutcome.CANCELLED) {
                markCancelled(run);
                return false;
            }
            if (approvedOutcome == ToolRoundOutcome.WAITING_FOR_INPUT
                    || approvedOutcome == ToolRoundOutcome.WAITING_FOR_SUBAGENTS
                    || approvedOutcome == ToolRoundOutcome.LEASE_LOST) {
                return false;
            }
        }

        // Worker 崩溃恢复兜底：若存在已前置派发但尚未收敛的 executing 子智能体委派或活跃子 Run，先执行汇合判定
        List<RunToolCallEntity> executingDispatches = runToolCallMapper.selectExecutingDispatchCalls(state.runId);
        boolean hasExecutingDispatches = executingDispatches != null && !executingDispatches.isEmpty();
        if (!hasExecutingDispatches && runMapper.countActiveChildrenByParentRunId(state.runId) <= 0L) {
            return true;
        }
        List<String> executingCallIds = hasExecutingDispatches
                ? executingDispatches.stream()
                        .map(RunToolCallEntity::getProtocolToolCallId)
                        .filter(Objects::nonNull)
                        .toList()
                : List.of();
        FinalizeDispatchOutcome recoveryOutcome = subagentRunCoordinator.suspendParentOrCollectCompleted(
                run, state.epoch, executingCallIds, List.of());
        if (recoveryOutcome == null
                || recoveryOutcome.status() == FinalizeDispatchStatus.LEASE_LOST_OR_CANCELLED) {
            if (runMapper.isRunOrParentCancelled(run)) {
                subagentRunCoordinator.cascadeCancelChildren(run, clock.instant());
                markCancelled(run);
            }
            return false;
        }
        return recoveryOutcome.status() != FinalizeDispatchStatus.SUSPENDED;
    }

    private LoopOutcome runLlmRounds(LoopContext ctx, ExecutionState state) {
        for (int i = 0; i < state.remainingRounds; i++) {
            int round = (int) state.usedRounds;
            if (handleStopIfRequested(ctx.run, state, true)) {
                return LoopOutcome.abortedOutcome();
            }

            // 高水位检查并按需执行 Run 内 Microcompact -> Autocompact -> 统一兜底
            state.midRunState = MidRunContextCompactor.compactIfNeeded(
                    ctx.run, ctx.modelProfile, ctx.compressionPolicy, llmProperties, ctx.messages,
                    ctx.executionPrefixEndIndex, ctx.tools, ctx.toolsTokens, contextAssembler.getTokenCounter(),
                    contextAssembler, ctx.compressionListener, state.midRunState, state.rawToolOutputs,
                    ctx.messageTokenCache);

            // 带 worker_id + execution_epoch 条件的局部 UPDATE，防止并发取消被覆盖或租约丢失后脑裂脏写
            int updatedCount = runMapper.incrementLlmRequestCountIfOwner(
                    state.runId, state.workerId, state.epoch, clock.instant());
            if (updatedCount == 0) {
                log.warn(
                        "run_lease_lost_or_cancelled_before_llm run_id={} worker_id={} epoch={}",
                        state.runId,
                        state.workerId,
                        state.epoch);
                return LoopOutcome.abortedOutcome();
            }
            state.usedRounds++;
            ctx.run.setLlmRequestCount(state.usedRounds);

            LlmStreamResult result = streamLlmRound(ctx, state, round);
            state.usage.record(result.usage());
            if (result.usage() != null && result.usage().cachedInputTokens() != null) {
                log.info(
                        "llm_prompt_cache_usage run_id={} round={} model={} input_tokens={} cached_input_tokens={} output_tokens={}",
                        state.runId,
                        round + 1,
                        ctx.modelProfile.model(),
                        result.usage().inputTokens(),
                        result.usage().cachedInputTokens(),
                        result.usage().outputTokens());
            }
            ctx.run.setUsage(state.usage.toRunUsage());

            // 在任何工具调用、挂起或终态之前保存已结束的主 Run 思考轮次。
            if (!saveReasoningIfPresent(ctx.run, state, round, result.reasoningContent())) {
                return LoopOutcome.abortedOutcome();
            }
            if (result.toolCalls() == null || result.toolCalls().isEmpty()) {
                String content = result.content() != null ? result.content() : "";
                if (!content.isBlank()) {
                    return LoopOutcome.answered(content);
                }
                if (!state.emptyResponseRetried && state.usedRounds < state.maxRounds) {
                    state.emptyResponseRetried = true;
                    log.warn("run_empty_response_retry run_id={} round={}", state.runId, round + 1);
                    ctx.messages.add(LlmMessage.ofText(
                            LlmRole.USER,
                            "上一轮未返回有效文本或工具调用。请根据已有上下文直接给出明确回复，或调用所需工具完成任务。"));
                    continue;
                }
                return LoopOutcome.failed("llm_empty_response");
            }

            if (!handleToolCallsAfterLlmRound(ctx, state, round, result)) {
                return LoopOutcome.abortedOutcome();
            }
        }
        return LoopOutcome.exhausted();
    }

    private LlmStreamResult streamLlmRound(LoopContext ctx, ExecutionState state, int round) {
        var modelOptions = ctx.options.model();
        int readTimeoutSec = Math.max(1, ctx.modelProfile.requestTimeoutSeconds());
        int totalTimeoutSec = resolveStreamTotalTimeoutSeconds(ctx.run, ctx.modelProfile, state);
        boolean hasTools = ctx.tools != null && !ctx.tools.isEmpty();
        Boolean parallelToolCalls = hasTools && ctx.modelProfile.supportsParallelToolCalls()
                ? Boolean.TRUE
                : null;
        String sessionId = ctx.run.getSessionId() != null && !ctx.run.getSessionId().isBlank()
                ? ctx.run.getSessionId()
                : ctx.run.getId();
        LlmRequest req = LlmRequest.builder()
                .messages(ctx.messages)
                .tools(ctx.tools)
                .toolChoice(hasTools ? LlmToolChoice.AUTO : null)
                .maxTokens(modelOptions.maxTokens() != null
                        ? modelOptions.maxTokens()
                        : ctx.modelProfile.maxOutputTokens())
                .temperature(modelOptions.temperature() != null
                        ? modelOptions.temperature()
                        : ctx.modelProfile.temperature())
                .topP(modelOptions.topP())
                .reasoningEffort(modelOptions.reasoningEffort())
                .parallelToolCalls(parallelToolCalls)
                .timeoutSeconds(readTimeoutSec)
                .totalTimeoutSeconds(totalTimeoutSec)
                .promptCacheKey(resolveEffectivePromptCacheKey(ctx.run, llmProperties))
                .sessionId(sessionId)
                .build();

        LlmStreamListener listener = buildStreamListener(state, round);
        state.llmCallInFlight = true;
        LlmStreamResult result = llmClient.stream(
                ctx.modelProfile,
                req,
                listener,
                state.control);
        state.llmCallInFlight = false;
        return result;
    }

    private LlmStreamListener buildStreamListener(ExecutionState state, int round) {
        if (!state.streamAllowed) {
            return new LlmStreamListener() {
            };
        }
        return new LlmStreamListener() {
            @Override
            public void onContentDelta(String delta) {
                if (!state.streamOpen || delta == null || delta.isEmpty()) {
                    return;
                }
                long seq = ++state.deltaSequence;
                if (!eventPublisher.publishEphemeral(
                        state.runId, state.epoch, round + 1, seq, "text_delta", delta)) {
                    state.streamOpen = false;
                }
            }

            @Override
            public void onReasoningDelta(String delta) {
                if (!state.streamOpen || delta == null || delta.isEmpty()) {
                    return;
                }
                long seq = ++state.deltaSequence;
                if (!eventPublisher.publishEphemeral(
                        state.runId, state.epoch, round + 1, seq, "reasoning_delta", delta)) {
                    state.streamOpen = false;
                }
            }
        };
    }

    private boolean saveReasoningIfPresent(
            RunEntity run, ExecutionState state, int round, String reasoningContent) {
        if (reasoningContent == null || reasoningContent.isBlank()) {
            return true;
        }
        if (reasoningService.saveRound(state.runId, state.workerId, state.epoch, round + 1, reasoningContent)) {
            if (state.subagentRun) {
                subagentRunCoordinator.notifyParentSubagentStatusChanged(run, run.getStatus());
            }
            return true;
        }
        if (runMapper.isRunOrParentCancelled(run)) {
            flushUsageIfDirtySafely(run, state.workerId, state.epoch, state.usage);
            markCancelled(run);
        }
        return false;
    }

    private boolean handleToolCallsAfterLlmRound(
            LoopContext ctx, ExecutionState state, int round, LlmStreamResult result) {
        // 非终态轮次（工具调用/挂起/触及上限）立即持久化累计用量，避免挂起或异常后丢失前段消耗
        if (!persistUsageCheckpoint(ctx.run, state.workerId, state.epoch, state.usage)) {
            return false;
        }
        if (state.usedRounds >= state.maxRounds) {
            log.warn(
                    "run_max_llm_requests_exceeded run_id={} used={} max={}",
                    state.runId,
                    state.usedRounds,
                    state.maxRounds);
            markFailed(ctx.run, RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED);
            return false;
        }
        if (!ctx.options.allowToolBatch().test(result.toolCalls().size())) {
            markFailed(ctx.run, "run_max_tool_calls_exceeded");
            return false;
        }

        ToolRoundOutcome roundOutcome = toolRoundCoordinator.executeRound(
                ctx.run, result, ctx.messages, round, ctx.options.tools(), ctx.circuitBreaker,
                ctx.hasRecallTool, ctx.executionPrefixEndIndex, state.midRunState, state.rawToolOutputs);
        if (roundOutcome == ToolRoundOutcome.WAITING_FOR_INPUT
                || roundOutcome == ToolRoundOutcome.WAITING_FOR_APPROVAL
                || roundOutcome == ToolRoundOutcome.WAITING_FOR_SUBAGENTS
                || roundOutcome == ToolRoundOutcome.LEASE_LOST) {
            return false;
        }
        if (roundOutcome == ToolRoundOutcome.CANCELLED) {
            markCancelled(ctx.run);
            return false;
        }
        return true;
    }

    private void handleLlmClientException(
            RunEntity run, ExecutionState state, LlmClientException e) {
        if ("llm_interrupted".equals(e.getErrorCode()) || "llm_cancelled".equals(e.getErrorCode())) {
            // 在访问 DB 与 Redis 发布取消事件前必须先清除线程中断标志，避免 Lettuce/JDBC 触发二次中断异常而误走 markFailed
            Thread.interrupted();
            ExecutionStopReason stopReason = resolveStopReason(run, state);
            if (stopReason == ExecutionStopReason.USER_CANCELLED) {
                log.info("run_llm_cancelled run_id={} code={}", state.runId, e.getErrorCode());
                flushAfterException(run, state);
                markCancelled(run);
            } else {
                // 非取消场景的中断（如心跳发现租约丢失、宽限期耗尽或停机排空）：直接退出，严禁覆写新 owner 状态
                log.warn(
                        "run_llm_interrupted_abort run_id={} worker_id={} epoch={} code={} reason={}",
                        state.runId,
                        state.workerId,
                        state.epoch,
                        e.getErrorCode(),
                        stopReason);
            }
            return;
        }
        flushAfterException(run, state);
        log.warn("run_llm_failed run_id={} code={}", state.runId, e.getErrorCode());
        markFailed(run, e.getErrorCode());
    }

    private void flushAfterException(RunEntity run, ExecutionState state) {
        if (state.llmCallInFlight) {
            state.usage.markIncompleteIfRecorded();
            state.llmCallInFlight = false;
        }
        flushUsageIfDirtySafely(run, state.workerId, state.epoch, state.usage);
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
            log.warn("run_usage_flush_failed run_id={} err={}", run.getId(), e.getMessage());
        }
    }

    private void completeRunWithAnswer(
            RunEntity run, SessionEntity session, String answerText, UsageAccumulator usage) {
        Instant now = clock.instant();
        String runId = run.getId();
        String sessionId = run.getSessionId();
        boolean subagentRun = run.isSubagent();
        List<MessagePart> parts = MessagePart.textParts(answerText);

        String assistantMsgId = subagentRun ? null : Ids.newId("msg");
        long epoch = run.effectiveEpoch(1L);
        RunUsage runUsage = usage.toRunUsage();
        boolean completed = Boolean.TRUE.equals(
                transactionTemplate.execute(
                        transaction -> persistCompletionInTransaction(
                                run, assistantMsgId, parts, runUsage, epoch, now)));
        if (!completed) {
            log.warn(
                    "run_lease_lost_or_cancelled_before_complete run_id={} worker_id={} epoch={}",
                    runId,
                    run.getWorkerId(),
                    epoch);
            return;
        }
        run.setUsage(runUsage);
        usage.markPersisted();
        deleteContextSnapshotSafely(runId);

        Map<String, Object> completedPayload = assistantMsgId != null
                ? Map.of(
                        "run_id",
                        runId,
                        "status",
                        RunStatus.COMPLETED,
                        "response_message_id",
                        assistantMsgId)
                : Map.of("run_id", runId, "status", RunStatus.COMPLETED);
        eventPublisher.publish(runId, sessionId, RunEventType.RUN_COMPLETED, completedPayload);

        eventPublisher.applyTerminalRetention(runId);
        if (subagentRun) {
            subagentRunCoordinator.onSubRunTerminal(
                    run, RunStatus.COMPLETED, answerText, null);
            return;
        }
        scheduleAutoTitleIfNeeded(run, session);
    }

    private void markCancelled(RunEntity run) {
        Instant now = clock.instant();
        long epoch = run.effectiveEpoch(1L);
        boolean marked = Boolean.TRUE.equals(transactionTemplate.execute(status -> {
            int updated = runMapper.markCancelledIfOwner(run.getId(), run.getWorkerId(), epoch, now);
            if (updated > 0) {
                runToolCallMapper.markExecutingRegularCallsUnknown(run.getId(), now);
            }
            return updated > 0;
        }));
        if (!marked) {
            log.warn(
                    "run_lease_lost_before_cancel run_id={} worker_id={} epoch={}",
                    run.getId(),
                    run.getWorkerId(),
                    epoch);
            return;
        }
        deleteContextSnapshotSafely(run.getId());
        eventPublisher.publish(
                run.getId(),
                run.getSessionId(),
                RunEventType.RUN_CANCELLED,
                Map.of("run_id", run.getId(), "status", RunStatus.CANCELLED));
        eventPublisher.applyTerminalRetention(run.getId());
        if (run.isSubagent()) {
            subagentRunCoordinator.onSubRunTerminal(
                    run, RunStatus.CANCELLED, null, "run_cancelled");
        }
    }

    private void markFailed(RunEntity run, String errorCode) {
        Instant now = clock.instant();
        String safeCode = errorCode != null ? errorCode : "run_execution_failed";
        long epoch = run.effectiveEpoch(1L);
        boolean marked = Boolean.TRUE.equals(transactionTemplate.execute(status -> {
            int updated = runMapper.markFailedIfOwner(
                    run.getId(), run.getWorkerId(), epoch, safeCode, now);
            if (updated > 0 && !run.isSubagent()) {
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
        deleteContextSnapshotSafely(run.getId());
        eventPublisher.publish(
                run.getId(),
                run.getSessionId(),
                RunEventType.RUN_FAILED,
                Map.of(
                        "run_id",
                        run.getId(),
                        "status",
                        RunStatus.FAILED,
                        "error_code",
                        safeCode));
        eventPublisher.applyTerminalRetention(run.getId());
        if (run.isSubagent()) {
            subagentRunCoordinator.onSubRunTerminal(run, RunStatus.FAILED, null, safeCode);
        }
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

    private boolean persistCompletionInTransaction(
            RunEntity run,
            String assistantMsgId,
            List<MessagePart> parts,
            RunUsage runUsage,
            long epoch,
            Instant now) {
        String runId = run.getId();
        String sessionId = run.getSessionId();
        SessionEntity lockedSession = assistantMsgId == null
                ? null
                : sessionMapper.selectActiveByIdAndOwnerForUpdate(sessionId, run.getOwnerId());
        int updated = runMapper.markCompletedIfOwner(
                runId, run.getWorkerId(), epoch, assistantMsgId, runUsage);
        if (updated == 0) {
            return false;
        }
        if (assistantMsgId != null) {
            insertAssistantConversationMessage(lockedSession, run, assistantMsgId, parts, now);
        }
        executionMessageWriter.writeParts(
                null, sessionId, runId, ExecutionMessageRole.ASSISTANT, parts, null, assistantMsgId, now);
        return true;
    }

    private void insertAssistantConversationMessage(
            SessionEntity lockedSession,
            RunEntity run,
            String assistantMsgId,
            List<MessagePart> parts,
            Instant now) {
        long nextConvSeq = (lockedSession != null && lockedSession.getLastMessageSequence() != null
                ? lockedSession.getLastMessageSequence()
                : 0L)
                + 1L;
        if (lockedSession != null) {
            lockedSession.setLastMessageSequence(nextConvSeq);
            lockedSession.setUpdatedAt(now);
            sessionMapper.updateById(lockedSession);
        }

        ConversationMessageEntity convMsg = new ConversationMessageEntity();
        convMsg.setId(assistantMsgId);
        convMsg.setSessionId(run.getSessionId());
        convMsg.setRole(ConversationMessageRole.ASSISTANT);
        convMsg.setStatus(ConversationMessageStatus.COMPLETED);
        convMsg.setSequence(nextConvSeq);
        convMsg.setParts(parts);
        convMsg.setReplyToMessageId(run.getTriggerMessageId());
        convMsg.setRunId(run.getId());
        convMsg.setContextTurnId(run.getTriggerMessageId());
        convMsg.setCreatedAt(now);
        convMsg.setCompletedAt(now);
        convMsg.setMetadata(Map.of());
        conversationMessageMapper.insert(convMsg);
    }

    private void scheduleAutoTitleIfNeeded(RunEntity run, SessionEntity session) {
        if (session == null || session.getTitle() != null) {
            return;
        }
        ConversationMessageEntity triggerMsg = conversationMessageMapper.selectById(run.getTriggerMessageId());
        if (triggerMsg != null) {
            String userText = MessageModels.extractText(triggerMsg.getParts());
            autoTitleService.scheduleAutoTitleIfEmpty(
                    run.getOwnerId(), run.getSessionId(), run.getModelProfileId(), userText);
        }
    }

    private void deleteContextSnapshotSafely(String runId) {
        RunContextSnapshotStore store = contextAssembler.getSnapshotStore();
        if (store != null) {
            store.delete(runId);
        }
    }

    private int resolveStreamTotalTimeoutSeconds(
            RunEntity run, RuntimeModelProfile runtime, ExecutionState state) {
        int profileCap = Math.max(
                1, Math.max(runtime.requestTimeoutSeconds(), runtime.executionTimeoutSeconds()));
        if (run.getExecutionDeadlineAt() == null) {
            return profileCap;
        }
        long remainingSec;
        if (run.getExecutionStartedAt() != null) {
            long totalBudgetSec = Duration.between(run.getExecutionStartedAt(), run.getExecutionDeadlineAt())
                    .getSeconds();
            long elapsedSec = TimeUnit.NANOSECONDS.toSeconds(Math.max(0L, System.nanoTime() - state.startedNanos));
            remainingSec = totalBudgetSec - elapsedSec;
        } else {
            remainingSec = Duration.between(clock.instant(), run.getExecutionDeadlineAt()).getSeconds();
        }
        long boundedRemaining = Math.max(1L, remainingSec);
        return (int) Math.min((long) profileCap, boundedRemaining);
    }

    private static int resolveMaxRounds(RunEntity run) {
        Integer configured = run.getMaxLlmRequests();
        if (configured == null || configured <= 0) {
            return RunModels.MAX_LLM_REQUESTS_PER_RUN;
        }
        return Math.min(configured, RunModels.MAX_LLM_REQUESTS_PER_RUN);
    }

    static String resolveEffectivePromptCacheKey(RunEntity run, LlmProperties llmProperties) {
        if (llmProperties == null || !llmProperties.promptCacheKeyEnabled()) {
            return null;
        }
        return resolvePromptCacheKey(run);
    }

    static String resolvePromptCacheKey(RunEntity run) {
        if (run == null) {
            return null;
        }
        String rawKey;
        if (!run.isSubagent()) {
            String promptVersionId = run.getMainPromptVersionId();
            String suffix = (promptVersionId != null && !promptVersionId.isBlank())
                    ? promptVersionId.strip()
                    : "default";
            rawKey = "athena:main:" + suffix;
        } else {
            String profileId = run.getSubagentProfileId();
            String slug = run.getSubagentSlug();
            String suffix;
            if (profileId != null && !profileId.isBlank()) {
                suffix = profileId.strip();
            } else if (slug != null && !slug.isBlank()) {
                suffix = slug.strip();
            } else {
                suffix = "default";
            }
            rawKey = "athena:subagent:" + suffix;
        }
        return rawKey.length() > 64 ? rawKey.substring(0, 64) : rawKey;
    }

    private static long resolveUsedRounds(RunEntity run) {
        return run.getLlmRequestCount() != null ? Math.max(0L, run.getLlmRequestCount()) : 0L;
    }

    static final class UsageAccumulator {

        private long inputTokens;
        private long outputTokens;
        private long cachedInputTokens;
        private boolean hasCachedInputTokens;
        private boolean complete;
        private boolean hasRecordedUsage;
        private boolean dirty;

        private UsageAccumulator(
                long inputTokens,
                long outputTokens,
                long cachedInputTokens,
                boolean hasCachedInputTokens,
                boolean complete,
                boolean hasRecordedUsage) {
            this.inputTokens = inputTokens;
            this.outputTokens = outputTokens;
            this.cachedInputTokens = cachedInputTokens;
            this.hasCachedInputTokens = hasCachedInputTokens;
            this.complete = complete;
            this.hasRecordedUsage = hasRecordedUsage;
            this.dirty = false;
        }

        static UsageAccumulator fromRun(RunEntity run, long usedRounds) {
            RunUsage persisted = run != null ? run.getUsage() : null;
            if (persisted == null || persisted.isEmpty()) {
                return new UsageAccumulator(0L, 0L, 0L, false, usedRounds == 0L, false);
            }
            boolean hasNumbers = persisted.inputTokens() != null && persisted.outputTokens() != null;
            long input = persisted.inputTokens() != null ? Math.max(0L, persisted.inputTokens()) : 0L;
            long output = persisted.outputTokens() != null ? Math.max(0L, persisted.outputTokens()) : 0L;
            boolean hasCached = persisted.cachedInputTokens() != null;
            long cached = hasCached ? Math.max(0L, persisted.cachedInputTokens()) : 0L;
            boolean complete = hasNumbers && Boolean.TRUE.equals(persisted.complete());
            return new UsageAccumulator(input, output, cached, hasCached, complete, true);
        }

        void record(LlmUsage usage) {
            if (usage != null && usage.isComplete()) {
                inputTokens += Math.max(0L, usage.inputTokens());
                outputTokens += Math.max(0L, usage.outputTokens());
            } else {
                complete = false;
            }
            if (usage != null && usage.cachedInputTokens() != null) {
                cachedInputTokens += Math.max(0L, usage.cachedInputTokens());
                hasCachedInputTokens = true;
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
            return RunUsage.of(
                    inputTokens,
                    outputTokens,
                    hasCachedInputTokens ? cachedInputTokens : null,
                    complete);
        }
    }

    private static final class ExecutionState {
        final String runId;
        final String sessionId;
        final boolean subagentRun;
        final String workerId;
        final long epoch;
        final int maxRounds;
        final int remainingRounds;
        final UsageAccumulator usage;
        final boolean streamAllowed;
        final ExecutionControl control;
        final long startedNanos = System.nanoTime();
        final Map<String, String> rawToolOutputs = new BoundedToolOutputMemory();
        MidRunCompressionState midRunState = MidRunCompressionState.empty();
        long usedRounds;
        boolean llmCallInFlight;
        long deltaSequence;
        boolean streamOpen;
        boolean emptyResponseRetried;

        private ExecutionState(
                RunEntity run,
                long usedRounds,
                int maxRounds,
                boolean streamAllowed,
                ExecutionControl control) {
            this.runId = run.getId();
            this.sessionId = run.getSessionId();
            this.subagentRun = run.isSubagent();
            this.workerId = run.getWorkerId();
            this.epoch = run.effectiveEpoch(1L);
            this.usedRounds = usedRounds;
            this.maxRounds = maxRounds;
            this.remainingRounds = (int) Math.max(0L, maxRounds - usedRounds);
            this.usage = UsageAccumulator.fromRun(run, usedRounds);
            this.streamAllowed = streamAllowed;
            this.streamOpen = streamAllowed;
            this.control = control != null ? control : ExecutionControl.NONE;
        }

        static ExecutionState create(RunEntity run, boolean streamAllowed, ExecutionControl control) {
            return new ExecutionState(
                    run, resolveUsedRounds(run), resolveMaxRounds(run), streamAllowed, control);
        }
    }

    private record LoopContext(
            RunEntity run,
            RuntimeModelProfile modelProfile,
            LlmCompressionPolicyVersionEntity compressionPolicy,
            List<LlmMessage> messages,
            int executionPrefixEndIndex,
            List<LlmToolDefinition> tools,
            int toolsTokens,
            boolean hasRecallTool,
            CompressionEventListener compressionListener,
            ToolFailureCircuitBreaker circuitBreaker,
            MessageTokenCache messageTokenCache,
            RunExecutionOptions options) {
    }

    private record LoopOutcome(boolean aborted, boolean completedWithAnswer, String finalAnswerText, String errorCode) {
        static LoopOutcome abortedOutcome() {
            return new LoopOutcome(true, false, "", null);
        }

        static LoopOutcome answered(String text) {
            return new LoopOutcome(false, true, text, null);
        }

        static LoopOutcome exhausted() {
            return new LoopOutcome(false, false, "", null);
        }

        static LoopOutcome failed(String errorCode) {
            return new LoopOutcome(false, false, "", errorCode);
        }
    }
}
