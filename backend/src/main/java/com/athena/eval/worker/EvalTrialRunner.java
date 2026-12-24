package com.athena.eval.worker;

import com.athena.common.Ids;
import com.athena.common.enums.EvalToolExecutionMode;
import com.athena.config.properties.EvalProperties;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.enums.EvalGraderType;
import com.athena.eval.enums.EvalRunStatus;
import com.athena.eval.enums.EvalTrialStatus;
import com.athena.eval.grader.EvalGraderEngine;
import com.athena.eval.grader.EvalGraderEngine.GradingOutcome;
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
import com.athena.org.mapper.UserMapper;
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
import com.athena.run.enums.RunStatus;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunModels.RunSubmitRequest;
import com.athena.run.service.RunEventPublisher;
import com.athena.run.service.RunService;
import com.athena.run.service.RunSnapshotService;
import com.athena.run.worker.RunExecutionOptions;
import com.athena.run.worker.RunExecutor;
import com.athena.session.entity.SessionEntity;
import com.athena.session.enums.SessionOrigin;
import com.athena.session.mapper.SessionMapper;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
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

    @FunctionalInterface
    interface EvalRunExecutorPort {
        void execute(RunEntity claimed, boolean stream, RunExecutionOptions options);
    }

    private final EvalRunMapper evalRunMapper;
    private final EvalTrialMapper evalTrialMapper;
    private final EvalVersionCaseMapper versionCaseMapper;
    private final EvalRunService evalRunService;
    private final EvalGraderEngine graderEngine;
    private final SessionMapper sessionMapper;
    private final RunService runService;
    private final RunMapper runMapper;
    private EvalRunExecutorPort runExecutor;
    private final ConversationMessageMapper messageMapper;
    private final RunToolCallMapper toolCallMapper;
    private final UserMemoryMapper userMemoryMapper;
    private final SessionFileMapper sessionFileMapper;
    private final ObjectStorageService objectStorageService;
    private final MemoryService memoryService;
    private final RunSnapshotService runSnapshotService;
    private final EvalProperties evalProperties;
    private final Clock clock;
    private final EvalInterruptHandler interrupts;
    private final UserMapper userMapper;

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
            SessionFileMapper sessionFileMapper,
            ObjectStorageService objectStorageService,
            MemoryService memoryService,
            RunSnapshotService runSnapshotService,
            EvalProperties evalProperties,
            Clock clock,
            EvalInterruptHandler interrupts,
            UserMapper userMapper) {
        this.evalRunMapper = evalRunMapper;
        this.evalTrialMapper = evalTrialMapper;
        this.versionCaseMapper = versionCaseMapper;
        this.evalRunService = evalRunService;
        this.graderEngine = graderEngine;
        this.sessionMapper = sessionMapper;
        this.runService = runService;
        this.runMapper = runMapper;
        this.runExecutor = runExecutor != null ? runExecutor::execute : null;
        this.messageMapper = messageMapper;
        this.toolCallMapper = toolCallMapper;
        this.userMemoryMapper = userMemoryMapper;
        this.sessionFileMapper = sessionFileMapper;
        this.objectStorageService = objectStorageService;
        this.memoryService = memoryService;
        this.runSnapshotService = runSnapshotService;
        this.evalProperties = evalProperties != null ? evalProperties : EvalProperties.defaults();
        this.clock = clock;
        this.interrupts = interrupts;
        this.userMapper = userMapper;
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

    /**
     * 阶段一：执行评测用例（多轮对话、工具调用与轨迹落库），成功后置为 awaiting_grading。
     */
    @SuppressWarnings("null")
    public void executeTrialPhase(EvalTrialEntity trial) {
        String trialId = trial.getId();
        String evalRunId = trial.getEvalRunId();
        long startNs = System.nanoTime();
        Instant trialStarted = clock.instant();
        try (AutoCloseable ignored = RunEventPublisher.suppressRealtimeForCurrentThread()) {
            EvalRunEntity evalRun = evalRunMapper.selectById(evalRunId);
            if (isRunAborted(evalRun)) {
                markTrialCancelled(evalTrialMapper, trial, clock.instant());
                return;
            }
            if (evalRun.getStatus() == EvalRunStatus.QUEUED) {
                evalRunMapper.markStarted(evalRunId, trialStarted);
            }
            EvalVersionCaseEntity versionCase = versionCaseMapper.selectById(trial.getVersionCaseId());
            if (versionCase == null || versionCase.getPayload() == null) {
                markTrialFailed(
                        evalTrialMapper,
                        trial,
                        "eval_version_case_missing",
                        startNs,
                        clock.instant(),
                        false);
                return;
            }
            runTrialTurns(trial, evalRun, versionCase, trialStarted, startNs);
        } catch (Exception ex) {
            log.warn("eval_trial_execution_failed trial_id={} err={}", trialId, ex.getMessage(), ex);
            markTrialFailed(
                    evalTrialMapper,
                    trial,
                    ex.getClass().getSimpleName() + ": " + ex.getMessage(),
                    startNs,
                    clock.instant(),
                    false);
        } finally {
            terminateUnfinishedEvalRuns(runMapper, trialId, clock.instant());
            cleanupEvalMemories(userMemoryMapper, trialId);
            evalRunService.refreshRunSummary(evalRunId);
        }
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
        RunExecutionOptions options = buildExecutionOptions(
                evalProperties, evalTrialMapper, trialId, payload, overrides, budget);

        String effectiveRunAs = contextSetup.runAsUserId() != null
                ? contextSetup.runAsUserId()
                : overrides.runAsUserId();
        if (effectiveRunAs != null) {
            EvalAuthHelper.validateRunAsUser(userMapper, effectiveRunAs);
        }
        String ownerId = effectiveRunAs != null ? effectiveRunAs : evalRun.getTriggeredBy();
        String sessionId = createEvalSession(
                sessionMapper, evalTrialMapper, trial, ownerId,
                contextSetup.projectId(), versionCase, clock.instant());
        seedInitialMemories(
                memoryService, ownerId, contextSetup.projectId(),
                sessionId, trialId, contextSetup.initialMemories());
        List<String> evalInputFileIds = cloneAttachmentsForEvalSession(
                sessionFileMapper, sessionMapper, objectStorageService, ownerId,
                sessionId, trialId,
                extractAttachmentIds(contextSetup),
                clock.instant());

        List<String> userTurns = extractUserTurns(payload.turns(), false);
        String validationError = validateUserTurns(userTurns, budget);
        if (validationError != null) {
            markTrialFailed(
                    evalTrialMapper, trial, validationError, startNs, clock.instant(), false);
            return;
        }

        int timeoutSeconds = resolveTrialTimeoutSeconds(budget);
        Instant trialDeadline = trialStarted.plusSeconds(timeoutSeconds);
        TurnLoopResult loop = executeTurnLoop(
                trial, sessionId, ownerId, userTurns, payload, contextSetup,
                overrides, evalInputFileIds, options, trialDeadline, timeoutSeconds);
        finalizeExecutionPhase(
                evalTrialMapper, toolCallMapper, trial, sessionId, budget,
                loop.runIds(), loop.inputTokens(), loop.outputTokens(), loop.decisions(),
                loop.lastError(), trialDeadline, clock, startNs);
    }

    private record TurnLoopResult(
            List<String> runIds,
            int inputTokens,
            int outputTokens,
            List<InterruptDecision> decisions,
            String lastError) {
    }

    private TurnLoopResult executeTurnLoop(
            EvalTrialEntity trial,
            String sessionId,
            String ownerId,
            List<String> userTurns,
            EvalCasePayload payload,
            ContextSetup contextSetup,
            ExecutionOverrides overrides,
            List<String> evalInputFileIds,
            RunExecutionOptions options,
            Instant trialDeadline,
            int timeoutSeconds) {
        List<String> skillIds = contextSetup.defaultSkillIds().stream()
                .filter(options.tools()::allowsSkill)
                .toList();
        List<String> kbIds = contextSetup.knowledgeBaseIds();
        ApprovalPolicy approvalPolicy = payload.approvalPolicy();
        List<String> inputAnswers = new ArrayList<>(extractUserTurns(payload.turns(), true));
        inputAnswers.addAll(approvalPolicy.inputAnswers());

        List<String> runIds = new ArrayList<>();
        int[] tokenTotals = new int[] { 0, 0 };
        List<InterruptDecision> decisions = new ArrayList<>();
        String lastError = null;

        for (int i = 0; i < userTurns.size(); i++) {
            if (!clock.instant().isBefore(trialDeadline)) {
                lastError = "eval_trial_timeout";
                break;
            }
            RunSubmitRequest req = new RunSubmitRequest(
                    Ids.newId("ereq"),
                    userTurns.get(i),
                    i == 0 ? skillIds : List.of(),
                    i == 0 ? evalInputFileIds : List.of(),
                    kbIds.isEmpty() ? null : kbIds,
                    overrides.modelProfileId());
            RunResponse created = runService.createEvalRun(sessionId, ownerId, trial.getId(), req);
            runIds.add(created.id());
            trial.setRunIds(List.copyOf(runIds));

            lastError = executeEvalRunToTerminal(
                    created.id(),
                    trial.getId(),
                    trialDeadline,
                    timeoutSeconds,
                    tokenTotals,
                    approvalPolicy,
                    inputAnswers,
                    decisions,
                    options);
            if (lastError != null) {
                break;
            }
        }
        return new TurnLoopResult(runIds, tokenTotals[0], tokenTotals[1], decisions, lastError);
    }

    /**
     * 阶段二：对已执行完成的 Trial 进行独立评判（规则断言 + LLM-as-a-Judge），使用独立超时与耗时统计。
     */
    @SuppressWarnings("null")
    public void gradeTrialPhase(EvalTrialEntity trial) {
        String trialId = trial.getId();
        String evalRunId = trial.getEvalRunId();
        long gradingStartNs = System.nanoTime();
        Instant gradingStarted = clock.instant();
        try {
            EvalRunEntity evalRun = evalRunMapper.selectById(evalRunId);
            if (isRunAborted(evalRun)) {
                markTrialCancelled(evalTrialMapper, trial, clock.instant());
                return;
            }
            EvalVersionCaseEntity versionCase = versionCaseMapper.selectById(trial.getVersionCaseId());
            if (versionCase == null || versionCase.getPayload() == null) {
                markTrialFailed(
                        evalTrialMapper,
                        trial,
                        "eval_version_case_missing",
                        gradingStartNs,
                        clock.instant(),
                        true);
                return;
            }
            runGrading(trial, evalRun, versionCase.getPayload(), gradingStarted, gradingStartNs);
        } catch (Exception ex) {
            log.warn("eval_trial_grading_failed trial_id={} err={}", trialId, ex.getMessage(), ex);
            markTrialFailed(
                    evalTrialMapper,
                    trial,
                    ex.getClass().getSimpleName() + ": " + ex.getMessage(),
                    gradingStartNs,
                    clock.instant(),
                    true);
        } finally {
            evalRunService.refreshRunSummary(evalRunId);
        }
    }

    private void runGrading(
            EvalTrialEntity trial,
            EvalRunEntity evalRun,
            EvalCasePayload payload,
            Instant gradingStarted,
            long gradingStartNs) {
        BudgetConfig budget = evalRun.getBudgetConfig();
        Instant gradingDeadline = gradingStarted.plusSeconds(resolveGradingTimeoutSeconds(budget));

        int totalInputTokens = trial.getInputTokens() != null ? trial.getInputTokens() : 0;
        int totalOutputTokens = trial.getOutputTokens() != null ? trial.getOutputTokens() : 0;
        long executionLatencyMs = trial.getLatencyMs() != null ? trial.getLatencyMs() : 0L;

        TrialEvidence evidence = new TrialEvidence(
                trial.getId(),
                extractUserTurns(payload.turns(), false),
                findLastAssistantReply(
                        messageMapper, trial.getSessionId()),
                loadSessionToolCalls(
                        toolCallMapper, trial.getSessionId()),
                executionLatencyMs,
                totalInputTokens,
                totalOutputTokens,
                payload,
                evalRun.getJudgeConfig(),
                gradingDeadline);
        GradingOutcome outcome = graderEngine.evaluateAndPersist(evidence);
        for (var grade : outcome.results()) {
            if (grade.getGraderType() == EvalGraderType.LLM_JUDGE && grade.getEvidence() != null) {
                totalInputTokens += grade.getEvidence().safeInputTokens();
                totalOutputTokens += grade.getEvidence().safeOutputTokens();
            }
        }
        trial.setInputTokens(totalInputTokens);
        trial.setOutputTokens(totalOutputTokens);
        trial.setTotalCostUsd(
                estimateCost(budget, totalInputTokens, totalOutputTokens));
        trial.setGradingLatencyMs((System.nanoTime() - gradingStartNs) / 1_000_000L);
        applyGradingOutcome(
                evalTrialMapper, trial, outcome, gradingDeadline, clock.instant());
    }

    /**
     * 自驱动执行指定评测 Run（含其派生的子 Agent Run），直到进入非 waiting_for_subagents 的终态。
     */
    private String executeEvalRunToTerminal(
            String runId,
            String trialId,
            Instant deadline,
            int timeoutSeconds,
            int[] tokenTotals,
            ApprovalPolicy approvalPolicy,
            List<String> inputAnswers,
            List<InterruptDecision> decisions,
            RunExecutionOptions options) {
        while (true) {
            if (!clock.instant().isBefore(deadline)) {
                return "eval_trial_timeout";
            }
            Instant claimNow = clock.instant();
            int leaseSeconds = Math.max(60, timeoutSeconds);
            int executionSeconds = (int) Math.min(
                    Integer.MAX_VALUE, Math.max(1L, Duration.between(claimNow, deadline).getSeconds()));
            RunEntity claimed = runMapper.claimEvalRunById(
                    runId,
                    "eval-worker-" + trialId,
                    leaseSeconds,
                    executionSeconds);
            if (claimed == null) {
                return "failed_to_claim_eval_run";
            }
            runSnapshotService.hydrate(claimed);
            runExecutor.execute(claimed, false, options);

            RunEntity current = runMapper.selectById(runId);
            if (current == null) {
                return "eval_run_disappeared";
            }
            if (tryResolveInterrupt(current, deadline, approvalPolicy, inputAnswers, decisions)) {
                continue;
            }
            if (current.getStatus() != RunStatus.WAITING_FOR_SUBAGENTS) {
                return evaluateNonSubagentOutcome(current, deadline, tokenTotals);
            }
            String subagentOutcome = driveChildSubagentRuns(
                    runId,
                    trialId,
                    deadline,
                    timeoutSeconds,
                    tokenTotals,
                    approvalPolicy,
                    inputAnswers,
                    decisions,
                    options);
            if (subagentOutcome == null) {
                continue;
            }
            return "COMPLETED_AFTER_CHILDREN".equals(subagentOutcome) ? null : subagentOutcome;
        }
    }

    private boolean tryResolveInterrupt(
            RunEntity current,
            Instant deadline,
            ApprovalPolicy approvalPolicy,
            List<String> inputAnswers,
            List<InterruptDecision> decisions) {
        return clock.instant().isBefore(deadline)
                && (current.getStatus() == RunStatus.WAITING_FOR_APPROVAL
                        || current.getStatus() == RunStatus.WAITING_FOR_INPUT)
                && interrupts.resolve(current, approvalPolicy, inputAnswers, decisions);
    }

    private String evaluateNonSubagentOutcome(
            RunEntity current, Instant deadline, int[] tokenTotals) {
        accumulateRunUsage(current, tokenTotals);
        if (!clock.instant().isBefore(deadline)) {
            return "eval_trial_timeout";
        }
        return current.getStatus() == RunStatus.COMPLETED
                ? null
                : formatRunErrorStatus(current);
    }

    private String driveChildSubagentRuns(
            String runId,
            String trialId,
            Instant deadline,
            int timeoutSeconds,
            int[] tokenTotals,
            ApprovalPolicy approvalPolicy,
            List<String> inputAnswers,
            List<InterruptDecision> decisions,
            RunExecutionOptions options) {
        List<RunEntity> children = runMapper.listByParentRunId(runId);
        String lastChildError = null;
        if (children != null) {
            for (RunEntity child : children) {
                if (child.getStatus() != RunStatus.QUEUED) {
                    continue;
                }
                Instant childDeadline = resolveRunDeadline(
                        clock.instant(), deadline, child.getTimeoutSeconds());
                String childError = executeEvalRunToTerminal(
                        child.getId(),
                        trialId,
                        childDeadline,
                        timeoutSeconds,
                        tokenTotals,
                        approvalPolicy,
                        inputAnswers,
                        decisions,
                        options);
                if (childError != null) {
                    lastChildError = childError;
                    if (isBlockingChildError(child.getId(), childError)) {
                        return childError;
                    }
                }
            }
        }
        return resolveParentAfterChildren(runId, lastChildError, tokenTotals);
    }

    private String resolveParentAfterChildren(
            String runId, String lastChildError, int[] tokenTotals) {
        RunEntity afterChildren = runMapper.selectById(runId);
        if (afterChildren == null) {
            return "eval_run_disappeared";
        }
        if (afterChildren.getStatus() == RunStatus.QUEUED) {
            return null;
        }
        if (afterChildren.getStatus() == RunStatus.COMPLETED) {
            accumulateRunUsage(afterChildren, tokenTotals);
            return "COMPLETED_AFTER_CHILDREN";
        }
        if (lastChildError != null && afterChildren.getStatus() == RunStatus.WAITING_FOR_SUBAGENTS) {
            return lastChildError;
        }
        return formatRunErrorStatus(afterChildren);
    }

    private boolean isBlockingChildError(String childRunId, String childError) {
        if ("eval_trial_timeout".equals(childError)) {
            return true;
        }
        RunEntity latestChild = runMapper.selectById(childRunId);
        return latestChild == null
                || latestChild.getStatus() == null
                || !latestChild.getStatus().isTerminal();
    }

    private int resolveTrialTimeoutSeconds(BudgetConfig budget) {
        return budget != null && budget.trialTimeoutSeconds() != null
                ? budget.trialTimeoutSeconds()
                : evalProperties.defaultTrialTimeoutSeconds();
    }

    private int resolveGradingTimeoutSeconds(BudgetConfig budget) {
        return budget != null && budget.gradingTimeoutSeconds() != null
                ? budget.gradingTimeoutSeconds()
                : evalProperties.defaultGradingTimeoutSeconds();
    }

    private static void seedInitialMemories(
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

    private static List<String> cloneAttachmentsForEvalSession(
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

    private static void terminateUnfinishedEvalRuns(RunMapper runMapper, String trialId, Instant now) {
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
    private static void cleanupEvalMemories(UserMemoryMapper userMemoryMapper, String trialId) {
        try {
            userMemoryMapper.delete(
                    new LambdaQueryWrapper<UserMemoryEntity>()
                            .eq(UserMemoryEntity::getEvalTrialId, trialId));
        } catch (Exception ex) {
            log.debug("cleanup_eval_memories_failed trial_id={} err={}", trialId, ex.getMessage());
        }
    }

    @SuppressWarnings("null")
    private static String findLastAssistantReply(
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

    private static BigDecimal estimateCost(BudgetConfig budget, int inputTokens, int outputTokens) {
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

    private static Instant resolveRunDeadline(
            Instant now, Instant parentDeadline, Integer runTimeoutSeconds) {
        if (runTimeoutSeconds == null || runTimeoutSeconds <= 0) {
            return parentDeadline;
        }
        Instant runDeadline = now.plusSeconds(runTimeoutSeconds);
        return runDeadline.isBefore(parentDeadline) ? runDeadline : parentDeadline;
    }

    private static List<String> extractUserTurns(List<EvalTurn> rawTurns, boolean inputAnswers) {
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

    private static RunExecutionOptions buildExecutionOptions(
            EvalProperties evalProperties,
            EvalTrialMapper evalTrialMapper,
            String trialId,
            EvalCasePayload payload,
            ExecutionOverrides overrides,
            BudgetConfig budget) {
        Integer maxToolCalls = budget != null ? budget.maxToolCalls() : null;
        EvalToolExecutionMode defaultToolMode = evalProperties.defaultToolExecutionMode() != null
                ? evalProperties.defaultToolExecutionMode()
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

    private static String createEvalSession(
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
    private static List<RunToolCallEntity> loadSessionToolCalls(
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
            EvalTrialStatus status = "eval_trial_timeout".equals(lastError)
                    ? EvalTrialStatus.TIMEOUT
                    : EvalTrialStatus.FAILED;
            applyTerminalOutcome(evalTrialMapper, trial, status, BigDecimal.ZERO, false, lastError, now);
            return;
        }
        trial.setStatus(EvalTrialStatus.AWAITING_GRADING);
        evalTrialMapper.updateById(trial);
    }

    private static void applyGradingOutcome(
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
            applyTerminalOutcome(evalTrialMapper, trial, EvalTrialStatus.TIMEOUT,
                    BigDecimal.ZERO, false, "eval_grading_timeout", now);
        } else if (outcome.hasGraderError()) {
            applyTerminalOutcome(evalTrialMapper, trial, EvalTrialStatus.FAILED,
                    outcome.autoScore(), false, outcome.graderErrorMessage(), now);
        } else {
            applyTerminalOutcome(evalTrialMapper, trial, EvalTrialStatus.COMPLETED,
                    outcome.autoScore(), outcome.autoPassed(), null, now);
        }
    }

    private static boolean isRunAborted(EvalRunEntity evalRun) {
        return evalRun == null
                || evalRun.getStatus() == EvalRunStatus.CANCELLED
                || evalRun.getStatus() == EvalRunStatus.BUDGET_EXCEEDED;
    }

    @SuppressWarnings("null")
    private static List<String> extractAttachmentIds(ContextSetup contextSetup) {
        return contextSetup.attachments().stream()
                .map(AttachmentRef::fileId)
                .filter(id -> id != null && !id.isBlank())
                .toList();
    }

    private static String validateUserTurns(List<String> userTurns, BudgetConfig budget) {
        if (budget != null && budget.maxTurns() != null && userTurns.size() > budget.maxTurns()) {
            return "eval_max_turns_exceeded";
        }
        return userTurns.isEmpty() ? "eval_case_has_no_turns" : null;
    }

    private static void accumulateRunUsage(RunEntity run, int[] tokenTotals) {
        if (run.getUsage() != null) {
            tokenTotals[0] += run.getUsage().inputTokens() instanceof Number n ? n.intValue() : 0;
            tokenTotals[1] += run.getUsage().outputTokens() instanceof Number n ? n.intValue() : 0;
        }
    }

    private static String formatRunErrorStatus(RunEntity run) {
        String status = run.getStatus() != null ? run.getStatus().value() : null;
        String suffix = run.getErrorCode() != null ? "(" + run.getErrorCode() + ")" : "";
        return "run_ended_with_status:" + status + suffix;
    }

    private static void markTrialCancelled(
            EvalTrialMapper evalTrialMapper, EvalTrialEntity trial, Instant now) {
        trial.setStatus(EvalTrialStatus.CANCELLED);
        trial.setFinishedAt(now);
        evalTrialMapper.updateById(trial);
    }

    private static void markTrialFailed(
            EvalTrialMapper evalTrialMapper,
            EvalTrialEntity trial,
            String error,
            long startNs,
            Instant now,
            boolean gradingPhase) {
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
        if (gradingPhase) {
            trial.setGradingLatencyMs(elapsedMs);
        } else {
            trial.setLatencyMs(elapsedMs);
        }
        applyTerminalOutcome(evalTrialMapper, trial, EvalTrialStatus.FAILED,
                BigDecimal.ZERO, false, error, now);
    }

    private static void applyTerminalOutcome(
            EvalTrialMapper evalTrialMapper,
            EvalTrialEntity trial,
            EvalTrialStatus status,
            BigDecimal autoScore,
            boolean passed,
            String errorMessage,
            Instant now) {
        trial.setStatus(status);
        trial.setAutoScore(autoScore);
        trial.setAutoPassed(passed);
        trial.setFinalPassed(passed);
        if (errorMessage != null) {
            trial.setErrorMessage(errorMessage);
        }
        trial.setFinishedAt(now);
        evalTrialMapper.updateById(trial);
    }
}
