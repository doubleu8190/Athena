package com.athena.run.worker;

import com.athena.common.Ids;
import com.athena.file.service.SessionFileService;
import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.message.service.ExecutionMessageWriter;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.enums.ToolKind;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels;
import com.athena.run.service.RunContextSnapshotStore;
import com.athena.run.service.RunContextSnapshotStore.RunContextSnapshot;
import com.athena.run.service.RunEventPublisher;
import com.athena.run.worker.SubagentRunCoordinator.PendingSubagentDispatch;
import com.athena.run.worker.ToolBatchExecutionSupport.RunnableToolTask;
import com.athena.run.worker.ToolRoundCoordinator.ToolRoundOutcome;
import com.athena.run.worker.compression.CompressionModels.MidRunCompressionState;
import com.athena.run.worker.compression.ToolOutputIngressSupport;
import com.athena.subagent.model.SubagentModels;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.tool.runtime.ToolRetryPolicy;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 工具调用记录落库、等待审批挂起、上下文快照保存与错误格式化辅助器。
 */
final class ToolResultPersistenceSupport {

    private final RunMapper runMapper;
    private final RunToolCallMapper runToolCallMapper;
    private final ExecutionMessageWriter executionMessageWriter;
    private final RunEventPublisher eventPublisher;
    private final SubagentRunCoordinator subagentRunCoordinator;
    private final RunContextSnapshotStore snapshotStore;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;
    private final int maxToolResultContextChars;
    private final SessionFileService sessionFileService;
    private final BooleanSupplier sandboxAvailableSupplier;

    ToolResultPersistenceSupport(
            RunMapper runMapper,
            RunToolCallMapper runToolCallMapper,
            ExecutionMessageWriter executionMessageWriter,
            RunEventPublisher eventPublisher,
            SubagentRunCoordinator subagentRunCoordinator,
            RunContextSnapshotStore snapshotStore,
            Clock clock,
            TransactionTemplate transactionTemplate,
            int maxToolResultContextChars) {
        this(runMapper, runToolCallMapper, executionMessageWriter, eventPublisher,
                subagentRunCoordinator, snapshotStore, clock, transactionTemplate,
                maxToolResultContextChars, null, () -> false);
    }

    ToolResultPersistenceSupport(
            RunMapper runMapper,
            RunToolCallMapper runToolCallMapper,
            ExecutionMessageWriter executionMessageWriter,
            RunEventPublisher eventPublisher,
            SubagentRunCoordinator subagentRunCoordinator,
            RunContextSnapshotStore snapshotStore,
            Clock clock,
            TransactionTemplate transactionTemplate,
            int maxToolResultContextChars,
            SessionFileService sessionFileService,
            BooleanSupplier sandboxAvailableSupplier) {
        this.runMapper = runMapper;
        this.runToolCallMapper = runToolCallMapper;
        this.executionMessageWriter = executionMessageWriter;
        this.eventPublisher = eventPublisher;
        this.subagentRunCoordinator = subagentRunCoordinator;
        this.snapshotStore = snapshotStore;
        this.clock = clock;
        this.transactionTemplate = transactionTemplate;
        this.maxToolResultContextChars = maxToolResultContextChars > 0
                ? maxToolResultContextChars
                : MidRunContextCompactor.MAX_TOOL_RESULT_CONTEXT_CHARS;
        this.sessionFileService = sessionFileService;
        this.sandboxAvailableSupplier = sandboxAvailableSupplier != null ? sandboxAvailableSupplier : () -> false;
    }

    String formatToolResultForContext(
            RunEntity run, RunToolCallEntity entity, String rawOutput, boolean hasRecallTool) {
        String recordId = entity != null ? entity.getId() : null;
        String protocolCallId = entity != null ? entity.getProtocolToolCallId() : null;
        boolean sandboxAvailable = sandboxAvailableSupplier.getAsBoolean();
        ToolOutputIngressSupport.OffloadResult offload = ToolOutputIngressSupport.tryOffloadStructuredList(
                sessionFileService,
                run != null ? run.getSessionId() : null,
                run != null ? run.getOwnerId() : null,
                recordId,
                rawOutput,
                maxToolResultContextChars,
                sandboxAvailable);
        return ToolOutputIngressSupport.truncateForContext(
                protocolCallId, rawOutput, maxToolResultContextChars, hasRecallTool, offload);
    }

    void saveWaitingContextSnapshot(
            RunEntity run,
            long epoch,
            long callMsgSeq,
            int executionPrefixEndIndex,
            List<ChatMessage> messages) {
        saveWaitingContextSnapshot(run, epoch, callMsgSeq, executionPrefixEndIndex, messages, null);
    }

    void saveWaitingContextSnapshot(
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

    ToolRoundOutcome suspendForToolApproval(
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

    boolean persistImmediateToolResult(
            RunEntity run,
            RunToolCallEntity entity,
            ToolExecutionResult result,
            boolean insert,
            List<ChatMessage> messages) {
        long epoch = run.getExecutionEpoch() != null ? run.getExecutionEpoch() : 1L;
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

    void persistToolResult(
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

    boolean isRunOrParentCancelled(RunEntity run) {
        RunStatus status = runMapper.selectStatusById(run.getId());
        if (RunModels.STATUS_CANCELLING.equals(status)
                || RunModels.STATUS_CANCELLED.equals(status)) {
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

    ToolRoundOutcome interruptedRound(RunEntity run) {
        return isRunOrParentCancelled(run) ? ToolRoundOutcome.CANCELLED : ToolRoundOutcome.LEASE_LOST;
    }

    static boolean isSubagentRun(RunEntity run) {
        return run != null && run.getDepth() != null && run.getDepth() > 0;
    }

    static boolean isDispatchSubagentsCall(String functionName, String toolId) {
        return SubagentModels.DISPATCH_SUBAGENTS_FUNCTION_NAME.equals(functionName)
                || SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID.equals(functionName)
                || SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID.equals(toolId);
    }

    static void fillSubagentSlotMessage(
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

    static RunToolCallEntity buildToolCallEntity(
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

    static Map<String, Object> buildToolCallEventPayload(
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

    static ToolExecutionResult formatFailedResultForLlm(ToolExecutionResult failure) {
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
}
