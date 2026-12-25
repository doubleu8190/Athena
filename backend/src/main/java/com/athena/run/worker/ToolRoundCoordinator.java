package com.athena.run.worker;

import com.athena.common.BuiltinToolIds;
import com.athena.common.Ids;
import com.athena.common.execution.ExecutionControl;
import com.athena.common.execution.ExecutionStopReason;
import com.athena.config.properties.LlmProperties;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.file.service.SessionFileService;
import com.athena.llm.client.LlmMessage;
import com.athena.llm.client.LlmStreamResult;
import com.athena.llm.client.LlmToolCall;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.enums.ConversationMessageRole;
import com.athena.message.enums.ConversationMessageStatus;
import com.athena.message.enums.ExecutionMessageRole;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.model.MessagePart;
import com.athena.message.model.MessagePart.OpenAiToolCall;
import com.athena.message.service.ExecutionMessageWriter;
import com.athena.message.service.ExecutionMessageWriter.WrittenExecutionMessage;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunInputRequestEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunInputRequestStatus;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.enums.ToolKind;
import com.athena.run.mapper.RunInputRequestMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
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
        WAITING_FOR_USER_ACTION,
        WAITING_FOR_SUBAGENTS,
        LEASE_LOST,
        CANCELLED
    }

    private record PendingUserInputCall(
            RunToolCallEntity entity,
            String question,
            List<String> options,
            boolean allowMultiple) {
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
    private final RunInputRequestMapper runInputRequestMapper;
    private final ConversationMessageMapper conversationMessageMapper;
    private final SessionMapper sessionMapper;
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
    private final RunExecutionControlRegistry controlRegistry;

    public ToolRoundCoordinator(
            RunMapper runMapper,
            RunToolCallMapper runToolCallMapper,
            RunInputRequestMapper runInputRequestMapper,
            ConversationMessageMapper conversationMessageMapper,
            SessionMapper sessionMapper,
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
            @Nullable SessionFileService sessionFileService,
            @Nullable SandboxToolExecutor sandboxToolExecutor,
            RunExecutionControlRegistry controlRegistry) {
        this.runMapper = runMapper;
        this.runToolCallMapper = runToolCallMapper;
        this.runInputRequestMapper = runInputRequestMapper;
        this.conversationMessageMapper = conversationMessageMapper;
        this.sessionMapper = sessionMapper;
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
        this.controlRegistry = controlRegistry;
    }

    private ExecutionControl resolveControl(RunEntity run) {
        if (run == null || run.getId() == null) {
            return ExecutionControl.NONE;
        }
        return controlRegistry.getOrNone(run.getId());
    }

    private boolean isCancelled(RunEntity run, ExecutionControl control) {
        return control.isCancelled() || runMapper.isRunOrParentCancelled(run);
    }

    private ToolRoundOutcome resolveStopOutcome(RunEntity run, ExecutionControl control) {
        ExecutionStopReason reason = control != null ? control.stopReason() : ExecutionStopReason.NONE;
        if (reason == ExecutionStopReason.USER_CANCELLED) {
            return ToolRoundOutcome.CANCELLED;
        }
        if (reason == ExecutionStopReason.LEASE_LOST || reason == ExecutionStopReason.SHUTDOWN) {
            return ToolRoundOutcome.LEASE_LOST;
        }
        return runMapper.isRunOrParentCancelled(run)
                ? ToolRoundOutcome.CANCELLED
                : ToolRoundOutcome.LEASE_LOST;
    }

    public ToolRoundOutcome executeRound(
            RunEntity run,
            LlmStreamResult result,
            List<LlmMessage> messages,
            int round,
            ToolOptions options,
            ToolFailureCircuitBreaker circuitBreaker) {
        return executeRound(run, result, messages, round, options, circuitBreaker, 0, null, null);
    }

    public ToolRoundOutcome executeRound(
            RunEntity run,
            LlmStreamResult result,
            List<LlmMessage> messages,
            int round,
            ToolOptions options,
            ToolFailureCircuitBreaker circuitBreaker,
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

        if (!staging.pendingApprovals.isEmpty() || staging.pendingUserInput != null) {
            saveWaitingContextSnapshot(
                    run, epoch, staging.callMsgSeq, executionPrefixEndIndex, messages, midRunState);
            return suspendForUserInteractions(
                    run,
                    epoch,
                    staging.pendingApprovals,
                    staging.pendingUserInput,
                    staging.runnableTasks,
                    staging.pendingSubagentDispatches);
        }

        return dispatchAndExecuteRound(
                run, messages, options, circuitBreaker,
                executionPrefixEndIndex, midRunState, rawToolOutputs, staging);
    }

    private ToolRoundOutcome checkStopBeforeTool(
            RunEntity run,
            ExecutionControl control,
            List<PendingSubagentDispatch> pendingDispatches) {
        if (control.isAbortedWithoutUserCancel()) {
            return ToolRoundOutcome.LEASE_LOST;
        }
        if (control.isUserCancelled() || runMapper.isRunOrParentCancelled(run)) {
            if (!pendingDispatches.isEmpty()) {
                subagentRunCoordinator.cancelPendingDispatches(pendingDispatches);
            }
            return ToolRoundOutcome.CANCELLED;
        }
        return null;
    }

    public ToolRoundOutcome executeApprovedTools(
            RunEntity run, List<RunToolCallEntity> approved, ToolOptions options) {
        long epoch = run.effectiveEpoch(1L);
        ExecutionControl control = resolveControl(run);
        List<PendingSubagentDispatch> pendingSubagentDispatches = new ArrayList<>();
        List<RunnableToolTask> runnableTasks = new ArrayList<>();

        for (int i = 0; i < approved.size(); i++) {
            RunToolCallEntity entity = approved.get(i);
            ToolRoundOutcome stopOutcome = checkStopBeforeTool(run, control, pendingSubagentDispatches);
            if (stopOutcome != null) {
                return stopOutcome;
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
            RunEntity run, LlmStreamResult result, List<LlmMessage> messages, long epoch, Instant now) {
        List<OpenAiToolCall> toolCallItems = new ArrayList<>(result.toolCalls().size());
        for (LlmToolCall tc : result.toolCalls()) {
            toolCallItems.add(OpenAiToolCall.function(tc.id(), tc.name(), tc.argumentsJson()));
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
            messages.add(LlmMessage.ofAssistantToolCalls(result.content(), result.toolCalls()));
        }
        return writtenCallMsg;
    }

    private ToolRoundOutcome classifyRoundToolCalls(
            RunEntity run,
            List<LlmToolCall> toolCalls,
            ToolOptions options,
            ToolFailureCircuitBreaker circuitBreaker,
            RoundStaging staging) {
        ExecutionControl control = resolveControl(run);
        for (int i = 0; i < toolCalls.size(); i++) {
            LlmToolCall tc = toolCalls.get(i);
            if (control.isAbortedWithoutUserCancel()) {
                return ToolRoundOutcome.LEASE_LOST;
            }
            if (control.isUserCancelled() || runMapper.isRunOrParentCancelled(run)) {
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
            LlmToolCall tc,
            int slotIndex,
            ToolOptions options,
            ToolFailureCircuitBreaker circuitBreaker,
            RoundStaging staging) {
        var tripped = circuitBreaker.checkTripped(tc.name(), tc.argumentsJson());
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
            return stageSubagentCallForSlot(
                    run, entity, tc.argumentsJson(), prepared, slotIndex, options, staging);
        }
        if (!prepared.isValid()) {
            circuitBreaker.recordFailure(tc.name(), tc.argumentsJson());
            ToolExecutionResult failedRes = formatFailedResultForLlm(prepared.validationError());
            List<LlmMessage> immediateMsgs = new ArrayList<>(1);
            if (!persistImmediateToolResult(run, entity, failedRes, true, immediateMsgs)) {
                return interruptedRound(run);
            }
            staging.slotMessages[slotIndex] = immediateMsgs.get(0);
            return null;
        }
        if (isRequestUserInputCall(tc.name(), prepared.toolId())) {
            if (staging.pendingUserInput != null) {
                ToolExecutionResult dup = formatFailedResultForLlm(
                        ToolExecutionResult.error("single_user_input_per_round", "每轮仅允许调用一次 request_user_input。"));
                List<LlmMessage> immediateMsgs = new ArrayList<>(1);
                if (!persistImmediateToolResult(run, entity, dup, true, immediateMsgs)) {
                    return interruptedRound(run);
                }
                staging.slotMessages[slotIndex] = immediateMsgs.get(0);
                return null;
            }
            staging.pendingUserInput = buildPendingUserInputCall(entity, prepared.arguments());
            return null;
        }
        if (prepared.requiresApproval()) {
            entity.setStatus(RunToolCallStatus.PENDING_APPROVAL);
            entity.setApprovalRequestedAt(staging.now);
            staging.pendingApprovals.add(entity);
            return null;
        }
        staging.runnableTasks.add(
                new RunnableToolTask(slotIndex, entity, tc.name(), tc.argumentsJson(), prepared, true));
        return null;
    }

    private ToolRoundOutcome recordCircuitTrippedCall(
            RunEntity run, LlmToolCall tc, int slotIndex, String tripMessage, RoundStaging staging) {
        RunToolCallEntity trippedEntity = buildToolCallEntity(
                run.getId(), run.getSessionId(), tc.id(), staging.nextOrdinal++,
                null, "builtin", tc.name(), staging.epoch, staging.callMsgId, false, staging.round, null);
        String llmMsg = ToolRetryPolicy.formatStructuredErrorForLlm(
                "tool_retry_circuit_open", tripMessage, 1, false, true);
        Map<String, Object> outcome = ToolRetryPolicy.enrichOutcomeWithRetryMetadata(
                Map.of("status", "error", "summary", tripMessage, "truncated", false), 1, false, true);
        ToolExecutionResult circuitFailure = new ToolExecutionResult(
                false, llmMsg, "tool_retry_circuit_open", outcome, false);
        List<LlmMessage> immediateMsgs = new ArrayList<>(1);
        if (!persistImmediateToolResult(run, trippedEntity, circuitFailure, true, immediateMsgs)) {
            return interruptedRound(run);
        }
        staging.slotMessages[slotIndex] = immediateMsgs.get(0);
        return null;
    }

    private PreparedToolCall prepareToolCallOrFallback(
            RunEntity run, LlmToolCall tc, ToolOptions options) {
        ToolExecutionContext toolCtx = new ToolExecutionContext(
                run.getId(), run.getSessionId(), run.getOwnerId(),
                tc.id(), tc.name(), tc.argumentsJson(), null, options);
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
        List<LlmMessage> immediateMsgs = new ArrayList<>(1);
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
            List<LlmMessage> messages,
            ToolOptions options,
            ToolFailureCircuitBreaker circuitBreaker,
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
                run, tasksToRun, batchResult, circuitBreaker,
                rawToolOutputs, staging.slotMessages);

        if (hasDispatchedSubagents) {
            ToolRoundOutcome finalizeAbort = finalizeRoundSubagents(
                    run, staging.epoch, staging.callMsgSeq, executionPrefixEndIndex, messages,
                    preDispatch, staging.slotMessages, staging.subagentSlotByToolCallId, midRunState);
            if (finalizeAbort != null) {
                return finalizeAbort;
            }
        }

        for (LlmMessage msg : staging.slotMessages) {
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
            Map<String, String> rawToolOutputs,
            LlmMessage[] slotMessages) {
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
            slotMessages[task.slotIndex()] = LlmMessage.ofToolResult(
                    callId,
                    formatToolResultForContext(run, task.entity(), toolRes.outputText()));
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
        ExecutionControl control = resolveControl(run);
        Map<Integer, ToolExecutionResult> resultsBySlot = new LinkedHashMap<>(tasks.size());
        for (RunnableToolTask task : tasks) {
            if (isCancelled(run, control)) {
                Thread.interrupted();
                return new BatchExecutionResult(resolveStopOutcome(run, control), Map.of());
            }
            ToolExecutionResult singleRes = executeAndRecordToolCall(run, task, options, null);
            if (singleRes == null || Thread.currentThread().isInterrupted() || control.isCancelled()) {
                Thread.interrupted();
                return new BatchExecutionResult(resolveStopOutcome(run, control), Map.of());
            }
            resultsBySlot.put(task.slotIndex(), singleRes);
        }
        return new BatchExecutionResult(ToolRoundOutcome.CONTINUE, resultsBySlot);
    }

    private BatchExecutionResult executeConcurrently(
            RunEntity run, List<RunnableToolTask> tasks, ToolOptions options) {
        ExecutionControl control = resolveControl(run);
        boolean suppressRealtime = RunEventPublisher.isRealtimeSuppressed();
        Semaphore concurrencyLimiter = new Semaphore(toolConcurrency);
        AtomicBoolean batchAborted = new AtomicBoolean(false);
        CountDownLatch doneLatch = new CountDownLatch(tasks.size());
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        List<Future<ToolExecutionResult>> futures = new ArrayList<>(tasks.size());
        try (AutoCloseable cancelGuard = control.bind(() -> abortBatch(batchAborted, futures, executor))) {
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
                if (isCancelled(run, control)) {
                    abortBatch(batchAborted, futures, executor);
                    return new BatchExecutionResult(resolveStopOutcome(run, control), Map.of());
                }
            }
            if (control.isCancelled() || batchAborted.get()) {
                return new BatchExecutionResult(resolveStopOutcome(run, control), Map.of());
            }
            return collectConcurrentResults(run, tasks, futures, batchAborted, executor);
        } catch (InterruptedException ie) {
            abortBatch(batchAborted, futures, executor);
            Thread.interrupted();
            return new BatchExecutionResult(resolveStopOutcome(run, control), Map.of());
        } catch (Exception ex) {
            abortBatch(batchAborted, futures, executor);
            if (ex instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException("工具并发执行失败", ex);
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
        notifyParentSubagentIfActive(run, batchAborted);

        ToolExecutionResult rawRes = invokeToolBridge(run, task, options, batchAborted);
        if (isAbortedOrInterrupted(batchAborted)) {
            return null;
        }
        ToolExecutionResult toolRes = rawRes.success() ? rawRes : formatFailedResultForLlm(rawRes);
        ToolExecutionResult persisted = transactionTemplate.execute(status -> {
            if (runMapper.lockActiveLeaseOwner(run.getId(), run.getWorkerId(), epoch) == null) {
                return null;
            }
            persistToolResult(
                    run,
                    entity,
                    toolRes,
                    false,
                    !run.isSubagent() && isBatchActive(batchAborted));
            return toolRes;
        });
        if (persisted != null) {
            notifyParentSubagentIfActive(run, batchAborted);
        }
        return persisted;
    }

    private static boolean isBatchActive(AtomicBoolean batchAborted) {
        return batchAborted == null || !batchAborted.get();
    }

    private void notifyParentSubagentIfActive(RunEntity run, AtomicBoolean batchAborted) {
        if (run.isSubagent() && isBatchActive(batchAborted)) {
            subagentRunCoordinator.notifyParentSubagentStatusChanged(run, run.getStatus());
        }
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
                options,
                resolveControl(run));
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
            RunEntity run, RunToolCallEntity entity, String rawOutput) {
        if (isToolCallResultGetCall(entity)) {
            return rawOutput != null ? rawOutput : "";
        }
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
                sandboxAvailable).content();
    }

    private static boolean isToolCallResultGetCall(RunToolCallEntity entity) {
        if (entity == null) {
            return false;
        }
        return BuiltinToolIds.isToolCallResultGet(entity.getFunctionName())
                || BuiltinToolIds.isToolCallResultGet(entity.getToolId());
    }

    private void saveWaitingContextSnapshot(
            RunEntity run,
            long epoch,
            long callMsgSeq,
            int executionPrefixEndIndex,
            List<LlmMessage> messages,
            MidRunCompressionState midRunState) {
        if (callMsgSeq <= 0L || messages == null || messages.isEmpty()) {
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

    private ToolRoundOutcome suspendForUserInteractions(
            RunEntity run,
            long epoch,
            List<RunToolCallEntity> pendingApprovals,
            @Nullable PendingUserInputCall pendingUserInput,
            List<RunnableToolTask> deferredTools,
            List<PendingSubagentDispatch> deferredDispatches) {
        String runId = run.getId();
        Instant now = clock.instant();
        String inputRequestId = pendingUserInput != null ? Ids.newId("inpreq") : null;
        String questionMsgId = pendingUserInput != null ? Ids.newId("msg") : null;

        boolean suspended = Boolean.TRUE.equals(transactionTemplate.execute(status -> {
            if (runMapper.markWaitingStatusIfOwner(
                    runId, run.getWorkerId(), epoch, RunStatus.WAITING_FOR_USER_ACTION, now) == 0) {
                return false;
            }
            List<Map<String, Object>> pendingSummaries = new ArrayList<>();
            insertPendingApprovalsForSuspension(pendingApprovals, pendingSummaries);
            if (pendingUserInput != null) {
                insertPendingUserInputForSuspension(
                        run, pendingUserInput, inputRequestId, questionMsgId, now, pendingSummaries);
            }
            insertDeferredCallsAsApproved(deferredTools, deferredDispatches);
            publishWaitingForUserActionEvent(run, pendingSummaries, inputRequestId, questionMsgId);
            return true;
        }));
        if (!suspended) {
            return runMapper.isRunOrParentCancelled(run)
                    ? ToolRoundOutcome.CANCELLED
                    : ToolRoundOutcome.LEASE_LOST;
        }
        if (run.isSubagent()) {
            subagentRunCoordinator.notifyParentSubagentStatusChanged(
                    run, RunStatus.WAITING_FOR_USER_ACTION);
        } else {
            eventPublisher.applyTerminalRetention(runId);
        }
        return ToolRoundOutcome.WAITING_FOR_USER_ACTION;
    }

    private void insertPendingApprovalsForSuspension(
            List<RunToolCallEntity> pendingApprovals, List<Map<String, Object>> pendingSummaries) {
        for (RunToolCallEntity approval : pendingApprovals) {
            runToolCallMapper.insert(approval);
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("id", approval.getProtocolToolCallId());
            summary.put("type", "tool_approval");
            putIfNonNull(summary, "protocol_tool_call_id", approval.getProtocolToolCallId());
            putIfNonNull(summary, "tool_name", approval.getFunctionName());
            pendingSummaries.add(summary);
        }
    }

    private void insertPendingUserInputForSuspension(
            RunEntity run,
            PendingUserInputCall pendingUserInput,
            String inputRequestId,
            String questionMsgId,
            Instant now,
            List<Map<String, Object>> pendingSummaries) {
        String runId = run.getId();
        SessionEntity session = sessionMapper.selectByIdAndOwnerForUpdate(run.getSessionId(), run.getOwnerId());
        if (session == null) {
            throw new IllegalStateException("Session not found while suspending for user input: " + run.getSessionId());
        }
        long nextSeq = (session.getLastMessageSequence() != null ? session.getLastMessageSequence() : 0L) + 1L;
        session.setLastMessageSequence(nextSeq);
        session.setUpdatedAt(now);
        sessionMapper.updateById(session);

        ConversationMessageEntity questionMsg = new ConversationMessageEntity();
        questionMsg.setId(questionMsgId);
        questionMsg.setSessionId(run.getSessionId());
        questionMsg.setRole(ConversationMessageRole.ASSISTANT);
        questionMsg.setStatus(ConversationMessageStatus.COMPLETED);
        questionMsg.setSequence(nextSeq);
        questionMsg.setParts(MessagePart.textParts(pendingUserInput.question()));
        questionMsg.setRunId(runId);
        questionMsg.setContextTurnId(
                run.getTriggerMessageId() != null && !run.getTriggerMessageId().isBlank()
                        ? run.getTriggerMessageId()
                        : questionMsgId);
        questionMsg.setCreatedAt(now);
        questionMsg.setCompletedAt(now);
        questionMsg.setMetadata(Map.of());
        conversationMessageMapper.insert(questionMsg);

        RunInputRequestEntity req = new RunInputRequestEntity();
        req.setId(inputRequestId);
        req.setRunId(runId);
        req.setSessionId(run.getSessionId());
        req.setQuestionMessageId(questionMsgId);
        req.setProtocolToolCallId(pendingUserInput.entity().getProtocolToolCallId());
        req.setOptions(pendingUserInput.options());
        req.setAllowMultiple(pendingUserInput.allowMultiple());
        req.setStatus(RunInputRequestStatus.PENDING);
        req.setCreatedAt(now);
        runInputRequestMapper.insert(req);

        RunToolCallEntity inputCall = pendingUserInput.entity();
        inputCall.setStatus(RunToolCallStatus.EXECUTING);
        inputCall.setStartedAt(now);
        runToolCallMapper.insert(inputCall);

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("id", inputRequestId);
        summary.put("type", "user_input");
        putIfNonNull(summary, "protocol_tool_call_id", inputCall.getProtocolToolCallId());
        summary.put("tool_name", BuiltinToolIds.REQUEST_USER_INPUT_FUNCTION_NAME);
        summary.put("question_message_id", questionMsgId);
        pendingSummaries.add(summary);
    }

    private void insertDeferredCallsAsApproved(
            List<RunnableToolTask> deferredTools, List<PendingSubagentDispatch> deferredDispatches) {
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
    }

    private void publishWaitingForUserActionEvent(
            RunEntity run,
            List<Map<String, Object>> pendingSummaries,
            String inputRequestId,
            String questionMsgId) {
        Map<String, Object> eventPayload = new LinkedHashMap<>();
        eventPayload.put("run_id", run.getId());
        eventPayload.put("status", RunStatus.WAITING_FOR_USER_ACTION.value());
        eventPayload.put("pending_interactions", pendingSummaries);
        if (inputRequestId != null) {
            eventPayload.put("input_request_id", inputRequestId);
            eventPayload.put("question_message_id", questionMsgId);
        }
        eventPublisher.publish(
                run.getId(),
                run.getSessionId(),
                RunEventType.RUN_WAITING_FOR_USER_ACTION,
                eventPayload);
    }

    private static boolean isRequestUserInputCall(String functionName, String toolId) {
        return BuiltinToolIds.REQUEST_USER_INPUT_FUNCTION_NAME.equals(functionName)
                || BuiltinToolIds.REQUEST_USER_INPUT_TOOL_ID.equals(toolId);
    }

    private static PendingUserInputCall buildPendingUserInputCall(
            RunToolCallEntity entity, Map<String, Object> parsedArgs) {
        String question = parsedArgs != null && parsedArgs.get("question") instanceof String s ? s.trim() : "";
        List<String> options = new ArrayList<>();
        if (parsedArgs != null && parsedArgs.get("options") instanceof List<?> rawList) {
            for (Object item : rawList) {
                if (item instanceof String s) {
                    String trimmed = s.trim();
                    if (!trimmed.isEmpty() && !options.contains(trimmed)) {
                        options.add(trimmed);
                    }
                }
            }
        }
        boolean allowMultiple = !options.isEmpty()
                && parsedArgs != null
                && Boolean.TRUE.equals(parsedArgs.get("allow_multiple"));
        return new PendingUserInputCall(entity, question, List.copyOf(options), allowMultiple);
    }

    private boolean persistImmediateToolResult(
            RunEntity run,
            RunToolCallEntity entity,
            ToolExecutionResult result,
            boolean insert,
            List<LlmMessage> messages) {
        long epoch = run.effectiveEpoch(1L);
        boolean persisted = Boolean.TRUE.equals(transactionTemplate.execute(status -> {
            if (runMapper.lockActiveLeaseOwner(run.getId(), run.getWorkerId(), epoch) == null) {
                return false;
            }
            persistToolResult(run, entity, result, insert, false);
            return true;
        }));
        if (persisted) {
            if (run.isSubagent()) {
                subagentRunCoordinator.notifyParentSubagentStatusChanged(run, run.getStatus());
            }
            if (messages != null) {
                messages.add(
                        LlmMessage.ofToolResult(
                                entity.getProtocolToolCallId(),
                                formatToolResultForContext(run, entity, result.outputText())));
            }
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
        if (batchOutcome == ToolRoundOutcome.CANCELLED
                || resolveStopOutcome(run, resolveControl(run)) == ToolRoundOutcome.CANCELLED) {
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
            List<LlmMessage> messages,
            PreDispatchOutcome preDispatch,
            LlmMessage[] slotMessages,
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
            List<LlmMessage> messages,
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
        return resolveStopOutcome(run, resolveControl(run));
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
            LlmMessage[] slotMessages,
            Map<String, Integer> subagentSlotByToolCallId,
            String toolCallId,
            String outputText) {
        if (toolCallId == null || subagentSlotByToolCallId == null) {
            return;
        }
        Integer slotIndex = subagentSlotByToolCallId.get(toolCallId);
        if (slotIndex != null && slotIndex >= 0 && slotIndex < slotMessages.length) {
            slotMessages[slotIndex] = LlmMessage.ofToolResult(toolCallId, outputText != null ? outputText : "");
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
        PendingUserInputCall pendingUserInput;
        final List<PendingSubagentDispatch> pendingSubagentDispatches = new ArrayList<>();
        final Map<String, Integer> subagentSlotByToolCallId = new LinkedHashMap<>();
        final List<RunnableToolTask> runnableTasks = new ArrayList<>();
        final LlmMessage[] slotMessages;
        final String callMsgId;
        final long callMsgSeq;
        final long epoch;
        final int round;
        final Instant now;
        long nextOrdinal;

        RoundStaging(
                int totalCalls, long nextOrdinal, String callMsgId, long callMsgSeq,
                long epoch, int round, Instant now) {
            this.slotMessages = new LlmMessage[totalCalls];
            this.nextOrdinal = nextOrdinal;
            this.callMsgId = callMsgId;
            this.callMsgSeq = callMsgSeq;
            this.epoch = epoch;
            this.round = round;
            this.now = now;
        }
    }
}
