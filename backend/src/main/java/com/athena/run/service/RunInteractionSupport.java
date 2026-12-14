package com.athena.run.service;

import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunInputRequestEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.ApprovalDecision;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunInputRequestStatus;
import com.athena.run.enums.RunRequestOperation;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.mapper.RunInputRequestMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels;
import com.athena.run.model.RunModels.RunAnswerRequest;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunModels.RunToolApprovalRequest;
import com.athena.run.service.RunSubmissionSupport.AppendedUserMessage;
import com.athena.run.worker.SubagentRunCoordinator;
import com.athena.message.enums.ExecutionMessageRole;
import com.athena.message.service.ExecutionMessageWriter;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.http.HttpStatus;

/**
 * Run 取消、补充输入回复与工具审批交互辅助器。
 */
final class RunInteractionSupport {

    private final SessionMapper sessionMapper;
    private final RunMapper runMapper;
    private final RunInputRequestMapper runInputRequestMapper;
    private final RunToolCallMapper runToolCallMapper;
    private final ExecutionMessageWriter executionMessageWriter;
    private final RunEventPublisher eventPublisher;
    private final Clock clock;
    private final ToolCallProjectionHelper toolCallProjectionHelper;
    private final SubagentRunCoordinator subagentRunCoordinator;
    private final RunContextSnapshotStore snapshotStore;
    private final RunSnapshotService runSnapshotService;
    private final RunResponseProjector responseProjector;
    private final RunSubmissionSupport submissionSupport;

    RunInteractionSupport(
            SessionMapper sessionMapper,
            RunMapper runMapper,
            RunInputRequestMapper runInputRequestMapper,
            RunToolCallMapper runToolCallMapper,
            ExecutionMessageWriter executionMessageWriter,
            RunEventPublisher eventPublisher,
            Clock clock,
            ToolCallProjectionHelper toolCallProjectionHelper,
            SubagentRunCoordinator subagentRunCoordinator,
            RunContextSnapshotStore snapshotStore,
            RunSnapshotService runSnapshotService,
            RunResponseProjector responseProjector,
            RunSubmissionSupport submissionSupport) {
        this.sessionMapper = sessionMapper;
        this.runMapper = runMapper;
        this.runInputRequestMapper = runInputRequestMapper;
        this.runToolCallMapper = runToolCallMapper;
        this.executionMessageWriter = executionMessageWriter;
        this.eventPublisher = eventPublisher;
        this.clock = clock;
        this.toolCallProjectionHelper = toolCallProjectionHelper;
        this.subagentRunCoordinator = subagentRunCoordinator;
        this.snapshotStore = snapshotStore;
        this.runSnapshotService = runSnapshotService;
        this.responseProjector = responseProjector;
        this.submissionSupport = submissionSupport;
    }

    RunResponse cancelRun(String sessionId, String ownerId, String runId) {
        RunEntity run = runMapper.selectByIdSessionOwnerForUpdate(runId, sessionId, ownerId);
        if (run == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "run_not_found");
        }
        RunStatus status = run.getStatus();
        if (status != null && (status.isTerminal() || status == RunStatus.CANCELLING)) {
            return responseProjector.toRunResponse(run, false);
        }

