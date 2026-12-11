package com.athena.eval.worker;

import com.athena.common.Ids;
import com.athena.config.AthenaProperties;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.grader.EvalGraderEngine;
import com.athena.eval.grader.EvalGraderEngine.GradingOutcome;
import com.athena.eval.grader.TrialEvidence;
import com.athena.eval.mapper.EvalRunMapper;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.mapper.EvalVersionCaseMapper;
import com.athena.eval.service.EvalRunService;
import com.athena.file.entity.SessionFileEntity;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.memory.service.MemoryService;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.preference.entity.UserMemoryEntity;
import com.athena.preference.mapper.UserMemoryMapper;
import com.athena.preference.model.UserMemorySource;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunModels.RunSubmitRequest;
import com.athena.run.service.RunService;
import com.athena.run.service.RunSnapshotService;
import com.athena.run.worker.RunExecutor;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * 单个评测 Trial 执行器：构建隔离会话与上下文、按脚本驱动单轮/多轮执行、收集轨迹并触发评分。
 */
@Component
public class EvalTrialRunner {

    private static final Logger log = LoggerFactory.getLogger(EvalTrialRunner.class);

    private final EvalRunMapper evalRunMapper;
    private final EvalTrialMapper evalTrialMapper;
    private final EvalVersionCaseMapper versionCaseMapper;
    private final EvalRunService evalRunService;
    private final EvalGraderEngine graderEngine;
    private final SessionMapper sessionMapper;
    private final RunService runService;
    private final RunMapper runMapper;
    private final RunExecutor runExecutor;
    private final ConversationMessageMapper messageMapper;
    private final RunToolCallMapper toolCallMapper;
    private final UserMemoryMapper userMemoryMapper;
    private final SessionFileMapper sessionFileMapper;
    private final ObjectStorageService objectStorageService;
    private final MemoryService memoryService;
    private final RunSnapshotService runSnapshotService;
    private final AthenaProperties properties;
    private final Clock clock;

    public EvalTrialRunner(
            EvalRunMapper evalRunMapper,
            EvalTrialMapper evalTrialMapper,
            EvalVersionCaseMapper versionCaseMapper,
            EvalRunService evalRunService,
            EvalGraderEngine graderEngine,
            SessionMapper sessionMapper,
            RunService runService,
            RunMapper runMapper,
            RunExecutor runExecutor,
            ConversationMessageMapper messageMapper,
            RunToolCallMapper toolCallMapper,
            UserMemoryMapper userMemoryMapper,
            Optional<SessionFileMapper> sessionFileMapper,
            Optional<ObjectStorageService> objectStorageService,
            Optional<MemoryService> memoryService,
            AthenaProperties properties,
            Clock clock) {
        this(
                evalRunMapper,
                evalTrialMapper,
                versionCaseMapper,
                evalRunService,
                graderEngine,
                sessionMapper,
                runService,
                runMapper,
                runExecutor,
                messageMapper,
                toolCallMapper,
                userMemoryMapper,
                sessionFileMapper,
                objectStorageService,
                memoryService,
                Optional.empty(),
                properties,
                clock);
    }

