package com.athena.run.worker;

import com.athena.common.Ids;
import com.athena.config.properties.LlmProperties;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.file.service.SessionFileService;
import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.llm.client.OpenAiStreamingClient.MergedToolCall;
import com.athena.llm.client.OpenAiStreamingClient.StreamResult;
import com.athena.message.model.MessagePart;
import com.athena.message.model.MessagePart.OpenAiToolCall;
import com.athena.message.enums.ExecutionMessageRole;
import com.athena.message.service.ExecutionMessageWriter;
import com.athena.message.service.ExecutionMessageWriter.WrittenExecutionMessage;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.enums.ToolKind;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.service.RunContextSnapshotStore;
import com.athena.run.service.RunContextSnapshotStore.RunContextSnapshot;
import com.athena.run.service.RunEventPublisher;
import com.athena.run.worker.SubagentRunCoordinator.CompletedDispatchMessage;
import com.athena.run.worker.SubagentRunCoordinator.FinalizeDispatchOutcome;
import com.athena.run.worker.SubagentRunCoordinator.FinalizeDispatchStatus;
import com.athena.run.worker.SubagentRunCoordinator.PendingSubagentDispatch;
import com.athena.run.worker.SubagentRunCoordinator.PreDispatchOutcome;
import com.athena.run.worker.SubagentRunCoordinator.PreDispatchStatus;
import com.athena.run.worker.SubagentRunCoordinator.PreparedSubagentDispatch;
import com.athena.run.worker.SubagentRunCoordinator.RejectedDispatchMessage;
import com.athena.run.worker.compression.CompressionModels.MidRunCompressionState;
import com.athena.run.worker.compression.ToolOutputIngressSupport;
import com.athena.sandbox.SandboxToolExecutor;
import com.athena.subagent.model.SubagentModels;
import com.athena.tool.runtime.ToolExecutionBridge;
import com.athena.tool.runtime.ToolExecutionBridge.PreparedToolCall;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionContext;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.tool.runtime.ToolExecutionBridge.ToolInterceptTarget;
import com.athena.tool.runtime.ToolExecutionBridge.ToolInterceptor;
import com.athena.tool.runtime.ToolOptions;
import com.athena.tool.runtime.ToolRetryPolicy;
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
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 工具轮次协调器：负责预检分类、虚拟线程并发批处理、审批恢复、子智能体委派协同与统一落库。
 */
@Component
public class ToolRoundCoordinator {

    private static final Logger log = LoggerFactory.getLogger(ToolRoundCoordinator.class);

    public enum ToolRoundOutcome {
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
            PreparedToolCall prepared,
            boolean insertBeforeExecute) {
    }

    private record BatchExecutionResult(
            ToolRoundOutcome outcome, Map<Integer, ToolExecutionResult> resultsBySlot) {
    }

    private final RunMapper runMapper;
    private final RunToolCallMapper runToolCallMapper;
    private final ExecutionMessageWriter executionMessageWriter;
    private final ToolExecutionBridge toolBridge;
    private final RunEventPublisher eventPublisher;
    private final SubagentRunCoordinator subagentRunCoordinator;
    private final RunContextAssembler contextAssembler;
    private final RunContextSnapshotStore snapshotStore;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;
    private final Duration cancelPollInterval;
    private final int toolConcurrency;
    private final int maxToolResultContextChars;
    private final SessionFileService sessionFileService;
    private final BooleanSupplier sandboxAvailableSupplier;

    public ToolRoundCoordinator(
            RunMapper runMapper,
            RunToolCallMapper runToolCallMapper,
            ExecutionMessageWriter executionMessageWriter,
            ToolExecutionBridge toolBridge,
            RunEventPublisher eventPublisher,
            SubagentRunCoordinator subagentRunCoordinator,
            RunContextAssembler contextAssembler,
            @Nullable RunContextSnapshotStore snapshotStore,
            Clock clock,
            RunWorkerProperties runWorkerProperties,
            LlmProperties llmProperties,
            TransactionTemplate transactionTemplate,
            @Nullable SessionFileService sessionFileService,
            @Nullable SandboxToolExecutor sandboxToolExecutor) {
        this.runMapper = runMapper;
        this.runToolCallMapper = runToolCallMapper;
        this.executionMessageWriter = executionMessageWriter;
        this.toolBridge = toolBridge;
        this.eventPublisher = eventPublisher;
        this.subagentRunCoordinator = subagentRunCoordinator;
        this.contextAssembler = contextAssembler;
        this.snapshotStore = snapshotStore;
        this.clock = clock;
        this.transactionTemplate = transactionTemplate;
        this.cancelPollInterval = RunWorkerProperties.resolveCancelPollInterval(runWorkerProperties, llmProperties);
        this.toolConcurrency = resolveToolConcurrency(runWorkerProperties);
        int configuredChars = llmProperties != null
                ? llmProperties.maxToolResultContextChars()
                : MidRunContextCompactor.MAX_TOOL_RESULT_CONTEXT_CHARS;
        this.maxToolResultContextChars = configuredChars > 0
                ? configuredChars
                : MidRunContextCompactor.MAX_TOOL_RESULT_CONTEXT_CHARS;
        this.sessionFileService = sessionFileService;
        this.sandboxAvailableSupplier = sandboxToolExecutor != null ? sandboxToolExecutor::isAvailable : () -> false;
    }

    public ToolRoundOutcome executeRound(
            RunEntity run,
            StreamResult result,
            List<ChatMessage> messages,
            int round,
            ToolOptions options,
            ToolFailureCircuitBreaker circuitBreaker) {
        return executeRound(run, result, messages, round, options, circuitBreaker, true, 0, null, null);
    }

