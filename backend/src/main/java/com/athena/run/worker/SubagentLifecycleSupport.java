package com.athena.run.worker;

import com.athena.common.Ids;
import com.athena.message.entity.ExecutionMessageEntity;
import com.athena.message.enums.ExecutionMessageRole;
import com.athena.message.mapper.ExecutionMessageMapper;
import com.athena.message.model.MessageModels;
import com.athena.message.model.MessagePart;
import com.athena.message.model.MessagePart.OpenAiToolCall;
import com.athena.message.model.MessagePart.ToolCallsPart;
import com.athena.message.service.ExecutionMessageWriter;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.mapper.RunInputRequestMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels;
import com.athena.run.service.RunContextSnapshotStore;
import com.athena.run.service.RunEventPublisher;
import com.athena.run.worker.SubagentRunCoordinator.CompletedDispatchMessage;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 子智能体中断恢复、终态回填、父 Run 唤醒与级联取消辅助组件。
 */
final class SubagentLifecycleSupport {

    private final RunMapper runMapper;
    private final RunToolCallMapper runToolCallMapper;
    private final RunInputRequestMapper runInputRequestMapper;
    private final ExecutionMessageMapper executionMessageMapper;
    private final ExecutionMessageWriter executionMessageWriter;
    private final RunEventPublisher eventPublisher;
    private final RunContextSnapshotStore snapshotStore;

    SubagentLifecycleSupport(
            RunMapper runMapper,
            RunToolCallMapper runToolCallMapper,
            RunInputRequestMapper runInputRequestMapper,
            ExecutionMessageMapper executionMessageMapper,
            ExecutionMessageWriter executionMessageWriter,
            RunEventPublisher eventPublisher,
            RunContextSnapshotStore snapshotStore) {
        this.runMapper = runMapper;
        this.runToolCallMapper = runToolCallMapper;
        this.runInputRequestMapper = runInputRequestMapper;
        this.executionMessageMapper = executionMessageMapper;
        this.executionMessageWriter = executionMessageWriter;
        this.eventPublisher = eventPublisher;
        this.snapshotStore = snapshotStore;
    }

    void recoverInterruptedToolsInTx(RunEntity run, long executionEpoch, Instant now) {
        for (RunToolCallEntity call : runToolCallMapper.selectInterruptedToolsForUpdate(
                run.getId(), executionEpoch)) {
            completeInterruptedTool(
                    run,
                    call,
                    findToolResult(run, call.getProtocolToolCallId()),
                    RunToolCallStatus.UNKNOWN,
                    "tool_execution_interrupted",
                    "工具执行中断，结果未知。",
                    now);
            runToolCallMapper.updateById(call);
        }
        backfillUnrecordedToolCalls(run, executionEpoch, now);
    }

    @SuppressWarnings("null")
    private void backfillUnrecordedToolCalls(RunEntity run, long executionEpoch, Instant now) {
        Set<String> recorded = new HashSet<>(runToolCallMapper.listProtocolToolCallIds(run.getId()));
        long ordinal = runToolCallMapper.selectMaxOrdinal(run.getId());
        List<ExecutionMessageEntity> messages = executionMessageMapper.selectList(
                new LambdaQueryWrapper<ExecutionMessageEntity>()
                        .eq(ExecutionMessageEntity::getRunId, run.getId())
                        .eq(ExecutionMessageEntity::getRole, ExecutionMessageRole.ASSISTANT)
                        .apply("parts @> jsonb_build_array(jsonb_build_object('type', CAST({0} AS text)))",
                                "tool_calls")
                        .orderByAsc(ExecutionMessageEntity::getSequence));
        for (ExecutionMessageEntity message : messages) {
            ordinal = backfillMessageToolCalls(run, message, executionEpoch, now, recorded, ordinal);
        }
    }

    private long backfillMessageToolCalls(
            RunEntity run,
            ExecutionMessageEntity message,
            long executionEpoch,
            Instant now,
            Set<String> recorded,
            long startOrdinal) {
        long ordinal = startOrdinal;
        for (MessagePart part : message.getParts()) {
            if (!(part instanceof ToolCallsPart calls) || calls.toolCalls() == null) {
                continue;
            }
            for (OpenAiToolCall tool : calls.toolCalls()) {
                if (!isBackfillableTool(tool, recorded)) {
                    continue;
                }
                insertBackfilledToolCall(run, message, tool, executionEpoch, ++ordinal, now);
            }
        }
        return ordinal;
    }

