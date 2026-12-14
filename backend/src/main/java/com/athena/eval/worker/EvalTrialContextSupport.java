package com.athena.eval.worker;

import com.athena.common.Ids;
import com.athena.common.enums.EvalToolExecutionMode;
import com.athena.config.properties.EvalProperties;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.enums.EvalRunStatus;
import com.athena.eval.enums.EvalTrialStatus;
import com.athena.eval.grader.EvalGraderEngine.GradingOutcome;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.model.EvalCaseModels.AttachmentRef;
import com.athena.eval.model.EvalCaseModels.ContextSetup;
import com.athena.eval.model.EvalCaseModels.EvalCasePayload;
import com.athena.eval.model.EvalCaseModels.EvalTurn;
import com.athena.eval.model.EvalCaseModels.InitialMemory;
import com.athena.eval.model.EvalRunModels.BudgetConfig;
import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.athena.eval.model.EvalTrialModels.InterruptDecision;
import com.athena.eval.model.EvalTrialModels.TrajectorySummary;
import com.athena.file.entity.SessionFileEntity;
import com.athena.file.enums.FileExtractionStatus;
import com.athena.file.enums.SessionFileSource;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.memory.service.MemoryService;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.enums.ConversationMessageRole;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.model.MessageModels;
import com.athena.preference.entity.UserMemoryEntity;
import com.athena.preference.enums.MemoryScope;
import com.athena.preference.enums.UserMemorySource;
import com.athena.preference.mapper.UserMemoryMapper;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.worker.RunExecutionOptions;
import com.athena.session.entity.SessionEntity;
import com.athena.session.enums.SessionOrigin;
import com.athena.session.mapper.SessionMapper;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

/**
 * 评测 Trial 上下文准备（初始记忆注入、隔离附件克隆）与清理辅助类。
 */
final class EvalTrialContextSupport {

    private static final Logger log = LoggerFactory.getLogger(EvalTrialContextSupport.class);

    private EvalTrialContextSupport() {
    }

    static void seedInitialMemories(
            MemoryService memoryService,
            String ownerId,
            String projectId,
            String sessionId,
            String trialId,
            List<InitialMemory> initialMemories) {
        if (initialMemories == null || initialMemories.isEmpty()) {
            return;
        }
        for (InitialMemory memory : initialMemories) {
            if (memory == null || memory.content() == null) {
                continue;
            }
            String memProjectId = memory.scope() == MemoryScope.PROJECT ? projectId : null;
            String scope = memory.scope() != null ? memory.scope().value() : MemoryScope.PERSONAL.value();
            memoryService.saveMemory(
                    ownerId,
                    memory.content(),
                    scope,
                    memProjectId,
                    memory.category(),
                    memory.pinned(),
                    UserMemorySource.MANUAL,
                    sessionId,
                    trialId);
        }
    }

    static List<String> cloneAttachmentsForEvalSession(
            SessionFileMapper sessionFileMapper,
            SessionMapper sessionMapper,
            ObjectStorageService objectStorageService,
            String ownerId,
            String evalSessionId,
            String trialId,
            List<String> sourceFileIds,
            Instant now) {
        if (sourceFileIds == null || sourceFileIds.isEmpty()) {
            return List.of();
        }
        List<String> clonedIds = new ArrayList<>(sourceFileIds.size());
        for (String sourceFileId : sourceFileIds) {
            SessionFileEntity source = requireReadableSourceFile(
                    sessionFileMapper, sessionMapper, ownerId, sourceFileId);
            String newFileId = cloneSingleAttachment(
                    sessionFileMapper,
                    objectStorageService,
                    source,
                    ownerId,
                    evalSessionId,
                    trialId,
                    sourceFileId,
                    now);
            clonedIds.add(newFileId);
        }
        return clonedIds;
    }

