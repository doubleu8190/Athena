package com.athena.run.worker;

import com.athena.config.properties.LlmProperties;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.config.properties.ToolProperties;
import com.athena.llm.client.OpenAiStreamingClient;
import com.athena.llm.client.OpenAiStreamingClient.ChatCompletionRequest;
import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.llm.client.OpenAiStreamingClient.LlmClientException;
import com.athena.llm.client.OpenAiStreamingClient.StreamListener;
import com.athena.llm.client.OpenAiStreamingClient.StreamResult;
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.service.ModelProfileService;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.service.ExecutionMessageWriter;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunEventType;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels;
import com.athena.run.service.AutoTitleService;
import com.athena.run.service.RunEventPublisher;
import com.athena.run.service.RunReasoningService;
import com.athena.run.worker.RunContextAssembler.AssembledContext;
import com.athena.run.worker.RunContextAssembler.CompressionEventListener;
import com.athena.run.worker.RunFinalizationSupport.UsageAccumulator;
import com.athena.run.worker.SubagentRunCoordinator.FinalizeDispatchOutcome;
import com.athena.run.worker.SubagentRunCoordinator.FinalizeDispatchStatus;
import com.athena.run.worker.ToolRoundCoordinator.ToolRoundOutcome;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.tool.runtime.ToolExecutionBridge;
import com.athena.tool.runtime.ToolOptions;
import com.athena.tool.runtime.ToolRetryPolicy;
import com.athena.web.DomainException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Run 单次异步执行引擎：组装系统提示词、上下文预算检查与压缩、OpenAI 流式推流、工具桥接及结果落库。
 */
@Component
public class RunExecutor {

    private static final Logger log = LoggerFactory.getLogger(RunExecutor.class);