    private static boolean isBackfillableTool(OpenAiToolCall tool, Set<String> recorded) {
        return tool != null
                && tool.id() != null
                && !tool.id().isBlank()
                && tool.function() != null
                && tool.function().name() != null
                && recorded.add(tool.id());
    }

    private void insertBackfilledToolCall(
            RunEntity run,
            ExecutionMessageEntity message,
            OpenAiToolCall tool,
            long executionEpoch,
            long ordinal,
            Instant now) {
        RunToolCallEntity call = new RunToolCallEntity();
        call.setId(Ids.newId("rtcall"));
        call.setRunId(run.getId());
        call.setSessionId(run.getSessionId());
        call.setProtocolToolCallId(tool.id());
        call.setFunctionName(tool.function().name());
        call.setOrdinal(ordinal);
        call.setExecutionEpoch(executionEpoch);
        call.setCallMessageId(message.getId());
        call.setRoundNo(run.getLlmRequestCount() == null ? 0L : Math.max(0L, run.getLlmRequestCount() - 1L));
        call.setRequiresApproval(false);
        ExecutionMessageEntity existing = findToolResult(run, tool.id());
        if (existing == null) {
            completeInterruptedTool(run, call, null, RunToolCallStatus.FAILED,
                    "tool_execution_not_started", "工具执行前 Worker 中断。", now);
        } else {
            completeInterruptedTool(run, call, existing, RunToolCallStatus.UNKNOWN,
                    "tool_execution_interrupted", "工具执行记录不完整。", now);
        }
        runToolCallMapper.insert(call);
    }

    @SuppressWarnings("null")
    private ExecutionMessageEntity findToolResult(RunEntity run, String callId) {
        return executionMessageMapper.selectOne(
                new LambdaQueryWrapper<ExecutionMessageEntity>()
                        .eq(ExecutionMessageEntity::getRunId, run.getId())
                        .eq(ExecutionMessageEntity::getRole, ExecutionMessageRole.TOOL)
                        .eq(ExecutionMessageEntity::getThreadId, run.getId())
                        .eq(ExecutionMessageEntity::getProtocolToolCallId, callId));
    }

    private void completeInterruptedTool(
            RunEntity run,
            RunToolCallEntity call,
            ExecutionMessageEntity existing,
            RunToolCallStatus status,
            String code,
            String summary,
            Instant now) {
        String resultId = existing != null
                ? existing.getId()
                : executionMessageWriter.writeToolResult(
                        null, run.getSessionId(), run.getId(), call.getProtocolToolCallId(), summary, now);
        call.setResultMessageId(resultId);
        call.setStatus(status);
        call.setFinishedAt(now);
        call.setErrorCode(code);
        call.setOutcome(Map.of(
                "status", status == RunToolCallStatus.UNKNOWN ? "unknown" : "error",
                "summary", summary,
                "truncated", false));
    }

    void stopChildrenInTx(RunEntity parentRun, Instant now, String errorCode, String summary) {
        List<RunEntity> children = runMapper.listByParentRunIdForUpdate(parentRun.getId());
        if (children != null) {
            for (RunEntity child : children) {
                stopSingleChild(child, now, errorCode, summary);
            }
        }
        cancelToolCalls(runToolCallMapper.selectExecutingDispatchCalls(parentRun.getId()), now, errorCode, summary);
        cancelToolCalls(runToolCallMapper.selectApprovedCalls(parentRun.getId()), now, errorCode, summary);
        cancelToolCalls(runToolCallMapper.selectPendingApprovals(parentRun.getId()), now, errorCode, summary);
    }