    public ToolRoundOutcome executeRound(
            RunEntity run,
            StreamResult result,
            List<ChatMessage> messages,
            int round,
            ToolOptions options,
            ToolFailureCircuitBreaker circuitBreaker,
            boolean hasRecallTool,
            int executionPrefixEndIndex,
            MidRunCompressionState midRunState,
            Map<String, String> rawToolOutputs) {
        long epoch = run.effectiveEpoch(1L);
        Instant now = clock.instant();

        WrittenExecutionMessage writtenCallMsg = recordAssistantToolCallsMessage(run, result, messages, epoch, now);
        if (writtenCallMsg == null) {
            return interruptedRound(run);
        }

        RoundStaging staging = new RoundStaging(
                result.toolCalls().size(),
                runToolCallMapper.selectMaxOrdinal(run.getId()) + 1L,
                writtenCallMsg.id(),
                writtenCallMsg.sequence(),
                epoch, round, now);
        ToolRoundOutcome classifyOutcome = classifyRoundToolCalls(
                run, result.toolCalls(), options, circuitBreaker, staging);
        if (classifyOutcome != null) {
            return classifyOutcome;
        }

        if (!staging.pendingApprovals.isEmpty()) {
            saveWaitingContextSnapshot(
                    run, epoch, staging.callMsgSeq, executionPrefixEndIndex, messages, midRunState);
            return suspendForToolApproval(
                    run, epoch, staging.pendingApprovals, staging.runnableTasks, staging.pendingSubagentDispatches);
        }

        return dispatchAndExecuteRound(
                run, messages, options, circuitBreaker, hasRecallTool,
                executionPrefixEndIndex, midRunState, rawToolOutputs, staging);
    }

    public ToolRoundOutcome executeApprovedTools(
            RunEntity run, List<RunToolCallEntity> approved, ToolOptions options) {
        long epoch = run.effectiveEpoch(1L);
        List<PendingSubagentDispatch> pendingSubagentDispatches = new ArrayList<>();
        List<RunnableToolTask> runnableTasks = new ArrayList<>();

        for (int i = 0; i < approved.size(); i++) {
            RunToolCallEntity entity = approved.get(i);
            if (runMapper.isRunOrParentCancelled(run)) {
                subagentRunCoordinator.cancelPendingDispatches(pendingSubagentDispatches);
                return ToolRoundOutcome.CANCELLED;
            }
            String argumentsJson = contextAssembler.resolveCallArgumentsJson(entity);
            if (isDispatchSubagentsCall(entity.getFunctionName(), entity.getToolId())) {
                ToolExecutionContext ctx = new ToolExecutionContext(
                        run.getId(), run.getSessionId(), run.getOwnerId(),
                        entity.getProtocolToolCallId(), entity.getFunctionName(),
                        argumentsJson, entity.getId(), options);
                PreparedToolCall prepared = toolBridge.prepareToolCall(RunEntityToolRunResolver.from(run), ctx);
                if (!stageSubagentDispatch(
                        run, entity, argumentsJson, prepared, false, null, pendingSubagentDispatches, options)) {
                    return interruptedRound(run);
                }
                continue;
            }
            runnableTasks.add(new RunnableToolTask(i, entity, entity.getFunctionName(), argumentsJson, null, false));
        }

        PreDispatchOutcome preDispatch = dispatchPendingSubagents(
                run, epoch, pendingSubagentDispatches, List.of(),
                "run_lease_lost_before_dispatch_subagents_after_approval");
        if (!pendingSubagentDispatches.isEmpty() && isPreDispatchAborted(preDispatch)) {
            return resolveAbortedPreDispatch(run, pendingSubagentDispatches);
        }
        boolean hasDispatchedSubagents = preDispatch != null && preDispatch.status() == PreDispatchStatus.DISPATCHED;

        BatchExecutionResult batchResult = executeToolBatch(run, runnableTasks, options);
        ToolRoundOutcome batchAbort = checkBatchAborted(
                run, batchResult.outcome(), hasDispatchedSubagents, pendingSubagentDispatches);
        if (batchAbort != null) {
            return batchAbort;
        }
        if (!hasDispatchedSubagents) {
            return ToolRoundOutcome.CONTINUE;
        }
        return finalizeApprovedSubagentDispatches(run, epoch, preDispatch);
    }

    private WrittenExecutionMessage recordAssistantToolCallsMessage(
            RunEntity run, StreamResult result, List<ChatMessage> messages, long epoch, Instant now) {
        List<OpenAiToolCall> toolCallItems = new ArrayList<>(result.toolCalls().size());
        List<Map<String, Object>> serializedToolCalls = new ArrayList<>(result.toolCalls().size());
        for (MergedToolCall tc : result.toolCalls()) {
            OpenAiToolCall item = OpenAiToolCall.function(tc.id(), tc.name(), tc.arguments());
            toolCallItems.add(item);
            serializedToolCalls.add(item.toMap());
        }

        WrittenExecutionMessage writtenCallMsg = transactionTemplate.execute(status -> {
            if (runMapper.lockActiveLeaseOwner(run.getId(), run.getWorkerId(), epoch) == null) {
                return null;
            }
            return executionMessageWriter.writePartsWithSequence(
                    null, run.getSessionId(), run.getId(), ExecutionMessageRole.ASSISTANT,
                    List.of(MessagePart.toolCalls(toolCallItems)), null, null, now);
        });
        if (writtenCallMsg != null) {
            messages.add(new ChatMessage(
                    "assistant", result.content() != null ? result.content() : "", null, serializedToolCalls));
        }
        return writtenCallMsg;
    }

    private ToolRoundOutcome classifyRoundToolCalls(
            RunEntity run,
            List<MergedToolCall> toolCalls,
            ToolOptions options,
            ToolFailureCircuitBreaker circuitBreaker,
            RoundStaging staging) {
        for (int i = 0; i < toolCalls.size(); i++) {
            MergedToolCall tc = toolCalls.get(i);
            if (runMapper.isRunOrParentCancelled(run)) {
                subagentRunCoordinator.cancelPendingDispatches(staging.pendingSubagentDispatches);
                return ToolRoundOutcome.CANCELLED;
            }
            ToolRoundOutcome itemOutcome = classifySingleToolCall(run, tc, i, options, circuitBreaker, staging);
            if (itemOutcome != null) {
                return itemOutcome;
            }
        }
        return null;
    }

