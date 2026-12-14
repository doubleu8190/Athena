package com.athena.run.worker;

import com.athena.common.Ids;
import com.athena.llm.client.OpenAiStreamingClient.UsageInfo;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.enums.ConversationMessageRole;
import com.athena.message.enums.ConversationMessageStatus;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.model.MessageModels;
import com.athena.message.model.MessagePart;
import com.athena.message.service.ExecutionMessageWriter;
import com.athena.run.entity.RunEntity;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunStatus;
import com.athena.run.mapper.RunMapper;
import com.athena.run.model.RunModels;
import com.athena.run.model.RunSnapshotModels.RunUsage;
import com.athena.run.service.AutoTitleService;
import com.athena.run.service.RunContextSnapshotStore;
import com.athena.run.service.RunEventPublisher;
import com.athena.run.worker.RunContextAssembler.CompressionEventListener;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Run 执行终态落库、累计用量检查点持久化、取消/失败收尾与压缩事件监听辅助器。
 */
final class RunFinalizationSupport {

    private static final Logger log = LoggerFactory.getLogger(RunFinalizationSupport.class);

    private final RunMapper runMapper;
    private final SessionMapper sessionMapper;
    private final ConversationMessageMapper conversationMessageMapper;
    private final ExecutionMessageWriter executionMessageWriter;
    private final RunEventPublisher eventPublisher;
    private final AutoTitleService autoTitleService;
    private final Clock clock;
    private final SubagentRunCoordinator subagentRunCoordinator;
    private final RunContextAssembler contextAssembler;
    private final TransactionTemplate transactionTemplate;

    RunFinalizationSupport(
            RunMapper runMapper,
            SessionMapper sessionMapper,
            ConversationMessageMapper conversationMessageMapper,
            ExecutionMessageWriter executionMessageWriter,
            RunEventPublisher eventPublisher,
            AutoTitleService autoTitleService,
            Clock clock,
            SubagentRunCoordinator subagentRunCoordinator,
            RunContextAssembler contextAssembler,
            TransactionTemplate transactionTemplate) {
        this.runMapper = runMapper;
        this.sessionMapper = sessionMapper;
        this.conversationMessageMapper = conversationMessageMapper;
        this.executionMessageWriter = executionMessageWriter;
        this.eventPublisher = eventPublisher;
        this.autoTitleService = autoTitleService;
        this.clock = clock;
        this.subagentRunCoordinator = subagentRunCoordinator;
        this.contextAssembler = contextAssembler;
        this.transactionTemplate = transactionTemplate;
    }