    private final RunMapper runMapper;
    private final RunToolCallMapper runToolCallMapper;
    private final SessionMapper sessionMapper;
    private final ModelProfileService modelProfileService;
    private final OpenAiStreamingClient llmClient;
    private final ToolExecutionBridge toolBridge;
    private final ToolRoundCoordinator toolRoundCoordinator;
    private final RunEventPublisher eventPublisher;
    private final Clock clock;
    private final Duration cancelPollInterval;
    private final LlmProperties llmProperties;
    private final SubagentRunCoordinator subagentRunCoordinator;
    private final RunContextAssembler contextAssembler;
    private final RunReasoningService reasoningService;
    private final ToolRetryPolicy toolRetryPolicy;
    private final RunFinalizationSupport finalizationSupport;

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
            RunWorkerProperties runWorkerProperties,
            LlmProperties llmProperties,
            ToolProperties toolProperties,
            SubagentRunCoordinator subagentRunCoordinator,
            RunContextAssembler contextAssembler,
            RunReasoningService reasoningService,
            TransactionTemplate transactionTemplate) {
        this.runMapper = runMapper;
        this.runToolCallMapper = runToolCallMapper;
        this.sessionMapper = sessionMapper;
        this.modelProfileService = modelProfileService;
        this.llmClient = llmClient;
        this.toolBridge = toolBridge;
        this.toolRoundCoordinator = toolRoundCoordinator;
        this.eventPublisher = eventPublisher;
        this.clock = clock;
        this.llmProperties = llmProperties != null ? llmProperties : new LlmProperties();
        this.cancelPollInterval = resolveCancelPollInterval(runWorkerProperties, this.llmProperties);
        this.subagentRunCoordinator = subagentRunCoordinator;
        this.contextAssembler = contextAssembler;
        this.reasoningService = reasoningService;
        this.toolRetryPolicy = ToolRetryPolicy.from(toolProperties);
        this.finalizationSupport = new RunFinalizationSupport(
                runMapper, sessionMapper, conversationMessageMapper, executionMessageWriter,
                eventPublisher, autoTitleService, clock, subagentRunCoordinator,
                contextAssembler, transactionTemplate);
    }

    private static Duration resolveCancelPollInterval(
            RunWorkerProperties runWorkerProperties, LlmProperties llmProperties) {
        if (runWorkerProperties != null) {
            return runWorkerProperties.resolveCancelPollInterval();
        }
        return (llmProperties != null ? llmProperties : new LlmProperties()).resolveCancelPollInterval();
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

    @SuppressWarnings("null")
    public void execute(RunEntity run, boolean streamAllowed, RunExecutionOptions options) {
        ExecutionState state = ExecutionState.create(run, streamAllowed);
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

            List<Map<String, Object>> tools = toolBridge.listToolsForRun(RunEntityToolRunResolver.from(run),
                    options.tools());
            CompressionEventListener compressionListener = finalizationSupport.buildCompressionEventListener(run,
                    state.subagentRun);
            boolean hasRecallTool = MidRunContextCompactor.hasGetToolCallResultTool(tools);

            // 优先复用挂起前缓存的上下文快照并增量拼接，未命中时回退全量构建
            AssembledContext assembled = contextAssembler.assembleInitialContext(
                    run,
                    modelProfile,
                    session,
                    options.prompts(),
                    tools,
                    compressionListener,
                    hasRecallTool);
            int toolsTokens = ContextBudgetCalculator.countToolsTokens(
                    tools, contextAssembler.getTokenCounter(), modelProfile.tokenizerEncoding().value());
            LlmCompressionPolicyVersionEntity compressionPolicy = contextAssembler.getModelProfileService() != null
                    ? contextAssembler.getModelProfileService()
                            .getCompressionPolicyEntity(run.getCompressionPolicyVersionId())
                    : null;
            ToolFailureCircuitBreaker circuitBreaker = ToolFailureCircuitBreaker.from(toolRetryPolicy);

            LoopContext loopCtx = new LoopContext(
                    run,
                    modelProfile,
                    compressionPolicy,
                    assembled.messages(),
                    assembled.executionPrefixEndIndex(),
                    tools,
                    toolsTokens,
                    hasRecallTool,
                    compressionListener,
                    circuitBreaker,
                    options);
            LoopOutcome outcome = runLlmRounds(loopCtx, state);
            if (outcome.aborted()) {
                return;
            }
            if (finalizationSupport.isRunOrParentCancelled(run)) {
                finalizationSupport.flushUsageIfDirtySafely(run, state.workerId, state.epoch, state.usage);
                finalizationSupport.markCancelled(run);
                return;
            }
            if (!outcome.completedWithAnswer()) {
                log.warn(
                        "run_max_llm_requests_exceeded run_id={} used={} max={}",
                        state.runId,
                        state.usedRounds,
                        state.maxRounds);
                finalizationSupport.flushUsageIfDirtySafely(run, state.workerId, state.epoch, state.usage);
                finalizationSupport.markFailed(run, RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED);
                return;
            }

            // 落库助手最终回复到 conversation_messages（仅主 Run）与 execution_messages
            finalizationSupport.completeRunWithAnswer(run, session, outcome.finalAnswerText(), state.usage);
        } catch (LlmClientException e) {
            handleLlmClientException(run, state, e);
        } catch (DomainException de) {
            flushAfterException(run, state);
            log.warn("run_domain_failed run_id={} code={}", state.runId, de.getCode());
            finalizationSupport.markFailed(run, de.getCode());
        } catch (Exception e) {
            flushAfterException(run, state);
            log.error("run_execution_unexpected_error run_id={}", state.runId, e);
            finalizationSupport.markFailed(run, "run_execution_failed");
        }
    }

    private boolean checkEntryGuards(RunEntity run, ExecutionState state) {
        if (finalizationSupport.isRunOrParentCancelled(run)) {
            finalizationSupport.markCancelled(run);
            return false;
        }
        if (state.remainingRounds <= 0) {
            log.warn(
                    "run_max_llm_requests_exceeded_on_resume run_id={} used={} max={}",
                    state.runId,
                    state.usedRounds,
                    state.maxRounds);
            finalizationSupport.markFailed(run, RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED);
            return false;
        }
        if (state.subagentRun) {
            subagentRunCoordinator.notifyParentSubagentStatusChanged(run, RunModels.STATUS_RUNNING);
        }
        return true;
    }

    @SuppressWarnings("null")
    private boolean recoverPendingStateBeforeLoop(
            RunEntity run, ExecutionState state, ToolOptions toolOptions) {
        if (state.epoch > 1L) {
            subagentRunCoordinator.recoverInterruptedTools(run, state.epoch);
        }

        List<RunToolCallEntity> approvedPending = runToolCallMapper.selectApprovedCalls(state.runId);
        if (!approvedPending.isEmpty()) {
            ToolRoundOutcome approvedOutcome = toolRoundCoordinator.executeApprovedTools(run, approvedPending,
                    toolOptions);
            if (approvedOutcome == ToolRoundOutcome.CANCELLED) {
                finalizationSupport.markCancelled(run);
                return false;
            }
            if (approvedOutcome == ToolRoundOutcome.WAITING_FOR_SUBAGENTS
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
            if (finalizationSupport.isRunOrParentCancelled(run)) {
                subagentRunCoordinator.cascadeCancelChildren(run, clock.instant());
                finalizationSupport.markCancelled(run);
            }
            return false;
        }
        return recoveryOutcome.status() != FinalizeDispatchStatus.SUSPENDED;
    }

    private LoopOutcome runLlmRounds(LoopContext ctx, ExecutionState state) {
        for (int i = 0; i < state.remainingRounds; i++) {
            int round = (int) state.usedRounds;
            if (finalizationSupport.isRunOrParentCancelled(ctx.run)) {
                finalizationSupport.flushUsageIfDirtySafely(
                        ctx.run, state.workerId, state.epoch, state.usage);
                finalizationSupport.markCancelled(ctx.run);
                return LoopOutcome.abortedOutcome();
            }

            // 高水位检查并按需执行 Run 内 Microcompact -> Autocompact -> 统一兜底
            MidRunContextCompactor.compactIfNeeded(
                    ctx.run,
                    ctx.modelProfile,
                    ctx.compressionPolicy,
                    llmProperties,
                    ctx.messages,
                    ctx.executionPrefixEndIndex,
                    ctx.tools,
                    ctx.toolsTokens,
                    contextAssembler.getTokenCounter(),
                    contextAssembler,
                    ctx.compressionListener);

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

            StreamResult result = streamLlmRound(ctx, state, round);
            state.usage.record(result.usage());
            ctx.run.setUsage(state.usage.toRunUsage());

            // 在任何工具调用、挂起或终态之前保存已结束的主 Run 思考轮次。
            if (!saveReasoningIfPresent(ctx.run, state, round, result.reasoningContent())) {
                return LoopOutcome.abortedOutcome();
            }
            if (result.toolCalls() == null || result.toolCalls().isEmpty()) {
                return LoopOutcome.answered(result.content() != null ? result.content() : "");
            }

            if (!handleToolCallsAfterLlmRound(ctx, state, round, result)) {
                return LoopOutcome.abortedOutcome();
            }
        }
        return LoopOutcome.exhausted();
    }

    private StreamResult streamLlmRound(LoopContext ctx, ExecutionState state, int round) {
        var modelOptions = ctx.options.model();
        int readTimeoutSec = Math.max(1, ctx.modelProfile.requestTimeoutSeconds());
        int totalTimeoutSec = resolveStreamTotalTimeoutSeconds(ctx.run, ctx.modelProfile);
        boolean hasTools = ctx.tools != null && !ctx.tools.isEmpty();
        Boolean parallelToolCalls = hasTools && ctx.modelProfile.supportsParallelToolCalls()
                ? Boolean.TRUE
                : null;
        ChatCompletionRequest req = new ChatCompletionRequest(
                ctx.messages,
                ctx.tools,
                hasTools ? "auto" : null,
                modelOptions.maxTokens() != null
                        ? modelOptions.maxTokens()
                        : ctx.modelProfile.maxOutputTokens(),
                modelOptions.temperature() != null
                        ? modelOptions.temperature()
                        : ctx.modelProfile.temperature(),
                readTimeoutSec,
                totalTimeoutSec,
                modelOptions.topP(),
                modelOptions.reasoningEffort(),
                parallelToolCalls);

        StreamListener listener = buildStreamListener(state, round);
        state.llmCallInFlight = true;
        StreamResult result = llmClient.stream(
                ctx.modelProfile,
                req,
                listener,
                () -> finalizationSupport.isRunOrParentCancelled(ctx.run),
                cancelPollInterval);
        state.llmCallInFlight = false;
        return result;
    }

    private StreamListener buildStreamListener(ExecutionState state, int round) {
        if (state.subagentRun || !state.streamAllowed) {
            return new StreamListener() {
            };
        }
        return new StreamListener() {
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
        if (state.subagentRun || reasoningContent == null || reasoningContent.isBlank()) {
            return true;
        }
        if (reasoningService.saveRound(state.runId, state.workerId, state.epoch, round + 1, reasoningContent)) {
            return true;
        }
        if (finalizationSupport.isRunOrParentCancelled(run)) {
            finalizationSupport.flushUsageIfDirtySafely(run, state.workerId, state.epoch, state.usage);
            finalizationSupport.markCancelled(run);
        }
        return false;
    }

    private boolean handleToolCallsAfterLlmRound(
            LoopContext ctx, ExecutionState state, int round, StreamResult result) {
        // 非终态轮次（工具调用/挂起/触及上限）立即持久化累计用量，避免挂起或异常后丢失前段消耗
        if (!finalizationSupport.persistUsageCheckpoint(
                ctx.run, state.workerId, state.epoch, state.usage)) {
            return false;
        }
        if (state.usedRounds >= state.maxRounds) {
            log.warn(
                    "run_max_llm_requests_exceeded run_id={} used={} max={}",
                    state.runId,
                    state.usedRounds,
                    state.maxRounds);
            finalizationSupport.markFailed(ctx.run, RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED);
            return false;
        }
        if (!ctx.options.allowToolBatch().test(result.toolCalls().size())) {
            finalizationSupport.markFailed(ctx.run, "run_max_tool_calls_exceeded");
            return false;
        }

        ToolRoundOutcome roundOutcome = toolRoundCoordinator.executeRound(
                ctx.run,
                result,
                ctx.messages,
                round,
                ctx.options.tools(),
                ctx.circuitBreaker,
                ctx.hasRecallTool,
                ctx.executionPrefixEndIndex);
        if (roundOutcome == ToolRoundOutcome.WAITING_FOR_APPROVAL
                || roundOutcome == ToolRoundOutcome.WAITING_FOR_SUBAGENTS
                || roundOutcome == ToolRoundOutcome.LEASE_LOST) {
            return false;
        }
        if (roundOutcome == ToolRoundOutcome.CANCELLED) {
            finalizationSupport.markCancelled(ctx.run);
            return false;
        }
        return true;
    }

    private void handleLlmClientException(
            RunEntity run, ExecutionState state, LlmClientException e) {
        if ("llm_interrupted".equals(e.getErrorCode())) {
            // 在访问 DB 与 Redis 发布取消事件前必须先清除线程中断标志，避免 Lettuce/JDBC 触发二次中断异常而误走 markFailed
            Thread.interrupted();
            if (finalizationSupport.isRunOrParentCancelled(run)) {
                log.info("run_llm_cancelled_after_interrupt run_id={}", state.runId);
                flushAfterException(run, state);
                finalizationSupport.markCancelled(run);
            } else {
                // 非取消场景的中断（如心跳发现租约丢失并主动中断工作线程）：直接退出，严禁 markFailed 覆盖新 owner
                log.warn(
                        "run_llm_interrupted_abort run_id={} worker_id={} epoch={}",
                        state.runId,
                        state.workerId,
                        state.epoch);
            }
            return;
        }
        flushAfterException(run, state);
        if ("llm_cancelled".equals(e.getErrorCode())) {
            // 流中命中取消请求：按 owner 条件落库 cancelled 终态
            log.info("run_llm_cancelled run_id={} code={}", state.runId, e.getErrorCode());
            finalizationSupport.markCancelled(run);
            return;
        }
        log.warn("run_llm_failed run_id={} code={}", state.runId, e.getErrorCode());
        finalizationSupport.markFailed(run, e.getErrorCode());
    }

    private void flushAfterException(RunEntity run, ExecutionState state) {
        if (state.llmCallInFlight) {
            state.usage.markIncompleteIfRecorded();
            state.llmCallInFlight = false;
        }
        finalizationSupport.flushUsageIfDirtySafely(run, state.workerId, state.epoch, state.usage);
    }

    private int resolveStreamTotalTimeoutSeconds(RunEntity run, RuntimeModelProfile runtime) {
        int profileCap = Math.max(
                1, Math.max(runtime.requestTimeoutSeconds(), runtime.executionTimeoutSeconds()));
        if (run.getExecutionDeadlineAt() == null) {
            return profileCap;
        }
        long remainingSec = Duration.between(clock.instant(), run.getExecutionDeadlineAt()).getSeconds();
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

    private static long resolveUsedRounds(RunEntity run) {
        return run.getLlmRequestCount() != null ? Math.max(0L, run.getLlmRequestCount()) : 0L;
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
        long usedRounds;
        boolean llmCallInFlight;
        long deltaSequence;
        boolean streamOpen;

        private ExecutionState(
                RunEntity run, long usedRounds, int maxRounds, boolean streamAllowed) {
            this.runId = run.getId();
            this.sessionId = run.getSessionId();
            this.subagentRun = RunFinalizationSupport.isSubagentRun(run);
            this.workerId = run.getWorkerId();
            this.epoch = run.getExecutionEpoch() != null ? run.getExecutionEpoch() : 1L;
            this.usedRounds = usedRounds;
            this.maxRounds = maxRounds;
            this.remainingRounds = (int) Math.max(0L, maxRounds - usedRounds);
            this.usage = UsageAccumulator.fromRun(run, usedRounds);
            this.streamAllowed = streamAllowed;
            this.streamOpen = !this.subagentRun && streamAllowed;
        }

        static ExecutionState create(RunEntity run, boolean streamAllowed) {
            return new ExecutionState(run, resolveUsedRounds(run), resolveMaxRounds(run), streamAllowed);
        }
    }

    private record LoopContext(
            RunEntity run,
            RuntimeModelProfile modelProfile,
            LlmCompressionPolicyVersionEntity compressionPolicy,
            List<ChatMessage> messages,
            int executionPrefixEndIndex,
            List<Map<String, Object>> tools,
            int toolsTokens,
            boolean hasRecallTool,
            CompressionEventListener compressionListener,
            ToolFailureCircuitBreaker circuitBreaker,
            RunExecutionOptions options) {
    }

    private record LoopOutcome(boolean aborted, boolean completedWithAnswer, String finalAnswerText) {
        static LoopOutcome abortedOutcome() {
            return new LoopOutcome(true, false, "");
        }

        static LoopOutcome answered(String text) {
            return new LoopOutcome(false, true, text);
        }

        static LoopOutcome exhausted() {
            return new LoopOutcome(false, false, "");
        }
    }
}
