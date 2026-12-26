package com.athena.eval.worker;

import com.athena.common.Ids;
import com.athena.common.enums.EvalToolExecutionMode;
import com.athena.config.properties.EvalProperties;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.enums.EvalCaseKind;
import com.athena.eval.enums.EvalRunStatus;
import com.athena.eval.enums.EvalTrialStatus;
import com.athena.eval.grader.EvalGraderEngine;
import com.athena.eval.grader.EvalGraderEngine.GradingOutcome;
import com.athena.eval.grader.GraphTrialEvidenceCollector;
import com.athena.eval.grader.TrialEvidence;
import com.athena.eval.mapper.EvalRunMapper;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.mapper.EvalVersionCaseMapper;
import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.athena.eval.model.EvalCaseModels.AttachmentRef;
import com.athena.eval.model.EvalCaseModels.ContextSetup;
import com.athena.eval.model.EvalCaseModels.EvalCasePayload;
import com.athena.eval.model.EvalCaseModels.EvalTurn;
import com.athena.eval.model.EvalCaseModels.InitialMemory;
import com.athena.eval.model.EvalRunModels.BudgetConfig;
import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.athena.eval.model.EvalTrialModels.InterruptDecision;
import com.athena.eval.model.EvalTrialModels.TrajectorySummary;
import com.athena.eval.service.EvalAuthHelper;
import com.athena.eval.service.EvalRunService;
import com.athena.file.entity.SessionFileEntity;
import com.athena.file.enums.FileExtractionStatus;
import com.athena.file.enums.SessionFileSource;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.checkpoint.mapper.GraphRunMapper;
import com.athena.graph.projection.ConversationMessageViewEntity;
import com.athena.graph.projection.ConversationMessageViewMapper;
import com.athena.graph.projection.ToolCallAuditEntity;
import com.athena.graph.projection.ToolCallAuditMapper;
import com.athena.graph.scheduler.GraphRunScheduler;
import com.athena.memory.service.MemoryService;
import com.athena.message.model.MessageModels;
import com.athena.org.mapper.UserMapper;
import com.athena.preference.entity.UserMemoryEntity;
import com.athena.preference.enums.MemoryScope;
import com.athena.preference.enums.UserMemorySource;
import com.athena.preference.mapper.UserMemoryMapper;
import com.athena.run.graph.AthenaGraphRunRuntimeFactory;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunModels.RunSubmitRequest;
import com.athena.run.worker.RunExecutionOptions;
import com.athena.session.entity.SessionEntity;
import com.athena.session.enums.SessionOrigin;
import com.athena.session.mapper.SessionMapper;
import com.athena.storage.ObjectStorageService;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class EvalTrialRunner {

    private static final Logger log = LoggerFactory.getLogger(EvalTrialRunner.class);

    @FunctionalInterface
    interface EvalRunExecutorPort {
        void execute(GraphRunEntity claimed, Map<String, Object> runtimeOptions);
    }

    private final EvalRunMapper evalRunMapper;
    private final EvalTrialMapper evalTrialMapper;
    private final EvalVersionCaseMapper versionCaseMapper;
    private final EvalRunService evalRunService;
    private final EvalGraderEngine graderEngine;
    private final SessionMapper sessionMapper;
    private final GraphRunMapper graphRunMapper;
    private final ConversationMessageViewMapper messageViewMapper;
    private final ToolCallAuditMapper toolCallAuditMapper;
    private final UserMemoryMapper userMemoryMapper;
    private final SessionFileMapper sessionFileMapper;
    private final ObjectStorageService objectStorageService;
    private final MemoryService memoryService;
    private final EvalProperties evalProperties;
    private final Clock clock;
    private final EvalInterruptHandler interrupts;
    private final UserMapper userMapper;
    private final com.athena.run.service.RunService runService;
    private final EvalForkReplayExecutor forkReplayExecutor;
    private final GraphTrialEvidenceCollector evidenceCollector;
    private EvalRunExecutorPort runExecutor;

    @Autowired
    public EvalTrialRunner(
            EvalRunMapper evalRunMapper,
            EvalTrialMapper evalTrialMapper,
            EvalVersionCaseMapper versionCaseMapper,
            EvalRunService evalRunService,
            EvalGraderEngine graderEngine,
            SessionMapper sessionMapper,
            com.athena.run.service.RunService runService,
            GraphRunMapper graphRunMapper,
            GraphRunScheduler graphRunScheduler,
            ConversationMessageViewMapper messageViewMapper,
            ToolCallAuditMapper toolCallAuditMapper,
            UserMemoryMapper userMemoryMapper,
            SessionFileMapper sessionFileMapper,
            ObjectStorageService objectStorageService,
            MemoryService memoryService,
            EvalProperties evalProperties,
            Clock clock,
            EvalInterruptHandler interrupts,
            UserMapper userMapper,
            @org.springframework.lang.Nullable EvalForkReplayExecutor forkReplayExecutor,
            @org.springframework.lang.Nullable GraphTrialEvidenceCollector evidenceCollector) {
        this.evalRunMapper = evalRunMapper;
        this.evalTrialMapper = evalTrialMapper;
        this.versionCaseMapper = versionCaseMapper;
        this.evalRunService = evalRunService;
        this.graderEngine = graderEngine;
        this.sessionMapper = sessionMapper;
        this.runService = runService;
        this.graphRunMapper = graphRunMapper;
        this.runExecutor = graphRunScheduler != null ? graphRunScheduler::executeClaimedRun : null;
        this.messageViewMapper = messageViewMapper;
        this.toolCallAuditMapper = toolCallAuditMapper;
        this.userMemoryMapper = userMemoryMapper;
        this.sessionFileMapper = sessionFileMapper;
        this.objectStorageService = objectStorageService;
        this.memoryService = memoryService;
        this.evalProperties = evalProperties != null ? evalProperties : EvalProperties.defaults();
        this.clock = clock;
        this.interrupts = interrupts;
        this.userMapper = userMapper;
        this.forkReplayExecutor = forkReplayExecutor;
        this.evidenceCollector = evidenceCollector;
    }

    public EvalTrialRunner(
            EvalRunMapper evalRunMapper,
            EvalTrialMapper evalTrialMapper,
            EvalVersionCaseMapper versionCaseMapper,
            EvalRunService evalRunService,
            EvalGraderEngine graderEngine,
            SessionMapper sessionMapper,
            com.athena.run.service.RunService runService,
            GraphRunMapper graphRunMapper,
            GraphRunScheduler graphRunScheduler,
            ConversationMessageViewMapper messageViewMapper,
            ToolCallAuditMapper toolCallAuditMapper,
            UserMemoryMapper userMemoryMapper,
            SessionFileMapper sessionFileMapper,
            ObjectStorageService objectStorageService,
            MemoryService memoryService,
            EvalProperties evalProperties,
            Clock clock,
            EvalInterruptHandler interrupts,
            UserMapper userMapper) {
        this(evalRunMapper, evalTrialMapper, versionCaseMapper, evalRunService, graderEngine,
                sessionMapper, runService, graphRunMapper, graphRunScheduler, messageViewMapper,
                toolCallAuditMapper, userMemoryMapper, sessionFileMapper, objectStorageService,
                memoryService, evalProperties, clock, interrupts, userMapper, null, null);
    }

    EvalTrialRunner withExecutorPort(EvalRunExecutorPort port) {
        this.runExecutor = port;
        return this;
    }

    public EvalProperties getConfig() {
        return evalProperties;
    }

    public void executeTrial(EvalTrialEntity trial) {
        executeTrialPhase(trial);
        if (trial != null && trial.getStatus() == EvalTrialStatus.AWAITING_GRADING) {
            gradeTrialPhase(trial);
        }
    }

    public void executeTrialPhase(EvalTrialEntity trial) {
        String trialId = trial.getId();
        String evalRunId = trial.getEvalRunId();
        long startNs = System.nanoTime();
        Instant trialStarted = clock.instant();
        try {
            EvalRunEntity evalRun = evalRunMapper.selectById(evalRunId);
            if (isRunAborted(evalRun)) {
                markTrialCancelled(trial, clock.instant());
                return;
            }
            if (evalRun.getStatus() == EvalRunStatus.QUEUED) {
                evalRunMapper.markStarted(evalRunId, trialStarted);
            }
            EvalVersionCaseEntity versionCase = versionCaseMapper.selectById(trial.getVersionCaseId());
            if (versionCase == null || versionCase.getPayload() == null) {
                markTrialFailed(trial, "eval_version_case_missing", startNs, clock.instant(), false);
                return;
            }
            if (versionCase.getCaseKind() == EvalCaseKind.CHECKPOINT_FORK) {
                runForkReplayTrial(trial, evalRun, versionCase, trialStarted, startNs);
            } else {
                runTrialTurns(trial, evalRun, versionCase, trialStarted, startNs);
            }
        } catch (Exception ex) {
            log.warn("eval_trial_execution_failed trial_id={} err={}", trialId, ex.getMessage(), ex);
            markTrialFailed(trial, ex.getClass().getSimpleName() + ": " + ex.getMessage(), startNs, clock.instant(), false);
        } finally {
            graphRunMapper.terminateUnfinishedByEvalTrialId(trialId, "eval_trial_finished");
            cleanupEvalMemories(trialId);
            evalRunService.refreshRunSummary(evalRunId);
        }
    }

    public void gradeTrialPhase(EvalTrialEntity trial) {
        String trialId = trial.getId();
        String evalRunId = trial.getEvalRunId();
        long startNs = System.nanoTime();
        try {
            EvalRunEntity evalRun = evalRunMapper.selectById(evalRunId);
            if (isRunAborted(evalRun)) {
                markTrialCancelled(trial, clock.instant());
                return;
            }
            EvalVersionCaseEntity versionCase = versionCaseMapper.selectById(trial.getVersionCaseId());
            if (versionCase == null || versionCase.getPayload() == null) {
                markTrialFailed(trial, "eval_version_case_missing", startNs, clock.instant(), false);
                return;
            }
            TrialEvidence evidence;
            if (evidenceCollector != null) {
                evidence = evidenceCollector.collect(trial, evalRun, versionCase);
            } else {
                String sessionId = trial.getSessionId();
                List<ConversationMessageViewEntity> messages = sessionId == null
                        ? List.of()
                        : messageViewMapper.listBySessionOrdered(sessionId);
                List<ToolCallAuditEntity> toolCalls = sessionId == null
                        ? List.of()
                        : toolCallAuditMapper.listBySessionOrdered(sessionId);
                String finalReply = extractLastAssistantReply(messages);
                List<String> userTurns = extractUserTurns(versionCase.getPayload().turns(), false);
                evidence = new TrialEvidence(
                        trialId,
                        userTurns,
                        finalReply,
                        toolCalls,
                        trial.getLatencyMs() == null ? 0L : trial.getLatencyMs(),
                        trial.getInputTokens() == null ? 0 : trial.getInputTokens(),
                        trial.getOutputTokens() == null ? 0 : trial.getOutputTokens(),
                        versionCase.getPayload(),
                        evalRun.getJudgeConfig());
            }

            GradingOutcome outcome = graderEngine.evaluateAndPersist(evidence);
            trial.setStatus(EvalTrialStatus.COMPLETED);
            trial.setAutoPassed(outcome.autoPassed());
            trial.setAutoScore(outcome.autoScore() == null
                    ? BigDecimal.ZERO
                    : outcome.autoScore().setScale(4, RoundingMode.HALF_UP));
            trial.setFinalPassed(outcome.autoPassed());
            trial.setFinishedAt(clock.instant());
            evalTrialMapper.updateById(trial);
        } catch (Exception ex) {
            log.warn("eval_trial_grading_failed trial_id={} err={}", trialId, ex.getMessage(), ex);
            markTrialFailed(trial, ex.getClass().getSimpleName() + ": " + ex.getMessage(), startNs, clock.instant(), false);
        } finally {
            evalRunService.refreshRunSummary(evalRunId);
        }
    }

    private void runForkReplayTrial(
            EvalTrialEntity trial,
            EvalRunEntity evalRun,
            EvalVersionCaseEntity versionCase,
            Instant trialStarted,
            long startNs) {
        if (forkReplayExecutor == null) {
            markTrialFailed(trial, "eval_fork_replay_executor_unavailable", startNs, clock.instant(), false);
            return;
        }
        EvalCasePayload payload = versionCase.getPayload();
        ExecutionOverrides overrides = evalRun.getExecutionOverrides() != null
                ? evalRun.getExecutionOverrides()
                : ExecutionOverrides.EMPTY;
        BudgetConfig budget = evalRun.getBudgetConfig();
        String effectiveRunAs = payload.contextSetup().runAsUserId() != null
                ? payload.contextSetup().runAsUserId()
                : overrides.runAsUserId();
        if (effectiveRunAs != null) {
            EvalAuthHelper.validateRunAsUser(userMapper, effectiveRunAs);
        }
        String ownerId = effectiveRunAs != null ? effectiveRunAs : evalRun.getTriggeredBy();
        int timeoutSeconds = resolveTrialTimeoutSeconds(budget);
        Instant deadline = trialStarted.plusSeconds(timeoutSeconds);
        RunExecutionOptions options = buildExecutionOptions(trial.getId(), payload, overrides, budget);
        Map<String, Object> runtimeOptions = Map.of(
                AthenaGraphRunRuntimeFactory.OPT_EXECUTION_OPTIONS, options,
                AthenaGraphRunRuntimeFactory.OPT_SUPPRESS_REALTIME, true);

        EvalForkReplayExecutor.ForkReplayOutcome outcome = forkReplayExecutor.executeForkReplay(
                trial, versionCase, ownerId, overrides, runtimeOptions, timeoutSeconds, deadline);

        trial.setSessionId(outcome.sessionId());
        trial.setThreadId(outcome.threadId());
        trial.setBranchId(outcome.branchId());
        trial.setBaseCheckpointId(outcome.baseCheckpointId());
        trial.setHeadCheckpointId(outcome.headCheckpointId());
        trial.setGraphVersionId(outcome.graphVersionId());
        trial.setSuperstepCount(outcome.superstepCount());
        trial.setVisitedNodes(outcome.visitedNodes());
        trial.setVisitedSubgraphs(outcome.visitedSubgraphs());
        trial.setLatencyMs(Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L));
        trial.setInputTokens(outcome.inputTokens());
        trial.setOutputTokens(outcome.outputTokens());
        trial.setRunIds(outcome.runId() == null ? List.of() : List.of(outcome.runId()));
        trial.setTrajectorySummary(outcome.trajectorySummary());

        if (outcome.errorCode() != null) {
            markTrialFailed(trial, outcome.errorCode(), startNs, clock.instant(), outcome.timedOut());
            return;
        }
        boolean hasGraders = payload.graders() != null && !payload.graders().isEmpty();
        if (!hasGraders) {
            trial.setStatus(EvalTrialStatus.COMPLETED);
            trial.setAutoPassed(true);
            trial.setAutoScore(BigDecimal.ONE.setScale(4, RoundingMode.HALF_UP));
            trial.setFinalPassed(true);
            trial.setFinishedAt(clock.instant());
        } else {
            trial.setStatus(EvalTrialStatus.AWAITING_GRADING);
        }
        evalTrialMapper.updateById(trial);
    }

    private void runTrialTurns(
            EvalTrialEntity trial,
            EvalRunEntity evalRun,
            EvalVersionCaseEntity versionCase,
            Instant trialStarted,
            long startNs) {
        String trialId = trial.getId();
        EvalCasePayload payload = versionCase.getPayload();
        ContextSetup contextSetup = payload.contextSetup();
        ExecutionOverrides overrides = evalRun.getExecutionOverrides() != null
                ? evalRun.getExecutionOverrides()
                : ExecutionOverrides.EMPTY;
        BudgetConfig budget = evalRun.getBudgetConfig();
        RunExecutionOptions options = buildExecutionOptions(trialId, payload, overrides, budget);

        String effectiveRunAs = contextSetup.runAsUserId() != null
                ? contextSetup.runAsUserId()
                : overrides.runAsUserId();
        if (effectiveRunAs != null) {
            EvalAuthHelper.validateRunAsUser(userMapper, effectiveRunAs);
        }
        String ownerId = effectiveRunAs != null ? effectiveRunAs : evalRun.getTriggeredBy();
        String sessionId = createEvalSession(trial, ownerId, contextSetup.projectId(), versionCase);
        seedInitialMemories(ownerId, contextSetup.projectId(), sessionId, trialId, contextSetup.initialMemories());
        List<String> evalInputFileIds = cloneAttachments(
                ownerId, sessionId, trialId, extractAttachmentIds(contextSetup));

        List<String> userTurns = extractUserTurns(payload.turns(), false);
        if (userTurns.isEmpty()) {
            markTrialFailed(trial, "eval_turns_empty", startNs, clock.instant(), false);
            return;
        }

        int timeoutSeconds = resolveTrialTimeoutSeconds(budget);
        Instant deadline = trialStarted.plusSeconds(timeoutSeconds);
        List<String> inputAnswers = new ArrayList<>(extractUserTurns(payload.turns(), true));
        inputAnswers.addAll(payload.approvalPolicy().inputAnswers());

        TurnExecutionSummary summary = executeTurns(
                trialId, sessionId, ownerId, userTurns, contextSetup, overrides,
                evalInputFileIds, options, payload.approvalPolicy(), inputAnswers, timeoutSeconds, deadline);
        finalizeTrialExecution(trial, payload, summary, startNs);
    }

    private record TurnExecutionSummary(
            List<String> runIds,
            int inputTokens,
            int outputTokens,
            List<InterruptDecision> decisions,
            String lastError,
            boolean timedOut,
            String sessionId) {
    }

    private TurnExecutionSummary executeTurns(
            String trialId,
            String sessionId,
            String ownerId,
            List<String> userTurns,
            ContextSetup contextSetup,
            ExecutionOverrides overrides,
            List<String> evalInputFileIds,
            RunExecutionOptions options,
            ApprovalPolicy approvalPolicy,
            List<String> inputAnswers,
            int timeoutSeconds,
            Instant deadline) {
        List<String> runIds = new ArrayList<>();
        List<InterruptDecision> decisions = new ArrayList<>();
        int inputTokens = 0;
        int outputTokens = 0;
        String lastError = null;
        boolean timedOut = false;

        Map<String, Object> runtimeOptions = Map.of(
                AthenaGraphRunRuntimeFactory.OPT_EXECUTION_OPTIONS, options,
                AthenaGraphRunRuntimeFactory.OPT_SUPPRESS_REALTIME, true);

        for (String turnText : userTurns) {
            if (clock.instant().isAfter(deadline)) {
                timedOut = true;
                lastError = "eval_trial_timeout";
                break;
            }
            RunResponse created = runService.createEvalRun(
                    sessionId,
                    ownerId,
                    trialId,
                    new RunSubmitRequest(
                            Ids.newId("ereq"),
                            turnText,
                            contextSetup.defaultSkillIds(),
                            evalInputFileIds,
                            contextSetup.knowledgeBaseIds(),
                            overrides.modelProfileId()));
            runIds.add(created.id());
            GraphRunEntity finished = driveRunToTerminal(
                    created.id(), approvalPolicy, inputAnswers, decisions, runtimeOptions, timeoutSeconds, deadline);
            if (finished == null) {
                lastError = "eval_run_missing";
                break;
            }
            if (finished.getUsage() != null) {
                inputTokens += intOf(finished.getUsage().get("input_tokens"));
                outputTokens += intOf(finished.getUsage().get("output_tokens"));
            }
            if (finished.getStatus() != GraphRunStatus.COMPLETED) {
                lastError = finished.getErrorCode() != null ? finished.getErrorCode() : finished.getStatus().value();
                break;
            }
        }
        return new TurnExecutionSummary(runIds, inputTokens, outputTokens, decisions, lastError, timedOut, sessionId);
    }

    private void finalizeTrialExecution(
            EvalTrialEntity trial, EvalCasePayload payload, TurnExecutionSummary summary, long startNs) {
        long latencyMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
        List<ToolCallAuditEntity> audits = toolCallAuditMapper.listBySessionOrdered(summary.sessionId());
        List<String> observedTools = audits.stream()
                .map(tc -> tc.getFunctionName() != null ? tc.getFunctionName() : tc.getToolId())
                .filter(name -> name != null && !name.isBlank())
                .distinct()
                .toList();
        trial.setLatencyMs(latencyMs);
        trial.setInputTokens(summary.inputTokens());
        trial.setOutputTokens(summary.outputTokens());
        trial.setRunIds(summary.runIds());
        trial.setTrajectorySummary(new TrajectorySummary(
                observedTools,
                audits.size(),
                0L,
                summary.runIds().size(),
                summary.decisions()));

        if (summary.lastError() != null) {
            markTrialFailed(trial, summary.lastError(), startNs, clock.instant(), summary.timedOut());
            return;
        }
        boolean hasGraders = payload.graders() != null && !payload.graders().isEmpty();
        if (!hasGraders) {
            trial.setStatus(EvalTrialStatus.COMPLETED);
            trial.setAutoPassed(true);
            trial.setAutoScore(BigDecimal.ONE.setScale(4, RoundingMode.HALF_UP));
            trial.setFinalPassed(true);
            trial.setFinishedAt(clock.instant());
        } else {
            trial.setStatus(EvalTrialStatus.AWAITING_GRADING);
        }
        evalTrialMapper.updateById(trial);
    }

    private GraphRunEntity driveRunToTerminal(
            String runId,
            ApprovalPolicy approvalPolicy,
            List<String> inputAnswers,
            List<InterruptDecision> decisions,
            Map<String, Object> runtimeOptions,
            int timeoutSeconds,
            Instant deadline) {
        int maxIterations = 20;
        for (int i = 0; i < maxIterations; i++) {
            if (clock.instant().isAfter(deadline)) {
                return graphRunMapper.selectById(runId);
            }
            GraphRunEntity claimed = graphRunMapper.claimRunById(
                    runId, "eval-" + runId, Math.max(30, timeoutSeconds), Math.max(30, timeoutSeconds));
            if (claimed != null && runExecutor != null) {
                runExecutor.execute(claimed, runtimeOptions);
            }
            GraphRunEntity current = graphRunMapper.selectById(runId);
            if (current == null || current.getStatus() != GraphRunStatus.WAITING_FOR_INTERACTION) {
                return current;
            }
            boolean resolved = interrupts.resolve(current, approvalPolicy, inputAnswers, decisions);
            if (!resolved) {
                return current;
            }
        }
        return graphRunMapper.selectById(runId);
    }

    private RunExecutionOptions buildExecutionOptions(
            String trialId,
            EvalCasePayload payload,
            ExecutionOverrides overrides,
            BudgetConfig budget) {
        EvalToolExecutionMode mode = overrides.toolExecutionMode() != null
                ? overrides.toolExecutionMode()
                : evalProperties.defaultToolExecutionMode();
        EvalToolMockDecorator mockDecorator = new EvalToolMockDecorator(payload.toolMocks(), mode);
        return EvalExecutionOverrides.build(overrides, mockDecorator, size -> true);
    }

    private String createEvalSession(
            EvalTrialEntity trial,
            String ownerId,
            String projectId,
            EvalVersionCaseEntity versionCase) {
        Instant now = clock.instant();
        SessionEntity session = new SessionEntity();
        session.setId(Ids.newId("ses"));
        session.setOwnerId(ownerId);
        session.setProjectId(projectId);
        session.setTitle("[EVAL] " + versionCase.getCaseKey());
        session.setOrigin(SessionOrigin.EVAL);
        session.setEvalTrialId(trial.getId());
        session.setCreatedAt(now);
        session.setUpdatedAt(now);
        sessionMapper.insert(session);

        trial.setSessionId(session.getId());
        evalTrialMapper.updateById(trial);
        return session.getId();
    }

    private void seedInitialMemories(
            String ownerId,
            String projectId,
            String sessionId,
            String trialId,
            List<InitialMemory> initialMemories) {
        if (initialMemories == null || initialMemories.isEmpty()) {
            return;
        }
        for (InitialMemory mem : initialMemories) {
            if (mem == null || mem.content() == null || mem.content().isBlank()) {
                continue;
            }
            String scope = mem.scope() != null ? mem.scope().value() : MemoryScope.PERSONAL.value();
            memoryService.saveMemory(
                    ownerId,
                    mem.content(),
                    scope,
                    MemoryScope.PROJECT.value().equals(scope) ? projectId : null,
                    mem.category(),
                    mem.pinned(),
                    UserMemorySource.MANUAL,
                    sessionId,
                    trialId);
        }
    }

    private List<String> cloneAttachments(
            String ownerId, String sessionId, String trialId, List<String> attachmentIds) {
        List<String> cloned = new ArrayList<>();
        if (attachmentIds == null || attachmentIds.isEmpty()) {
            return cloned;
        }
        for (String srcId : attachmentIds) {
            SessionFileEntity src = sessionFileMapper.selectById(srcId);
            if (src == null) {
                continue;
            }
            String newId = Ids.newId("file");
            String newKey = "eval/" + trialId + "/" + newId + "/" + src.getFilename();
            try (InputStream in = objectStorageService.getStream(src.getObjectKey())) {
                byte[] bytes = in.readAllBytes();
                objectStorageService.putBytes(newKey, bytes, src.getMimeType());
                SessionFileEntity copy = new SessionFileEntity();
                copy.setId(newId);
                copy.setSessionId(sessionId);
                copy.setOwnerId(ownerId);
                copy.setSource(SessionFileSource.UPLOAD);
                copy.setFilename(src.getFilename());
                copy.setLabel(src.getLabel());
                copy.setMimeType(src.getMimeType());
                copy.setSizeBytes(src.getSizeBytes());
                copy.setContentSha256(src.getContentSha256());
                copy.setObjectKey(newKey);
                copy.setExtractionStatus(FileExtractionStatus.NONE);
                copy.setCreatedAt(clock.instant());
                sessionFileMapper.insert(copy);
                cloned.add(newId);
            } catch (Exception e) {
                log.warn("eval_attachment_clone_failed src={} err={}", srcId, e.getMessage());
            }
        }
        return cloned;
    }

    private void cleanupEvalMemories(String trialId) {
        try {
            userMemoryMapper.delete(
                    new LambdaQueryWrapper<UserMemoryEntity>()
                            .eq(UserMemoryEntity::getEvalTrialId, trialId));
        } catch (Exception ignored) {
        }
    }

    private boolean isRunAborted(EvalRunEntity run) {
        return run == null
                || run.getStatus() == EvalRunStatus.CANCELLED
                || run.getStatus() == EvalRunStatus.BUDGET_EXCEEDED;
    }

    private void markTrialCancelled(EvalTrialEntity trial, Instant now) {
        trial.setStatus(EvalTrialStatus.CANCELLED);
        trial.setFinishedAt(now);
        evalTrialMapper.updateById(trial);
    }

    private void markTrialFailed(
            EvalTrialEntity trial, String errorCode, long startNs, Instant now, boolean timeout) {
        trial.setStatus(timeout ? EvalTrialStatus.TIMEOUT : EvalTrialStatus.FAILED);
        trial.setErrorMessage(errorCode);
        trial.setAutoPassed(false);
        trial.setFinalPassed(false);
        trial.setLatencyMs(Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L));
        trial.setFinishedAt(now);
        evalTrialMapper.updateById(trial);
    }

    private int resolveTrialTimeoutSeconds(BudgetConfig budget) {
        if (budget != null && budget.trialTimeoutSeconds() != null && budget.trialTimeoutSeconds() > 0) {
            return budget.trialTimeoutSeconds();
        }
        return evalProperties.defaultTrialTimeoutSeconds();
    }

    private static List<String> extractAttachmentIds(ContextSetup setup) {
        if (setup == null || setup.attachments() == null) {
            return List.of();
        }
        List<String> ids = new ArrayList<>();
        for (AttachmentRef ref : setup.attachments()) {
            if (ref != null && ref.fileId() != null && !ref.fileId().isBlank()) {
                ids.add(ref.fileId().trim());
            }
        }
        return ids;
    }

    private static List<String> extractUserTurns(List<EvalTurn> turns, boolean followUpOnly) {
        if (turns == null || turns.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (EvalTurn turn : turns) {
            if (turn == null || turn.content() == null || turn.content().isBlank()) {
                continue;
            }
            boolean isInput = turn.isInputAnswer();
            if (followUpOnly == isInput) {
                out.add(turn.content().trim());
            }
        }
        return out;
    }

    private static String extractLastAssistantReply(List<ConversationMessageViewEntity> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            ConversationMessageViewEntity msg = messages.get(i);
            if ("ASSISTANT".equalsIgnoreCase(msg.getRole())) {
                String text = MessageModels.extractViewText(msg.getParts());
                if (!text.isBlank()) {
                    return text;
                }
            }
        }
        return "";
    }

    private static int intOf(Object raw) {
        return raw instanceof Number n ? n.intValue() : 0;
    }
}
