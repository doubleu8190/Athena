package com.athena.run.worker;

import com.athena.config.properties.LlmProperties;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.file.service.SessionFileService;
import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.llm.client.OpenAiStreamingClient.MergedToolCall;
import com.athena.llm.client.OpenAiStreamingClient.StreamResult;
import com.athena.message.model.MessagePart;
import com.athena.message.model.MessagePart.OpenAiToolCall;
import com.athena.message.service.ExecutionMessageWriter;
import com.athena.message.service.ExecutionMessageWriter.WrittenExecutionMessage;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.service.RunContextSnapshotStore;
import com.athena.run.service.RunEventPublisher;
import com.athena.run.worker.SubagentRunCoordinator.PendingSubagentDispatch;
import com.athena.run.worker.SubagentRunCoordinator.PreDispatchOutcome;
import com.athena.run.worker.SubagentRunCoordinator.PreDispatchStatus;
import com.athena.run.worker.SubagentRunCoordinator.RejectedDispatchMessage;
import com.athena.run.worker.ToolBatchExecutionSupport.BatchExecutionResult;
import com.athena.run.worker.ToolBatchExecutionSupport.RunnableToolTask;
import com.athena.run.worker.compression.CompressionModels.MidRunCompressionState;
import com.athena.sandbox.SandboxToolExecutor;
import com.athena.tool.runtime.ToolExecutionBridge;
import com.athena.tool.runtime.ToolExecutionBridge.PreparedToolCall;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionContext;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.tool.runtime.ToolExecutionBridge.ToolInterceptTarget;
import com.athena.tool.runtime.ToolOptions;
import com.athena.tool.runtime.ToolRetryPolicy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 工具轮次协调器：负责预检分类、虚拟线程并发批处理、审批恢复、子智能体委派协同与统一落库。
 */
@Component
public class ToolRoundCoordinator {

    public enum ToolRoundOutcome {
        CONTINUE,
        WAITING_FOR_APPROVAL,
        WAITING_FOR_SUBAGENTS,
        LEASE_LOST,
        CANCELLED
    }

