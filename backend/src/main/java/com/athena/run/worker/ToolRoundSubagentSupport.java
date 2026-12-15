package com.athena.run.worker;

import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.worker.SubagentRunCoordinator.CompletedDispatchMessage;
import com.athena.run.worker.SubagentRunCoordinator.FinalizeDispatchOutcome;
import com.athena.run.worker.SubagentRunCoordinator.FinalizeDispatchStatus;
import com.athena.run.worker.SubagentRunCoordinator.PendingSubagentDispatch;
import com.athena.run.worker.SubagentRunCoordinator.PreDispatchOutcome;
import com.athena.run.worker.SubagentRunCoordinator.PreDispatchStatus;
import com.athena.run.worker.SubagentRunCoordinator.PreparedSubagentDispatch;
import com.athena.run.worker.ToolRoundCoordinator.ToolRoundOutcome;
import com.athena.run.worker.compression.CompressionModels.MidRunCompressionState;
import com.athena.tool.runtime.ToolExecutionBridge.PreparedToolCall;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.tool.runtime.ToolExecutionBridge.ToolInterceptTarget;
import com.athena.tool.runtime.ToolExecutionBridge.ToolInterceptor;
import com.athena.tool.runtime.ToolOptions;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 工具轮次中的子智能体委派协同辅助组件，负责拦截、预检入队、挂起汇合与取消回滚。
 */
final class ToolRoundSubagentSupport {

    private static final Logger log = LoggerFactory.getLogger(ToolRoundSubagentSupport.class);

    private final SubagentRunCoordinator subagentRunCoordinator;
    private final ToolResultPersistenceSupport persistenceSupport;
    private final Clock clock;

    ToolRoundSubagentSupport(
            SubagentRunCoordinator subagentRunCoordinator,
            ToolResultPersistenceSupport persistenceSupport,
            Clock clock) {
        this.subagentRunCoordinator = subagentRunCoordinator;
        this.persistenceSupport = persistenceSupport;
        this.clock = clock;
    }

    PreDispatchOutcome dispatchPendingSubagents(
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
        if (isPreDispatchAborted(preDispatch) && !persistenceSupport.isRunOrParentCancelled(run)) {
            log.warn(
                    "{} run_id={} worker_id={} epoch={}",
                    leaseLostLogEvent, run.getId(), run.getWorkerId(), epoch);
        }
        return preDispatch;
    }

    static boolean isPreDispatchAborted(PreDispatchOutcome preDispatch) {
        return preDispatch == null
                || preDispatch.status() == PreDispatchStatus.LEASE_LOST_OR_CANCELLED;
    }

    ToolRoundOutcome resolveAbortedPreDispatch(
            RunEntity run, List<PendingSubagentDispatch> pendingDispatches) {
        if (persistenceSupport.isRunOrParentCancelled(run)) {
            subagentRunCoordinator.cancelPendingDispatches(pendingDispatches);
            return ToolRoundOutcome.CANCELLED;
        }
        return ToolRoundOutcome.LEASE_LOST;
    }

    ToolRoundOutcome checkBatchAborted(
            RunEntity run,
            ToolRoundOutcome batchOutcome,
            boolean hasDispatchedSubagents,
            List<PendingSubagentDispatch> pendingDispatches) {
        if (batchOutcome == ToolRoundOutcome.LEASE_LOST) {
            return ToolRoundOutcome.LEASE_LOST;
        }
        if (batchOutcome == ToolRoundOutcome.CANCELLED
                || persistenceSupport.isRunOrParentCancelled(run)) {
            if (hasDispatchedSubagents) {
                subagentRunCoordinator.cascadeCancelChildren(run, clock.instant());
            } else {
                subagentRunCoordinator.cancelPendingDispatches(pendingDispatches);
            }
            return ToolRoundOutcome.CANCELLED;
        }
        return null;
    }