    private void stopSingleChild(RunEntity child, Instant now, String errorCode, String summary) {
        RunStatus status = child.getStatus();
        if (status != null && (status.isTerminal() || status == RunStatus.CANCELLING)) {
            return;
        }
        if (status == RunStatus.RUNNING) {
            runMapper.update(
                    null,
                    new UpdateWrapper<RunEntity>()
                            .eq("id", child.getId())
                            .eq("status", RunStatus.RUNNING.value())
                            .set("status", RunStatus.CANCELLING.value())
                            .set("cancel_requested_at", now)
                            .set("updated_at", now));
            eventPublisher.publish(
                    child.getId(),
                    child.getSessionId(),
                    RunEventType.RUN_CANCELLING,
                    Map.of("run_id", child.getId(), "status", RunStatus.CANCELLING.value()));
            return;
        }
        runMapper.update(
                null,
                new UpdateWrapper<RunEntity>()
                        .eq("id", child.getId())
                        .set("status", RunStatus.CANCELLED.value())
                        .set("cancel_requested_at", now)
                        .set("finished_at", now)
                        .set("updated_at", now));
        runInputRequestMapper.closePendingByRunId(child.getId(), now);
        cancelToolCalls(runToolCallMapper.selectPendingApprovals(child.getId()), now, errorCode, summary);
        cancelToolCalls(runToolCallMapper.selectApprovedCalls(child.getId()), now, errorCode, summary);
        eventPublisher.publish(
                child.getId(),
                child.getSessionId(),
                RunEventType.RUN_CANCELLED,
                Map.of("run_id", child.getId(), "status", RunStatus.CANCELLED.value()));
        deleteSnapshotAfterCommit(child.getId());
    }

