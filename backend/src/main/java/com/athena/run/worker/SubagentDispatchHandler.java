package com.athena.run.worker;

import com.athena.llm.client.LlmMessage;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.worker.SubagentRunCoordinator.CompletedDispatchMessage;
import com.athena.run.worker.SubagentRunCoordinator.FinalizeDispatchOutcome;
import com.athena.run.worker.SubagentRunCoordinator.FinalizeDispatchStatus;
import com.athena.run.worker.SubagentRunCoordinator.PendingSubagentDispatch;
import com.athena.run.worker.SubagentRunCoordinator.PreDispatchOutcome;
import com.athena.run.worker.SubagentRunCoordinator.PreDispatchStatus;
import com.athena.run.worker.SubagentRunCoordinator.PreparedSubagentDispatch;
import com.athena.run.worker.SubagentRunCoordinator.RejectedDispatchMessage;
import com.athena.run.worker.ToolRoundCoordinator.ToolRoundOutcome;
import com.athena.subagent.model.SubagentModels;
import com.athena.tool.runtime.ToolExecutionBridge.PreparedToolCall;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.tool.runtime.ToolExecutionBridge.ToolInterceptTarget;
import com.athena.tool.runtime.ToolExecutionBridge.ToolInterceptor;
import com.athena.tool.runtime.ToolOptions;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

/**
 * 子智能体异步工具处理器：将 dispatch_subagents 的预检、拦截、前置派发、汇合挂起与级联取消
 * 收口为统一工具协议，避免协调器直接耦合子智能体状态机细节。
 */
@Component
class SubagentDispatchHandler {

    private static final Logger log = LoggerFactory.getLogger(SubagentDispatchHandler.class);

    record DispatchResult(
            boolean dispatched,
            boolean siblingToolsPersisted,
            @Nullable PreDispatchOutcome rawOutcome,
            List<RejectedDispatchMessage> rejectedMessages,
            @Nullable ToolRoundOutcome abortOutcome) {

        static DispatchResult empty() {
            return new DispatchResult(false, false, null, List.of(), null);
        }

        static DispatchResult aborted(ToolRoundOutcome outcome) {
            return new DispatchResult(false, false, null, List.of(), outcome);
        }

        static DispatchResult of(PreDispatchOutcome raw) {
            return new DispatchResult(
                    raw.status() == PreDispatchStatus.DISPATCHED,
                    true,
                    raw,
                    raw.rejectedMessages(),
                    null);
        }
    }

    record FinalizeResult(
            @Nullable ToolRoundOutcome stopOutcome,
            List<CompletedDispatchMessage> completedMessages) {

        static FinalizeResult stopped(ToolRoundOutcome outcome) {
            return new FinalizeResult(outcome, List.of());
        }

        static FinalizeResult completed(List<CompletedDispatchMessage> messages) {
            return new FinalizeResult(null, messages);
        }
    }

    private final SubagentRunCoordinator subagentRunCoordinator;
    private final ToolResultRecorder resultRecorder;
    private final Clock clock;
    private final RunStopGuard stopGuard;

    SubagentDispatchHandler(
            SubagentRunCoordinator subagentRunCoordinator,
            ToolResultRecorder resultRecorder,
            Clock clock,
            RunStopGuard stopGuard) {
        this.subagentRunCoordinator = subagentRunCoordinator;
        this.resultRecorder = resultRecorder;
        this.clock = clock;
        this.stopGuard = stopGuard;
    }

    boolean supports(String functionName, String toolId) {
        return SubagentModels.DISPATCH_SUBAGENTS_FUNCTION_NAME.equals(functionName)
                || SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID.equals(functionName)
                || SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID.equals(toolId);
    }

    ToolCallDisposition prepare(
            RunEntity run,
            RunToolCallEntity entity,
            String argumentsJson,
            @Nullable PreparedToolCall prepared,
            boolean isNewEntity,
            @Nullable ToolOptions options) {
        if (prepared != null && !prepared.isValid()) {
            return persistImmediateDisposition(run, entity, prepared.validationError(), isNewEntity);
        }
        if (options != null && options.interceptor() != null) {
            ToolExecutionResult intercepted = intercept(entity, prepared, options.interceptor());
            if (intercepted != null) {
                return persistImmediateDisposition(run, entity, intercepted, isNewEntity);
            }
        }
        PreparedSubagentDispatch prep = subagentRunCoordinator.prepareSubagentDispatch(
                run, argumentsJson, options != null ? options : ToolOptions.DEFAULT);
        if (!prep.valid()) {
            return persistImmediateDisposition(run, entity, prep.failure(), isNewEntity);
        }
        return new ToolCallDisposition.AsyncDispatch(new PendingSubagentDispatch(entity, prep, !isNewEntity));
    }

