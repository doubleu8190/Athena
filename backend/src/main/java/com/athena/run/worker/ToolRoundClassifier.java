package com.athena.run.worker;

import com.athena.common.BuiltinToolIds;
import com.athena.common.Ids;
import com.athena.llm.client.LlmMessage;
import com.athena.llm.client.LlmToolCall;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.enums.ToolKind;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.worker.SubagentRunCoordinator.PendingSubagentDispatch;
import com.athena.run.worker.ToolBatchExecutor.RunnableToolTask;
import com.athena.run.worker.ToolRoundCoordinator.ToolRoundOutcome;
import com.athena.run.worker.ToolRoundCoordinator.ToolRoundRequest;
import com.athena.run.worker.UserInteractionSuspender.PendingUserInputCall;
import com.athena.tool.runtime.ToolExecutionBridge;
import com.athena.tool.runtime.ToolExecutionBridge.PreparedToolCall;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionContext;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.tool.runtime.ToolOptions;
import com.athena.tool.runtime.ToolRetryPolicy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

@Component
class ToolRoundClassifier {

    record ApprovedBatch(
            List<PendingSubagentDispatch> asyncDispatches,
            List<RunnableToolTask> syncTasks,
            @Nullable ToolRoundOutcome abortOutcome) {

        static ApprovedBatch aborted(ToolRoundOutcome outcome) {
            return new ApprovedBatch(List.of(), List.of(), outcome);
        }
    }

    static final class ClassifiedRound {
        private final LlmMessage[] slotMessages;
        private final List<RunToolCallEntity> pendingApprovals = new ArrayList<>();
        private final List<PendingSubagentDispatch> asyncDispatches = new ArrayList<>();
        private final Map<String, Integer> asyncSlotByToolCallId = new LinkedHashMap<>();
        private final List<RunnableToolTask> syncTasks = new ArrayList<>();
        private final long callMsgSeq;
        private PendingUserInputCall pendingUserInput;
        private ToolRoundOutcome abortOutcome;

        ClassifiedRound(int totalCalls, long callMsgSeq) {
            this.slotMessages = new LlmMessage[totalCalls];
            this.callMsgSeq = callMsgSeq;
        }

        List<RunToolCallEntity> pendingApprovals() {
            return pendingApprovals;
        }

        @Nullable
        PendingUserInputCall pendingUserInput() {
            return pendingUserInput;
        }

        List<PendingSubagentDispatch> asyncDispatches() {
            return asyncDispatches;
        }

        List<RunnableToolTask> syncTasks() {
            return syncTasks;
        }

        long callMsgSeq() {
            return callMsgSeq;
        }

        @Nullable
        ToolRoundOutcome abortOutcome() {
            return abortOutcome;
        }

        boolean requiresUserInteraction() {
            return !pendingApprovals.isEmpty() || pendingUserInput != null;
        }

        List<RunToolCallEntity> syncToolEntities() {
            return syncTasks.stream().map(RunnableToolTask::entity).toList();
        }

        void addAsyncDispatch(int slotIndex, PendingSubagentDispatch dispatch) {
            asyncDispatches.add(dispatch);
            asyncSlotByToolCallId.put(dispatch.toolCall().getProtocolToolCallId(), slotIndex);
        }

        void fillSlot(int slotIndex, LlmMessage message) {
            if (slotIndex >= 0 && slotIndex < slotMessages.length) {
                slotMessages[slotIndex] = message;
            }
        }

        void fillAsyncSlot(String toolCallId, String outputText) {
            if (toolCallId == null) {
                return;
            }
            Integer slotIndex = asyncSlotByToolCallId.get(toolCallId);
            if (slotIndex != null) {
                fillSlot(slotIndex, LlmMessage.ofToolResult(toolCallId, outputText != null ? outputText : ""));
            }
        }

        void flushTo(List<LlmMessage> messages) {
            for (LlmMessage msg : slotMessages) {
                if (msg != null) {
                    messages.add(msg);
                }
            }
        }
    }

    private final RunToolCallMapper runToolCallMapper;
    private final ToolExecutionBridge toolBridge;
    private final RunContextAssembler contextAssembler;
    private final ToolResultRecorder resultRecorder;
    private final SubagentDispatchHandler subagentHandler;
    private final RunStopGuard stopGuard;

    ToolRoundClassifier(
            RunToolCallMapper runToolCallMapper,
            ToolExecutionBridge toolBridge,
            RunContextAssembler contextAssembler,
            ToolResultRecorder resultRecorder,
            SubagentDispatchHandler subagentHandler,
            RunStopGuard stopGuard) {
        this.runToolCallMapper = runToolCallMapper;
        this.toolBridge = toolBridge;
        this.contextAssembler = contextAssembler;
        this.resultRecorder = resultRecorder;
        this.subagentHandler = subagentHandler;
        this.stopGuard = stopGuard;
    }