    ToolRoundOutcome finalizeRoundSubagents(
            RunEntity run,
            long epoch,
            long callMsgSeq,
            int executionPrefixEndIndex,
            List<ChatMessage> messages,
            PreDispatchOutcome preDispatch,
            ChatMessage[] slotMessages,
            Map<String, Integer> subagentSlotByToolCallId,
            MidRunCompressionState midRunState) {
        persistenceSupport.saveWaitingContextSnapshot(
                run, epoch, callMsgSeq, executionPrefixEndIndex, messages, midRunState);
        FinalizeDispatchOutcome finalizeOutcome = subagentRunCoordinator.suspendParentOrCollectCompleted(
                run, epoch, preDispatch.dispatchedToolCallIds(), preDispatch.subRunIds());
        if (finalizeOutcome == null
                || finalizeOutcome.status() == FinalizeDispatchStatus.LEASE_LOST_OR_CANCELLED) {
            if (persistenceSupport.isRunOrParentCancelled(run)) {
                subagentRunCoordinator.cascadeCancelChildren(run, clock.instant());
                return ToolRoundOutcome.CANCELLED;
            }
            log.warn(
                    "run_lease_lost_before_waiting_subagents run_id={} worker_id={} epoch={}",
                    run.getId(), run.getWorkerId(), epoch);
            return ToolRoundOutcome.LEASE_LOST;
        }
        if (finalizeOutcome.status() == FinalizeDispatchStatus.SUSPENDED) {
            return ToolRoundOutcome.WAITING_FOR_SUBAGENTS;
        }
        for (CompletedDispatchMessage completed : finalizeOutcome.completedMessages()) {
            ToolResultPersistenceSupport.fillSubagentSlotMessage(
                    slotMessages, subagentSlotByToolCallId, completed.toolCallId(), completed.outputText());
        }
        return null;
    }

    ToolRoundOutcome finalizeApprovedSubagentDispatches(
            RunEntity run, long epoch, PreDispatchOutcome preDispatch) {
        FinalizeDispatchOutcome finalizeOutcome = subagentRunCoordinator.suspendParentOrCollectCompleted(
                run, epoch, preDispatch.dispatchedToolCallIds(), preDispatch.subRunIds());
        if (finalizeOutcome == null
                || finalizeOutcome.status() == FinalizeDispatchStatus.LEASE_LOST_OR_CANCELLED) {
            if (persistenceSupport.isRunOrParentCancelled(run)) {
                subagentRunCoordinator.cascadeCancelChildren(run, clock.instant());
                return ToolRoundOutcome.CANCELLED;
            }
            log.warn(
                    "run_lease_lost_before_waiting_subagents_after_approval run_id={} worker_id={} epoch={}",
                    run.getId(), run.getWorkerId(), epoch);
            return ToolRoundOutcome.LEASE_LOST;
        }
        return finalizeOutcome.status() == FinalizeDispatchStatus.SUSPENDED
                ? ToolRoundOutcome.WAITING_FOR_SUBAGENTS
                : ToolRoundOutcome.CONTINUE;
    }

    boolean stageSubagentDispatch(
            RunEntity run,
            RunToolCallEntity entity,
            String argumentsJson,
            PreparedToolCall prepared,
            boolean isNewEntity,
            List<ChatMessage> messages,
            List<PendingSubagentDispatch> pendingDispatches,
            ToolOptions options) {
        if (prepared != null && !prepared.isValid()) {
            return persistenceSupport.persistImmediateToolResult(
                    run, entity, prepared.validationError(), isNewEntity, messages);
        }
        if (options != null && options.interceptor() != null) {
            ToolExecutionResult intercepted = interceptSubagentDispatch(entity, prepared, options.interceptor());
            if (intercepted != null) {
                return persistenceSupport.persistImmediateToolResult(
                        run, entity, intercepted, isNewEntity, messages);
            }
        }
        PreparedSubagentDispatch prep = options == null || options.subagentIds() == null
                ? subagentRunCoordinator.prepareSubagentDispatch(run, argumentsJson)
                : subagentRunCoordinator.prepareSubagentDispatch(run, argumentsJson, options);
        if (!prep.valid()) {
            return persistenceSupport.persistImmediateToolResult(
                    run, entity, prep.failure(), isNewEntity, messages);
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
}