    private ToolRoundOutcome classifySingleToolCall(
            RunEntity run,
            MergedToolCall tc,
            int slotIndex,
            ToolOptions options,
            ToolFailureCircuitBreaker circuitBreaker,
            RoundStaging staging) {
        var tripped = circuitBreaker.checkTripped(tc.name(), tc.arguments());
        if (tripped.isPresent()) {
            return recordCircuitTrippedCall(run, tc, slotIndex, tripped.get().message(), staging);
        }

        PreparedToolCall prepared = prepareToolCallOrFallback(run, tc, options);
        RunToolCallEntity entity = buildToolCallEntity(
                run.getId(), run.getSessionId(), tc.id(), staging.nextOrdinal++,
                prepared.toolId(), prepared.toolKind() != null ? prepared.toolKind() : "builtin",
                tc.name(), staging.epoch, staging.callMsgId, prepared.requiresApproval(),
                staging.round, prepared.safeSkillProjection());

        if (isDispatchSubagentsCall(tc.name(), prepared.toolId())) {
            return stageSubagentCallForSlot(run, entity, tc.arguments(), prepared, slotIndex, options, staging);
        }
        if (!prepared.isValid()) {
            circuitBreaker.recordFailure(tc.name(), tc.arguments());
            ToolExecutionResult failedRes = formatFailedResultForLlm(prepared.validationError());
            List<ChatMessage> immediateMsgs = new ArrayList<>(1);
            if (!persistImmediateToolResult(run, entity, failedRes, true, immediateMsgs)) {
                return interruptedRound(run);
            }
            staging.slotMessages[slotIndex] = immediateMsgs.get(0);
            return null;
        }
        if (prepared.requiresApproval()) {
            entity.setStatus(RunToolCallStatus.PENDING_APPROVAL);
            entity.setApprovalRequestedAt(staging.now);
            staging.pendingApprovals.add(entity);
            return null;
        }
        staging.runnableTasks.add(new RunnableToolTask(slotIndex, entity, tc.name(), tc.arguments(), prepared, true));
        return null;
    }

    private ToolRoundOutcome recordCircuitTrippedCall(
            RunEntity run, MergedToolCall tc, int slotIndex, String tripMessage, RoundStaging staging) {
        RunToolCallEntity trippedEntity = buildToolCallEntity(
                run.getId(), run.getSessionId(), tc.id(), staging.nextOrdinal++,
                null, "builtin", tc.name(), staging.epoch, staging.callMsgId, false, staging.round, null);
        String llmMsg = ToolRetryPolicy.formatStructuredErrorForLlm(
                "tool_retry_circuit_open", tripMessage, 1, false, true);
        Map<String, Object> outcome = ToolRetryPolicy.enrichOutcomeWithRetryMetadata(
                Map.of("status", "error", "summary", tripMessage, "truncated", false), 1, false, true);
        ToolExecutionResult circuitFailure = new ToolExecutionResult(
                false, llmMsg, "tool_retry_circuit_open", outcome, false);
        List<ChatMessage> immediateMsgs = new ArrayList<>(1);
        if (!persistImmediateToolResult(run, trippedEntity, circuitFailure, true, immediateMsgs)) {
            return interruptedRound(run);
        }
        staging.slotMessages[slotIndex] = immediateMsgs.get(0);
        return null;
    }

    private PreparedToolCall prepareToolCallOrFallback(
            RunEntity run, MergedToolCall tc, ToolOptions options) {
        ToolExecutionContext toolCtx = new ToolExecutionContext(
                run.getId(), run.getSessionId(), run.getOwnerId(),
                tc.id(), tc.name(), tc.arguments(), null, options);
        PreparedToolCall rawPrepared = toolBridge.prepareToolCall(RunEntityToolRunResolver.from(run), toolCtx);
        if (rawPrepared != null) {
            return rawPrepared;
        }
        return PreparedToolCall.ready(
                tc.name(), null, "builtin", false, false, ToolInterceptTarget.BUILTIN, Map.of(), null,
                (execCtx, timeout) -> ToolExecutionResult.error("tool_unavailable", "工具不可用。"));
    }

    private ToolRoundOutcome stageSubagentCallForSlot(
            RunEntity run,
            RunToolCallEntity entity,
            String argumentsJson,
            PreparedToolCall prepared,
            int slotIndex,
            ToolOptions options,
            RoundStaging staging) {
        List<ChatMessage> immediateMsgs = new ArrayList<>(1);
        int beforeCount = staging.pendingSubagentDispatches.size();
        if (!stageSubagentDispatch(
                run, entity, argumentsJson, prepared, true, immediateMsgs,
                staging.pendingSubagentDispatches, options)) {
            return interruptedRound(run);
        }
        if (!immediateMsgs.isEmpty()) {
            staging.slotMessages[slotIndex] = immediateMsgs.get(0);
        } else if (staging.pendingSubagentDispatches.size() > beforeCount) {
            staging.subagentSlotByToolCallId.put(entity.getProtocolToolCallId(), slotIndex);
        }
        return null;
    }