    boolean isRunOrParentCancelled(RunEntity run) {
        if (isCancellingOrCancelled(run.getId())) {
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

    boolean persistUsageCheckpoint(
            RunEntity run, String workerId, long epoch, UsageAccumulator usage) {
        RunUsage runUsage = usage.toRunUsage();
        run.setUsage(runUsage);
        int updated = runMapper.updateUsageIfOwner(
                run.getId(), workerId, epoch, runUsage, clock.instant());
        if (updated == 0) {
            log.warn(
                    "run_lease_lost_after_llm run_id={} worker_id={} epoch={}",
                    run.getId(),
                    workerId,
                    epoch);
            return false;
        }
        usage.markPersisted();
        return true;
    }

    void flushUsageIfDirtySafely(
            RunEntity run, String workerId, long epoch, UsageAccumulator usage) {
        if (usage == null || !usage.isDirty()) {
            return;
        }
        try {
            persistUsageCheckpoint(run, workerId, epoch, usage);
        } catch (Exception e) {
            log.warn("run_usage_flush_failed run_id={} err={}", run.getId(), e.getMessage());
        }
    }

    void completeRunWithAnswer(
            RunEntity run, SessionEntity session, String answerText, UsageAccumulator usage) {
        Instant now = clock.instant();
        String runId = run.getId();
        String sessionId = run.getSessionId();
        boolean subagentRun = isSubagentRun(run);
        List<MessagePart> parts = MessagePart.textParts(answerText);

        String assistantMsgId = subagentRun ? null : Ids.newId("msg");
        long epoch = run.getExecutionEpoch() != null ? run.getExecutionEpoch() : 1L;
        RunUsage runUsage = usage.toRunUsage();
        boolean completed = Boolean.TRUE.equals(
                transactionTemplate.execute(
                        transaction -> persistCompletionInTransaction(
                                run, assistantMsgId, parts, runUsage, epoch, now)));
        if (!completed) {
            log.warn(
                    "run_lease_lost_or_cancelled_before_complete run_id={} worker_id={} epoch={}",
                    runId,
                    run.getWorkerId(),
                    epoch);
            return;
        }
        run.setUsage(runUsage);
        usage.markPersisted();
        deleteContextSnapshotSafely(runId);

        Map<String, Object> completedPayload = assistantMsgId != null
                ? Map.of(
                        "run_id",
                        runId,
                        "status",
                        RunModels.STATUS_COMPLETED,
                        "response_message_id",
                        assistantMsgId)
                : Map.of("run_id", runId, "status", RunModels.STATUS_COMPLETED);
        eventPublisher.publish(runId, sessionId, RunEventType.RUN_COMPLETED, completedPayload);

        if (subagentRun) {
            subagentRunCoordinator.onSubRunTerminal(
                    run, RunModels.STATUS_COMPLETED, answerText, null);
            return;
        }
        eventPublisher.applyTerminalRetention(runId);
        scheduleAutoTitleIfNeeded(run, session);
    }

    void markCancelled(RunEntity run) {
        Instant now = clock.instant();
        long epoch = run.getExecutionEpoch() != null ? run.getExecutionEpoch() : 1L;
        int updated = runMapper.markCancelledIfOwner(run.getId(), run.getWorkerId(), epoch, now);
        if (updated == 0) {
            log.warn(
                    "run_lease_lost_before_cancel run_id={} worker_id={} epoch={}",
                    run.getId(),
                    run.getWorkerId(),
                    epoch);
            return;
        }
        deleteContextSnapshotSafely(run.getId());
        eventPublisher.publish(
                run.getId(),
                run.getSessionId(),
                RunEventType.RUN_CANCELLED,
                Map.of("run_id", run.getId(), "status", RunModels.STATUS_CANCELLED));
        if (isSubagentRun(run)) {
            subagentRunCoordinator.onSubRunTerminal(
                    run, RunModels.STATUS_CANCELLED, null, "run_cancelled");
        } else {
            eventPublisher.applyTerminalRetention(run.getId());
        }
    }

    void markFailed(RunEntity run, String errorCode) {
        Instant now = clock.instant();
        String safeCode = errorCode != null ? errorCode : "run_execution_failed";
        long epoch = run.getExecutionEpoch() != null ? run.getExecutionEpoch() : 1L;
        boolean marked = Boolean.TRUE.equals(transactionTemplate.execute(status -> {
            int updated = runMapper.markFailedIfOwner(
                    run.getId(), run.getWorkerId(), epoch, safeCode, now);
            if (updated > 0 && !isSubagentRun(run)) {
                subagentRunCoordinator.stopChildrenAfterParentFailure(run, now);
            }
            return updated > 0;
        }));
        if (!marked) {
            log.warn(
                    "run_lease_lost_before_fail run_id={} worker_id={} epoch={}",
                    run.getId(),
                    run.getWorkerId(),
                    epoch);
            return;
        }
        deleteContextSnapshotSafely(run.getId());
        eventPublisher.publish(
                run.getId(),
                run.getSessionId(),
                RunEventType.RUN_FAILED,
                Map.of(
                        "run_id",
                        run.getId(),
                        "status",
                        RunModels.STATUS_FAILED,
                        "error_code",
                        safeCode));
        if (isSubagentRun(run)) {
            subagentRunCoordinator.onSubRunTerminal(run, RunModels.STATUS_FAILED, null, safeCode);
        } else {
            eventPublisher.applyTerminalRetention(run.getId());
        }
    }

    CompressionEventListener buildCompressionEventListener(RunEntity run, boolean subagentRun) {
        if (subagentRun) {
            return CompressionEventListener.NOOP;
        }
        String runId = run.getId();
        String sessionId = run.getSessionId();
        return new CompressionEventListener() {
            @Override
            public void onCompressionStarted(
                    String scope, String tier, int tokensBefore, int effectiveTrigger) {
                eventPublisher.publish(
                        runId,
                        sessionId,
                        RunEventType.CONTEXT_COMPRESSION_STARTED,
                        Map.of(
                                "scope", scope,
                                "tier", tier,
                                "tokens_before", tokensBefore,
                                "effective_trigger", effectiveTrigger));
            }

            @Override
            public void onCompressionCompleted(
                    String scope,
                    String tier,
                    int tokensBefore,
                    int tokensAfter,
                    long durationMs,
                    boolean fallbackUsed) {
                eventPublisher.publish(
                        runId,
                        sessionId,
                        RunEventType.CONTEXT_COMPRESSION_COMPLETED,
                        Map.of(
                                "scope", scope,
                                "tier", tier,
                                "tokens_before", tokensBefore,
                                "tokens_after", tokensAfter,
                                "duration_ms", durationMs,
                                "fallback_used", fallbackUsed));
            }
        };
    }

    static boolean isSubagentRun(RunEntity run) {
        return run != null && run.getDepth() != null && run.getDepth() > 0;
    }

    private boolean persistCompletionInTransaction(
            RunEntity run,
            String assistantMsgId,
            List<MessagePart> parts,
            RunUsage runUsage,
            long epoch,
            Instant now) {
        String runId = run.getId();
        String sessionId = run.getSessionId();
        SessionEntity lockedSession = assistantMsgId == null
                ? null
                : sessionMapper.selectActiveByIdAndOwnerForUpdate(sessionId, run.getOwnerId());
        int updated = runMapper.markCompletedIfOwner(
                runId, run.getWorkerId(), epoch, assistantMsgId, runUsage, clock.instant());
        if (updated == 0) {
            return false;
        }
        if (assistantMsgId != null) {
            insertAssistantConversationMessage(
                    lockedSession, run, assistantMsgId, parts, now);
        }
        executionMessageWriter.writeParts(
                null, sessionId, runId, "assistant", parts, null, assistantMsgId, now);
        return true;
    }

    private void insertAssistantConversationMessage(
            SessionEntity lockedSession,
            RunEntity run,
            String assistantMsgId,
            List<MessagePart> parts,
            Instant now) {
        long nextConvSeq = (lockedSession != null && lockedSession.getLastMessageSequence() != null
                ? lockedSession.getLastMessageSequence()
                : 0L)
                + 1L;
        if (lockedSession != null) {
            lockedSession.setLastMessageSequence(nextConvSeq);
            lockedSession.setUpdatedAt(now);
            sessionMapper.updateById(lockedSession);
        }

        ConversationMessageEntity convMsg = new ConversationMessageEntity();
        convMsg.setId(assistantMsgId);
        convMsg.setSessionId(run.getSessionId());
        convMsg.setRole(ConversationMessageRole.ASSISTANT);
        convMsg.setStatus(ConversationMessageStatus.COMPLETED);
        convMsg.setSequence(nextConvSeq);
        convMsg.setParts(parts);
        convMsg.setReplyToMessageId(run.getTriggerMessageId());
        convMsg.setRunId(run.getId());
        convMsg.setContextTurnId(run.getTriggerMessageId());
        convMsg.setCreatedAt(now);
        convMsg.setCompletedAt(now);
        convMsg.setMetadata(Map.of());
        conversationMessageMapper.insert(convMsg);
    }

    private void scheduleAutoTitleIfNeeded(RunEntity run, SessionEntity session) {
        if (session == null || session.getTitle() != null) {
            return;
        }
        ConversationMessageEntity triggerMsg = conversationMessageMapper.selectById(run.getTriggerMessageId());
        if (triggerMsg != null) {
            String userText = MessageModels.extractText(triggerMsg.getParts());
            autoTitleService.scheduleAutoTitleIfEmpty(
                    run.getOwnerId(), run.getSessionId(), run.getModelProfileId(), userText);
        }
    }

    private boolean isCancellingOrCancelled(String runId) {
        RunStatus status = runMapper.selectStatusById(runId);
        return RunModels.STATUS_CANCELLING.equals(status)
                || RunModels.STATUS_CANCELLED.equals(status);
    }

    private void deleteContextSnapshotSafely(String runId) {
        RunContextSnapshotStore store = contextAssembler.getSnapshotStore();
        if (store != null) {
            store.delete(runId);
        }
    }

    static final class UsageAccumulator {

        private long inputTokens;
        private long outputTokens;
        private boolean complete;
        private boolean hasRecordedUsage;
        private boolean dirty;

        private UsageAccumulator(
                long inputTokens, long outputTokens, boolean complete, boolean hasRecordedUsage) {
            this.inputTokens = inputTokens;
            this.outputTokens = outputTokens;
            this.complete = complete;
            this.hasRecordedUsage = hasRecordedUsage;
            this.dirty = false;
        }

        static UsageAccumulator fromRun(RunEntity run, long usedRounds) {
            RunUsage persisted = run != null ? run.getUsage() : null;
            if (persisted == null || persisted.isEmpty()) {
                return new UsageAccumulator(0L, 0L, usedRounds == 0L, false);
            }
            boolean hasNumbers = persisted.inputTokens() != null && persisted.outputTokens() != null;
            long input = persisted.inputTokens() != null ? Math.max(0L, persisted.inputTokens()) : 0L;
            long output = persisted.outputTokens() != null ? Math.max(0L, persisted.outputTokens()) : 0L;
            boolean complete = hasNumbers && Boolean.TRUE.equals(persisted.complete());
            return new UsageAccumulator(input, output, complete, true);
        }

        void record(UsageInfo usage) {
            if (usage != null && usage.isComplete()) {
                inputTokens += Math.max(0L, usage.inputTokens());
                outputTokens += Math.max(0L, usage.outputTokens());
            } else {
                complete = false;
            }
            hasRecordedUsage = true;
            dirty = true;
        }

        void markIncompleteIfRecorded() {
            if (hasRecordedUsage && complete) {
                complete = false;
                dirty = true;
            }
        }

        boolean isDirty() {
            return dirty;
        }

        void markPersisted() {
            dirty = false;
        }

        RunUsage toRunUsage() {
            return RunUsage.of(inputTokens, outputTokens, complete);
        }
    }
}