    private static SessionFileEntity requireReadableSourceFile(
            SessionFileMapper sessionFileMapper,
            SessionMapper sessionMapper,
            String ownerId,
            String sourceFileId) {
        SessionFileEntity source = sessionFileMapper.selectById(sourceFileId);
        if (source == null || !ownerId.equals(source.getOwnerId())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "eval_attachment_not_found");
        }
        SessionEntity sourceSession = source.getSessionId() != null ? sessionMapper.selectById(source.getSessionId())
                : null;
        if (sourceSession == null
                || !ownerId.equals(sourceSession.getOwnerId())
                || sourceSession.getDeletedAt() != null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "eval_attachment_not_found");
        }
        return source;
    }

    private static String cloneSingleAttachment(
            SessionFileMapper sessionFileMapper,
            ObjectStorageService objectStorageService,
            SessionFileEntity source,
            String ownerId,
            String evalSessionId,
            String trialId,
            String sourceFileId,
            Instant now) {
        String newFileId = Ids.newId("sfile");
        String newObjectKey = "session-files/" + evalSessionId + "/" + newFileId;
        int maxBytes = (int) Math.min(Integer.MAX_VALUE, Math.max(1024L, source.getSizeBytes() + 1024L));
        byte[] fileBytes = objectStorageService.getBytes(source.getObjectKey(), maxBytes);
        objectStorageService.putBytes(newObjectKey, fileBytes, source.getMimeType());

        ExtractedClone extracted = cloneExtractedTextIfReady(objectStorageService, source, evalSessionId, newFileId);

        SessionFileEntity cloned = new SessionFileEntity();
        cloned.setId(newFileId);
        cloned.setSessionId(evalSessionId);
        cloned.setOwnerId(ownerId);
        cloned.setSource(SessionFileSource.UPLOAD);
        cloned.setFilename(source.getFilename());
        cloned.setLabel(source.getLabel());
        cloned.setMimeType(source.getMimeType());
        cloned.setSizeBytes(source.getSizeBytes());
        cloned.setContentSha256(source.getContentSha256());
        cloned.setObjectKey(newObjectKey);
        cloned.setIdempotencyKey("eval:" + trialId + ":" + sourceFileId);
        cloned.setRequestFingerprint(source.getContentSha256());
        cloned.setExtractionStatus(extracted.status());
        cloned.setExtractedTextObjectKey(extracted.objectKey());
        cloned.setExtractedTextBytes(extracted.sizeBytes());
        cloned.setCreatedAt(now);
        sessionFileMapper.insert(cloned);
        return newFileId;
    }

    private record ExtractedClone(
            FileExtractionStatus status, String objectKey, Long sizeBytes) {
    }

    private static ExtractedClone cloneExtractedTextIfReady(
            ObjectStorageService objectStorageService,
            SessionFileEntity source,
            String evalSessionId,
            String newFileId) {
        if (source.getExtractionStatus() != FileExtractionStatus.READY
                || source.getExtractedTextObjectKey() == null
                || source.getExtractedTextObjectKey().isBlank()) {
            return new ExtractedClone(FileExtractionStatus.NONE, null, null);
        }
        int maxTextBytes = source.getExtractedTextBytes() != null
                ? (int) Math.min(
                        Integer.MAX_VALUE,
                        Math.max(1024L, source.getExtractedTextBytes() + 1024L))
                : 10 * 1024 * 1024;
        byte[] textBytes = objectStorageService.getBytes(source.getExtractedTextObjectKey(), maxTextBytes);
        String newExtractedKey = "session-files-extracted/" + evalSessionId + "/" + newFileId + ".txt";
        objectStorageService.putBytes(newExtractedKey, textBytes, "text/plain; charset=utf-8");
        return new ExtractedClone(
                FileExtractionStatus.READY, newExtractedKey, (long) textBytes.length);
    }

    static void terminateUnfinishedEvalRuns(RunMapper runMapper, String trialId, Instant now) {
        try {
            runMapper.failUnfinishedEvalRuns(trialId, "eval_trial_terminated", now);
            runMapper.failUnfinishedEvalToolCalls(trialId, "eval_trial_terminated", now);
            runMapper.closePendingEvalInputRequests(trialId, now);
        } catch (Exception ex) {
            log.warn(
                    "terminate_unfinished_eval_runs_failed trial_id={} err={}",
                    trialId,
                    ex.getMessage());
        }
    }

    @SuppressWarnings("null")
    static void cleanupEvalMemories(UserMemoryMapper userMemoryMapper, String trialId) {
        try {
            userMemoryMapper.delete(
                    new LambdaQueryWrapper<UserMemoryEntity>()
                            .eq(UserMemoryEntity::getEvalTrialId, trialId));
        } catch (Exception ex) {
            log.debug("cleanup_eval_memories_failed trial_id={} err={}", trialId, ex.getMessage());
        }
    }

    @SuppressWarnings("null")
    static String findLastAssistantReply(
            ConversationMessageMapper messageMapper, String sessionId) {
        if (sessionId == null) {
            return "";
        }
        List<ConversationMessageEntity> msgs = messageMapper.selectList(
                new LambdaQueryWrapper<ConversationMessageEntity>()
                        .eq(ConversationMessageEntity::getSessionId, sessionId)
                        .eq(
                                ConversationMessageEntity::getRole,
                                ConversationMessageRole.ASSISTANT)
                        .orderByDesc(ConversationMessageEntity::getSequence));
        if (msgs.isEmpty()) {
            return "";
        }
        return MessageModels.extractText(msgs.get(0).getParts());
    }

    static BigDecimal estimateCost(BudgetConfig budget, int inputTokens, int outputTokens) {
        BigDecimal inputRate = budget != null ? budget.inputCostPerMillionTokens() : null;
        BigDecimal outputRate = budget != null ? budget.outputCostPerMillionTokens() : null;
        return estimateTokenCost(inputRate, inputTokens)
                .add(estimateTokenCost(outputRate, outputTokens))
                .setScale(6, RoundingMode.HALF_UP);
    }

    private static BigDecimal estimateTokenCost(BigDecimal ratePerMillion, int tokens) {
        if (ratePerMillion == null) {
            return BigDecimal.ZERO;
        }
        return ratePerMillion.multiply(BigDecimal.valueOf(tokens)).movePointLeft(6);
    }

    static Instant resolveRunDeadline(
            Instant now, Instant parentDeadline, Integer runTimeoutSeconds) {
        if (runTimeoutSeconds == null || runTimeoutSeconds <= 0) {
            return parentDeadline;
        }
        Instant runDeadline = now.plusSeconds(runTimeoutSeconds);
        return runDeadline.isBefore(parentDeadline) ? runDeadline : parentDeadline;
    }

    static List<String> extractUserTurns(List<EvalTurn> rawTurns, boolean inputAnswers) {
        if (rawTurns == null || rawTurns.isEmpty()) {
            return List.of();
        }
        List<String> turns = new ArrayList<>();
        for (EvalTurn turn : rawTurns) {
            if (turn != null
                    && "user".equals(turn.role())
                    && turn.content() != null
                    && turn.isInputAnswer() == inputAnswers) {
                turns.add(turn.content());
            }
        }
        return turns;
    }

    static RunExecutionOptions buildExecutionOptions(
            EvalProperties evalProperties,
            EvalTrialMapper evalTrialMapper,
            String trialId,
            EvalCasePayload payload,
            ExecutionOverrides overrides,
            BudgetConfig budget) {
        Integer maxToolCalls = budget != null ? budget.maxToolCalls() : null;
        EvalToolExecutionMode defaultToolMode = evalProperties.getDefaultToolExecutionMode() != null
                ? evalProperties.getDefaultToolExecutionMode()
                : EvalToolExecutionMode.MOCK_EXTERNAL;
        EvalToolExecutionMode effectiveToolMode = overrides.toolExecutionMode() != null
                ? overrides.toolExecutionMode()
                : defaultToolMode;
        var interceptor = new EvalToolMockDecorator(payload.toolMocks(), effectiveToolMode);
        return EvalExecutionOverrides.build(
                overrides,
                interceptor,
                size -> maxToolCalls == null
                        || evalTrialMapper.countEvalTrialCalls(trialId) + size <= maxToolCalls);
    }

    static String createEvalSession(
            SessionMapper sessionMapper,
            EvalTrialMapper evalTrialMapper,
            EvalTrialEntity trial,
            String ownerId,
            String projectId,
            EvalVersionCaseEntity versionCase,
            Instant now) {
        String sessionId = Ids.newId("sess");
        SessionEntity session = new SessionEntity();
        session.setId(sessionId);
        session.setOwnerId(ownerId);
        session.setTitle("[Eval] " + versionCase.getCaseKey() + " #" + trial.getTrialIndex());
        session.setProjectId(projectId);
        session.setLastMessageSequence(0L);
        session.setOrigin(SessionOrigin.EVAL);
        session.setEvalTrialId(trial.getId());
        session.setCreatedAt(now);
        session.setUpdatedAt(now);
        sessionMapper.insert(session);

        trial.setSessionId(sessionId);
        evalTrialMapper.updateById(trial);
        return sessionId;
    }

    @SuppressWarnings("null")
    static List<RunToolCallEntity> loadSessionToolCalls(
            RunToolCallMapper toolCallMapper, String sessionId) {
        if (sessionId == null) {
            return List.of();
        }
        return toolCallMapper.selectList(
                new LambdaQueryWrapper<RunToolCallEntity>()
                        .eq(RunToolCallEntity::getSessionId, sessionId)
                        .orderByAsc(RunToolCallEntity::getOrdinal));
    }

    static void finalizeExecutionPhase(
            EvalTrialMapper evalTrialMapper,
            RunToolCallMapper toolCallMapper,
            EvalTrialEntity trial,
            String sessionId,
            BudgetConfig budget,
            List<String> runIds,
            int inputTokens,
            int outputTokens,
            List<InterruptDecision> decisions,
            String loopError,
            Instant trialDeadline,
            Clock clock,
            long startNs) {
        long latencyMs = (System.nanoTime() - startNs) / 1_000_000L;
        List<RunToolCallEntity> toolCalls = loadSessionToolCalls(toolCallMapper, sessionId);
        List<String> toolNames = toolCalls.stream()
                .map(tc -> tc.getFunctionName() != null ? tc.getFunctionName() : tc.getToolId())
                .toList();
        long mockCallCount = toolCalls.stream().filter(tc -> Boolean.TRUE.equals(tc.getMocked())).count();

        trial.setRunIds(runIds);
        trial.setLatencyMs(latencyMs);
        trial.setInputTokens(inputTokens);
        trial.setOutputTokens(outputTokens);
        trial.setTotalCostUsd(estimateCost(budget, inputTokens, outputTokens));
        trial.setTrajectorySummary(
                new TrajectorySummary(
                        toolNames, toolCalls.size(), mockCallCount, runIds.size(), decisions));

        Instant now = clock.instant();
        String lastError = loopError;
        if (lastError == null && !now.isBefore(trialDeadline)) {
            lastError = "eval_trial_timeout";
        }
        if (lastError != null) {
            trial.setStatus(
                    "eval_trial_timeout".equals(lastError)
                            ? EvalTrialStatus.TIMEOUT
                            : EvalTrialStatus.FAILED);
            trial.setAutoScore(BigDecimal.ZERO);
            trial.setAutoPassed(false);
            trial.setFinalPassed(false);
            trial.setErrorMessage(lastError);
            trial.setFinishedAt(now);
            evalTrialMapper.updateById(trial);
            return;
        }
        trial.setStatus(EvalTrialStatus.AWAITING_GRADING);
        evalTrialMapper.updateById(trial);
    }

    static void applyGradingOutcome(
            EvalTrialMapper evalTrialMapper,
            EvalTrialEntity trial,
            GradingOutcome outcome,
            Instant gradingDeadline,
            Instant now) {
        boolean timedOut = !now.isBefore(gradingDeadline)
                || (outcome.hasGraderError()
                        && outcome.graderErrorMessage() != null
                        && outcome.graderErrorMessage().contains("eval_grading_timeout"));
        if (timedOut) {
            trial.setStatus(EvalTrialStatus.TIMEOUT);
            trial.setAutoScore(BigDecimal.ZERO);
            trial.setAutoPassed(false);
            trial.setFinalPassed(false);
            trial.setErrorMessage("eval_grading_timeout");
        } else if (outcome.hasGraderError()) {
            trial.setStatus(EvalTrialStatus.FAILED);
            trial.setAutoScore(outcome.autoScore());
            trial.setAutoPassed(false);
            trial.setFinalPassed(false);
            trial.setErrorMessage(outcome.graderErrorMessage());
        } else {
            trial.setStatus(EvalTrialStatus.COMPLETED);
            trial.setAutoScore(outcome.autoScore());
            trial.setAutoPassed(outcome.autoPassed());
            trial.setFinalPassed(outcome.autoPassed());
        }
        trial.setFinishedAt(now);
        evalTrialMapper.updateById(trial);
    }

    static boolean isRunAborted(EvalRunEntity evalRun) {
        return evalRun == null
                || evalRun.getStatus() == EvalRunStatus.CANCELLED
                || evalRun.getStatus() == EvalRunStatus.BUDGET_EXCEEDED;
    }

    @SuppressWarnings("null")
    static List<String> extractAttachmentIds(ContextSetup contextSetup) {
        return contextSetup.attachments().stream()
                .map(AttachmentRef::fileId)
                .filter(id -> id != null && !id.isBlank())
                .toList();
    }

    static String validateUserTurns(List<String> userTurns, BudgetConfig budget) {
        if (budget != null && budget.maxTurns() != null && userTurns.size() > budget.maxTurns()) {
            return "eval_max_turns_exceeded";
        }
        return userTurns.isEmpty() ? "eval_case_has_no_turns" : null;
    }

    static void accumulateRunUsage(RunEntity run, int[] tokenTotals) {
        if (run.getUsage() != null) {
            tokenTotals[0] += run.getUsage().inputTokens() instanceof Number n ? n.intValue() : 0;
            tokenTotals[1] += run.getUsage().outputTokens() instanceof Number n ? n.intValue() : 0;
        }
    }

    static String formatRunErrorStatus(RunEntity run) {
        String status = run.getStatus() != null ? run.getStatus().value() : null;
        String suffix = run.getErrorCode() != null ? "(" + run.getErrorCode() + ")" : "";
        return "run_ended_with_status:" + status + suffix;
    }

    static void markTrialCancelled(
            EvalTrialMapper evalTrialMapper, EvalTrialEntity trial, Instant now) {
        trial.setStatus(EvalTrialStatus.CANCELLED);
        trial.setFinishedAt(now);
        evalTrialMapper.updateById(trial);
    }

    static void markTrialFailed(
            EvalTrialMapper evalTrialMapper,
            EvalTrialEntity trial,
            String error,
            long startNs,
            Instant now,
            boolean gradingPhase) {
        trial.setStatus(EvalTrialStatus.FAILED);
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
        if (gradingPhase) {
            trial.setGradingLatencyMs(elapsedMs);
        } else {
            trial.setLatencyMs(elapsedMs);
        }
        trial.setAutoScore(BigDecimal.ZERO);
        trial.setAutoPassed(false);
        trial.setFinalPassed(false);
        trial.setErrorMessage(error);
        trial.setFinishedAt(now);
        evalTrialMapper.updateById(trial);
    }
}
