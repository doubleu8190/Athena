package com.athena.run.worker;

import com.athena.config.properties.LlmProperties;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.file.service.SessionFileService;
import com.athena.llm.client.LlmMessage;
import com.athena.llm.client.LlmStreamResult;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.service.ExecutionMessageWriter;
import com.athena.message.service.ExecutionMessageWriter.WrittenExecutionMessage;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.mapper.RunInputRequestMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.service.RunContextSnapshotStore;
import com.athena.run.service.RunContextSnapshotStore.RunContextSnapshot;
import com.athena.run.service.RunEventPublisher;
import com.athena.run.worker.SubagentDispatchHandler.DispatchResult;
import com.athena.run.worker.SubagentDispatchHandler.FinalizeResult;
import com.athena.run.worker.SubagentRunCoordinator.CompletedDispatchMessage;
import com.athena.run.worker.SubagentRunCoordinator.PendingSubagentDispatch;
import com.athena.run.worker.SubagentRunCoordinator.RejectedDispatchMessage;
import com.athena.run.worker.ToolBatchExecutor.BatchExecutionResult;
import com.athena.run.worker.ToolBatchExecutor.RunnableToolTask;
import com.athena.run.worker.ToolBatchExecutor.ToolPersistenceMode;
import com.athena.run.worker.ToolRoundClassifier.ApprovedBatch;
import com.athena.run.worker.ToolRoundClassifier.ClassifiedRound;
import com.athena.run.worker.compression.CompressionModels.MidRunCompressionState;
import com.athena.sandbox.SandboxToolExecutor;
import com.athena.session.mapper.SessionMapper;
import com.athena.tool.runtime.ToolExecutionBridge;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.tool.runtime.ToolOptions;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public class ToolRoundCoordinator {

    public enum ToolRoundOutcome {
        CONTINUE,
        WAITING_FOR_USER_ACTION,
        WAITING_FOR_SUBAGENTS,
        LEASE_LOST,
        CANCELLED
    }

    public record ToolRoundRequest(
            RunEntity run,
            LlmStreamResult result,
            List<LlmMessage> messages,
            int round,
            ToolOptions options,
            ToolFailureCircuitBreaker circuitBreaker,
            int executionPrefixEndIndex,
            MidRunCompressionState midRunState,
            Map<String, String> rawToolOutputs) {
    }

    private record DispatchAndBatchResult(
            @Nullable DispatchResult dispatch,
            @Nullable BatchExecutionResult batch,
            @Nullable ToolRoundOutcome abortOutcome) {

        static DispatchAndBatchResult aborted(ToolRoundOutcome outcome) {
            return new DispatchAndBatchResult(null, null, outcome);
        }
    }

    private final RunContextSnapshotStore snapshotStore;
    private final Clock clock;
    private final ToolResultRecorder resultRecorder;
    private final UserInteractionSuspender interactionSuspender;
    private final ToolBatchExecutor batchExecutor;
    private final SubagentDispatchHandler subagentHandler;
    private final ToolRoundClassifier roundClassifier;
    private final RunStopGuard stopGuard;

    @Autowired
    ToolRoundCoordinator(
            RunContextSnapshotStore snapshotStore,
            Clock clock,
            ToolResultRecorder resultRecorder,
            UserInteractionSuspender interactionSuspender,
            ToolBatchExecutor batchExecutor,
            SubagentDispatchHandler subagentHandler,
            ToolRoundClassifier roundClassifier,
            RunStopGuard stopGuard) {
        this.snapshotStore = snapshotStore;
        this.clock = clock;
        this.resultRecorder = resultRecorder;
        this.interactionSuspender = interactionSuspender;
        this.batchExecutor = batchExecutor;
        this.subagentHandler = subagentHandler;
        this.roundClassifier = roundClassifier;
        this.stopGuard = stopGuard;
    }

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
        this(
                snapshotStore,
                clock,
                buildStandaloneComponents(
                        runMapper,
                        runToolCallMapper,
                        runInputRequestMapper,
                        conversationMessageMapper,
                        sessionMapper,
                        executionMessageWriter,
                        toolBridge,
                        eventPublisher,
                        subagentRunCoordinator,
                        contextAssembler,
                        clock,
                        runWorkerProperties,
                        llmProperties,
                        transactionTemplate,
                        sessionFileService,
                        sandboxToolExecutor,
                        controlRegistry));
    }

    private record StandaloneComponents(
            ToolResultRecorder recorder,
            UserInteractionSuspender suspender,
            ToolBatchExecutor batchExecutor,
            SubagentDispatchHandler subagentHandler,
            ToolRoundClassifier roundClassifier,
            RunStopGuard stopGuard) {
    }

    private ToolRoundCoordinator(
            RunContextSnapshotStore snapshotStore,
            Clock clock,
            StandaloneComponents components) {
        this(
                snapshotStore,
                clock,
                components.recorder(),
                components.suspender(),
                components.batchExecutor(),
                components.subagentHandler(),
                components.roundClassifier(),
                components.stopGuard());
    }

    private static StandaloneComponents buildStandaloneComponents(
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
            Clock clock,
            RunWorkerProperties runWorkerProperties,
            LlmProperties llmProperties,
            TransactionTemplate transactionTemplate,
            @Nullable SessionFileService sessionFileService,
            @Nullable SandboxToolExecutor sandboxToolExecutor,
            RunExecutionControlRegistry controlRegistry) {
        RunStopGuard stopGuard = new RunStopGuard(runMapper, controlRegistry);
        ToolResultRecorder recorder = new ToolResultRecorder(
                runMapper,
                runToolCallMapper,
                executionMessageWriter,
                eventPublisher,
                subagentRunCoordinator,
                clock,
                llmProperties,
                transactionTemplate,
                sessionFileService,
                sandboxToolExecutor);
        UserInteractionSuspender suspender = new UserInteractionSuspender(
                runMapper,
                runToolCallMapper,
                runInputRequestMapper,
                conversationMessageMapper,
                sessionMapper,
                eventPublisher,
                subagentRunCoordinator,
                clock,
                transactionTemplate,
                stopGuard);
        ToolBatchExecutor batchExecutor = new ToolBatchExecutor(
                runMapper,
                runToolCallMapper,
                toolBridge,
                eventPublisher,
                subagentRunCoordinator,
                recorder,
                clock,
                runWorkerProperties,
                llmProperties,
                transactionTemplate,
                stopGuard);
        SubagentDispatchHandler subagentHandler = new SubagentDispatchHandler(
                subagentRunCoordinator, recorder, clock, stopGuard);
        ToolRoundClassifier roundClassifier = new ToolRoundClassifier(
                runToolCallMapper,
                toolBridge,
                contextAssembler,
                recorder,
                subagentHandler,
                stopGuard);
        return new StandaloneComponents(recorder, suspender, batchExecutor, subagentHandler, roundClassifier, stopGuard);
    }

    public ToolRoundOutcome executeRound(ToolRoundRequest request) {
        RunEntity run = request.run();
        long epoch = run.effectiveEpoch(1L);
        Instant now = clock.instant();

        WrittenExecutionMessage writtenCallMsg = resultRecorder.recordAssistantToolCallsMessage(
                run, request.result(), request.messages(), epoch, now);
        if (writtenCallMsg == null) {
            return stopGuard.resolveStopOutcome(run);
        }

        ClassifiedRound classified = roundClassifier.classifyRound(
                request, writtenCallMsg.id(), writtenCallMsg.sequence(), epoch, now);
        if (classified.abortOutcome() != null) {
            return classified.abortOutcome();
        }

        if (classified.requiresUserInteraction()) {
            saveWaitingContextSnapshot(request, epoch, classified.callMsgSeq());
            return interactionSuspender.suspend(
                    run,
                    epoch,
                    classified.pendingApprovals(),
                    classified.pendingUserInput(),
                    classified.syncToolEntities(),
                    classified.asyncDispatches());
        }

        DispatchAndBatchResult exec = dispatchAndRunBatch(
                run,
                epoch,
                request.options(),
                classified.asyncDispatches(),
                classified.syncTasks(),
                ToolPersistenceMode.INSERT_NEW,
                "");
        if (exec.abortOutcome() != null) {
            return exec.abortOutcome();
        }

        for (RejectedDispatchMessage rejected : exec.dispatch().rejectedMessages()) {
            classified.fillAsyncSlot(rejected.toolCallId(), rejected.outputText());
        }
        applyBatchResultsToSlots(request, classified.syncTasks(), exec.batch(), classified);

        if (exec.dispatch().dispatched()) {
            // 快照必须在 flushTo 之前写入，确保恢复时只含 assistant tool_calls 消息
            saveWaitingContextSnapshot(request, epoch, classified.callMsgSeq());
            FinalizeResult finalized = subagentHandler.finalizeOrSuspend(
                    run, epoch, exec.dispatch(), "run_lease_lost_before_waiting_subagents");
            if (finalized.stopOutcome() != null) {
                return finalized.stopOutcome();
            }
            for (CompletedDispatchMessage completed : finalized.completedMessages()) {
                classified.fillAsyncSlot(completed.toolCallId(), completed.outputText());
            }
        }

        classified.flushTo(request.messages());
        return ToolRoundOutcome.CONTINUE;
    }

    public ToolRoundOutcome executeApprovedTools(
            RunEntity run, List<RunToolCallEntity> approved, ToolOptions options) {
        long epoch = run.effectiveEpoch(1L);
        ApprovedBatch approvedBatch = roundClassifier.classifyApprovedTools(run, approved, options);
        if (approvedBatch.abortOutcome() != null) {
            return approvedBatch.abortOutcome();
        }

        DispatchAndBatchResult exec = dispatchAndRunBatch(
                run,
                epoch,
                options,
                approvedBatch.asyncDispatches(),
                approvedBatch.syncTasks(),
                ToolPersistenceMode.UPDATE_EXISTING,
                "_after_approval");
        if (exec.abortOutcome() != null) {
            return exec.abortOutcome();
        }

        if (exec.dispatch().dispatched()) {
            FinalizeResult finalized = subagentHandler.finalizeOrSuspend(
                    run, epoch, exec.dispatch(), "run_lease_lost_before_waiting_subagents_after_approval");
            if (finalized.stopOutcome() != null) {
                return finalized.stopOutcome();
            }
        }
        return ToolRoundOutcome.CONTINUE;
    }

    @SuppressWarnings("null")
    private DispatchAndBatchResult dispatchAndRunBatch(
            RunEntity run,
            long epoch,
            ToolOptions options,
            List<PendingSubagentDispatch> asyncDispatches,
            List<RunnableToolTask> syncTasks,
            ToolPersistenceMode initialPersistenceMode,
            String logSuffix) {
        List<RunToolCallEntity> siblingToolCalls = initialPersistenceMode == ToolPersistenceMode.INSERT_NEW
                ? syncTasks.stream().map(RunnableToolTask::entity).toList()
                : List.of();
        DispatchResult dispatch = subagentHandler.dispatch(
                run, epoch, asyncDispatches, siblingToolCalls,
                "run_lease_lost_before_dispatch_subagents" + logSuffix);
        if (dispatch.abortOutcome() != null) {
            return DispatchAndBatchResult.aborted(dispatch.abortOutcome());
        }

        ToolPersistenceMode batchMode = dispatch.siblingToolsPersisted()
                ? ToolPersistenceMode.UPDATE_EXISTING
                : initialPersistenceMode;
        BatchExecutionResult batch = batchExecutor.executeBatch(run, syncTasks, options, batchMode);
        if (batch.outcome() == ToolRoundOutcome.LEASE_LOST) {
            return DispatchAndBatchResult.aborted(ToolRoundOutcome.LEASE_LOST);
        }
        if (batch.outcome() == ToolRoundOutcome.CANCELLED
                || stopGuard.checkStop(run) == ToolRoundOutcome.CANCELLED) {
            subagentHandler.cancelOnUserCancel(run, dispatch.dispatched(), asyncDispatches);
            return DispatchAndBatchResult.aborted(ToolRoundOutcome.CANCELLED);
        }
        return new DispatchAndBatchResult(dispatch, batch, null);
    }

    private void applyBatchResultsToSlots(
            ToolRoundRequest request,
            List<RunnableToolTask> tasks,
            BatchExecutionResult batchResult,
            ClassifiedRound classified) {
        RunEntity run = request.run();
        ToolFailureCircuitBreaker circuitBreaker = request.circuitBreaker();
        Map<String, String> rawToolOutputs = request.rawToolOutputs();
        for (RunnableToolTask task : tasks) {
            ToolExecutionResult toolRes = batchResult.resultsBySlot().get(task.slotIndex());
            if (toolRes == null) {
                continue;
            }
            if (toolRes.success()) {
                circuitBreaker.recordSuccess(task.functionName(), task.argumentsJson());
            } else if (ToolResultRecorder.isPermissionDeniedFailure(toolRes)) {
                circuitBreaker.recordPermissionDenied(task.functionName(), task.argumentsJson());
            } else {
                circuitBreaker.recordFailure(task.functionName(), task.argumentsJson());
            }
            String callId = task.entity().getProtocolToolCallId();
            if (rawToolOutputs != null && callId != null && toolRes.outputText() != null) {
                rawToolOutputs.put(callId, toolRes.outputText());
            }
            classified.fillSlot(
                    task.slotIndex(),
                    resultRecorder.toContextToolMessage(run, task.entity(), toolRes.outputText()));
        }
    }

    private void saveWaitingContextSnapshot(ToolRoundRequest request, long epoch, long callMsgSeq) {
        List<LlmMessage> messages = request.messages();
        if (callMsgSeq <= 0L || messages == null || messages.isEmpty()) {
            return;
        }
        RunEntity run = request.run();
        snapshotStore.save(
                new RunContextSnapshot(
                        RunContextSnapshotStore.SCHEMA_VERSION,
                        run.getId(),
                        epoch,
                        run.getContextCutoffSequence(),
                        callMsgSeq,
                        Math.max(0, Math.min(request.executionPrefixEndIndex(), messages.size())),
                        List.copyOf(messages),
                        clock.instant(),
                        request.midRunState()));
    }
}