    void deleteSnapshotAfterCommit(String runId) {
        if (snapshotStore == null) {
            return;
        }
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            snapshotStore.delete(runId);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                snapshotStore.delete(runId);
            }
        });
    }

    void sweepAndResumeWaitingParent(RunEntity parent, Instant now) {
        backfillResidualExecutingCalls(parent, now);
        int resumed = runMapper.resumeFromWaitingForSubagents(parent.getId(), now);
        if (resumed > 0) {
            eventPublisher.publish(
                    parent.getId(),
                    parent.getSessionId(),
                    RunEventType.SUBAGENTS_RESUMED,
                    Map.of("run_id", parent.getId(), "status", RunStatus.QUEUED.value()));
        }
    }

    Map<String, String> backfillResidualExecutingCalls(RunEntity parent, Instant now) {
        Map<String, String> backfilledTexts = new LinkedHashMap<>();
        List<RunToolCallEntity> residualCalls = runToolCallMapper.selectExecutingDispatchCalls(parent.getId());
        if (residualCalls == null || residualCalls.isEmpty()) {
            return backfilledTexts;
        }
        Map<String, RunEntity> byParentCallId = indexChildrenByParentCallId(parent.getId());
        for (RunToolCallEntity call : residualCalls) {
            RunEntity child = byParentCallId.get(call.getProtocolToolCallId());
            RunStatus terminalStatus = child != null && child.getStatus() != null
                    ? child.getStatus()
                    : RunStatus.FAILED;
            String errCode = child != null ? child.getErrorCode() : "subagent_missing";
            String resolvedText = backfillParentToolCall(
                    parent, call, child, terminalStatus, null, errCode, now);
            if (call.getProtocolToolCallId() != null) {
                backfilledTexts.put(call.getProtocolToolCallId(), resolvedText);
            }
        }
        return backfilledTexts;
    }

    private Map<String, RunEntity> indexChildrenByParentCallId(String parentRunId) {
        List<RunEntity> children = runMapper.listByParentRunId(parentRunId);
        Map<String, RunEntity> byParentCallId = new LinkedHashMap<>();
        if (children != null) {
            for (RunEntity child : children) {
                if (child.getParentProtocolToolCallId() != null) {
                    byParentCallId.put(child.getParentProtocolToolCallId(), child);
                }
            }
        }
        return byParentCallId;
    }

    List<String> resolveWaitingSubRunIds(String parentRunId, List<String> dispatchedSubRunIds) {
        if (dispatchedSubRunIds != null && !dispatchedSubRunIds.isEmpty()) {
            return List.copyOf(dispatchedSubRunIds);
        }
        List<RunEntity> children = runMapper.listByParentRunId(parentRunId);
        if (children == null || children.isEmpty()) {
            return List.of();
        }
        List<String> activeIds = new ArrayList<>();
        for (RunEntity child : children) {
            if (child != null && child.getId() != null
                    && (child.getStatus() == null || !child.getStatus().isTerminal())) {
                activeIds.add(child.getId());
            }
        }
        return List.copyOf(activeIds);
    }

    List<CompletedDispatchMessage> loadCompletedDispatchMessages(
            RunEntity parent,
            List<String> dispatchedToolCallIds,
            Map<String, String> backfilledTexts) {
        if (dispatchedToolCallIds == null || dispatchedToolCallIds.isEmpty()) {
            return List.of();
        }
        List<CompletedDispatchMessage> completed = new ArrayList<>(dispatchedToolCallIds.size());
        for (String toolCallId : dispatchedToolCallIds) {
            if (toolCallId == null || toolCallId.isBlank()) {
                continue;
            }
            String text = resolveCompletedDispatchText(parent, toolCallId, backfilledTexts);
            completed.add(new CompletedDispatchMessage(toolCallId, text != null ? text : ""));
        }
        return List.copyOf(completed);
    }

    @SuppressWarnings("null")
    private String resolveCompletedDispatchText(
            RunEntity parent, String toolCallId, Map<String, String> backfilledTexts) {
        String text = backfilledTexts != null ? backfilledTexts.get(toolCallId) : null;
        if (text != null) {
            return text;
        }
        RunToolCallEntity call = runToolCallMapper.selectByRunAndCallId(
                parent.getId(), parent.getSessionId(), toolCallId);
        if (call != null && call.getResultMessageId() != null && !call.getResultMessageId().isBlank()) {
            ExecutionMessageEntity msg = executionMessageMapper.selectById(call.getResultMessageId());
            if (msg != null) {
                return MessageModels.extractText(msg.getParts());
            }
        }
        ExecutionMessageEntity toolMsg = executionMessageMapper.selectOne(
                new LambdaQueryWrapper<ExecutionMessageEntity>()
                        .eq(ExecutionMessageEntity::getRunId, parent.getId())
                        .eq(ExecutionMessageEntity::getRole, ExecutionMessageRole.TOOL)
                        .eq(ExecutionMessageEntity::getProtocolToolCallId, toolCallId)
                        .orderByDesc(ExecutionMessageEntity::getSequence)
                        .last("LIMIT 1"));
        if (toolMsg != null) {
            return MessageModels.extractText(toolMsg.getParts());
        }
        if (call != null && call.getOutcome() != null
                && call.getOutcome().get("summary") instanceof String summary) {
            return summary;
        }
        return null;
    }

    String backfillParentToolCall(
            RunEntity parent,
            RunToolCallEntity parentCall,
            RunEntity subRun,
            RunStatus terminalStatus,
            String finalOutputText,
            String safeErrorCode,
            Instant now) {
        String subRunId = subRun != null ? subRun.getId() : null;
        TerminalResolution res = resolveTerminalOutcome(
                subRun, subRunId, terminalStatus, finalOutputText, safeErrorCode);
        Map<String, Object> outcome = buildBackfillOutcome(subRun, subRunId, res);

        if (parentCall.getResultMessageId() == null
                && (parent.getStatus() == RunStatus.WAITING_FOR_SUBAGENTS
                        || parent.getStatus() == RunStatus.RUNNING)) {
            String resultMsgId = executionMessageWriter.writeToolResult(
                    null,
                    parent.getSessionId(),
                    parent.getId(),
                    parentCall.getProtocolToolCallId(),
                    res.resolvedText(),
                    now);
            parentCall.setResultMessageId(resultMsgId);
        }

        parentCall.setFinishedAt(now);
        parentCall.setStatus(res.callStatus());
        parentCall.setErrorCode(res.callErrCode());
        parentCall.setOutcome(outcome);
        runToolCallMapper.updateById(parentCall);
        return res.resolvedText();
    }

    private record TerminalResolution(
            String resolvedText,
            RunToolCallStatus callStatus,
            String outcomeStatus,
            String callErrCode) {
    }

    private TerminalResolution resolveTerminalOutcome(
            RunEntity subRun,
            String subRunId,
            RunStatus terminalStatus,
            String finalOutputText,
            String safeErrorCode) {
        if (terminalStatus == RunStatus.COMPLETED) {
            String text = finalOutputText != null
                    ? finalOutputText
                    : resolveSubRunFinalAssistantText(subRunId);
            return new TerminalResolution(
                    text != null ? text : "", RunToolCallStatus.COMPLETED, "ok", null);
        }
        if (terminalStatus == RunStatus.CANCELLED) {
            String err = safeErrorCode != null ? safeErrorCode : "run_cancelled";
            return new TerminalResolution(
                    "子智能体任务已取消。", RunToolCallStatus.CANCELLED, "cancelled", err);
        }
        String err = safeErrorCode != null
                ? safeErrorCode
                : (subRun != null && subRun.getErrorCode() != null
                        ? subRun.getErrorCode()
                        : "subagent_execution_failed");
        return new TerminalResolution(
                resolveFailureMessage(err), RunToolCallStatus.FAILED, "error", err);
    }

    private static String resolveFailureMessage(String err) {
        if ("run_execution_timeout".equals(err)) {
            return "子智能体执行超时。";
        }
        if ("run_worker_lost".equals(err)) {
            return "子智能体执行节点失联，任务已终止。";
        }
        if (RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED.equals(err)) {
            return "子智能体已达到最大推理轮次上限。";
        }
        return "子智能体执行失败（" + err + "）。";
    }

    private static Map<String, Object> buildBackfillOutcome(
            RunEntity subRun, String subRunId, TerminalResolution res) {
        String text = res.resolvedText();
        String summary = text.length() > 300 ? text.substring(0, 300) : text;
        Map<String, Object> outcome = new LinkedHashMap<>();
        outcome.put("status", res.outcomeStatus());
        if (subRunId != null) {
            outcome.put("sub_run_id", subRunId);
        }
        if (subRun != null && subRun.getSubagentSlug() != null) {
            outcome.put("subagent_slug", subRun.getSubagentSlug());
        }
        if (subRun != null && subRun.getSubagentName() != null) {
            outcome.put("subagent_name", subRun.getSubagentName());
        }
        outcome.put("summary", summary);
        outcome.put("truncated", false);
        return outcome;
    }

    void publishSubagentStatusChanged(
            String parentRunId,
            String sessionId,
            String subRunId,
            String parentToolCallId,
            String subagentSlug,
            String subagentName,
            RunStatus status,
            String safeErrorCode) {
        Map<String, Object> payload = new LinkedHashMap<>();
        if (subRunId != null) {
            payload.put("sub_run_id", subRunId);
        }
        if (parentToolCallId != null) {
            payload.put("parent_protocol_tool_call_id", parentToolCallId);
        }
        if (subagentSlug != null) {
            payload.put("subagent_slug", subagentSlug);
        }
        if (subagentName != null) {
            payload.put("subagent_name", subagentName);
        }
        payload.put("status", status != null ? status.value() : null);
        if (safeErrorCode != null && !safeErrorCode.isBlank()) {
            payload.put("error_code", safeErrorCode);
        }
        eventPublisher.publish(parentRunId, sessionId, RunEventType.SUBAGENT_STATUS_CHANGED, payload);
    }

    @SuppressWarnings("null")
    private String resolveSubRunFinalAssistantText(String subRunId) {
        if (subRunId == null || subRunId.isBlank()) {
            return "";
        }
        ExecutionMessageEntity lastAssistant = executionMessageMapper.selectOne(
                new LambdaQueryWrapper<ExecutionMessageEntity>()
                        .eq(ExecutionMessageEntity::getRunId, subRunId)
                        .eq(ExecutionMessageEntity::getRole, ExecutionMessageRole.ASSISTANT)
                        .orderByDesc(ExecutionMessageEntity::getSequence)
                        .last("LIMIT 1"));
        return lastAssistant != null ? MessageModels.extractText(lastAssistant.getParts()) : "";
    }

    void cancelToolCalls(
            List<RunToolCallEntity> calls, Instant now, String errorCode, String summary) {
        if (calls == null || calls.isEmpty()) {
            return;
        }
        for (RunToolCallEntity call : calls) {
            call.setStatus(RunToolCallStatus.CANCELLED);
            call.setFinishedAt(now);
            call.setErrorCode(errorCode);
            call.setOutcome(Map.of(
                    "status", "cancelled",
                    "summary", summary,
                    "truncated", false));
            runToolCallMapper.updateById(call);
        }
    }
}