    private final RunMapper runMapper;
    private final RunToolCallMapper runToolCallMapper;
    private final ExecutionMessageWriter executionMessageWriter;
    private final ToolExecutionBridge toolBridge;
    private final SubagentRunCoordinator subagentRunCoordinator;
    private final RunContextAssembler contextAssembler;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;
    private final ToolResultPersistenceSupport persistenceSupport;
    private final ToolBatchExecutionSupport batchExecutionSupport;
    private final ToolRoundSubagentSupport subagentSupport;
    private final int maxToolResultContextChars;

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
            RunWorkerProperties runWorkerProperties,
            LlmProperties llmProperties,
            TransactionTemplate transactionTemplate,
            ObjectProvider<SessionFileService> sessionFileServiceProvider,
            ObjectProvider<SandboxToolExecutor> sandboxToolExecutorProvider) {
        this(
                runMapper, runToolCallMapper, executionMessageWriter, toolBridge, eventPublisher,
                subagentRunCoordinator, contextAssembler,
                snapshotStoreProvider != null ? snapshotStoreProvider.getIfAvailable() : null,
                clock, runWorkerProperties, llmProperties, transactionTemplate,
                sessionFileServiceProvider != null ? sessionFileServiceProvider.getIfAvailable() : null,
                sandboxToolExecutorProvider != null ? sandboxToolExecutorProvider.getIfAvailable() : null);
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
            RunWorkerProperties runWorkerProperties,
            LlmProperties llmProperties,
            TransactionTemplate transactionTemplate) {
        this(
                runMapper, runToolCallMapper, executionMessageWriter, toolBridge, eventPublisher,
                subagentRunCoordinator, contextAssembler, snapshotStore,
                clock, runWorkerProperties, llmProperties, transactionTemplate, null, null);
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
            RunWorkerProperties runWorkerProperties,
            LlmProperties llmProperties,
            TransactionTemplate transactionTemplate,
            SessionFileService sessionFileService,
            SandboxToolExecutor sandboxToolExecutor) {
        this.runMapper = runMapper;
        this.runToolCallMapper = runToolCallMapper;
        this.executionMessageWriter = executionMessageWriter;
        this.toolBridge = toolBridge;
        this.subagentRunCoordinator = subagentRunCoordinator;
        this.contextAssembler = contextAssembler;
        this.clock = clock;
        this.transactionTemplate = transactionTemplate;
        Duration cancelPollInterval = resolveCancelPollInterval(runWorkerProperties, llmProperties);
        int toolConcurrency = resolveToolConcurrency(runWorkerProperties);
        this.maxToolResultContextChars = llmProperties != null
                ? llmProperties.getMaxToolResultContextChars()
                : MidRunContextCompactor.MAX_TOOL_RESULT_CONTEXT_CHARS;
        this.persistenceSupport = new ToolResultPersistenceSupport(
                runMapper, runToolCallMapper, executionMessageWriter, eventPublisher,
                subagentRunCoordinator, snapshotStore, clock, transactionTemplate,
                this.maxToolResultContextChars, sessionFileService,
                sandboxToolExecutor != null ? sandboxToolExecutor::isAvailable : () -> false);
        this.batchExecutionSupport = new ToolBatchExecutionSupport(
                runMapper, runToolCallMapper, toolBridge, eventPublisher, this.persistenceSupport,
                clock, transactionTemplate, cancelPollInterval, toolConcurrency);
        this.subagentSupport = new ToolRoundSubagentSupport(
                subagentRunCoordinator, this.persistenceSupport, clock);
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
        return executeRound(
                run, result, messages, round, options, circuitBreaker, hasRecallTool,
                executionPrefixEndIndex, null, null);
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
        long epoch = run.getExecutionEpoch() != null ? run.getExecutionEpoch() : 1L;
        Instant now = clock.instant();

        WrittenExecutionMessage writtenCallMsg = recordAssistantToolCallsMessage(run, result, messages, epoch, now);
        if (writtenCallMsg == null) {
            return persistenceSupport.interruptedRound(run);
        }

        RoundStaging staging = new RoundStaging(
                result.toolCalls().size(),
                runToolCallMapper.selectMaxOrdinal(run.getId()) + 1L,
                writtenCallMsg.id(),
                writtenCallMsg.sequence(),
                epoch, round, now);
        ToolRoundOutcome classifyOutcome = classifyRoundToolCalls(run, result.toolCalls(), options, circuitBreaker,
                staging);
        if (classifyOutcome != null) {
            return classifyOutcome;
        }

        if (!staging.pendingApprovals.isEmpty()) {
            persistenceSupport.saveWaitingContextSnapshot(
                    run, epoch, staging.callMsgSeq, executionPrefixEndIndex, messages, midRunState);
            return persistenceSupport.suspendForToolApproval(
                    run, epoch, staging.pendingApprovals, staging.runnableTasks, staging.pendingSubagentDispatches);
        }

        return dispatchAndExecuteRound(
                run, messages, options, circuitBreaker, hasRecallTool,
                executionPrefixEndIndex, midRunState, rawToolOutputs, staging);
    }

    public ToolRoundOutcome executeApprovedTools(
            RunEntity run, List<RunToolCallEntity> approved, ToolOptions options) {
        long epoch = run.getExecutionEpoch() != null ? run.getExecutionEpoch() : 1L;
        List<PendingSubagentDispatch> pendingSubagentDispatches = new ArrayList<>();
        List<RunnableToolTask> runnableTasks = new ArrayList<>();

        for (int i = 0; i < approved.size(); i++) {
            RunToolCallEntity entity = approved.get(i);
            if (persistenceSupport.isRunOrParentCancelled(run)) {
                subagentRunCoordinator.cancelPendingDispatches(pendingSubagentDispatches);
                return ToolRoundOutcome.CANCELLED;
            }
            String argumentsJson = contextAssembler.resolveCallArgumentsJson(entity);
            if (ToolResultPersistenceSupport.isDispatchSubagentsCall(entity.getFunctionName(), entity.getToolId())) {
                ToolExecutionContext ctx = new ToolExecutionContext(
                        run.getId(), run.getSessionId(), run.getOwnerId(),
                        entity.getProtocolToolCallId(), entity.getFunctionName(),
                        argumentsJson, entity.getId(), options);
                PreparedToolCall prepared = toolBridge.prepareToolCall(RunEntityToolRunResolver.from(run), ctx);
                if (!subagentSupport.stageSubagentDispatch(
                        run, entity, argumentsJson, prepared, false, null, pendingSubagentDispatches, options)) {
                    return persistenceSupport.interruptedRound(run);
                }
                continue;
            }
            runnableTasks.add(new RunnableToolTask(i, entity, entity.getFunctionName(), argumentsJson, null, false));
        }

        PreDispatchOutcome preDispatch = subagentSupport.dispatchPendingSubagents(
                run, epoch, pendingSubagentDispatches, List.of(),
                "run_lease_lost_before_dispatch_subagents_after_approval");
        if (!pendingSubagentDispatches.isEmpty() && ToolRoundSubagentSupport.isPreDispatchAborted(preDispatch)) {
            return subagentSupport.resolveAbortedPreDispatch(run, pendingSubagentDispatches);
        }
        boolean hasDispatchedSubagents = preDispatch != null && preDispatch.status() == PreDispatchStatus.DISPATCHED;

        BatchExecutionResult batchResult = batchExecutionSupport.executeToolBatch(run, runnableTasks, options);
        ToolRoundOutcome batchAbort = subagentSupport.checkBatchAborted(
                run, batchResult.outcome(), hasDispatchedSubagents, pendingSubagentDispatches);
        if (batchAbort != null) {
            return batchAbort;
        }
        if (!hasDispatchedSubagents) {
            return ToolRoundOutcome.CONTINUE;
        }
        return subagentSupport.finalizeApprovedSubagentDispatches(run, epoch, preDispatch);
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
                    null, run.getSessionId(), run.getId(), "assistant",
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
            if (persistenceSupport.isRunOrParentCancelled(run)) {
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
        RunToolCallEntity entity = ToolResultPersistenceSupport.buildToolCallEntity(
                run.getId(), run.getSessionId(), tc.id(), staging.nextOrdinal++,
                prepared.toolId(), prepared.toolKind() != null ? prepared.toolKind() : "builtin",
                tc.name(), staging.epoch, staging.callMsgId, prepared.requiresApproval(),
                staging.round, prepared.safeSkillProjection());

        if (ToolResultPersistenceSupport.isDispatchSubagentsCall(tc.name(), prepared.toolId())) {
            return stageSubagentCallForSlot(run, entity, tc.arguments(), prepared, slotIndex, options, staging);
        }
        if (!prepared.isValid()) {
            circuitBreaker.recordFailure(tc.name(), tc.arguments());
            ToolExecutionResult failedRes = ToolResultPersistenceSupport
                    .formatFailedResultForLlm(prepared.validationError());
            List<ChatMessage> immediateMsgs = new ArrayList<>(1);
            if (!persistenceSupport.persistImmediateToolResult(run, entity, failedRes, true, immediateMsgs)) {
                return persistenceSupport.interruptedRound(run);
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
        RunToolCallEntity trippedEntity = ToolResultPersistenceSupport.buildToolCallEntity(
                run.getId(), run.getSessionId(), tc.id(), staging.nextOrdinal++,
                null, "builtin", tc.name(), staging.epoch, staging.callMsgId, false, staging.round, null);
        String llmMsg = ToolRetryPolicy.formatStructuredErrorForLlm(
                "tool_retry_circuit_open", tripMessage, 1, false, true);
        Map<String, Object> outcome = ToolRetryPolicy.enrichOutcomeWithRetryMetadata(
                Map.of("status", "error", "summary", tripMessage, "truncated", false), 1, false, true);
        ToolExecutionResult circuitFailure = new ToolExecutionResult(
                false, llmMsg, "tool_retry_circuit_open", outcome, false);
        List<ChatMessage> immediateMsgs = new ArrayList<>(1);
        if (!persistenceSupport.persistImmediateToolResult(run, trippedEntity, circuitFailure, true, immediateMsgs)) {
            return persistenceSupport.interruptedRound(run);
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
        if (!subagentSupport.stageSubagentDispatch(
                run, entity, argumentsJson, prepared, true, immediateMsgs,
                staging.pendingSubagentDispatches, options)) {
            return persistenceSupport.interruptedRound(run);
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
        PreDispatchOutcome preDispatch = subagentSupport.dispatchPendingSubagents(
                run, staging.epoch, staging.pendingSubagentDispatches,
                staging.runnableTasks.stream().map(RunnableToolTask::entity).toList(),
                "run_lease_lost_before_dispatch_subagents");
        if (!staging.pendingSubagentDispatches.isEmpty()
                && ToolRoundSubagentSupport.isPreDispatchAborted(preDispatch)) {
            return subagentSupport.resolveAbortedPreDispatch(run, staging.pendingSubagentDispatches);
        }

        List<RunnableToolTask> tasksToRun = staging.runnableTasks;
        if (preDispatch != null) {
            for (RejectedDispatchMessage rejected : preDispatch.rejectedMessages()) {
                ToolResultPersistenceSupport.fillSubagentSlotMessage(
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

        BatchExecutionResult batchResult = batchExecutionSupport.executeToolBatch(run, tasksToRun, options);
        ToolRoundOutcome batchAbort = subagentSupport.checkBatchAborted(
                run, batchResult.outcome(), hasDispatchedSubagents, staging.pendingSubagentDispatches);
        if (batchAbort != null) {
            return batchAbort;
        }

        applyBatchResultsToSlots(
                run, tasksToRun, batchResult, circuitBreaker, hasRecallTool,
                rawToolOutputs, staging.slotMessages);

        if (hasDispatchedSubagents) {
            ToolRoundOutcome finalizeAbort = subagentSupport.finalizeRoundSubagents(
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
            } else {
                circuitBreaker.recordFailure(task.functionName(), task.argumentsJson());
            }
            String callId = task.entity().getProtocolToolCallId();
            if (rawToolOutputs != null && callId != null && toolRes.outputText() != null) {
                rawToolOutputs.put(callId, toolRes.outputText());
            }
            slotMessages[task.slotIndex()] = ChatMessage.ofToolResult(
                    callId,
                    persistenceSupport.formatToolResultForContext(
                            run, task.entity(), toolRes.outputText(), hasRecallTool));
        }
    }

    private static int resolveToolConcurrency(RunWorkerProperties runWorkerProperties) {
        return runWorkerProperties == null ? 4 : Math.max(1, runWorkerProperties.getToolConcurrency());
    }

    private static Duration resolveCancelPollInterval(
            RunWorkerProperties runWorkerProperties, LlmProperties llmProperties) {
        if (runWorkerProperties != null) {
            return runWorkerProperties.resolveCancelPollInterval();
        }
        return (llmProperties != null ? llmProperties : new LlmProperties()).resolveCancelPollInterval();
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