    DispatchResult dispatch(
            RunEntity run,
            long epoch,
            List<PendingSubagentDispatch> pendingDispatches,
            List<RunToolCallEntity> siblingToolCalls,
            String leaseLostLogEvent) {
        if (pendingDispatches == null || pendingDispatches.isEmpty()) {
            return DispatchResult.empty();
        }
        PreDispatchOutcome preDispatch = subagentRunCoordinator.dispatchSubRuns(
                run, epoch, pendingDispatches, siblingToolCalls);
        if (preDispatch == null || preDispatch.status() == PreDispatchStatus.LEASE_LOST_OR_CANCELLED) {
            ToolRoundOutcome outcome = stopGuard.resolveStopOutcome(run);
            if (outcome == ToolRoundOutcome.CANCELLED) {
                subagentRunCoordinator.cancelPendingDispatches(pendingDispatches);
                return DispatchResult.aborted(outcome);
            }
            log.warn(
                    "{} run_id={} worker_id={} epoch={}",
                    leaseLostLogEvent, run.getId(), run.getWorkerId(), epoch);
            return DispatchResult.aborted(outcome);
        }
        return DispatchResult.of(preDispatch);
    }

    FinalizeResult finalizeOrSuspend(
            RunEntity run,
            long epoch,
            DispatchResult dispatchResult,
            String leaseLostLogEvent) {
        if (dispatchResult == null || !dispatchResult.dispatched() || dispatchResult.rawOutcome() == null) {
            return FinalizeResult.completed(List.of());
        }
        PreDispatchOutcome preDispatch = dispatchResult.rawOutcome();
        FinalizeDispatchOutcome finalizeOutcome = subagentRunCoordinator.suspendParentOrCollectCompleted(
                run, epoch, preDispatch.dispatchedToolCallIds(), preDispatch.subRunIds());
        if (finalizeOutcome == null
                || finalizeOutcome.status() == FinalizeDispatchStatus.LEASE_LOST_OR_CANCELLED) {
            ToolRoundOutcome outcome = stopGuard.resolveStopOutcome(run);
            if (outcome == ToolRoundOutcome.CANCELLED) {
                subagentRunCoordinator.cascadeCancelChildren(run, clock.instant());
                return FinalizeResult.stopped(outcome);
            }
            log.warn(
                    "{} run_id={} worker_id={} epoch={}",
                    leaseLostLogEvent, run.getId(), run.getWorkerId(), epoch);
            return FinalizeResult.stopped(outcome);
        }
        if (finalizeOutcome.status() == FinalizeDispatchStatus.SUSPENDED) {
            return FinalizeResult.stopped(ToolRoundOutcome.WAITING_FOR_SUBAGENTS);
        }
        return FinalizeResult.completed(finalizeOutcome.completedMessages());
    }

    void cancelOnUserCancel(
            RunEntity run, boolean alreadyDispatched, List<PendingSubagentDispatch> pendingDispatches) {
        if (alreadyDispatched) {
            subagentRunCoordinator.cascadeCancelChildren(run, clock.instant());
        } else if (pendingDispatches != null && !pendingDispatches.isEmpty()) {
            subagentRunCoordinator.cancelPendingDispatches(pendingDispatches);
        }
    }

    private ToolCallDisposition persistImmediateDisposition(
            RunEntity run,
            RunToolCallEntity entity,
            ToolExecutionResult result,
            boolean isNewEntity) {
        Optional<LlmMessage> msg = resultRecorder.persistImmediateToolResult(run, entity, result, isNewEntity);
        return msg.<ToolCallDisposition>map(ToolCallDisposition.Completed::new)
                .orElseGet(() -> new ToolCallDisposition.Aborted(stopGuard.resolveStopOutcome(run)));
    }

    private ToolExecutionResult intercept(
            RunToolCallEntity entity, @Nullable PreparedToolCall prepared, ToolInterceptor interceptor) {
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