    ClassifiedRound classifyRound(
            ToolRoundRequest request, String callMsgId, long callMsgSeq, long epoch, Instant now) {
        RunEntity run = request.run();
        List<LlmToolCall> toolCalls = request.result().toolCalls();
        ClassifiedRound classified = new ClassifiedRound(toolCalls.size(), callMsgSeq);
        long nextOrdinal = runToolCallMapper.selectMaxOrdinal(run.getId()) + 1L;

        for (int i = 0; i < toolCalls.size(); i++) {
            ToolRoundOutcome stopOutcome = checkStopAndCancelPending(run, classified.asyncDispatches);
            if (stopOutcome != null) {
                classified.abortOutcome = stopOutcome;
                return classified;
            }
            ToolCallDisposition disposition = classifyToolCall(
                    request, toolCalls.get(i), i, nextOrdinal++, callMsgId, epoch, now, classified);
            ToolRoundOutcome abort = applyDisposition(disposition, i, classified);
            if (abort != null) {
                classified.abortOutcome = abort;
                return classified;
            }
        }
        return classified;
    }

    ApprovedBatch classifyApprovedTools(
            RunEntity run, List<RunToolCallEntity> approved, ToolOptions options) {
        List<PendingSubagentDispatch> asyncDispatches = new ArrayList<>();
        List<RunnableToolTask> syncTasks = new ArrayList<>();

        for (int i = 0; i < approved.size(); i++) {
            ToolRoundOutcome stopOutcome = checkStopAndCancelPending(run, asyncDispatches);
            if (stopOutcome != null) {
                return ApprovedBatch.aborted(stopOutcome);
            }
            RunToolCallEntity entity = approved.get(i);
            String argumentsJson = contextAssembler.resolveCallArgumentsJson(entity);
            if (subagentHandler.supports(entity.getFunctionName(), entity.getToolId())) {
                ToolExecutionContext ctx = new ToolExecutionContext(
                        run.getId(), run.getSessionId(), run.getOwnerId(),
                        entity.getProtocolToolCallId(), entity.getFunctionName(),
                        argumentsJson, entity.getId(), options);
                PreparedToolCall prepared = toolBridge.prepareToolCall(RunEntityToolRunResolver.from(run), ctx);
                ToolCallDisposition disposition = subagentHandler.prepare(
                        run, entity, argumentsJson, prepared, false, options);
                if (disposition instanceof ToolCallDisposition.Aborted aborted) {
                    return ApprovedBatch.aborted(aborted.outcome());
                }
                if (disposition instanceof ToolCallDisposition.AsyncDispatch async) {
                    asyncDispatches.add(async.dispatch());
                }
                continue;
            }
            syncTasks.add(new RunnableToolTask(i, entity, entity.getFunctionName(), argumentsJson, null));
        }
        return new ApprovedBatch(asyncDispatches, syncTasks, null);
    }

    private ToolCallDisposition classifyToolCall(
            ToolRoundRequest request,
            LlmToolCall tc,
            int slotIndex,
            long ordinal,
            String callMsgId,
            long epoch,
            Instant now,
            ClassifiedRound classified) {
        RunEntity run = request.run();
        var tripped = request.circuitBreaker().checkTripped(tc.name(), tc.argumentsJson());
        if (tripped.isPresent()) {
            return buildCircuitTrippedDisposition(
                    run, tc, tripped.get().message(), ordinal, callMsgId, epoch, request.round());
        }

        ToolExecutionContext toolCtx = new ToolExecutionContext(
                run.getId(), run.getSessionId(), run.getOwnerId(),
                tc.id(), tc.name(), tc.argumentsJson(), null, request.options());
        PreparedToolCall prepared = toolBridge.prepareToolCall(RunEntityToolRunResolver.from(run), toolCtx);
        RunToolCallEntity entity = buildToolCallEntity(
                run.getId(), run.getSessionId(), tc.id(), ordinal,
                prepared.toolId(), prepared.toolKind() != null ? prepared.toolKind() : "builtin",
                tc.name(), epoch, callMsgId, prepared.requiresApproval(),
                request.round(), prepared.safeSkillProjection());

        if (subagentHandler.supports(tc.name(), prepared.toolId())) {
            return subagentHandler.prepare(
                    run, entity, tc.argumentsJson(), prepared, true, request.options());
        }
        if (!prepared.isValid()) {
            request.circuitBreaker().recordFailure(tc.name(), tc.argumentsJson());
            return persistImmediateDisposition(
                    run, entity, ToolResultRecorder.formatFailedResultForLlm(prepared.validationError()));
        }
        if (isRequestUserInputCall(tc.name(), prepared.toolId())) {
            return classifyUserInputCall(run, entity, prepared, classified);
        }
        if (prepared.requiresApproval()) {
            entity.setStatus(RunToolCallStatus.PENDING_APPROVAL);
            entity.setApprovalRequestedAt(now);
            return new ToolCallDisposition.WaitUserApproval(entity);
        }
        return new ToolCallDisposition.SyncRunnable(
                new RunnableToolTask(slotIndex, entity, tc.name(), tc.argumentsJson(), prepared));
    }