    @Autowired
    public EvalTrialRunner(
            EvalRunMapper evalRunMapper,
            EvalTrialMapper evalTrialMapper,
            EvalVersionCaseMapper versionCaseMapper,
            EvalRunService evalRunService,
            EvalGraderEngine graderEngine,
            SessionMapper sessionMapper,
            RunService runService,
            RunMapper runMapper,
            RunExecutor runExecutor,
            ConversationMessageMapper messageMapper,
            RunToolCallMapper toolCallMapper,
            UserMemoryMapper userMemoryMapper,
            Optional<SessionFileMapper> sessionFileMapper,
            Optional<ObjectStorageService> objectStorageService,
            Optional<MemoryService> memoryService,
            Optional<RunSnapshotService> runSnapshotService,
            AthenaProperties properties,
            Clock clock) {
        this.evalRunMapper = evalRunMapper;
        this.evalTrialMapper = evalTrialMapper;
        this.versionCaseMapper = versionCaseMapper;
        this.evalRunService = evalRunService;
        this.graderEngine = graderEngine;
        this.sessionMapper = sessionMapper;
        this.runService = runService;
        this.runMapper = runMapper;
        this.runExecutor = runExecutor;
        this.messageMapper = messageMapper;
        this.toolCallMapper = toolCallMapper;
        this.userMemoryMapper = userMemoryMapper;
        this.sessionFileMapper = sessionFileMapper != null ? sessionFileMapper.orElse(null) : null;
        this.objectStorageService =
                objectStorageService != null ? objectStorageService.orElse(null) : null;
        this.memoryService = memoryService != null ? memoryService.orElse(null) : null;
        this.runSnapshotService =
                runSnapshotService != null ? runSnapshotService.orElse(null) : null;
        this.properties = properties;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    @SuppressWarnings("unchecked")
    public void executeTrial(EvalTrialEntity trial) {
        String trialId = trial.getId();
        String evalRunId = trial.getEvalRunId();
        long startNs = System.nanoTime();
        try {
            EvalRunEntity evalRun = evalRunMapper.selectById(evalRunId);
            if (evalRun == null
                    || "cancelled".equals(evalRun.getStatus())
                    || "budget_exceeded".equals(evalRun.getStatus())) {
                markTrialCancelled(trial);
                return;
            }
            EvalVersionCaseEntity versionCase =
                    versionCaseMapper.selectById(trial.getVersionCaseId());
            if (versionCase == null || versionCase.getPayloadJson() == null) {
                markTrialFailed(trial, "eval_version_case_missing", startNs);
                return;
            }
            Map<String, Object> payload = versionCase.getPayloadJson();
            Map<String, Object> contextSetup =
                    payload.get("context_setup") instanceof Map<?, ?> m
                            ? (Map<String, Object>) m
                            : Map.of();
            Map<String, Object> targetConfig =
                    evalRun.getTargetConfigJson() != null
                            ? evalRun.getTargetConfigJson()
                            : Map.of();

            String ownerId = evalRun.getTriggeredBy();
            String projectId = str(contextSetup.get("project_id"));
            List<String> skillIds = strList(contextSetup.get("default_skill_ids"));
            List<String> kbIds = strList(contextSetup.get("knowledge_base_ids"));
            List<String> inputFileIds = extractAttachmentFileIds(contextSetup.get("attachments"));
            String modelProfileId = str(targetConfig.get("model_profile_id"));

            Instant now = clock.instant();
            String sessionId = Ids.newId("sess");
            SessionEntity session = new SessionEntity();
            session.setId(sessionId);
            session.setOwnerId(ownerId);
            session.setTitle("[Eval] " + versionCase.getCaseKey() + " #" + trial.getTrialIndex());
            session.setProjectId(projectId);
            session.setLastMessageSequence(0L);
            session.setOrigin("eval");
            session.setEvalTrialId(trialId);
            session.setCreatedAt(now);
            session.setUpdatedAt(now);
            sessionMapper.insert(session);

            trial.setSessionId(sessionId);
            evalTrialMapper.updateById(trial);

            seedInitialMemories(
                    ownerId, projectId, sessionId, trialId, contextSetup.get("initial_memories"));
            List<String> evalInputFileIds =
                    cloneAttachmentsForEvalSession(
                            ownerId, sessionId, trialId, inputFileIds, now);

            List<String> userTurns = extractUserTurns(payload.get("turns"));
            if (userTurns.isEmpty()) {
                markTrialFailed(trial, "eval_case_has_no_turns", startNs);
                return;
            }

            int timeoutSeconds =
                    properties != null && properties.getEval() != null
                            ? properties.getEval().getDefaultTrialTimeoutSeconds()
                            : 120;

            Instant trialDeadline = clock.instant().plusSeconds(timeoutSeconds);
            List<String> runIds = new ArrayList<>();
            int[] tokenTotals = new int[] {0, 0};
            String lastError = null;

            for (int i = 0; i < userTurns.size(); i++) {
                String turnText = userTurns.get(i);
                RunSubmitRequest req =
                        new RunSubmitRequest(
                                Ids.newId("ereq"),
                                turnText,
                                i == 0 ? skillIds : List.of(),
                                i == 0 ? evalInputFileIds : List.of(),
                                kbIds.isEmpty() ? null : kbIds,
                                modelProfileId);
                RunResponse created =
                        runService.createEvalRun(sessionId, ownerId, trialId, req);
                runIds.add(created.id());

                lastError =
                        executeEvalRunToTerminal(
                                created.id(), trialId, trialDeadline, timeoutSeconds, tokenTotals);
                if (lastError != null) {
                    break;
                }
            }
            int totalInputTokens = tokenTotals[0];
            int totalOutputTokens = tokenTotals[1];

            long latencyMs = (System.nanoTime() - startNs) / 1_000_000L;
            List<RunToolCallEntity> toolCalls =
                    toolCallMapper.selectList(
                            new LambdaQueryWrapper<RunToolCallEntity>()
                                    .eq(RunToolCallEntity::getSessionId, sessionId)
                                    .orderByAsc(RunToolCallEntity::getOrdinal));

            String finalReply = findLastAssistantReply(sessionId);
            Map<String, Object> trajectory = new LinkedHashMap<>();
            trajectory.put(
                    "tool_names",
                    toolCalls.stream()
                            .map(tc -> tc.getModelName() != null ? tc.getModelName() : tc.getToolId())
                            .toList());
            trajectory.put("tool_call_count", toolCalls.size());
            trajectory.put("turns_executed", runIds.size());

            trial.setRunIdsJson(runIds);
            trial.setLatencyMs(latencyMs);
            trial.setInputTokens(totalInputTokens);
            trial.setOutputTokens(totalOutputTokens);
            trial.setTotalCostUsd(
                    estimateCostUsd(evalRun, totalInputTokens, totalOutputTokens));
            trial.setTrajectorySummaryJson(trajectory);

            if (lastError != null) {
                trial.setStatus("failed");
                trial.setAutoScore(BigDecimal.ZERO);
                trial.setAutoPassed(false);
                trial.setFinalPassed(false);
                trial.setErrorMessage(lastError);
                trial.setFinishedAt(clock.instant());
                evalTrialMapper.updateById(trial);
                return;
            }

            TrialEvidence evidence =
                    new TrialEvidence(
                            trialId,
                            userTurns,
                            finalReply,
                            toolCalls,
                            latencyMs,
                            totalInputTokens,
                            totalOutputTokens,
                            payload,
                            evalRun.getJudgeConfigJson());
            GradingOutcome outcome = graderEngine.evaluateAndPersist(evidence);

            if (outcome.hasGraderError()) {
                trial.setStatus("failed");
                trial.setAutoScore(outcome.autoScore());
                trial.setAutoPassed(false);
                trial.setFinalPassed(false);
                trial.setErrorMessage(outcome.graderErrorMessage());
                trial.setFinishedAt(clock.instant());
                evalTrialMapper.updateById(trial);
                return;
            }

            trial.setStatus("completed");
            trial.setAutoScore(outcome.autoScore());
            trial.setAutoPassed(outcome.autoPassed());
            trial.setFinalPassed(outcome.autoPassed());
            trial.setFinishedAt(clock.instant());
            evalTrialMapper.updateById(trial);
        } catch (Exception ex) {
            log.warn("eval_trial_execution_failed trial_id={} err={}", trialId, ex.getMessage(), ex);
            markTrialFailed(trial, ex.getClass().getSimpleName() + ": " + ex.getMessage(), startNs);
        } finally {
            terminateUnfinishedEvalRuns(trialId);
            cleanupEvalMemories(trialId);
            evalRunService.refreshRunSummary(evalRunId);
        }
    }

    /**
     * 自驱动执行指定评测 Run（含其派生的子 Agent Run），直到进入非 waiting_for_subagents 的终态。
     */
    private String executeEvalRunToTerminal(
            String runId,
            String trialId,
            Instant deadline,
            int timeoutSeconds,
            int[] tokenTotals) {
        while (true) {
            if (clock.instant().isAfter(deadline)) {
                return "eval_trial_timeout";
            }
            Instant claimNow = clock.instant();
            RunEntity claimed =
                    runMapper.claimEvalRunById(
                            runId,
                            "eval-worker-" + trialId,
                            claimNow,
                            claimNow.plusSeconds(Math.max(60, timeoutSeconds)),
                            deadline);
            if (claimed == null) {
                return "failed_to_claim_eval_run";
            }
            if (runSnapshotService != null) {
                runSnapshotService.hydrate(claimed);
            }
            runExecutor.execute(claimed, false);

            RunEntity current = runMapper.selectById(runId);
            if (current == null) {
                return "eval_run_disappeared";
            }
            if (!"waiting_for_subagents".equals(current.getStatus())) {
                if (current.getUsage() != null) {
                    tokenTotals[0] += intVal(current.getUsage().get("input_tokens"));
                    tokenTotals[1] += intVal(current.getUsage().get("output_tokens"));
                }
                if ("completed".equals(current.getStatus())) {
                    return null;
                }
                return "run_ended_with_status:"
                        + current.getStatus()
                        + (current.getSafeErrorCode() != null
                                ? "(" + current.getSafeErrorCode() + ")"
                                : "");
            }

            // 父 Run 正在等待子 Agent：在评测线程内依次执行全部 queued 子 Run，再恢复父 Run
            List<RunEntity> children = runMapper.listByParentRunId(runId);
            boolean executedAnyChild = false;
            if (children != null) {
                for (RunEntity child : children) {
                    if ("queued".equals(child.getStatus())) {
                        executedAnyChild = true;
                        Instant childDeadline =
                                resolveRunDeadline(
                                        clock.instant(), deadline, child.getTimeoutSeconds());
                        executeEvalRunToTerminal(
                                child.getId(), trialId, childDeadline, timeoutSeconds, tokenTotals);
                    }
                }
            }
            RunEntity afterChildren = runMapper.selectById(runId);
            if (afterChildren == null) {
                return "eval_run_disappeared";
            }
            if ("queued".equals(afterChildren.getStatus())) {
                continue;
            }
            if ("completed".equals(afterChildren.getStatus())) {
                if (afterChildren.getUsage() != null) {
                    tokenTotals[0] += intVal(afterChildren.getUsage().get("input_tokens"));
                    tokenTotals[1] += intVal(afterChildren.getUsage().get("output_tokens"));
                }
                return null;
            }
            if (!executedAnyChild) {
                return "run_ended_with_status:" + afterChildren.getStatus();
            }
        }
    }

    private Instant resolveRunDeadline(
            Instant now, Instant parentDeadline, Integer runTimeoutSeconds) {
        if (runTimeoutSeconds == null || runTimeoutSeconds <= 0) {
            return parentDeadline;
        }
        Instant runDeadline = now.plusSeconds(runTimeoutSeconds);
        return runDeadline.isBefore(parentDeadline) ? runDeadline : parentDeadline;
    }

    private void seedInitialMemories(
            String ownerId,
            String projectId,
            String sessionId,
            String trialId,
            Object rawMemories) {
        if (memoryService == null || !(rawMemories instanceof List<?> list) || list.isEmpty()) {
            return;
        }
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> m)) {
                continue;
            }
            String content = str(m.get("content"));
            if (content == null) {
                continue;
            }
            String scope = str(m.get("scope"));
            if (scope == null) {
                scope = "personal";
            }
            String category = str(m.get("category"));
            if (category == null) {
                category = "fact";
            }
            Boolean pinned = m.get("pinned") instanceof Boolean b ? b : Boolean.FALSE;
            String memProjectId = "project".equalsIgnoreCase(scope) ? projectId : null;
            memoryService.saveMemory(
                    ownerId,
                    content,
                    scope,
                    memProjectId,
                    category,
                    pinned,
                    UserMemorySource.MANUAL,
                    sessionId,
                    trialId);
        }
    }

    private List<String> cloneAttachmentsForEvalSession(
            String ownerId,
            String evalSessionId,
            String trialId,
            List<String> sourceFileIds,
            Instant now) {
        if (sourceFileIds == null || sourceFileIds.isEmpty()) {
            return List.of();
        }
        if (sessionFileMapper == null || objectStorageService == null) {
            throw new DomainException(
                    HttpStatus.SERVICE_UNAVAILABLE, "eval_attachment_storage_unavailable");
        }
        List<String> clonedIds = new ArrayList<>(sourceFileIds.size());
        for (String sourceFileId : sourceFileIds) {
            SessionFileEntity source = sessionFileMapper.selectById(sourceFileId);
            if (source == null || !ownerId.equals(source.getOwnerId())) {
                throw new DomainException(HttpStatus.NOT_FOUND, "eval_attachment_not_found");
            }
            SessionEntity sourceSession =
                    source.getSessionId() != null
                            ? sessionMapper.selectById(source.getSessionId())
                            : null;
            if (sourceSession == null
                    || !ownerId.equals(sourceSession.getOwnerId())
                    || sourceSession.getDeletedAt() != null) {
                throw new DomainException(HttpStatus.NOT_FOUND, "eval_attachment_not_found");
            }
            String newFileId = Ids.newId("sfile");
            String newObjectKey = "session-files/" + evalSessionId + "/" + newFileId;
            int maxBytes =
                    (int) Math.min(Integer.MAX_VALUE, Math.max(1024L, source.getSizeBytes() + 1024L));
            byte[] fileBytes = objectStorageService.getBytes(source.getObjectKey(), maxBytes);
            objectStorageService.putBytes(newObjectKey, fileBytes, source.getMimeType());

            String newExtractedKey = null;
            Long newExtractedBytes = null;
            String extractionStatus = "none";
            if ("ready".equals(source.getExtractionStatus())
                    && source.getExtractedTextKey() != null
                    && !source.getExtractedTextKey().isBlank()) {
                int maxTextBytes =
                        source.getExtractedTextBytes() != null
                                ? (int)
                                        Math.min(
                                                Integer.MAX_VALUE,
                                                Math.max(1024L, source.getExtractedTextBytes() + 1024L))
                                : 10 * 1024 * 1024;
                byte[] textBytes =
                        objectStorageService.getBytes(source.getExtractedTextKey(), maxTextBytes);
                newExtractedKey = "session-files-extracted/" + evalSessionId + "/" + newFileId + ".txt";
                objectStorageService.putBytes(
                        newExtractedKey, textBytes, "text/plain; charset=utf-8");
                newExtractedBytes = (long) textBytes.length;
                extractionStatus = "ready";
            }

            SessionFileEntity cloned = new SessionFileEntity();
            cloned.setId(newFileId);
            cloned.setSessionId(evalSessionId);
            cloned.setOwnerId(ownerId);
            cloned.setSource("upload");
            cloned.setFilename(source.getFilename());
            cloned.setLabel(source.getLabel());
            cloned.setMimeType(source.getMimeType());
            cloned.setSizeBytes(source.getSizeBytes());
            cloned.setSha256(source.getSha256());
            cloned.setObjectKey(newObjectKey);
            cloned.setIdempotencyKey("eval:" + trialId + ":" + sourceFileId);
            cloned.setRequestFingerprint(source.getSha256());
            cloned.setExtractionStatus(extractionStatus);
            cloned.setExtractedTextKey(newExtractedKey);
            cloned.setExtractedTextBytes(newExtractedBytes);
            cloned.setCreatedAt(now);
            sessionFileMapper.insert(cloned);
            clonedIds.add(newFileId);
        }
        return clonedIds;
    }

    private void markTrialCancelled(EvalTrialEntity trial) {
        trial.setStatus("cancelled");
        trial.setFinishedAt(clock.instant());
        evalTrialMapper.updateById(trial);
    }

    private void markTrialFailed(EvalTrialEntity trial, String error, long startNs) {
        trial.setStatus("failed");
        trial.setLatencyMs((System.nanoTime() - startNs) / 1_000_000L);
        trial.setAutoScore(BigDecimal.ZERO);
        trial.setAutoPassed(false);
        trial.setFinalPassed(false);
        trial.setErrorMessage(error);
        trial.setFinishedAt(clock.instant());
        evalTrialMapper.updateById(trial);
    }

    private void terminateUnfinishedEvalRuns(String trialId) {
        Instant now = clock.instant();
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

    private void cleanupEvalMemories(String trialId) {
        try {
            userMemoryMapper.delete(
                    new LambdaQueryWrapper<UserMemoryEntity>()
                            .eq(UserMemoryEntity::getEvalTrialId, trialId));
        } catch (Exception ex) {
            log.debug("cleanup_eval_memories_failed trial_id={} err={}", trialId, ex.getMessage());
        }
    }

    private String findLastAssistantReply(String sessionId) {
        List<ConversationMessageEntity> msgs =
                messageMapper.selectList(
                        new LambdaQueryWrapper<ConversationMessageEntity>()
                                .eq(ConversationMessageEntity::getSessionId, sessionId)
                                .eq(ConversationMessageEntity::getRole, "assistant")
                                .orderByDesc(ConversationMessageEntity::getSequence));
        if (msgs.isEmpty()) {
            return "";
        }
        List<Object> parts = msgs.get(0).getParts();
        if (parts == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Object part : parts) {
            if (part instanceof Map<?, ?> map
                    && "text".equals(map.get("type"))
                    && map.get("text") instanceof String text) {
                if (!sb.isEmpty()) {
                    sb.append('\n');
                }
                sb.append(text);
            }
        }
        return sb.toString();
    }

    private static List<String> extractUserTurns(Object rawTurns) {
        if (!(rawTurns instanceof List<?> list)) {
            return List.of();
        }
        List<String> turns = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof String s && !s.isBlank()) {
                turns.add(s);
            } else if (item instanceof Map<?, ?> m) {
                Object content = m.get("content");
                if (content instanceof String s && !s.isBlank()) {
                    turns.add(s);
                }
            }
        }
        return turns;
    }

    private static List<String> extractAttachmentFileIds(Object rawAttachments) {
        if (!(rawAttachments instanceof List<?> list)) {
            return List.of();
        }
        List<String> ids = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof String s && !s.isBlank()) {
                ids.add(s.trim());
            } else if (item instanceof Map<?, ?> m && m.get("file_id") instanceof String fid && !fid.isBlank()) {
                ids.add(fid.trim());
            }
        }
        return ids;
    }

    private static String str(Object v) {
        return v instanceof String s && !s.isBlank() ? s.trim() : null;
    }

    private static List<String> strList(Object v) {
        if (!(v instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (Object item : list) {
            if (item != null && !item.toString().isBlank()) {
                out.add(item.toString().trim());
            }
        }
        return out;
    }

    private static int intVal(Object v) {
        return v instanceof Number n ? n.intValue() : 0;
    }

    private BigDecimal estimateCostUsd(
            EvalRunEntity evalRun, int inputTokens, int outputTokens) {
        BigDecimal defaultIn =
                properties != null
                                && properties.getEval() != null
                                && properties.getEval().getInputCostPer1mTokensUsd() != null
                        ? properties.getEval().getInputCostPer1mTokensUsd()
                        : BigDecimal.ZERO;
        BigDecimal defaultOut =
                properties != null
                                && properties.getEval() != null
                                && properties.getEval().getOutputCostPer1mTokensUsd() != null
                        ? properties.getEval().getOutputCostPer1mTokensUsd()
                        : BigDecimal.ZERO;

        BigDecimal inputRate =
                resolveRate(
                        evalRun.getBudgetConfigJson(),
                        evalRun.getTargetConfigJson(),
                        "input_cost_per_1m_usd",
                        defaultIn);
        BigDecimal outputRate =
                resolveRate(
                        evalRun.getBudgetConfigJson(),
                        evalRun.getTargetConfigJson(),
                        "output_cost_per_1m_usd",
                        defaultOut);

        BigDecimal oneMillion = BigDecimal.valueOf(1_000_000L);
        BigDecimal inputCost =
                BigDecimal.valueOf(Math.max(0, inputTokens))
                        .multiply(inputRate)
                        .divide(oneMillion, 6, RoundingMode.HALF_UP);
        BigDecimal outputCost =
                BigDecimal.valueOf(Math.max(0, outputTokens))
                        .multiply(outputRate)
                        .divide(oneMillion, 6, RoundingMode.HALF_UP);
        return inputCost.add(outputCost).setScale(6, RoundingMode.HALF_UP);
    }

    private static BigDecimal resolveRate(
            Map<String, Object> budgetConfig,
            Map<String, Object> targetConfig,
            String key,
            BigDecimal fallback) {
        BigDecimal fromBudget = decimalVal(budgetConfig != null ? budgetConfig.get(key) : null);
        if (fromBudget != null && fromBudget.compareTo(BigDecimal.ZERO) >= 0) {
            return fromBudget;
        }
        BigDecimal fromTarget = decimalVal(targetConfig != null ? targetConfig.get(key) : null);
        if (fromTarget != null && fromTarget.compareTo(BigDecimal.ZERO) >= 0) {
            return fromTarget;
        }
        return fallback != null ? fallback : BigDecimal.ZERO;
    }

    private static BigDecimal decimalVal(Object v) {
        if (v instanceof BigDecimal bd) {
            return bd;
        }
        if (v instanceof Number n) {
            return BigDecimal.valueOf(n.doubleValue());
        }
        if (v instanceof String s && !s.isBlank()) {
            try {
                return new BigDecimal(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }
}
