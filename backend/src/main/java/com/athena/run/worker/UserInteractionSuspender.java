package com.athena.run.worker;

import com.athena.common.BuiltinToolIds;
import com.athena.common.Ids;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.enums.ConversationMessageRole;
import com.athena.message.enums.ConversationMessageStatus;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.model.MessagePart;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunInputRequestEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunInputRequestStatus;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.mapper.RunInputRequestMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.service.RunEventPublisher;
import com.athena.run.worker.SubagentRunCoordinator.PendingSubagentDispatch;
import com.athena.run.worker.ToolRoundCoordinator.ToolRoundOutcome;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 人工交互挂起器：负责将存在工具审批或用户输入请求的轮次原子挂起为 WAITING_FOR_USER_ACTION，
 * 并将同轮其余可执行调用标记为 APPROVED 延后至恢复时执行。
 */
@Component
class UserInteractionSuspender {

    record PendingUserInputCall(
            RunToolCallEntity entity,
            String question,
            List<String> options,
            boolean allowMultiple) {
    }

    private final RunMapper runMapper;
    private final RunToolCallMapper runToolCallMapper;
    private final RunInputRequestMapper runInputRequestMapper;
    private final ConversationMessageMapper conversationMessageMapper;
    private final SessionMapper sessionMapper;
    private final RunEventPublisher eventPublisher;
    private final SubagentRunCoordinator subagentRunCoordinator;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;
    private final RunStopGuard stopGuard;

    UserInteractionSuspender(
            RunMapper runMapper,
            RunToolCallMapper runToolCallMapper,
            RunInputRequestMapper runInputRequestMapper,
            ConversationMessageMapper conversationMessageMapper,
            SessionMapper sessionMapper,
            RunEventPublisher eventPublisher,
            SubagentRunCoordinator subagentRunCoordinator,
            Clock clock,
            TransactionTemplate transactionTemplate,
            RunStopGuard stopGuard) {
        this.runMapper = runMapper;
        this.runToolCallMapper = runToolCallMapper;
        this.runInputRequestMapper = runInputRequestMapper;
        this.conversationMessageMapper = conversationMessageMapper;
        this.sessionMapper = sessionMapper;
        this.eventPublisher = eventPublisher;
        this.subagentRunCoordinator = subagentRunCoordinator;
        this.clock = clock;
        this.transactionTemplate = transactionTemplate;
        this.stopGuard = stopGuard;
    }

    static PendingUserInputCall buildPendingUserInputCall(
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

    ToolRoundOutcome suspend(
            RunEntity run,
            long epoch,
            List<RunToolCallEntity> pendingApprovals,
            @Nullable PendingUserInputCall pendingUserInput,
            List<RunToolCallEntity> deferredToolCalls,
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
            insertDeferredCallsAsApproved(deferredToolCalls, deferredDispatches);
            publishWaitingForUserActionEvent(run, pendingSummaries, inputRequestId, questionMsgId);
            return true;
        }));
        if (!suspended) {
            return stopGuard.resolveStopOutcome(run);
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
            List<RunToolCallEntity> deferredToolCalls, List<PendingSubagentDispatch> deferredDispatches) {
        for (RunToolCallEntity call : deferredToolCalls) {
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

    private static void putIfNonNull(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }
}
