package com.athena.run.worker;

import com.athena.run.enums.RunStatus;
import com.athena.run.enums.ToolKind;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.enums.RunEventType;
import com.athena.common.Ids;
import com.athena.config.AthenaProperties;
import com.athena.llm.client.OpenAiStreamingClient;
import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.llm.client.OpenAiStreamingClient.MergedToolCall;
import com.athena.llm.client.OpenAiStreamingClient.StreamResult;
import com.athena.message.model.MessagePart;
import com.athena.message.model.MessagePart.OpenAiToolCall;
import com.athena.message.service.ExecutionMessageWriter;
import com.athena.message.service.ExecutionMessageWriter.WrittenExecutionMessage;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels;
import com.athena.run.service.RunContextSnapshotStore;
import com.athena.run.service.RunContextSnapshotStore.RunContextSnapshot;
import com.athena.run.service.RunEventPublisher;
import com.athena.run.worker.RunExecutionOptions.ToolOptions;
import com.athena.run.worker.SubagentRunCoordinator.CompletedDispatchMessage;
import com.athena.run.worker.SubagentRunCoordinator.FinalizeDispatchOutcome;
import com.athena.run.worker.SubagentRunCoordinator.FinalizeDispatchStatus;
import com.athena.run.worker.SubagentRunCoordinator.PendingSubagentDispatch;
import com.athena.run.worker.SubagentRunCoordinator.PreDispatchOutcome;
import com.athena.run.worker.SubagentRunCoordinator.PreDispatchStatus;
import com.athena.run.worker.SubagentRunCoordinator.PreparedSubagentDispatch;
import com.athena.run.worker.SubagentRunCoordinator.RejectedDispatchMessage;
import com.athena.run.worker.ToolExecutionBridge.PreparedToolCall;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionContext;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionResult;
import com.athena.run.worker.ToolExecutionBridge.ToolInterceptTarget;
import com.athena.run.worker.ToolExecutionBridge.ToolInterceptor;
import com.athena.subagent.model.SubagentModels;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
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
            ToolRoundOutcome outcome,
            Map<Integer, ToolExecutionResult> resultsBySlot) {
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

    public ToolRoundCoordinator(
            RunMapper runMapper,
            RunToolCallMapper runToolCallMapper,
            ExecutionMessageWriter executionMessageWriter,
            ToolExecutionBridge toolBridge,
            RunEventPublisher eventPublisher,
            SubagentRunCoordinator subagentRunCoordinator,
            RunContextAssembler contextAssembler,
            Clock clock,
            AthenaProperties properties,
            TransactionTemplate transactionTemplate) {
        this(
                runMapper,
                runToolCallMapper,
                executionMessageWriter,
                toolBridge,
                eventPublisher,
                subagentRunCoordinator,
                contextAssembler,
                (RunContextSnapshotStore) null,
                clock,
                properties,
                transactionTemplate);
    }

    @Autowired
    public ToolRoundCoordinator(
            RunMapper runMapper,
            RunToolCallMapper runToolCallMapper,
            ExecutionMessageWriter executionMessageWriter,
            ToolExecutionBridge toolBridge,
            RunEventPublisher eventPublisher,
            SubagentRunCoordinator subagentRunCoordinator,
            RunContextAssembler contextAssembler,
            ObjectProvider<RunContextSnapshotStore> snapshotStoreProvider,
            Clock clock,
            AthenaProperties properties,
            TransactionTemplate transactionTemplate) {
        this(
                runMapper,
                runToolCallMapper,
                executionMessageWriter,
                toolBridge,
                eventPublisher,
                subagentRunCoordinator,
                contextAssembler,
                snapshotStoreProvider != null ? snapshotStoreProvider.getIfAvailable() : null,
                clock,
                properties,
                transactionTemplate);
    }

    public ToolRoundCoordinator(
            RunMapper runMapper,
            RunToolCallMapper runToolCallMapper,
            ExecutionMessageWriter executionMessageWriter,
            ToolExecutionBridge toolBridge,
            RunEventPublisher eventPublisher,
            SubagentRunCoordinator subagentRunCoordinator,
            RunContextAssembler contextAssembler,
            RunContextSnapshotStore snapshotStore,
            Clock clock,
            AthenaProperties properties,
            TransactionTemplate transactionTemplate) {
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
        this.cancelPollInterval = resolveCancelPollInterval(properties);
        this.toolConcurrency = resolveToolConcurrency(properties);
    }

    public ToolRoundOutcome executeRound(
            RunEntity run,
            StreamResult result,
            List<ChatMessage> messages,
            int round,
            ToolOptions options,
            ToolFailureCircuitBreaker circuitBreaker) {
        return executeRound(run, result, messages, round, options, circuitBreaker, true, 0);
    }

    public ToolRoundOutcome executeRound(
            RunEntity run,
            StreamResult result,
            List<ChatMessage> messages,
            int round,
            ToolOptions options,
            ToolFailureCircuitBreaker circuitBreaker,
            boolean hasRecallTool) {
        return executeRound(run, result, messages, round, options, circuitBreaker, hasRecallTool, 0);
    }

    public ToolRoundOutcome executeRound(
            RunEntity run,
            StreamResult result,
            List<ChatMessage> messages,
            int round,
            ToolOptions options,
            ToolFailureCircuitBreaker circuitBreaker,
            boolean hasRecallTool,
            int executionPrefixEndIndex) {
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

        WrittenExecutionMessage writtenCallMsg = transactionTemplate.execute(status -> {
            if (runMapper.lockActiveLeaseOwner(runId, run.getWorkerId(), epoch) == null) {
                return null;
            }
            return executionMessageWriter.writePartsWithSequence(
                    null, sessionId, runId, "assistant",
                    List.of(MessagePart.toolCalls(toolCallItems)), null, null, now);
        });
        if (writtenCallMsg == null) {
            return interruptedRound(run);
        }
        String callMsgId = writtenCallMsg.id();
        long callMsgSeq = writtenCallMsg.sequence();

        messages.add(
                new ChatMessage(
                        "assistant",
                        result.content() != null ? result.content() : "",
                        null,
                        serializedToolCalls));

        long nextOrdinal = runToolCallMapper.selectMaxOrdinal(runId) + 1L;
        List<RunToolCallEntity> pendingApprovals = new ArrayList<>();
        List<PendingSubagentDispatch> pendingSubagentDispatches = new ArrayList<>();
        Map<String, Integer> subagentSlotByToolCallId = new LinkedHashMap<>();
        int totalCalls = result.toolCalls().size();
        ChatMessage[] slotMessages = new ChatMessage[totalCalls];
        List<RunnableToolTask> runnableTasks = new ArrayList<>();

        for (int i = 0; i < totalCalls; i++) {
            MergedToolCall tc = result.toolCalls().get(i);
            if (isRunOrParentCancelled(run)) {
                subagentRunCoordinator.cancelPendingDispatches(pendingSubagentDispatches);
                return ToolRoundOutcome.CANCELLED;
            }
            var tripped = circuitBreaker.checkTripped(tc.name(), tc.arguments());
            if (tripped.isPresent()) {
                var trip = tripped.get();
                RunToolCallEntity trippedEntity = buildToolCallEntity(
                        runId,
                        sessionId,
                        tc.id(),
                        nextOrdinal++,
                        null,
                        "builtin",
                        tc.name(),
                        epoch,
                        callMsgId,
                        false,
                        round,
                        null);
                String llmMsg = ToolRetryPolicy.formatStructuredErrorForLlm(
                        "tool_retry_circuit_open", trip.message(), 1, false, true);
                Map<String, Object> outcome = ToolRetryPolicy.enrichOutcomeWithRetryMetadata(
                        Map.of("status", "error", "summary", trip.message(), "truncated", false),
                        1,
                        false,
                        true);
                ToolExecutionResult circuitFailure = new ToolExecutionResult(
                        false, llmMsg, "tool_retry_circuit_open", outcome, false);
                List<ChatMessage> immediateMsgs = new ArrayList<>(1);
                if (!persistImmediateToolResult(run, trippedEntity, circuitFailure, true, immediateMsgs)) {
                    return interruptedRound(run);
                }
                slotMessages[i] = immediateMsgs.get(0);
                continue;
            }

            ToolExecutionContext toolCtx = new ToolExecutionContext(
                    runId,
                    sessionId,
                    run.getOwnerId(),
                    tc.id(),
                    tc.name(),
                    tc.arguments(),
                    null,
                    options);
            PreparedToolCall rawPrepared = toolBridge.prepareToolCall(run, toolCtx);
            PreparedToolCall prepared = rawPrepared != null
                    ? rawPrepared
                    : PreparedToolCall.ready(
                            tc.name(),
                            null,
                            "builtin",
                            false,
                            false,
                            ToolInterceptTarget.BUILTIN,
                            Map.of(),
                            null,
                            (execCtx, timeout) -> ToolExecutionResult.error("tool_unavailable", "工具不可用。"));

            RunToolCallEntity entity = buildToolCallEntity(
                    runId,
                    sessionId,
                    tc.id(),
                    nextOrdinal++,
                    prepared.toolId(),
                    prepared.toolKind() != null ? prepared.toolKind() : "builtin",
                    tc.name(),
                    epoch,
                    callMsgId,
                    prepared.requiresApproval(),
                    round,
                    prepared.safeSkillProjection());

            if (isDispatchSubagentsCall(tc.name(), prepared.toolId())) {
                List<ChatMessage> subagentImmediateMessages = new ArrayList<>(1);
                int beforeCount = pendingSubagentDispatches.size();
                if (!stageSubagentDispatch(
                        run,
                        entity,
                        tc.arguments(),
                        prepared,
                        true,
                        subagentImmediateMessages,
                        pendingSubagentDispatches,
                        options)) {
                    return interruptedRound(run);
                }
                if (!subagentImmediateMessages.isEmpty()) {
                    slotMessages[i] = subagentImmediateMessages.get(0);
                } else if (pendingSubagentDispatches.size() > beforeCount) {
                    subagentSlotByToolCallId.put(entity.getProtocolToolCallId(), i);
                }
                continue;
            }

            if (!prepared.isValid()) {
                circuitBreaker.recordFailure(tc.name(), tc.arguments());
                ToolExecutionResult failedRes = formatFailedResultForLlm(prepared.validationError());
                List<ChatMessage> immediateMsgs = new ArrayList<>(1);
                if (!persistImmediateToolResult(run, entity, failedRes, true, immediateMsgs)) {
                    return interruptedRound(run);
                }
                slotMessages[i] = immediateMsgs.get(0);
                continue;
            }

            if (prepared.requiresApproval()) {
                entity.setStatus(RunToolCallStatus.PENDING_APPROVAL);
                entity.setApprovalRequestedAt(now);
                pendingApprovals.add(entity);
                continue;
            }

            runnableTasks.add(
                    new RunnableToolTask(i, entity, tc.name(), tc.arguments(), prepared, true));
        }

        if (!pendingApprovals.isEmpty()) {
            saveWaitingContextSnapshot(run, epoch, callMsgSeq, executionPrefixEndIndex, messages);
            return suspendForToolApproval(
                    run, epoch, pendingApprovals, runnableTasks, pendingSubagentDispatches);
        }

        PreDispatchOutcome preDispatch = null;
        if (!pendingSubagentDispatches.isEmpty()) {
            preDispatch =
                    subagentRunCoordinator.dispatchSubRuns(
                            run,
                            epoch,
                            pendingSubagentDispatches,
                            runnableTasks.stream().map(RunnableToolTask::entity).toList());
            if (preDispatch == null
                    || preDispatch.status() == PreDispatchStatus.LEASE_LOST_OR_CANCELLED) {
                if (isRunOrParentCancelled(run)) {
                    subagentRunCoordinator.cancelPendingDispatches(pendingSubagentDispatches);
                    return ToolRoundOutcome.CANCELLED;
                }
                log.warn(
                        "run_lease_lost_before_dispatch_subagents run_id={} worker_id={} epoch={}",
                        runId,
                        run.getWorkerId(),
                        epoch);
                return ToolRoundOutcome.LEASE_LOST;
            }
            for (RejectedDispatchMessage rejected : preDispatch.rejectedMessages()) {
                fillSubagentSlotMessage(
                        slotMessages,
                        subagentSlotByToolCallId,
                        rejected.toolCallId(),
                        rejected.outputText());
            }
        }
        if (preDispatch != null) {
            runnableTasks = runnableTasks.stream()
                    .map(task -> new RunnableToolTask(
                            task.slotIndex(), task.entity(), task.functionName(),
                            task.argumentsJson(), task.prepared(), false))
                    .toList();
        }
        boolean hasDispatchedSubagents =
                preDispatch != null && preDispatch.status() == PreDispatchStatus.DISPATCHED;

        BatchExecutionResult batchResult = executeToolBatch(run, runnableTasks, options);
        if (batchResult.outcome() == ToolRoundOutcome.CANCELLED) {
            if (hasDispatchedSubagents) {
                subagentRunCoordinator.cascadeCancelChildren(run, clock.instant());
            } else {
                subagentRunCoordinator.cancelPendingDispatches(pendingSubagentDispatches);
            }
            return ToolRoundOutcome.CANCELLED;
        }
        if (batchResult.outcome() == ToolRoundOutcome.LEASE_LOST) {
            return ToolRoundOutcome.LEASE_LOST;
        }
        if (isRunOrParentCancelled(run)) {
            if (hasDispatchedSubagents) {
                subagentRunCoordinator.cascadeCancelChildren(run, clock.instant());
            } else {
                subagentRunCoordinator.cancelPendingDispatches(pendingSubagentDispatches);
            }
            return ToolRoundOutcome.CANCELLED;
        }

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
                    task.entity().getProtocolToolCallId(),
                    MidRunContextCompactor.truncateToolResultForContext(
                            task.entity().getProtocolToolCallId(),
                            toolRes.outputText(),
                            hasRecallTool));
        }

        if (hasDispatchedSubagents) {
            saveWaitingContextSnapshot(run, epoch, callMsgSeq, executionPrefixEndIndex, messages);
            FinalizeDispatchOutcome finalizeOutcome =
                    subagentRunCoordinator.suspendParentOrCollectCompleted(
                            run,
                            epoch,
                            preDispatch.dispatchedToolCallIds(),
                            preDispatch.subRunIds());
            if (finalizeOutcome == null
                    || finalizeOutcome.status()
                            == FinalizeDispatchStatus.LEASE_LOST_OR_CANCELLED) {
                if (isRunOrParentCancelled(run)) {
                    subagentRunCoordinator.cascadeCancelChildren(run, clock.instant());
                    return ToolRoundOutcome.CANCELLED;
                }
                log.warn(
                        "run_lease_lost_before_waiting_subagents run_id={} worker_id={} epoch={}",
                        runId,
                        run.getWorkerId(),
                        epoch);
                return ToolRoundOutcome.LEASE_LOST;
            }
            if (finalizeOutcome.status() == FinalizeDispatchStatus.SUSPENDED) {
                return ToolRoundOutcome.WAITING_FOR_SUBAGENTS;
            }
            for (CompletedDispatchMessage completed : finalizeOutcome.completedMessages()) {
                fillSubagentSlotMessage(
                        slotMessages,
                        subagentSlotByToolCallId,
                        completed.toolCallId(),
                        completed.outputText());
            }
        }

        for (ChatMessage msg : slotMessages) {
            if (msg != null) {
                messages.add(msg);
            }
        }
        return ToolRoundOutcome.CONTINUE;
    }

    private void saveWaitingContextSnapshot(
            RunEntity run,
            long epoch,
            long callMsgSeq,
            int executionPrefixEndIndex,
            List<ChatMessage> messages) {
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
                        clock.instant()));
    }

    private ToolRoundOutcome suspendForToolApproval(
            RunEntity run,
            long epoch,
            List<RunToolCallEntity> pendingApprovals,
            List<RunnableToolTask> deferredTools,
            List<PendingSubagentDispatch> deferredDispatches) {
        String runId = run.getId();
        boolean suspended = Boolean.TRUE.equals(transactionTemplate.execute(status -> {
            if (runMapper.markWaitingForApprovalIfOwner(
                    runId, run.getWorkerId(), epoch, clock.instant()) == 0) {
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
                    Map.of("run_id", runId, "status", RunModels.STATUS_WAITING_FOR_APPROVAL));
            return true;
        }));
        if (!suspended) {
            return isRunOrParentCancelled(run)
                    ? ToolRoundOutcome.CANCELLED
                    : ToolRoundOutcome.LEASE_LOST;
        }
        if (isSubagentRun(run)) {
            subagentRunCoordinator.notifyParentSubagentStatusChanged(
                    run, RunModels.STATUS_WAITING_FOR_APPROVAL);
        } else {
            eventPublisher.applyTerminalRetention(runId);
        }
        return ToolRoundOutcome.WAITING_FOR_APPROVAL;
    }

    public ToolRoundOutcome executeApprovedTools(
            RunEntity run, List<RunToolCallEntity> approved, ToolOptions options) {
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
                ToolExecutionContext ctx = new ToolExecutionContext(
                        run.getId(),
                        run.getSessionId(),
                        run.getOwnerId(),
                        entity.getProtocolToolCallId(),
                        entity.getFunctionName(),
                        argumentsJson,
                        entity.getId(),
                        options);
                PreparedToolCall prepared = toolBridge.prepareToolCall(run, ctx);
                if (!stageSubagentDispatch(
                        run,
                        entity,
                        argumentsJson,
                        prepared,
                        false,
                        null,
                        pendingSubagentDispatches,
                        options)) {
                    return interruptedRound(run);
                }
                continue;
            }

            runnableTasks.add(new RunnableToolTask(i, entity, entity.getFunctionName(), argumentsJson, null, false));
        }

        PreDispatchOutcome preDispatch = null;
        if (!pendingSubagentDispatches.isEmpty()) {
            preDispatch =
                    subagentRunCoordinator.dispatchSubRuns(run, epoch, pendingSubagentDispatches, List.of());
            if (preDispatch == null
                    || preDispatch.status() == PreDispatchStatus.LEASE_LOST_OR_CANCELLED) {
                if (isRunOrParentCancelled(run)) {
                    subagentRunCoordinator.cancelPendingDispatches(pendingSubagentDispatches);
                    return ToolRoundOutcome.CANCELLED;
                }
                log.warn(
                        "run_lease_lost_before_dispatch_subagents_after_approval run_id={} worker_id={} epoch={}",
                        run.getId(),
                        run.getWorkerId(),
                        epoch);
                return ToolRoundOutcome.LEASE_LOST;
            }
        }
        boolean hasDispatchedSubagents =
                preDispatch != null && preDispatch.status() == PreDispatchStatus.DISPATCHED;

        BatchExecutionResult batchResult = executeToolBatch(run, runnableTasks, options);
        if (batchResult.outcome() == ToolRoundOutcome.CANCELLED) {
            if (hasDispatchedSubagents) {
                subagentRunCoordinator.cascadeCancelChildren(run, clock.instant());
            } else {
                subagentRunCoordinator.cancelPendingDispatches(pendingSubagentDispatches);
            }
            return ToolRoundOutcome.CANCELLED;
        }
        if (batchResult.outcome() == ToolRoundOutcome.LEASE_LOST) {
            return ToolRoundOutcome.LEASE_LOST;
        }
        if (isRunOrParentCancelled(run)) {
            if (hasDispatchedSubagents) {
                subagentRunCoordinator.cascadeCancelChildren(run, clock.instant());
            } else {
                subagentRunCoordinator.cancelPendingDispatches(pendingSubagentDispatches);
            }
            return ToolRoundOutcome.CANCELLED;
        }

        if (hasDispatchedSubagents) {
            FinalizeDispatchOutcome finalizeOutcome =
                    subagentRunCoordinator.suspendParentOrCollectCompleted(
                            run,
                            epoch,
                            preDispatch.dispatchedToolCallIds(),
                            preDispatch.subRunIds());
            if (finalizeOutcome == null
                    || finalizeOutcome.status()
                            == FinalizeDispatchStatus.LEASE_LOST_OR_CANCELLED) {
                if (isRunOrParentCancelled(run)) {
                    subagentRunCoordinator.cascadeCancelChildren(run, clock.instant());
                    return ToolRoundOutcome.CANCELLED;
                }
                log.warn(
                        "run_lease_lost_before_waiting_subagents_after_approval run_id={} worker_id={} epoch={}",
                        run.getId(),
                        run.getWorkerId(),
                        epoch);
                return ToolRoundOutcome.LEASE_LOST;
            }
            if (finalizeOutcome.status() == FinalizeDispatchStatus.SUSPENDED) {
                return ToolRoundOutcome.WAITING_FOR_SUBAGENTS;
            }
        }
        return ToolRoundOutcome.CONTINUE;
    }

    private BatchExecutionResult executeToolBatch(
            RunEntity run, List<RunnableToolTask> tasks, ToolOptions options) {
        if (tasks.isEmpty()) {
            return new BatchExecutionResult(ToolRoundOutcome.CONTINUE, Map.of());
        }
        if (tasks.size() == 1 || toolConcurrency <= 1) {
            Map<Integer, ToolExecutionResult> resultsBySlot = new LinkedHashMap<>(tasks.size());
            for (RunnableToolTask task : tasks) {
                if (isRunOrParentCancelled(run)) {
                    return new BatchExecutionResult(ToolRoundOutcome.CANCELLED, Map.of());
                }
                ToolExecutionResult singleRes = executeAndRecordToolCall(run, task, options, null);
                if (singleRes == null || Thread.currentThread().isInterrupted()) {
                    Thread.interrupted();
                    return new BatchExecutionResult(
                            isRunOrParentCancelled(run)
                                    ? ToolRoundOutcome.CANCELLED
                                    : ToolRoundOutcome.LEASE_LOST,
                            Map.of());
                }
                resultsBySlot.put(task.slotIndex(), singleRes);
            }
            return new BatchExecutionResult(ToolRoundOutcome.CONTINUE, resultsBySlot);
        }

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
                                () -> {
                                    AutoCloseable realtimeGuard = suppressRealtime
                                            ? RunEventPublisher
                                                    .suppressRealtimeForCurrentThread()
                                            : null;
                                    try {
                                        if (batchAborted.get()
                                                || Thread.currentThread().isInterrupted()) {
                                            return null;
                                        }
                                        concurrencyLimiter.acquire();
                                        try {
                                            if (batchAborted.get()
                                                    || Thread.currentThread().isInterrupted()) {
                                                return null;
                                            }
                                            if (isRunOrParentCancelled(run)) {
                                                batchAborted.set(true);
                                                return null;
                                            }
                                            return executeAndRecordToolCall(
                                                    run, task, options, batchAborted);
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
                    abortBatch(batchAborted, futures, executor);
                    throw new IllegalStateException("工具执行结果未能持久化", ee.getCause());
                }
            }
            if (resultsBySlot.size() != tasks.size()) {
                return new BatchExecutionResult(
                        isRunOrParentCancelled(run)
                                ? ToolRoundOutcome.CANCELLED
                                : ToolRoundOutcome.LEASE_LOST,
                        Map.of());
            }
            return new BatchExecutionResult(ToolRoundOutcome.CONTINUE, resultsBySlot);
        } catch (InterruptedException ie) {
            abortBatch(batchAborted, futures, executor);
            Thread.interrupted();
            return new BatchExecutionResult(
                    isRunOrParentCancelled(run)
                            ? ToolRoundOutcome.CANCELLED
                            : ToolRoundOutcome.LEASE_LOST,
                    Map.of());
        } finally {
            if (!batchAborted.get()) {
                executor.shutdown();
            }
        }
    }

    private ToolExecutionResult executeAndRecordToolCall(
            RunEntity run,
            RunnableToolTask task,
            ToolOptions options,
            AtomicBoolean batchAborted) {
        if ((batchAborted != null && batchAborted.get()) || Thread.currentThread().isInterrupted()) {
            return null;
        }
        RunToolCallEntity entity = task.entity();
        long epoch = run.getExecutionEpoch() != null ? run.getExecutionEpoch() : 1L;
        boolean started = Boolean.TRUE.equals(transactionTemplate.execute(status -> {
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
            if (!isSubagentRun(run) && (batchAborted == null || !batchAborted.get())) {
                eventPublisher.publish(
                        run.getId(),
                        run.getSessionId(),
                        RunEventType.TOOL_CALL_STARTED,
                        buildToolCallEventPayload(run.getId(), entity, null));
            }
            return true;
        }));
        if (!started || Thread.currentThread().isInterrupted()
                || (batchAborted != null && batchAborted.get())) {
            return null;
        }

        ToolExecutionContext context = new ToolExecutionContext(
                run.getId(),
                run.getSessionId(),
                run.getOwnerId(),
                entity.getProtocolToolCallId(),
                entity.getFunctionName(),
                task.argumentsJson(),
                entity.getId(),
                options);
        ToolExecutionResult rawRes;
        try {
            rawRes = task.prepared() != null
                    ? toolBridge.executePreparedToolCall(task.prepared(), context)
                    : toolBridge.executeToolCall(run, context);
        } catch (RuntimeException ex) {
            if (batchAborted == null) {
                throw ex;
            }
            log.warn("tool_parallel_execution_unexpected_error run_id={} tool_call_id={}",
                    run.getId(), entity.getProtocolToolCallId(), ex);
            rawRes = ToolExecutionResult.error("tool_execution_failed", "工具并行执行失败。");
        }
        if ((batchAborted != null && batchAborted.get()) || Thread.currentThread().isInterrupted()) {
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
                    !isSubagentRun(run) && (batchAborted == null || !batchAborted.get()),
                    null);
            return toolRes;
        });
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
        PreparedSubagentDispatch prep = options == null || options.subagentIds() == null
                ? subagentRunCoordinator.prepareSubagentDispatch(run, argumentsJson)
                : subagentRunCoordinator.prepareSubagentDispatch(run, argumentsJson, options);
        if (!prep.valid()) {
            return persistImmediateToolResult(run, entity, prep.failure(), isNewEntity, messages);
        }
        pendingDispatches.add(new PendingSubagentDispatch(entity, prep, !isNewEntity));
        return true;
    }

    private boolean persistImmediateToolResult(
            RunEntity run,
            RunToolCallEntity entity,
            ToolExecutionResult result,
            boolean insert,
            List<ChatMessage> messages) {
        long epoch = run.getExecutionEpoch() != null ? run.getExecutionEpoch() : 1L;
        return Boolean.TRUE.equals(transactionTemplate.execute(status -> {
            if (runMapper.lockActiveLeaseOwner(run.getId(), run.getWorkerId(), epoch) == null) {
                return false;
            }
            persistToolResult(run, entity, result, insert, false, messages);
            return true;
        }));
    }

    private ToolRoundOutcome interruptedRound(RunEntity run) {
        return isRunOrParentCancelled(run) ? ToolRoundOutcome.CANCELLED : ToolRoundOutcome.LEASE_LOST;
    }

    private ToolExecutionResult interceptSubagentDispatch(
            RunToolCallEntity entity, PreparedToolCall prepared, ToolInterceptor interceptor) {
        Map<String, Object> args = prepared != null && prepared.arguments() != null ? prepared.arguments() : Map.of();
        String functionName = entity.getFunctionName() != null && !entity.getFunctionName().isBlank()
                ? entity.getFunctionName().trim()
                : null;
        String toolId = entity.getToolId() != null && !entity.getToolId().isBlank()
                ? entity.getToolId().trim()
                : null;
        try {
            if (functionName != null) {
                ToolExecutionResult intercepted = interceptor.intercept(functionName, args,
                        ToolInterceptTarget.BUILTIN);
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
            slotMessages[slotIndex] =
                    ChatMessage.ofToolResult(toolCallId, outputText != null ? outputText : "");
        }
    }

    private void persistToolResult(
            RunEntity run,
            RunToolCallEntity entity,
            ToolExecutionResult toolRes,
            boolean insertRecord,
            boolean publishEvent,
            List<ChatMessage> messages) {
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
        if (messages != null) {
            messages.add(
                    ChatMessage.ofToolResult(
                            entity.getProtocolToolCallId(),
                            MidRunContextCompactor.truncateToolResultForContext(
                                    entity.getProtocolToolCallId(),
                                    toolRes.outputText(),
                                    true)));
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
        if (entity.getProtocolToolCallId() != null) {
            payload.put("protocol_tool_call_id", entity.getProtocolToolCallId());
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
                failure.errorCode(),
                failure.outputText(),
                attempts,
                retryable,
                circuitBroken);
        return new ToolExecutionResult(
                false, formattedText, failure.errorCode(), enrichedOutcome, failure.mocked());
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

    private boolean isCancellingOrCancelled(String runId) {
        RunStatus status = runMapper.selectStatusById(runId);
        return RunModels.STATUS_CANCELLING.equals(status)
                || RunModels.STATUS_CANCELLED.equals(status);
    }

    private static boolean isSubagentRun(RunEntity run) {
        return run != null && run.getDepth() != null && run.getDepth() > 0;
    }

    private static boolean isDispatchSubagentsCall(String functionName, String toolId) {
        return SubagentModels.DISPATCH_SUBAGENTS_FUNCTION_NAME.equals(functionName)
                || SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID.equals(functionName)
                || SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID.equals(toolId);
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
}