    @SuppressWarnings("null")
    private ToolRoundOutcome dispatchAndExecuteRound(
            RunEntity run,
            List<ChatMessage> messages,
            ToolOptions options,
            ToolFailureCircuitBreaker circuitBreaker,
            boolean hasRecallTool,
            int executionPrefixEndIndex,
            MidRunCompressionState midRunState,
            Map<String, String> rawToolOutputs,
            RoundStaging staging) {
        PreDispatchOutcome preDispatch = dispatchPendingSubagents(
                run, staging.epoch, staging.pendingSubagentDispatches,
                staging.runnableTasks.stream().map(RunnableToolTask::entity).toList(),
                "run_lease_lost_before_dispatch_subagents");
        if (!staging.pendingSubagentDispatches.isEmpty() && isPreDispatchAborted(preDispatch)) {
            return resolveAbortedPreDispatch(run, staging.pendingSubagentDispatches);
        }

        List<RunnableToolTask> tasksToRun = staging.runnableTasks;
        if (preDispatch != null) {
            for (RejectedDispatchMessage rejected : preDispatch.rejectedMessages()) {
                fillSubagentSlotMessage(
                        staging.slotMessages, staging.subagentSlotByToolCallId,
                        rejected.toolCallId(), rejected.outputText());
            }
            tasksToRun = staging.runnableTasks.stream()
                    .map(task -> new RunnableToolTask(
                            task.slotIndex(), task.entity(), task.functionName(),
                            task.argumentsJson(), task.prepared(), false))
                    .toList();
        }
        boolean hasDispatchedSubagents = preDispatch != null && preDispatch.status() == PreDispatchStatus.DISPATCHED;

        BatchExecutionResult batchResult = executeToolBatch(run, tasksToRun, options);
        ToolRoundOutcome batchAbort = checkBatchAborted(
                run, batchResult.outcome(), hasDispatchedSubagents, staging.pendingSubagentDispatches);
        if (batchAbort != null) {
            return batchAbort;
        }

        applyBatchResultsToSlots(
                run, tasksToRun, batchResult, circuitBreaker, hasRecallTool,
                rawToolOutputs, staging.slotMessages);

        if (hasDispatchedSubagents) {
            ToolRoundOutcome finalizeAbort = finalizeRoundSubagents(
                    run, staging.epoch, staging.callMsgSeq, executionPrefixEndIndex, messages,
                    preDispatch, staging.slotMessages, staging.subagentSlotByToolCallId, midRunState);
            if (finalizeAbort != null) {
                return finalizeAbort;
            }
        }

        for (ChatMessage msg : staging.slotMessages) {
            if (msg != null) {
                messages.add(msg);
            }
        }
        return ToolRoundOutcome.CONTINUE;
    }

    private void applyBatchResultsToSlots(
            RunEntity run,
            List<RunnableToolTask> tasks,
            BatchExecutionResult batchResult,
            ToolFailureCircuitBreaker circuitBreaker,
            boolean hasRecallTool,
            Map<String, String> rawToolOutputs,
            ChatMessage[] slotMessages) {
        for (RunnableToolTask task : tasks) {
            ToolExecutionResult toolRes = batchResult.resultsBySlot().get(task.slotIndex());
            if (toolRes == null) {
                continue;
            }
            if (toolRes.success()) {
                circuitBreaker.recordSuccess(task.functionName(), task.argumentsJson());
            } else if (isPermissionDeniedFailure(toolRes)) {
                circuitBreaker.recordPermissionDenied(task.functionName(), task.argumentsJson());
            } else {
                circuitBreaker.recordFailure(task.functionName(), task.argumentsJson());
            }
            String callId = task.entity().getProtocolToolCallId();
            if (rawToolOutputs != null && callId != null && toolRes.outputText() != null) {
                rawToolOutputs.put(callId, toolRes.outputText());
            }
            slotMessages[task.slotIndex()] = ChatMessage.ofToolResult(
                    callId,
                    formatToolResultForContext(run, task.entity(), toolRes.outputText(), hasRecallTool));
        }
    }

    private static boolean isPermissionDeniedFailure(ToolExecutionResult toolRes) {
        String code = toolRes.errorCode();
        if ("tool_permission_denied".equals(code)
                || "mcp_access_denied".equals(code)
                || "subagent_tool_forbidden".equals(code)
                || "PERMISSION_DENIED".equals(code)) {
            return true;
        }
        String text = toolRes.outputText();
        return text != null && text.contains("\"PERMISSION_DENIED\"");
    }

    private BatchExecutionResult executeToolBatch(
            RunEntity run, List<RunnableToolTask> tasks, ToolOptions options) {
        if (tasks.isEmpty()) {
            return new BatchExecutionResult(ToolRoundOutcome.CONTINUE, Map.of());
        }
        if (tasks.size() == 1 || toolConcurrency <= 1) {
            return executeSequentially(run, tasks, options);
        }
        return executeConcurrently(run, tasks, options);
    }

    private BatchExecutionResult executeSequentially(
            RunEntity run, List<RunnableToolTask> tasks, ToolOptions options) {
        Map<Integer, ToolExecutionResult> resultsBySlot = new LinkedHashMap<>(tasks.size());
        for (RunnableToolTask task : tasks) {
            if (runMapper.isRunOrParentCancelled(run)) {
                return new BatchExecutionResult(ToolRoundOutcome.CANCELLED, Map.of());
            }
            ToolExecutionResult singleRes = executeAndRecordToolCall(run, task, options, null);
            if (singleRes == null || Thread.currentThread().isInterrupted()) {
                Thread.interrupted();
                return new BatchExecutionResult(interruptedRound(run), Map.of());
            }
            resultsBySlot.put(task.slotIndex(), singleRes);
        }
        return new BatchExecutionResult(ToolRoundOutcome.CONTINUE, resultsBySlot);
    }

    private BatchExecutionResult executeConcurrently(
            RunEntity run, List<RunnableToolTask> tasks, ToolOptions options) {
        boolean suppressRealtime = RunEventPublisher.isRealtimeSuppressed();
        Semaphore concurrencyLimiter = new Semaphore(toolConcurrency);
        AtomicBoolean batchAborted = new AtomicBoolean(false);
        CountDownLatch doneLatch = new CountDownLatch(tasks.size());
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        List<Future<ToolExecutionResult>> futures = new ArrayList<>(tasks.size());
        try {
            for (RunnableToolTask task : tasks) {
                futures.add(
                        executor.submit(
                                () -> runConcurrentTask(
                                        run,
                                        task,
                                        options,
                                        suppressRealtime,
                                        concurrencyLimiter,
                                        batchAborted,
                                        doneLatch)));
            }

            long pollMs = Math.max(20L, cancelPollInterval.toMillis());
            while (!doneLatch.await(pollMs, TimeUnit.MILLISECONDS)) {
                if (runMapper.isRunOrParentCancelled(run)) {
                    abortBatch(batchAborted, futures, executor);
                    return new BatchExecutionResult(ToolRoundOutcome.CANCELLED, Map.of());
                }
            }
            return collectConcurrentResults(run, tasks, futures, batchAborted, executor);
        } catch (InterruptedException ie) {
            abortBatch(batchAborted, futures, executor);
            Thread.interrupted();
            return new BatchExecutionResult(interruptedRound(run), Map.of());
        } finally {
            if (!batchAborted.get()) {
                executor.shutdown();
            }
        }
    }

