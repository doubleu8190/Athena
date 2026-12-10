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
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.preference.entity.UserMemoryEntity;
import com.athena.preference.mapper.UserMemoryMapper;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunModels.RunSubmitRequest;
import com.athena.run.service.RunService;
import com.athena.run.worker.RunExecutor;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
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
    private final AthenaProperties properties;
    private final Clock clock;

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
                    || "CANCELLED".equals(evalRun.getStatus())
                    || "BUDGET_EXCEEDED".equals(evalRun.getStatus())) {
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

            List<String> userTurns = extractUserTurns(payload.get("turns"));
            if (userTurns.isEmpty()) {
                markTrialFailed(trial, "eval_case_has_no_turns", startNs);
                return;
            }

            int timeoutSeconds =
                    properties != null && properties.getEval() != null
                            ? properties.getEval().getDefaultTrialTimeoutSeconds()
                            : 120;

            List<String> runIds = new ArrayList<>();
            int totalInputTokens = 0;
            int totalOutputTokens = 0;
            String lastError = null;

            for (int i = 0; i < userTurns.size(); i++) {
                String turnText = userTurns.get(i);
                RunSubmitRequest req =
                        new RunSubmitRequest(
                                Ids.newId("ereq"),
                                turnText,
                                i == 0 ? skillIds : List.of(),
                                i == 0 ? inputFileIds : List.of(),
                                kbIds.isEmpty() ? null : kbIds,
                                modelProfileId);
                RunResponse created =
                        runService.createEvalRun(sessionId, ownerId, trialId, req);
                runIds.add(created.id());

                Instant claimNow = clock.instant();
                RunEntity claimed =
                        runMapper.claimEvalRunById(
                                created.id(),
                                "eval-worker-" + trialId,
                                claimNow,
                                claimNow.plusSeconds(Math.max(60, timeoutSeconds)),
                                claimNow.plusSeconds(timeoutSeconds));
                if (claimed == null) {
                    lastError = "failed_to_claim_eval_run";
                    break;
                }
                runExecutor.execute(claimed, false);

                RunEntity finished = runMapper.selectById(created.id());
                if (finished == null) {
                    lastError = "eval_run_disappeared";
                    break;
                }
                if (finished.getUsage() != null) {
                    totalInputTokens += intVal(finished.getUsage().get("input_tokens"));
                    totalOutputTokens += intVal(finished.getUsage().get("output_tokens"));
                }
                if (!"completed".equals(finished.getStatus())) {
                    lastError =
                            "run_ended_with_status:"
                                    + finished.getStatus()
                                    + (finished.getSafeErrorCode() != null
                                            ? "(" + finished.getSafeErrorCode() + ")"
                                            : "");
                    break;
                }
            }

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
            trial.setTrajectorySummaryJson(trajectory);

            if (lastError != null) {
                trial.setStatus("FAILED");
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

            trial.setStatus("COMPLETED");
            trial.setAutoScore(outcome.autoScore());
            trial.setAutoPassed(outcome.autoPassed());
            trial.setFinalPassed(outcome.autoPassed());
            trial.setFinishedAt(clock.instant());
            evalTrialMapper.updateById(trial);
        } catch (Exception ex) {
            log.warn("eval_trial_execution_failed trial_id={} err={}", trialId, ex.getMessage(), ex);
            markTrialFailed(trial, ex.getClass().getSimpleName() + ": " + ex.getMessage(), startNs);
        } finally {
            cleanupEvalMemories(trialId);
            evalRunService.refreshRunSummary(evalRunId);
        }
    }

    private void markTrialCancelled(EvalTrialEntity trial) {
        trial.setStatus("CANCELLED");
        trial.setFinishedAt(clock.instant());
        evalTrialMapper.updateById(trial);
    }

    private void markTrialFailed(EvalTrialEntity trial, String error, long startNs) {
        trial.setStatus("FAILED");
        trial.setLatencyMs((System.nanoTime() - startNs) / 1_000_000L);
        trial.setAutoScore(BigDecimal.ZERO);
        trial.setAutoPassed(false);
        trial.setFinalPassed(false);
        trial.setErrorMessage(error);
        trial.setFinishedAt(clock.instant());
        evalTrialMapper.updateById(trial);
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
}