        Instant now = clock.instant();
        boolean isRootRun = run.getDepth() == null || run.getDepth() == 0;
        if (status == RunStatus.RUNNING) {
            markRunCancelling(run, sessionId, ownerId, isRootRun, now);
        } else {
            markRunCancelledImmediately(run, sessionId, ownerId, isRootRun, now);
        }
        return responseProjector.toRunResponse(
                runMapper.selectByIdSessionOwner(runId, sessionId, ownerId), false);
    }

    RunResponse answerInputRequest(
            String sessionId,
            String ownerId,
            String runId,
            String inputRequestId,
            RunAnswerRequest req) {
        validateAnswerRequest(req);

        SessionEntity session = sessionMapper.selectActiveByIdAndOwnerForUpdate(sessionId, ownerId);
        if (session == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_not_found");
        }

        String fingerprint = RunModels.sha256Hex("answer|" + runId + "|" + inputRequestId + "|" + req.text());
        RunResponse replay = submissionSupport.findIdempotentReplay(
                ownerId, sessionId, RunRequestOperation.ANSWER, req.requestId(), fingerprint, runId);
        if (replay != null) {
            return replay;
        }

        RunEntity run = requireRunInStatusForUpdate(
                runId, sessionId, ownerId, RunStatus.WAITING_FOR_INPUT, "run_not_waiting_for_input");
        RunInputRequestEntity inputReq = runInputRequestMapper.selectByIdAndRunForUpdate(inputRequestId, runId,
                sessionId);
        if (inputReq == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "input_request_not_found");
        }
        if (inputReq.getStatus() != RunInputRequestStatus.PENDING) {
            throw new DomainException(HttpStatus.CONFLICT, "input_request_not_pending");
        }

        Instant now = clock.instant();
        AppendedUserMessage answerMsg = submissionSupport.appendSessionUserMessage(
                session,
                runId,
                req.text(),
                inputReq.getQuestionMessageId(),
                run.getTriggerMessageId(),
                now);
        String answerMsgId = answerMsg.messageId();

        inputReq.setStatus(RunInputRequestStatus.ANSWERED);
        inputReq.setAnswerMessageId(answerMsgId);
        inputReq.setAnsweredAt(now);
        runInputRequestMapper.updateById(inputReq);

        boolean isSubagent = run.getDepth() != null && run.getDepth() > 0;
        if (isSubagent) {
            executionMessageWriter.writeParts(
                    null, sessionId, runId, ExecutionMessageRole.USER, answerMsg.parts(), null, answerMsgId, now);
        }

        // 仅局部更新入队与上下文截断字段，避免全字段 updateById 覆盖 event_sequence
        runMapper.update(
                null,
                new UpdateWrapper<RunEntity>()
                        .eq("id", runId)
                        .eq("session_id", sessionId)
                        .eq("owner_id", ownerId)
                        .set("status", RunStatus.QUEUED.value())
                        .set("context_cutoff_sequence", answerMsg.sequence())
                        .set("queued_at", now)
                        .set("updated_at", now));

        submissionSupport.recordRunRequest(
                ownerId,
                sessionId,
                RunRequestOperation.ANSWER,
                req.requestId(),
                fingerprint,
                Map.of("run_id", runId),
                now);
        eventPublisher.publish(
                runId,
                sessionId,
                RunEventType.INPUT_REQUEST_ANSWERED,
                Map.of("input_request_id", inputRequestId, "answer_message_id", answerMsgId));
        eventPublisher.publish(
                runId,
                sessionId,
                RunEventType.RUN_QUEUED,
                Map.of("run_id", runId, "status", RunStatus.QUEUED.value()));
        if (isSubagent && run.getParentRunId() != null && !run.getParentRunId().isBlank()) {
            RunSubmissionSupport.runAfterCommit(
                    () -> subagentRunCoordinator.notifyParentSubagentStatusChanged(run, RunStatus.QUEUED));
        }

        return responseProjector.toRunResponse(
                runMapper.selectByIdSessionOwner(runId, sessionId, ownerId), false);
    }

    RunResponse approveOrRejectToolCall(
            String sessionId,
            String ownerId,
            String runId,
            String callId,
            RunToolApprovalRequest req) {
        if (req == null || req.requestId() == null || req.requestId().isBlank() || req.decision() == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "run_approval_invalid");
        }

        String expectedScriptSha = req.expectedScriptSha256() != null
                ? req.expectedScriptSha256().trim().toLowerCase(Locale.ROOT)
                : "";
        String fingerprint = RunModels.sha256Hex(
                "approval|"
                        + runId
                        + "|"
                        + callId
                        + "|"
                        + req.decision().value()
                        + (expectedScriptSha.isEmpty() ? "" : "|" + expectedScriptSha));
        RunResponse replay = submissionSupport.findIdempotentReplay(
                ownerId,
                sessionId,
                RunRequestOperation.DECIDE_TOOL_APPROVAL,
                req.requestId(),
                fingerprint,
                runId);
        if (replay != null) {
            return replay;
        }

        RunEntity run = requireRunInStatusForUpdate(
                runId, sessionId, ownerId, RunStatus.WAITING_FOR_APPROVAL, "run_not_waiting_for_approval");
        RunToolCallEntity call = requirePendingToolCallForUpdate(runId, sessionId, callId);

        Instant now = clock.instant();
        applyToolApprovalDecision(run, call, req.decision(), expectedScriptSha, now);
        submissionSupport.recordRunRequest(
                ownerId,
                sessionId,
                RunRequestOperation.DECIDE_TOOL_APPROVAL,
                req.requestId(),
                fingerprint,
                Map.of("run_id", runId, "call_id", callId),
                now);
        eventPublisher.publish(
                runId,
                sessionId,
                RunEventType.TOOL_APPROVAL_DECIDED,
                Map.of("call_id", callId, "decision", req.decision().value()));

        List<RunToolCallEntity> remaining = runToolCallMapper.selectPendingApprovals(runId);
        if (remaining.isEmpty()) {
            requeueAfterAllApprovalsDecided(run, sessionId, ownerId, now);
        }
        if (run.getParentRunId() != null && !run.getParentRunId().isBlank()) {
            RunStatus nextChildStatus = remaining.isEmpty()
                    ? RunStatus.QUEUED
                    : RunStatus.WAITING_FOR_APPROVAL;
            RunSubmissionSupport.runAfterCommit(
                    () -> subagentRunCoordinator.notifyParentSubagentStatusChanged(run, nextChildStatus));
        }

        return responseProjector.toRunResponse(
                runMapper.selectByIdSessionOwner(runId, sessionId, ownerId), false);
    }

    private static void validateAnswerRequest(RunAnswerRequest req) {
        if (req == null
                || req.requestId() == null
                || req.requestId().isBlank()
                || req.text() == null
                || req.text().isBlank()
                || req.text().length() > RunModels.MAX_TEXT_LENGTH) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "run_input_invalid");
        }
    }

    private RunEntity requireRunInStatusForUpdate(
            String runId, String sessionId, String ownerId, RunStatus expectedStatus, String conflictCode) {
        RunEntity run = runMapper.selectByIdSessionOwnerForUpdate(runId, sessionId, ownerId);
        if (run == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "run_not_found");
        }
        if (run.getStatus() != expectedStatus) {
            throw new DomainException(HttpStatus.CONFLICT, conflictCode);
        }
        return run;
    }

    private RunToolCallEntity requirePendingToolCallForUpdate(
            String runId, String sessionId, String callId) {
        RunToolCallEntity call = runToolCallMapper.selectByRunAndCallIdForUpdate(runId, sessionId, callId);
        if (call == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "tool_call_not_found");
        }
        if (call.getStatus() != RunToolCallStatus.PENDING_APPROVAL) {
            throw new DomainException(HttpStatus.CONFLICT, "tool_call_not_pending_approval");
        }
        return call;
    }

    private void markRunCancelling(
            RunEntity run, String sessionId, String ownerId, boolean isRootRun, Instant now) {
        String runId = run.getId();
        run.setStatus(RunStatus.CANCELLING);
        run.setCancelRequestedAt(now);
        run.setUpdatedAt(now);
        // 仅局部更新状态字段，严禁回写内存旧 event_sequence 覆盖原子递增结果
        runMapper.update(
                null,
                new UpdateWrapper<RunEntity>()
                        .eq("id", runId)
                        .eq("session_id", sessionId)
                        .eq("owner_id", ownerId)
                        .set("status", RunStatus.CANCELLING.value())
                        .set("cancel_requested_at", now)
                        .set("updated_at", now));
        eventPublisher.publish(
                runId,
                sessionId,
                RunEventType.RUN_CANCELLING,
                Map.of("run_id", runId, "status", RunStatus.CANCELLING.value()));
        if (isRootRun) {
            subagentRunCoordinator.cascadeCancelChildren(run, now);
        }
    }

    private void markRunCancelledImmediately(
            RunEntity run, String sessionId, String ownerId, boolean isRootRun, Instant now) {
        String runId = run.getId();
        run.setStatus(RunStatus.CANCELLED);
        run.setCancelRequestedAt(now);
        run.setFinishedAt(now);
        run.setUpdatedAt(now);
        runMapper.update(
                null,
                new UpdateWrapper<RunEntity>()
                        .eq("id", runId)
                        .eq("session_id", sessionId)
                        .eq("owner_id", ownerId)
                        .set("status", RunStatus.CANCELLED.value())
                        .set("cancel_requested_at", now)
                        .set("finished_at", now)
                        .set("updated_at", now));
        runInputRequestMapper.closePendingByRunId(runId, now);
        if (isRootRun) {
            subagentRunCoordinator.cascadeCancelChildren(run, now);
        } else {
            submissionSupport.cancelToolCalls(runToolCallMapper.selectPendingApprovals(runId), now);
            submissionSupport.cancelToolCalls(runToolCallMapper.selectApprovedCalls(runId), now);
        }
        eventPublisher.publish(
                runId,
                sessionId,
                RunEventType.RUN_CANCELLED,
                Map.of("run_id", runId, "status", RunStatus.CANCELLED.value()));
        if (run.getParentRunId() != null && !run.getParentRunId().isBlank()) {
            RunSubmissionSupport.runAfterCommit(
                    () -> subagentRunCoordinator.onSubRunTerminal(
                            run, RunStatus.CANCELLED, null, "run_cancelled"));
        }
        if (snapshotStore != null) {
            RunSubmissionSupport.runAfterCommit(() -> snapshotStore.delete(runId));
        }
    }

    private void applyToolApprovalDecision(
            RunEntity run,
            RunToolCallEntity call,
            ApprovalDecision decision,
            String expectedScriptSha,
            Instant now) {
        boolean approved = decision == ApprovalDecision.APPROVE;
        if (approved && ToolCallProjectionHelper.isSandboxExecuteCall(call)) {
            runSnapshotService.hydrate(run);
            String actualSha = toolCallProjectionHelper.computeExpectedSandboxApprovalHash(run, call);
            if (actualSha == null
                    || expectedScriptSha.isEmpty()
                    || !actualSha.equalsIgnoreCase(expectedScriptSha)) {
                throw new DomainException(HttpStatus.CONFLICT, "sandbox_approval_hash_mismatch");
            }
        }
        call.setApprovalDecision(decision);
        call.setApprovalDecidedAt(now);
        call.setStatus(approved ? RunToolCallStatus.APPROVED : RunToolCallStatus.CANCELLED);
        if (!approved) {
            call.setFinishedAt(now);
            call.setErrorCode("tool_approval_rejected");
            // 统一工具 outcome.status 枚举为前端可识别的 cancelled（数据库 run_tool_calls.status 仍为
            // cancelled）
            call.setOutcome(
                    Map.of("status", "cancelled", "summary", "Rejected by user", "truncated", false));
        }
        runToolCallMapper.updateById(call);
    }

    private void requeueAfterAllApprovalsDecided(
            RunEntity run, String sessionId, String ownerId, Instant now) {
        String runId = run.getId();
        run.setStatus(RunStatus.QUEUED);
        run.setQueuedAt(now);
        run.setUpdatedAt(now);
        // 仅局部更新状态与入队时间，严禁在 eventPublisher.publish 之后调用 updateById(run) 回退
        // event_sequence
        runMapper.update(
                null,
                new UpdateWrapper<RunEntity>()
                        .eq("id", runId)
                        .eq("session_id", sessionId)
                        .eq("owner_id", ownerId)
                        .set("status", RunStatus.QUEUED.value())
                        .set("queued_at", now)
                        .set("updated_at", now));
        eventPublisher.publish(
                runId,
                sessionId,
                RunEventType.RUN_QUEUED,
                Map.of("run_id", runId, "status", RunStatus.QUEUED.value()));
    }
}