    private ToolExecutionResult runConcurrentTask(
            RunEntity run,
            RunnableToolTask task,
            ToolOptions options,
            boolean suppressRealtime,
            Semaphore concurrencyLimiter,
            AtomicBoolean batchAborted,
            CountDownLatch doneLatch) {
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
                if (runMapper.isRunOrParentCancelled(run)) {
                    batchAborted.set(true);
                    return null;
                }
                return executeAndRecordToolCall(run, task, options, batchAborted);
            } finally {
                concurrencyLimiter.release();
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            closeGuardQuietly(realtimeGuard);
            doneLatch.countDown();
        }
    }

    private BatchExecutionResult collectConcurrentResults(
            RunEntity run,
            List<RunnableToolTask> tasks,
            List<Future<ToolExecutionResult>> futures,
            AtomicBoolean batchAborted,
            ExecutorService executor)
            throws InterruptedException {
        Map<Integer, ToolExecutionResult> resultsBySlot = new LinkedHashMap<>(tasks.size());
        for (int i = 0; i < tasks.size(); i++) {
            RunnableToolTask task = tasks.get(i);
            try {
                ToolExecutionResult res = futures.get(i).get();
                if (res != null) {
                    resultsBySlot.put(task.slotIndex(), res);
                }
            } catch (ExecutionException ee) {
                abortBatch(batchAborted, futures, executor);
                throw new IllegalStateException("工具执行结果未能持久化", ee.getCause());
            }
        }
        if (resultsBySlot.size() != tasks.size()) {
            return new BatchExecutionResult(interruptedRound(run), Map.of());
        }
        return new BatchExecutionResult(ToolRoundOutcome.CONTINUE, resultsBySlot);
    }

    private ToolExecutionResult executeAndRecordToolCall(
            RunEntity run,
            RunnableToolTask task,
            ToolOptions options,
            AtomicBoolean batchAborted) {
        if (isAbortedOrInterrupted(batchAborted)) {
            return null;
        }
        RunToolCallEntity entity = task.entity();
        long epoch = run.effectiveEpoch(1L);
        if (!markToolExecuting(run, task, epoch, batchAborted)
                || isAbortedOrInterrupted(batchAborted)) {
            return null;
        }

        ToolExecutionResult rawRes = invokeToolBridge(run, task, options, batchAborted);
        if (isAbortedOrInterrupted(batchAborted)) {
            return null;
        }
        ToolExecutionResult toolRes = rawRes.success() ? rawRes : formatFailedResultForLlm(rawRes);
        return transactionTemplate.execute(status -> {
            if (runMapper.lockActiveLeaseOwner(run.getId(), run.getWorkerId(), epoch) == null) {
                return null;
            }
            persistToolResult(
                    run,
                    entity,
                    toolRes,
                    false,
                    !run.isSubagent() && (batchAborted == null || !batchAborted.get()));
            return toolRes;
        });
    }

    private boolean markToolExecuting(
            RunEntity run, RunnableToolTask task, long epoch, AtomicBoolean batchAborted) {
        RunToolCallEntity entity = task.entity();
        return Boolean.TRUE.equals(transactionTemplate.execute(status -> {
            if (runMapper.lockActiveLeaseOwner(run.getId(), run.getWorkerId(), epoch) == null) {
                return false;
            }
            entity.setStatus(RunToolCallStatus.EXECUTING);
            entity.setExecutionEpoch(epoch);
            entity.setStartedAt(clock.instant());
            if (task.insertBeforeExecute()) {
                runToolCallMapper.insert(entity);
            } else {
                runToolCallMapper.updateById(entity);
            }
            if (!run.isSubagent() && (batchAborted == null || !batchAborted.get())) {
                eventPublisher.publish(
                        run.getId(),
                        run.getSessionId(),
                        RunEventType.TOOL_CALL_STARTED,
                        buildToolCallEventPayload(run.getId(), entity, null));
            }
            return true;
        }));
    }

    private ToolExecutionResult invokeToolBridge(
            RunEntity run, RunnableToolTask task, ToolOptions options, AtomicBoolean batchAborted) {
        RunToolCallEntity entity = task.entity();
        ToolExecutionContext context = new ToolExecutionContext(
                run.getId(),
                run.getSessionId(),
                run.getOwnerId(),
                entity.getProtocolToolCallId(),
                entity.getFunctionName(),
                task.argumentsJson(),
                entity.getId(),
                options);
        try {
            return task.prepared() != null
                    ? toolBridge.executePreparedToolCall(task.prepared(), context)
                    : toolBridge.executeToolCall(RunEntityToolRunResolver.from(run), context);
        } catch (RuntimeException ex) {
            if (batchAborted == null) {
                throw ex;
            }
            log.warn(
                    "tool_parallel_execution_unexpected_error run_id={} tool_call_id={}",
                    run.getId(),
                    entity.getProtocolToolCallId(),
                    ex);
            return ToolExecutionResult.error("tool_execution_failed", "工具并行执行失败。");
        }
    }

    private String formatToolResultForContext(
            RunEntity run, RunToolCallEntity entity, String rawOutput, boolean hasRecallTool) {
        String recordId = entity != null ? entity.getId() : null;
        String protocolCallId = entity != null ? entity.getProtocolToolCallId() : null;
        boolean sandboxAvailable = sandboxAvailableSupplier.getAsBoolean();
        return ToolOutputIngressSupport.ingestForContext(
                sessionFileService,
                run != null ? run.getSessionId() : null,
                run != null ? run.getOwnerId() : null,
                recordId,
                protocolCallId,
                rawOutput,
                maxToolResultContextChars,
                hasRecallTool,
                sandboxAvailable).content();
    }

    private void saveWaitingContextSnapshot(
            RunEntity run,
            long epoch,
            long callMsgSeq,
            int executionPrefixEndIndex,
            List<ChatMessage> messages,
            MidRunCompressionState midRunState) {
        if (snapshotStore == null || callMsgSeq <= 0L || messages == null || messages.isEmpty()) {
            return;
        }
        snapshotStore.save(
                new RunContextSnapshot(
                        RunContextSnapshotStore.SCHEMA_VERSION,
                        run.getId(),
                        epoch,
                        run.getContextCutoffSequence(),
                        callMsgSeq,
                        Math.max(0, Math.min(executionPrefixEndIndex, messages.size())),
                        List.copyOf(messages),
                        clock.instant(),
                        midRunState));
    }

    private ToolRoundOutcome suspendForToolApproval(
            RunEntity run,
            long epoch,
            List<RunToolCallEntity> pendingApprovals,
            List<RunnableToolTask> deferredTools,
            List<PendingSubagentDispatch> deferredDispatches) {
        String runId = run.getId();
        boolean suspended = Boolean.TRUE.equals(transactionTemplate.execute(status -> {
            if (runMapper.markWaitingStatusIfOwner(
                    runId, run.getWorkerId(), epoch, RunStatus.WAITING_FOR_APPROVAL, clock.instant()) == 0) {
                return false;
            }
            pendingApprovals.forEach(runToolCallMapper::insert);
            for (RunnableToolTask task : deferredTools) {
                RunToolCallEntity call = task.entity();
                call.setStatus(RunToolCallStatus.APPROVED);
                runToolCallMapper.insert(call);
            }
            for (PendingSubagentDispatch dispatch : deferredDispatches) {
                RunToolCallEntity call = dispatch.toolCall();
                call.setStatus(RunToolCallStatus.APPROVED);
                runToolCallMapper.insert(call);
            }
            eventPublisher.publish(
                    runId,
                    run.getSessionId(),
                    RunEventType.RUN_WAITING_FOR_APPROVAL,
                    Map.of("run_id", runId, "status", RunStatus.WAITING_FOR_APPROVAL));
            return true;
        }));
        if (!suspended) {
            return runMapper.isRunOrParentCancelled(run)
                    ? ToolRoundOutcome.CANCELLED
                    : ToolRoundOutcome.LEASE_LOST;
        }
        if (run.isSubagent()) {
            subagentRunCoordinator.notifyParentSubagentStatusChanged(
                    run, RunStatus.WAITING_FOR_APPROVAL);
        } else {
            eventPublisher.applyTerminalRetention(runId);
        }
        return ToolRoundOutcome.WAITING_FOR_APPROVAL;
    }

    private boolean persistImmediateToolResult(
            RunEntity run,
            RunToolCallEntity entity,
            ToolExecutionResult result,
            boolean insert,
            List<ChatMessage> messages) {
        long epoch = run.effectiveEpoch(1L);
        boolean persisted = Boolean.TRUE.equals(transactionTemplate.execute(status -> {
            if (runMapper.lockActiveLeaseOwner(run.getId(), run.getWorkerId(), epoch) == null) {
                return false;
            }
            persistToolResult(run, entity, result, insert, false);
            return true;
        }));
        if (persisted && messages != null) {
            messages.add(
                    ChatMessage.ofToolResult(
                            entity.getProtocolToolCallId(),
                            formatToolResultForContext(run, entity, result.outputText(), true)));
        }
        return persisted;
    }

    private void persistToolResult(
            RunEntity run,
            RunToolCallEntity entity,
            ToolExecutionResult toolRes,
            boolean insertRecord,
            boolean publishEvent) {
        Instant finishedAt = clock.instant();
        if (entity.getStartedAt() == null) {
            entity.setStartedAt(finishedAt);
        }
        String resultMsgId = executionMessageWriter.writeToolResult(
                null,
                run.getSessionId(),
                run.getId(),
                entity.getProtocolToolCallId(),
                toolRes.outputText(),
                finishedAt);
        String finalStatus = toolRes.success() ? "completed" : "failed";
        entity.setResultMessageId(resultMsgId);
        entity.setFinishedAt(finishedAt);
        entity.setStatus(RunToolCallStatus.fromValue(finalStatus));
        entity.setErrorCode(toolRes.errorCode());
        entity.setOutcome(toolRes.outcome());
        entity.setMocked(toolRes.mocked());
        if (insertRecord) {
            runToolCallMapper.insert(entity);
        } else {
            runToolCallMapper.updateById(entity);
        }
        if (publishEvent) {
            eventPublisher.publish(
                    run.getId(),
                    run.getSessionId(),
                    RunEventType.TOOL_CALL_FINISHED,
                    buildToolCallEventPayload(run.getId(), entity, finalStatus));
        }
    }

    private PreDispatchOutcome dispatchPendingSubagents(
            RunEntity run,
            long epoch,
            List<PendingSubagentDispatch> pendingDispatches,
            List<RunToolCallEntity> siblingToolCalls,
            String leaseLostLogEvent) {
        if (pendingDispatches.isEmpty()) {
            return null;
        }
        PreDispatchOutcome preDispatch = subagentRunCoordinator.dispatchSubRuns(
                run, epoch, pendingDispatches, siblingToolCalls);
        if (isPreDispatchAborted(preDispatch) && !runMapper.isRunOrParentCancelled(run)) {
            log.warn(
                    "{} run_id={} worker_id={} epoch={}",
                    leaseLostLogEvent, run.getId(), run.getWorkerId(), epoch);
        }
        return preDispatch;
    }

    private ToolRoundOutcome resolveAbortedPreDispatch(
            RunEntity run, List<PendingSubagentDispatch> pendingDispatches) {
        if (runMapper.isRunOrParentCancelled(run)) {
            subagentRunCoordinator.cancelPendingDispatches(pendingDispatches);
            return ToolRoundOutcome.CANCELLED;
        }
        return ToolRoundOutcome.LEASE_LOST;
    }

    private ToolRoundOutcome checkBatchAborted(
            RunEntity run,
            ToolRoundOutcome batchOutcome,
            boolean hasDispatchedSubagents,
            List<PendingSubagentDispatch> pendingDispatches) {
        if (batchOutcome == ToolRoundOutcome.LEASE_LOST) {
            return ToolRoundOutcome.LEASE_LOST;
        }
        if (batchOutcome == ToolRoundOutcome.CANCELLED || runMapper.isRunOrParentCancelled(run)) {
            if (hasDispatchedSubagents) {
                subagentRunCoordinator.cascadeCancelChildren(run, clock.instant());
            } else {
                subagentRunCoordinator.cancelPendingDispatches(pendingDispatches);
            }
            return ToolRoundOutcome.CANCELLED;
        }
        return null;
    }

    private ToolRoundOutcome finalizeRoundSubagents(
            RunEntity run,
            long epoch,
            long callMsgSeq,
            int executionPrefixEndIndex,
            List<ChatMessage> messages,
            PreDispatchOutcome preDispatch,
            ChatMessage[] slotMessages,
            Map<String, Integer> subagentSlotByToolCallId,
            MidRunCompressionState midRunState) {
        saveWaitingContextSnapshot(run, epoch, callMsgSeq, executionPrefixEndIndex, messages, midRunState);
        FinalizeDispatchOutcome finalizeOutcome = subagentRunCoordinator.suspendParentOrCollectCompleted(
                run, epoch, preDispatch.dispatchedToolCallIds(), preDispatch.subRunIds());
        ToolRoundOutcome stopOutcome = resolveFinalizeStopOutcome(
                run, epoch, finalizeOutcome, "run_lease_lost_before_waiting_subagents");
        if (stopOutcome != null) {
            return stopOutcome;
        }
        for (CompletedDispatchMessage completed : finalizeOutcome.completedMessages()) {
            fillSubagentSlotMessage(
                    slotMessages, subagentSlotByToolCallId, completed.toolCallId(), completed.outputText());
        }
        return null;
    }

    private ToolRoundOutcome finalizeApprovedSubagentDispatches(
            RunEntity run, long epoch, PreDispatchOutcome preDispatch) {
        FinalizeDispatchOutcome finalizeOutcome = subagentRunCoordinator.suspendParentOrCollectCompleted(
                run, epoch, preDispatch.dispatchedToolCallIds(), preDispatch.subRunIds());
        ToolRoundOutcome stopOutcome = resolveFinalizeStopOutcome(
                run, epoch, finalizeOutcome, "run_lease_lost_before_waiting_subagents_after_approval");
        return stopOutcome != null ? stopOutcome : ToolRoundOutcome.CONTINUE;
    }

    private ToolRoundOutcome resolveFinalizeStopOutcome(
            RunEntity run, long epoch, FinalizeDispatchOutcome finalizeOutcome, String leaseLostLogEvent) {
        if (finalizeOutcome == null
                || finalizeOutcome.status() == FinalizeDispatchStatus.LEASE_LOST_OR_CANCELLED) {
            if (runMapper.isRunOrParentCancelled(run)) {
                subagentRunCoordinator.cascadeCancelChildren(run, clock.instant());
                return ToolRoundOutcome.CANCELLED;
            }
            log.warn("{} run_id={} worker_id={} epoch={}", leaseLostLogEvent, run.getId(), run.getWorkerId(), epoch);
            return ToolRoundOutcome.LEASE_LOST;
        }
        return finalizeOutcome.status() == FinalizeDispatchStatus.SUSPENDED
                ? ToolRoundOutcome.WAITING_FOR_SUBAGENTS
                : null;
    }

    private boolean stageSubagentDispatch(
            RunEntity run,
            RunToolCallEntity entity,
            String argumentsJson,
            PreparedToolCall prepared,
            boolean isNewEntity,
            List<ChatMessage> messages,
            List<PendingSubagentDispatch> pendingDispatches,
            ToolOptions options) {
        if (prepared != null && !prepared.isValid()) {
            return persistImmediateToolResult(run, entity, prepared.validationError(), isNewEntity, messages);
        }
        if (options != null && options.interceptor() != null) {
            ToolExecutionResult intercepted = interceptSubagentDispatch(entity, prepared, options.interceptor());
            if (intercepted != null) {
                return persistImmediateToolResult(run, entity, intercepted, isNewEntity, messages);
            }
        }
        PreparedSubagentDispatch prep = subagentRunCoordinator.prepareSubagentDispatch(
                run, argumentsJson, options != null ? options : ToolOptions.DEFAULT);
        if (!prep.valid()) {
            return persistImmediateToolResult(run, entity, prep.failure(), isNewEntity, messages);
        }
        pendingDispatches.add(new PendingSubagentDispatch(entity, prep, !isNewEntity));
        return true;
    }

    private ToolExecutionResult interceptSubagentDispatch(
            RunToolCallEntity entity, PreparedToolCall prepared, ToolInterceptor interceptor) {
        Map<String, Object> args = prepared != null && prepared.arguments() != null
                ? prepared.arguments()
                : Map.of();
        String functionName = entity.getFunctionName() != null && !entity.getFunctionName().isBlank()
                ? entity.getFunctionName().trim()
                : null;
        String toolId = entity.getToolId() != null && !entity.getToolId().isBlank()
                ? entity.getToolId().trim()
                : null;
        try {
            if (functionName != null) {
                ToolExecutionResult intercepted = interceptor.intercept(
                        functionName, args, ToolInterceptTarget.BUILTIN);
                if (intercepted != null) {
                    return intercepted;
                }
            }
            if (toolId != null && !toolId.equals(functionName)) {
                return interceptor.intercept(toolId, args, ToolInterceptTarget.BUILTIN);
            }
            return null;
        } catch (IllegalArgumentException ex) {
            String code = ex.getMessage() != null && !ex.getMessage().isBlank()
                    ? ex.getMessage()
                    : "tool_interceptor_invalid";
            return ToolExecutionResult.error(code, "工具拦截规则配置无效。");
        }
    }

    private ToolRoundOutcome interruptedRound(RunEntity run) {
        return runMapper.isRunOrParentCancelled(run) ? ToolRoundOutcome.CANCELLED : ToolRoundOutcome.LEASE_LOST;
    }

    private static boolean isPreDispatchAborted(PreDispatchOutcome preDispatch) {
        return preDispatch == null
                || preDispatch.status() == PreDispatchStatus.LEASE_LOST_OR_CANCELLED;
    }

    private static boolean isDispatchSubagentsCall(String functionName, String toolId) {
        return SubagentModels.DISPATCH_SUBAGENTS_FUNCTION_NAME.equals(functionName)
                || SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID.equals(functionName)
                || SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID.equals(toolId);
    }

    private static void fillSubagentSlotMessage(
            ChatMessage[] slotMessages,
            Map<String, Integer> subagentSlotByToolCallId,
            String toolCallId,
            String outputText) {
        if (toolCallId == null || subagentSlotByToolCallId == null) {
            return;
        }
        Integer slotIndex = subagentSlotByToolCallId.get(toolCallId);
        if (slotIndex != null && slotIndex >= 0 && slotIndex < slotMessages.length) {
            slotMessages[slotIndex] = ChatMessage.ofToolResult(toolCallId, outputText != null ? outputText : "");
        }
    }

    private static RunToolCallEntity buildToolCallEntity(
            String runId,
            String sessionId,
            String toolCallId,
            long ordinal,
            String toolId,
            String toolKind,
            String functionName,
            long epoch,
            String callMessageId,
            boolean requiresApproval,
            int round,
            Map<String, Object> safeSkillProjection) {
        RunToolCallEntity entity = new RunToolCallEntity();
        entity.setId(Ids.newId("rtcall"));
        entity.setRunId(runId);
        entity.setSessionId(sessionId);
        entity.setProtocolToolCallId(toolCallId);
        entity.setOrdinal(ordinal);
        entity.setToolId(toolId);
        entity.setToolKind(toolKind == null ? null : ToolKind.fromValue(toolKind));
        entity.setFunctionName(functionName);
        entity.setExecutionEpoch(epoch);
        entity.setCallMessageId(callMessageId);
        entity.setRequiresApproval(requiresApproval);
        entity.setRoundNo((long) round);
        if (safeSkillProjection != null) {
            entity.setSafeSkillProjection(safeSkillProjection);
        }
        return entity;
    }

    private static Map<String, Object> buildToolCallEventPayload(
            String runId, RunToolCallEntity entity, String status) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("run_id", runId);
        putIfNonNull(payload, "protocol_tool_call_id", entity.getProtocolToolCallId());
        putIfNonNull(payload, "record_id", entity.getId());
        putIfNonNull(payload, "function_name", entity.getFunctionName());
        putIfNonNull(payload, "ordinal", entity.getOrdinal());
        putIfNonNull(payload, "status", status);
        return payload;
    }

    private static void putIfNonNull(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }

    private static ToolExecutionResult formatFailedResultForLlm(ToolExecutionResult failure) {
        if (failure == null) {
            return ToolExecutionResult.error("tool_error", "工具调用失败。");
        }
        Map<String, Object> outcome = failure.outcome();
        int attempts = outcome != null && outcome.get("attempts") instanceof Number n
                ? Math.max(1, n.intValue())
                : 1;
        boolean retryable = outcome != null && Boolean.TRUE.equals(outcome.get("retryable"));
        boolean circuitBroken = outcome != null && Boolean.TRUE.equals(outcome.get("circuit_broken"));
        Map<String, Object> enrichedOutcome = outcome != null && outcome.containsKey("attempts")
                ? outcome
                : ToolRetryPolicy.enrichOutcomeWithRetryMetadata(
                        outcome, attempts, retryable, circuitBroken);
        String formattedText = ToolRetryPolicy.formatStructuredErrorForLlm(
                failure.errorCode(), failure.outputText(), attempts, retryable, circuitBroken);
        return new ToolExecutionResult(
                false, formattedText, failure.errorCode(), enrichedOutcome, failure.mocked());
    }

    private static boolean isAbortedOrInterrupted(AtomicBoolean batchAborted) {
        return (batchAborted != null && batchAborted.get()) || Thread.currentThread().isInterrupted();
    }

    private static void closeGuardQuietly(AutoCloseable guard) {
        if (guard == null) {
            return;
        }
        try {
            guard.close();
        } catch (Exception ignored) {
            // 忽略关闭异常
        }
    }

    private static void abortBatch(
            AtomicBoolean batchAborted,
            List<Future<ToolExecutionResult>> futures,
            ExecutorService executor) {
        batchAborted.set(true);
        for (Future<ToolExecutionResult> f : futures) {
            f.cancel(true);
        }
        executor.shutdownNow();
    }

    private static int resolveToolConcurrency(RunWorkerProperties runWorkerProperties) {
        return runWorkerProperties == null ? 4 : Math.max(1, runWorkerProperties.toolConcurrency());
    }

    private static final class RoundStaging {
        final List<RunToolCallEntity> pendingApprovals = new ArrayList<>();
        final List<PendingSubagentDispatch> pendingSubagentDispatches = new ArrayList<>();
        final Map<String, Integer> subagentSlotByToolCallId = new LinkedHashMap<>();
        final List<RunnableToolTask> runnableTasks = new ArrayList<>();
        final ChatMessage[] slotMessages;
        final String callMsgId;
        final long callMsgSeq;
        final long epoch;
        final int round;
        final Instant now;
        long nextOrdinal;

        RoundStaging(
                int totalCalls, long nextOrdinal, String callMsgId, long callMsgSeq,
                long epoch, int round, Instant now) {
            this.slotMessages = new ChatMessage[totalCalls];
            this.nextOrdinal = nextOrdinal;
            this.callMsgId = callMsgId;
            this.callMsgSeq = callMsgSeq;
            this.epoch = epoch;
            this.round = round;
            this.now = now;
        }
    }
}