    private ToolRoundOutcome applyDisposition(
            ToolCallDisposition disposition, int slotIndex, ClassifiedRound classified) {
        return switch (disposition) {
            case ToolCallDisposition.Completed completed -> {
                classified.fillSlot(slotIndex, completed.message());
                yield null;
            }
            case ToolCallDisposition.WaitUserApproval approval -> {
                classified.pendingApprovals.add(approval.entity());
                yield null;
            }
            case ToolCallDisposition.WaitUserInput userInput -> {
                classified.pendingUserInput = userInput.inputCall();
                yield null;
            }
            case ToolCallDisposition.SyncRunnable runnable -> {
                classified.syncTasks.add(runnable.task());
                yield null;
            }
            case ToolCallDisposition.AsyncDispatch async -> {
                classified.addAsyncDispatch(slotIndex, async.dispatch());
                yield null;
            }
            case ToolCallDisposition.Aborted aborted -> aborted.outcome();
        };
    }

    private ToolCallDisposition classifyUserInputCall(
            RunEntity run, RunToolCallEntity entity, PreparedToolCall prepared, ClassifiedRound classified) {
        if (classified.pendingUserInput != null) {
            ToolExecutionResult dup = ToolResultRecorder.formatFailedResultForLlm(
                    ToolExecutionResult.error("single_user_input_per_round", "每轮仅允许调用一次 request_user_input。"));
            return persistImmediateDisposition(run, entity, dup);
        }
        return new ToolCallDisposition.WaitUserInput(
                UserInteractionSuspender.buildPendingUserInputCall(entity, prepared.arguments()));
    }

    private ToolCallDisposition buildCircuitTrippedDisposition(
            RunEntity run,
            LlmToolCall tc,
            String tripMessage,
            long ordinal,
            String callMsgId,
            long epoch,
            int round) {
        RunToolCallEntity trippedEntity = buildToolCallEntity(
                run.getId(), run.getSessionId(), tc.id(), ordinal,
                null, "builtin", tc.name(), epoch, callMsgId, false, round, null);
        String llmMsg = ToolRetryPolicy.formatStructuredErrorForLlm(
                "tool_retry_circuit_open", tripMessage, 1, false, true);
        Map<String, Object> outcome = ToolRetryPolicy.enrichOutcomeWithRetryMetadata(
                Map.of("status", "error", "summary", tripMessage, "truncated", false), 1, false, true);
        ToolExecutionResult circuitFailure = new ToolExecutionResult(
                false, llmMsg, "tool_retry_circuit_open", outcome, false);
        return persistImmediateDisposition(run, trippedEntity, circuitFailure);
    }

    private ToolCallDisposition persistImmediateDisposition(
            RunEntity run, RunToolCallEntity entity, ToolExecutionResult failure) {
        Optional<LlmMessage> msg = resultRecorder.persistImmediateToolResult(run, entity, failure, true);
        return msg.<ToolCallDisposition>map(ToolCallDisposition.Completed::new)
                .orElseGet(() -> new ToolCallDisposition.Aborted(stopGuard.resolveStopOutcome(run)));
    }

    @Nullable
    private ToolRoundOutcome checkStopAndCancelPending(
            RunEntity run, List<PendingSubagentDispatch> pendingDispatches) {
        ToolRoundOutcome stopOutcome = stopGuard.checkStop(run);
        if (stopOutcome == ToolRoundOutcome.CANCELLED) {
            subagentHandler.cancelOnUserCancel(run, false, pendingDispatches);
        }
        return stopOutcome;
    }

    private static boolean isRequestUserInputCall(String functionName, String toolId) {
        return BuiltinToolIds.REQUEST_USER_INPUT_FUNCTION_NAME.equals(functionName)
                || BuiltinToolIds.REQUEST_USER_INPUT_TOOL_ID.equals(toolId);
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
}
