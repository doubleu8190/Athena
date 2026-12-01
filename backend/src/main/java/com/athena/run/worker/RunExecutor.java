package com.athena.run.worker;

import com.athena.common.Ids;
import com.athena.config.AthenaProperties;
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.service.ModelProfileService;
import com.athena.llm.client.OpenAiStreamingClient;
import com.athena.llm.client.OpenAiStreamingClient.ChatCompletionRequest;
import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.llm.client.OpenAiStreamingClient.CompleteResult;
import com.athena.llm.client.OpenAiStreamingClient.LlmClientException;
import com.athena.llm.client.OpenAiStreamingClient.MergedToolCall;
import com.athena.llm.client.OpenAiStreamingClient.StreamListener;
import com.athena.llm.client.OpenAiStreamingClient.StreamResult;
import com.athena.llm.client.OpenAiStreamingClient.UsageInfo;
import com.athena.llm.client.TokenCounter;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.entity.ExecutionMessageEntity;
import com.athena.message.mapper.ExecutionMessageMapper;
import com.athena.preference.service.PreferenceService;
import com.athena.project.entity.ProjectEntity;
import com.athena.project.mapper.ProjectMapper;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionContext;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionResult;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.systemprompt.entity.SystemPromptVersionEntity;
import com.athena.systemprompt.mapper.SystemPromptVersionMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.entity.SessionContextSummaryEntity;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.mapper.SessionContextSummaryMapper;
import com.athena.run.model.RunModels;
import com.athena.run.service.AutoTitleService;
import com.athena.run.service.RunEventPublisher;

/**
 * Run 单次异步执行引擎：组装系统提示词、上下文预算检查与压缩、OpenAI 流式推流、工具桥接及结果落库。
 */
@Component
public class RunExecutor {

    private static final Logger log = LoggerFactory.getLogger(RunExecutor.class);

    private final RunMapper runMapper;
    private final RunToolCallMapper runToolCallMapper;
    private final SessionMapper sessionMapper;
    private final ProjectMapper projectMapper;
    private final ConversationMessageMapper conversationMessageMapper;
    private final ExecutionMessageMapper executionMessageMapper;
    private final SessionContextSummaryMapper summaryMapper;
    private final SystemPromptVersionMapper systemPromptVersionMapper;
    private final PreferenceService preferenceService;
    private final ModelProfileService modelProfileService;
    private final TokenCounter tokenCounter;
    private final OpenAiStreamingClient llmClient;
    private final ToolExecutionBridge toolBridge;
    private final RunEventPublisher eventPublisher;
    private final AutoTitleService autoTitleService;
    private final Clock clock;
    private final Duration cancelPollInterval;

    @Autowired
    public RunExecutor(
            RunMapper runMapper,
            RunToolCallMapper runToolCallMapper,
            SessionMapper sessionMapper,
            ProjectMapper projectMapper,
            ConversationMessageMapper conversationMessageMapper,
            ExecutionMessageMapper executionMessageMapper,
            SessionContextSummaryMapper summaryMapper,
            SystemPromptVersionMapper systemPromptVersionMapper,
            PreferenceService preferenceService,
            ModelProfileService modelProfileService,
            TokenCounter tokenCounter,
            OpenAiStreamingClient llmClient,
            ToolExecutionBridge toolBridge,
            RunEventPublisher eventPublisher,
            AutoTitleService autoTitleService,
            Clock clock,
            AthenaProperties properties) {
        this.runMapper = runMapper;
        this.runToolCallMapper = runToolCallMapper;
        this.sessionMapper = sessionMapper;
        this.projectMapper = projectMapper;
        this.conversationMessageMapper = conversationMessageMapper;
        this.executionMessageMapper = executionMessageMapper;
        this.summaryMapper = summaryMapper;
        this.systemPromptVersionMapper = systemPromptVersionMapper;
        this.preferenceService = preferenceService;
        this.modelProfileService = modelProfileService;
        this.tokenCounter = tokenCounter;
        this.llmClient = llmClient;
        this.toolBridge = toolBridge;
        this.eventPublisher = eventPublisher;
        this.autoTitleService = autoTitleService;
        this.clock = clock;
        this.cancelPollInterval = resolveCancelPollInterval(properties);
    }

    private static Duration resolveCancelPollInterval(AthenaProperties properties) {
        if (properties == null
                || properties.getWorkers() == null
                || properties.getWorkers().getRun() == null) {
            return OpenAiStreamingClient.DEFAULT_CANCEL_POLL_INTERVAL;
        }
        double cancelPollSeconds = properties.getWorkers().getRun().getCancelPollSeconds();
        if (!Double.isFinite(cancelPollSeconds) || cancelPollSeconds <= 0.0) {
            return OpenAiStreamingClient.DEFAULT_CANCEL_POLL_INTERVAL;
        }
        // 取消轮询间隔下限保护 50ms，避免配置过小导致高频率空转查询数据库
        long pollMs = Math.max(50L, Math.round(cancelPollSeconds * 1000.0));
        return Duration.ofMillis(pollMs);
    }

    /**
     * 执行已抢占的 Run，直到完成、等待人工交互/审批、取消或失败。
     */
    public void execute(RunEntity run) {
        String runId = run.getId();
        String sessionId = run.getSessionId();
        try {
            eventPublisher.publish(
                    runId,
                    sessionId,
                    "run_started",
                    Map.of(
                            "run_id",
                            runId,
                            "execution_epoch",
                            run.getExecutionEpoch() != null ? run.getExecutionEpoch() : 1L));

            if (isCancellingOrCancelled(runId)) {
                markCancelled(run);
                return;
            }

            RuntimeModelProfile runtime =
                    modelProfileService.resolveRuntimeCredentials(run.getModelConfigVersionId());
            SessionEntity session = sessionMapper.selectById(sessionId);
            String systemPrompt = buildSystemPrompt(run, session);

            // 检查已批准待执行的工具调用（审批恢复场景）
            List<RunToolCallEntity> approvedPending = runToolCallMapper.selectApprovedCalls(runId);
            if (!approvedPending.isEmpty()) {
                executeApprovedTools(run, approvedPending);
            }

            // 构建历史上下文并进行 Token 预算检查与必要压缩
            List<ChatMessage> messages =
                    buildContextMessagesWithCompression(run, runtime, systemPrompt);
            // 追加当前 Run 已落库的执行轨迹消息（含审批恢复前的 assistant tool_calls 与 tool 结果）
            appendPersistedExecutionMessages(runId, messages);

            List<Map<String, Object>> tools = toolBridge.listToolsForRun(run);
            long totalInputTokens = 0L;
            long totalOutputTokens = 0L;
            boolean usageComplete = true;
            long execSeq = resolveNextExecSequence(runId);
            int maxRounds =
                    run.getMaxLlmRequests() != null
                            ? Math.min(run.getMaxLlmRequests(), RunModels.MAX_LLM_REQUESTS_PER_RUN)
                            : RunModels.MAX_LLM_REQUESTS_PER_RUN;
            String workerId = run.getWorkerId();
            long epoch = run.getExecutionEpoch() != null ? run.getExecutionEpoch() : 1L;

            String finalAnswerText = "";
            for (int round = 0; round < maxRounds; round++) {
                if (isCancellingOrCancelled(runId)) {
                    markCancelled(run);
                    return;
                }

                // 带 worker_id + execution_epoch 条件的局部 UPDATE，防止并发取消被覆盖或租约丢失后脑裂脏写
                int updatedCount =
                        runMapper.incrementLlmRequestCountIfOwner(
                                runId, workerId, epoch, clock.instant());
                if (updatedCount == 0) {
                    log.warn(
                            "run_lease_lost_or_cancelled_before_llm run_id={} worker_id={} epoch={}",
                            runId,
                            workerId,
                            epoch);
                    return;
                }

                // 拆分单块空闲超时（requestTimeoutSeconds）与总超时（受 executionTimeoutSeconds 与任务剩余截止时间封顶）
                int readTimeoutSec = Math.max(1, runtime.requestTimeoutSeconds());
                int totalTimeoutSec = resolveStreamTotalTimeoutSeconds(run, runtime);
                ChatCompletionRequest req =
                        new ChatCompletionRequest(
                                messages,
                                tools,
                                tools != null && !tools.isEmpty() ? "auto" : null,
                                runtime.maxOutputTokens(),
                                runtime.temperature(),
                                readTimeoutSec,
                                totalTimeoutSec);

                StreamResult result =
                        llmClient.stream(
                                runtime,
                                req,
                                new StreamListener() {
                                    @Override
                                    public void onContentDelta(String delta) {
                                        eventPublisher.publishEphemeral(
                                                runId,
                                                "text_delta",
                                                Map.of("text", delta != null ? delta : ""));
                                    }

                                    @Override
                                    public void onReasoningDelta(String delta) {
                                        eventPublisher.publishEphemeral(
                                                runId,
                                                "reasoning_delta",
                                                Map.of("text", delta != null ? delta : ""));
                                    }
                                },
                                () -> isCancellingOrCancelled(runId),
                                cancelPollInterval);

                UsageInfo u = result.usage();
                if (u != null && u.isComplete()) {
                    totalInputTokens += u.inputTokens();
                    totalOutputTokens += u.outputTokens();
                } else {
                    usageComplete = false;
                }

                if (result.toolCalls() == null || result.toolCalls().isEmpty()) {
                    finalAnswerText = result.content() != null ? result.content() : "";
                    break;
                }

                // 处理工具调用轮次
                boolean pausedForApproval =
                        handleToolCallRound(
                                run,
                                result,
                                messages,
                                round,
                                execSeq);
                execSeq = resolveNextExecSequence(runId);
                if (pausedForApproval) {
                    return;
                }
            }

            if (isCancellingOrCancelled(runId)) {
                markCancelled(run);
                return;
            }

            // 落库助手最终回复到 conversation_messages 与 execution_messages
            completeRunWithAnswer(
                    run,
                    session,
                    finalAnswerText,
                    execSeq,
                    totalInputTokens,
                    totalOutputTokens,
                    usageComplete);

        } catch (LlmClientException e) {
            if ("llm_interrupted".equals(e.getErrorCode())) {
                // 在访问 DB 与 Redis 发布取消事件前必须先清除线程中断标志，避免 Lettuce/JDBC 触发二次中断异常而误走 markFailed
                Thread.interrupted();
                if (isCancellingOrCancelled(runId)) {
                    log.info("run_llm_cancelled_after_interrupt run_id={}", runId);
                    markCancelled(run);
                } else {
                    // 非取消场景的中断（如心跳发现租约丢失并主动中断工作线程）：直接退出，严禁 markFailed 覆盖新 owner
                    log.warn(
                            "run_llm_interrupted_abort run_id={} worker_id={} epoch={}",
                            runId,
                            run.getWorkerId(),
                            run.getExecutionEpoch());
                }
                return;
            }
            if ("llm_cancelled".equals(e.getErrorCode())) {
                // 流中命中取消请求：按 owner 条件落库 cancelled 终态
                log.info("run_llm_cancelled run_id={} code={}", runId, e.getErrorCode());
                markCancelled(run);
                return;
            }
            log.warn("run_llm_failed run_id={} code={}", runId, e.getErrorCode());
            markFailed(run, e.getErrorCode());
        } catch (Exception e) {
            log.error("run_execution_unexpected_error run_id={}", runId, e);
            markFailed(run, "run_execution_failed");
        }
    }

    private String buildSystemPrompt(RunEntity run, SessionEntity session) {
        List<String> parts = new ArrayList<>();
        SystemPromptVersionEntity mainPrompt =
                systemPromptVersionMapper.selectByIdAndKind(run.getMainPromptVersionId(), "main");
        if (mainPrompt != null && mainPrompt.getContent() != null && !mainPrompt.getContent().isBlank()) {
            parts.add(mainPrompt.getContent().strip());
        }

        if (session != null && session.getProjectId() != null) {
            ProjectEntity project = projectMapper.selectById(session.getProjectId());
            if (project != null
                    && project.getDeletedTime() == null
                    && project.getInstructions() != null
                    && !project.getInstructions().isBlank()) {
                parts.add("【项目指令】\n" + project.getInstructions().strip());
            }
        }

        String prefPrompt = preferenceService.buildPreferencePromptContext(run.getOwnerId());
        if (prefPrompt != null && !prefPrompt.isBlank()) {
            parts.add(prefPrompt);
        }
        return String.join("\n\n", parts);
    }

    private List<ChatMessage> buildContextMessagesWithCompression(
            RunEntity run, RuntimeModelProfile runtime, String systemPrompt) {
        String sessionId = run.getSessionId();
        SessionContextSummaryEntity latestSummary =
                summaryMapper.selectLatestBySessionId(sessionId);
        long afterSeq =
                latestSummary != null && latestSummary.getCoveredThroughSequence() != null
                        ? latestSummary.getCoveredThroughSequence()
                        : 0L;

        List<ConversationMessageEntity> history =
                conversationMessageMapper.selectList(
                        new LambdaQueryWrapper<ConversationMessageEntity>()
                                .eq(ConversationMessageEntity::getSessionId, sessionId)
                                .gt(ConversationMessageEntity::getSequence, afterSeq)
                                .le(
                                        ConversationMessageEntity::getSequence,
                                        run.getContextCutoffSequence())
                                .eq(ConversationMessageEntity::getStatus, "completed")
                                .orderByAsc(ConversationMessageEntity::getSequence));

        // 检查是否触发上下文压缩
        LlmCompressionPolicyVersionEntity policy =
                modelProfileService.getCompressionPolicyEntity(run.getCompressionPolicyVersionId());
        if (policy != null && history.size() > 2) {
            int totalTokens = tokenCounter.countTokens(systemPrompt, runtime.tokenizerEncoding());
            if (latestSummary != null) {
                totalTokens +=
                        tokenCounter.countTokens(
                                latestSummary.getText(), runtime.tokenizerEncoding());
            }
            for (ConversationMessageEntity m : history) {
                totalTokens +=
                        tokenCounter.countMessageTokens(
                                m.getRole(), extractText(m.getParts()), runtime.tokenizerEncoding());
            }
            if (totalTokens > policy.getTriggerTokens()) {
                SessionContextSummaryEntity createdSummary =
                        tryCompressHistory(run, policy, latestSummary, history);
                if (createdSummary != null) {
                    latestSummary = createdSummary;
                    long newCutoff = createdSummary.getCoveredThroughSequence();
                    history =
                            history.stream()
                                    .filter(m -> m.getSequence() > newCutoff)
                                    .toList();
                }
            }
        }

        List<ChatMessage> result = new ArrayList<>();
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            result.add(ChatMessage.ofText("system", systemPrompt));
        }
        if (latestSummary != null && latestSummary.getText() != null && !latestSummary.getText().isBlank()) {
            result.add(
                    ChatMessage.ofText(
                            "system", "【历史对话摘要】\n" + latestSummary.getText().strip()));
        }
        for (ConversationMessageEntity m : history) {
            result.add(ChatMessage.ofText(m.getRole(), extractText(m.getParts())));
        }
        return result;
    }

    private SessionContextSummaryEntity tryCompressHistory(
            RunEntity run,
            LlmCompressionPolicyVersionEntity policy,
            SessionContextSummaryEntity parentSummary,
            List<ConversationMessageEntity> history) {
        try {
            // 保留最近至少 2 条消息，仅压缩较早的历史片段
            int splitIdx = Math.max(1, history.size() - 2);
            List<ConversationMessageEntity> toCompress = history.subList(0, splitIdx);
            long coveredSeq = toCompress.get(toCompress.size() - 1).getSequence();

            RuntimeModelProfile compRuntime =
                    modelProfileService.resolveRuntimeCredentials(
                            policy.getCompressionModelProfileId());
            SystemPromptVersionEntity compPrompt =
                    systemPromptVersionMapper.selectByIdAndKind(
                            run.getCompressionPromptVersionId(), "compression");
            String sysText =
                    compPrompt != null && compPrompt.getContent() != null
                            ? compPrompt.getContent()
                            : "请将以下历史对话压缩为简洁准确的状态摘要，保留关键事实、决策与待办。";

            StringBuilder transcript = new StringBuilder();
            if (parentSummary != null && parentSummary.getText() != null) {
                transcript.append("【既有摘要】\n").append(parentSummary.getText()).append("\n\n");
            }
            for (ConversationMessageEntity m : toCompress) {
                transcript
                        .append(m.getRole())
                        .append(": ")
                        .append(extractText(m.getParts()))
                        .append("\n");
            }

            CompleteResult compResult =
                    llmClient.complete(
                            compRuntime,
                            new ChatCompletionRequest(
                                    List.of(
                                            ChatMessage.ofText("system", sysText),
                                            ChatMessage.ofText("user", transcript.toString())),
                                    null,
                                    null,
                                    policy.getSummaryTokenCap().intValue(),
                                    0.1,
                                    compRuntime.requestTimeoutSeconds()));
            if (compResult.content() == null || compResult.content().isBlank()) {
                return null;
            }

            SessionContextSummaryEntity summary = new SessionContextSummaryEntity();
            summary.setId(Ids.newId("ctxsum"));
            summary.setSessionId(run.getSessionId());
            summary.setOwnerId(run.getOwnerId());
            summary.setCoveredThroughSequence(coveredSeq);
            summary.setParentSummaryId(parentSummary != null ? parentSummary.getId() : null);
            summary.setText(compResult.content().strip());
            summary.setRunId(run.getId());
            summary.setExecutionEpoch(
                    run.getExecutionEpoch() != null ? run.getExecutionEpoch() : 1L);
            summary.setOperationId(Ids.newId("cmpop"));
            summary.setPolicyVersionId(policy.getId());
            summary.setCompressionModelVersionId(policy.getCompressionModelProfileId());
            summary.setCompressionPromptVersionId(run.getCompressionPromptVersionId());
            summary.setCreatedAt(clock.instant());
            summaryMapper.insert(summary);
            return summary;
        } catch (LlmClientException lce) {
            if ("llm_interrupted".equals(lce.getErrorCode())
                    || Thread.currentThread().isInterrupted()) {
                // 上下文压缩阶段命中失租/调度中断时立即向上透传，严禁吞掉后继续发起主推流
                throw lce;
            }
            log.warn("context_compression_failed run_id={} err={}", run.getId(), lce.getMessage());
            return null;
        } catch (Exception e) {
            if (Thread.currentThread().isInterrupted()) {
                throw new LlmClientException(
                        "llm_interrupted", 0, "Context compression interrupted", e);
            }
            log.warn("context_compression_failed run_id={} err={}", run.getId(), e.getMessage());
            return null;
        }
    }

    private boolean handleToolCallRound(
            RunEntity run,
            StreamResult result,
            List<ChatMessage> messages,
            int round,
            long startExecSeq) {
        String runId = run.getId();
        String sessionId = run.getSessionId();
        Instant now = clock.instant();
        long epoch = run.getExecutionEpoch() != null ? run.getExecutionEpoch() : 1L;

        List<Map<String, Object>> serializedToolCalls = new ArrayList<>();
        for (MergedToolCall tc : result.toolCalls()) {
            serializedToolCalls.add(
                    Map.of(
                            "id",
                            tc.id(),
                            "type",
                            "function",
                            "function",
                            Map.of("name", tc.name(), "arguments", tc.arguments())));
        }

        String callMsgId = Ids.newId("emsg");
        ExecutionMessageEntity assistantExecMsg = new ExecutionMessageEntity();
        assistantExecMsg.setId(callMsgId);
        assistantExecMsg.setSessionId(sessionId);
        assistantExecMsg.setRunId(runId);
        assistantExecMsg.setThreadId(runId);
        assistantExecMsg.setSequence(startExecSeq);
        assistantExecMsg.setRole("assistant");
        assistantExecMsg.setParts(
                List.of(Map.of("type", "tool_calls", "tool_calls", serializedToolCalls)));
        assistantExecMsg.setCreatedAt(now);
        assistantExecMsg.setMetadata(Map.of());
        executionMessageMapper.insert(assistantExecMsg);

        messages.add(
                new ChatMessage(
                        "assistant",
                        result.content() != null ? result.content() : "",
                        null,
                        serializedToolCalls));

        long nextOrdinal = runToolCallMapper.selectMaxOrdinal(runId) + 1L;
        long nextExecSeq = startExecSeq + 1L;
        boolean waitingApproval = false;

        for (MergedToolCall tc : result.toolCalls()) {
            boolean needsApproval = toolBridge.requiresApproval(run, tc.name());
            ToolExecutionBridge.ToolMetadata metadata =
                    toolBridge.resolveToolMetadata(run, tc.name());
            ToolExecutionContext toolCtx =
                    new ToolExecutionContext(
                            runId, sessionId, run.getOwnerId(), tc.id(), tc.name(), tc.arguments());
            RunToolCallEntity entity = new RunToolCallEntity();
            entity.setId(Ids.newId("rtcall"));
            entity.setRunId(runId);
            entity.setSessionId(sessionId);
            entity.setToolCallId(tc.id());
            entity.setOrdinal(nextOrdinal++);
            entity.setToolId(metadata != null ? metadata.toolId() : null);
            entity.setToolKind(
                    metadata != null && metadata.toolKind() != null
                            ? metadata.toolKind()
                            : "builtin");
            entity.setModelName(tc.name());
            entity.setExecutionEpoch(epoch);
            entity.setCallMessageId(callMsgId);
            entity.setRequiresApproval(needsApproval);
            entity.setRound((long) round);

            if (needsApproval) {
                Optional<ToolExecutionResult> validationFailure =
                        toolBridge.validateToolCallArguments(toolCtx);
                if (validationFailure != null && validationFailure.isPresent()) {
                    // 参数非法的审批工具直接标记 failed 并回传错误给模型重试，避免触发无效人工审批卡
                    ToolExecutionResult failure = validationFailure.get();
                    Instant failedAt = clock.instant();
                    String resultMsgId =
                            insertToolResultExecutionMessage(
                                    runId,
                                    sessionId,
                                    nextExecSeq++,
                                    tc.id(),
                                    failure.outputText(),
                                    failedAt);
                    entity.setStartedAt(failedAt);
                    entity.setFinishedAt(failedAt);
                    entity.setResultMessageId(resultMsgId);
                    entity.setStatus("failed");
                    entity.setSafeErrorCode(failure.errorCode());
                    entity.setOutcome(failure.outcome());
                    runToolCallMapper.insert(entity);
                    messages.add(
                            ChatMessage.ofToolResult(
                                    tc.id(),
                                    failure.outputText() != null ? failure.outputText() : ""));
                    continue;
                }
                // 需要审批的工具调用此时先落库为 pending_approval 状态，等待人工审批后再执行
                entity.setStatus("pending_approval");
                entity.setRequestedAt(now);
                runToolCallMapper.insert(entity);
                waitingApproval = true;
                continue;
            }

            entity.setStatus("executing");
            entity.setStartedAt(clock.instant());
            runToolCallMapper.insert(entity);

            ToolExecutionResult toolRes = toolBridge.executeToolCall(toolCtx);

            Instant finishedAt = clock.instant();
            String resultMsgId =
                    insertToolResultExecutionMessage(
                            runId,
                            sessionId,
                            nextExecSeq++,
                            tc.id(),
                            toolRes.outputText(),
                            finishedAt);

            entity.setResultMessageId(resultMsgId);
            entity.setFinishedAt(finishedAt);
            entity.setStatus(toolRes.success() ? "completed" : "failed");
            entity.setSafeErrorCode(toolRes.errorCode());
            entity.setOutcome(toolRes.outcome());
            runToolCallMapper.updateById(entity);

            messages.add(
                    ChatMessage.ofToolResult(
                            tc.id(), toolRes.outputText() != null ? toolRes.outputText() : ""));
        }

        if (waitingApproval) {
            int updated =
                    runMapper.markWaitingForApprovalIfOwner(
                            runId, run.getWorkerId(), epoch, clock.instant());
            if (updated == 0) {
                log.warn(
                        "run_lease_lost_before_waiting_approval run_id={} worker_id={} epoch={}",
                        runId,
                        run.getWorkerId(),
                        epoch);
                return true;
            }
            eventPublisher.publish(
                    runId,
                    sessionId,
                    "run_waiting_for_approval",
                    Map.of("run_id", runId, "status", RunModels.STATUS_WAITING_FOR_APPROVAL));
            return true;
        }
        return false;
    }

    private void executeApprovedTools(RunEntity run, List<RunToolCallEntity> approved) {
        long nextExecSeq = resolveNextExecSequence(run.getId());
        for (RunToolCallEntity entity : approved) {
            entity.setStatus("executing");
            entity.setStartedAt(clock.instant());
            runToolCallMapper.updateById(entity);

            String argumentsJson = resolveCallArgumentsJson(entity);
            ToolExecutionResult toolRes =
                    toolBridge.executeToolCall(
                            new ToolExecutionContext(
                                    run.getId(),
                                    run.getSessionId(),
                                    run.getOwnerId(),
                                    entity.getToolCallId(),
                                    entity.getModelName(),
                                    argumentsJson));
            Instant finishedAt = clock.instant();
            String resultMsgId =
                    insertToolResultExecutionMessage(
                            run.getId(),
                            run.getSessionId(),
                            nextExecSeq++,
                            entity.getToolCallId(),
                            toolRes.outputText(),
                            finishedAt);

            entity.setResultMessageId(resultMsgId);
            entity.setFinishedAt(finishedAt);
            entity.setStatus(toolRes.success() ? "completed" : "failed");
            entity.setSafeErrorCode(toolRes.errorCode());
            entity.setOutcome(toolRes.outcome());
            runToolCallMapper.updateById(entity);
        }
    }

    private String insertToolResultExecutionMessage(
            String runId,
            String sessionId,
            long sequence,
            String toolCallId,
            String outputText,
            Instant createdAt) {
        String resultMsgId = Ids.newId("emsg");
        ExecutionMessageEntity toolExecMsg = new ExecutionMessageEntity();
        toolExecMsg.setId(resultMsgId);
        toolExecMsg.setSessionId(sessionId);
        toolExecMsg.setRunId(runId);
        toolExecMsg.setThreadId(runId);
        toolExecMsg.setSequence(sequence);
        toolExecMsg.setRole("tool");
        toolExecMsg.setToolCallId(toolCallId);
        toolExecMsg.setParts(
                List.of(
                        Map.of(
                                "type",
                                "text",
                                "text",
                                outputText != null ? outputText : "")));
        toolExecMsg.setCreatedAt(createdAt);
        toolExecMsg.setMetadata(Map.of());
        executionMessageMapper.insert(toolExecMsg);
        return resultMsgId;
    }

    private void completeRunWithAnswer(
            RunEntity run,
            SessionEntity session,
            String answerText,
            long execSeq,
            long inputTokens,
            long outputTokens,
            boolean usageComplete) {
        Instant now = clock.instant();
        String runId = run.getId();
        String sessionId = run.getSessionId();

        SessionEntity lockedSession =
                sessionMapper.selectActiveByIdAndOwnerForUpdate(sessionId, run.getOwnerId());
        long nextConvSeq =
                (lockedSession != null && lockedSession.getLastMessageSequence() != null
                                ? lockedSession.getLastMessageSequence()
                                : 0L)
                        + 1L;
        if (lockedSession != null) {
            lockedSession.setLastMessageSequence(nextConvSeq);
            lockedSession.setUpdatedAt(now);
            sessionMapper.updateById(lockedSession);
        }

        String assistantMsgId = Ids.newId("msg");
        List<Object> parts = List.of(Map.of("type", "text", "text", answerText));
        ConversationMessageEntity convMsg = new ConversationMessageEntity();
        convMsg.setId(assistantMsgId);
        convMsg.setSessionId(sessionId);
        convMsg.setRole("assistant");
        convMsg.setStatus("completed");
        convMsg.setSequence(nextConvSeq);
        convMsg.setParts(parts);
        convMsg.setReplyToMessageId(run.getTriggerMessageId());
        convMsg.setRunId(runId);
        convMsg.setContextTurnId(run.getTriggerMessageId());
        convMsg.setCreatedAt(now);
        convMsg.setCompletedAt(now);
        convMsg.setMetadata(Map.of());
        conversationMessageMapper.insert(convMsg);

        ExecutionMessageEntity execMsg = new ExecutionMessageEntity();
        execMsg.setId(Ids.newId("emsg"));
        execMsg.setSessionId(sessionId);
        execMsg.setRunId(runId);
        execMsg.setThreadId(runId);
        execMsg.setSequence(execSeq);
        execMsg.setRole("assistant");
        execMsg.setParts(parts);
        execMsg.setSourceMessageId(assistantMsgId);
        execMsg.setCreatedAt(now);
        execMsg.setMetadata(Map.of());
        executionMessageMapper.insert(execMsg);

        Map<String, Object> usageMap = new LinkedHashMap<>();
        usageMap.put("input_tokens", inputTokens);
        usageMap.put("output_tokens", outputTokens);
        usageMap.put("total_tokens", inputTokens + outputTokens);
        usageMap.put("complete", usageComplete);
        usageMap.put("attempts", List.of());

        long epoch = run.getExecutionEpoch() != null ? run.getExecutionEpoch() : 1L;
        int completedRows =
                runMapper.markCompletedIfOwner(
                        runId, run.getWorkerId(), epoch, assistantMsgId, usageMap, now);
        if (completedRows == 0) {
            log.warn(
                    "run_lease_lost_or_cancelled_before_complete run_id={} worker_id={} epoch={}",
                    runId,
                    run.getWorkerId(),
                    epoch);
            return;
        }

        eventPublisher.publish(
                runId,
                sessionId,
                "run_completed",
                Map.of(
                        "run_id",
                        runId,
                        "status",
                        RunModels.STATUS_COMPLETED,
                        "report_message_id",
                        assistantMsgId));

        // 仅主 Run 且会话标题为空时触发异步自动标题生成
        if ((run.getDepth() == null || run.getDepth() == 0)
                && session != null
                && session.getTitle() == null) {
            ConversationMessageEntity triggerMsg =
                    conversationMessageMapper.selectById(run.getTriggerMessageId());
            if (triggerMsg != null) {
                String userText = extractText(triggerMsg.getParts());
                autoTitleService.scheduleAutoTitleIfEmpty(
                        run.getOwnerId(), sessionId, run.getModelConfigVersionId(), userText);
            }
        }
    }

    private void markCancelled(RunEntity run) {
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
        eventPublisher.publish(
                run.getId(),
                run.getSessionId(),
                "run_cancelled",
                Map.of("run_id", run.getId(), "status", RunModels.STATUS_CANCELLED));
    }

    private void markFailed(RunEntity run, String errorCode) {
        Instant now = clock.instant();
        String safeCode = errorCode != null ? errorCode : "run_execution_failed";
        long epoch = run.getExecutionEpoch() != null ? run.getExecutionEpoch() : 1L;
        int updated =
                runMapper.markFailedIfOwner(
                        run.getId(), run.getWorkerId(), epoch, safeCode, now);
        if (updated == 0) {
            log.warn(
                    "run_lease_lost_before_fail run_id={} worker_id={} epoch={}",
                    run.getId(),
                    run.getWorkerId(),
                    epoch);
            return;
        }
        eventPublisher.publish(
                run.getId(),
                run.getSessionId(),
                "run_failed",
                Map.of(
                        "run_id",
                        run.getId(),
                        "status",
                        RunModels.STATUS_FAILED,
                        "safe_error_code",
                        safeCode));
    }

    /**
     * 加载当前 Run 在 execution_messages 中已落库的 assistant(tool_calls) 与 tool 消息，确保审批恢复不丢失工具上下文。
     */
    private void appendPersistedExecutionMessages(String runId, List<ChatMessage> messages) {
        List<ExecutionMessageEntity> execRows =
                executionMessageMapper.selectList(
                        new LambdaQueryWrapper<ExecutionMessageEntity>()
                                .eq(ExecutionMessageEntity::getRunId, runId)
                                .in(ExecutionMessageEntity::getRole, List.of("assistant", "tool"))
                                .orderByAsc(ExecutionMessageEntity::getSequence));
        if (execRows == null || execRows.isEmpty()) {
            return;
        }
        for (ExecutionMessageEntity row : execRows) {
            if ("assistant".equals(row.getRole())) {
                List<Map<String, Object>> toolCalls = extractToolCalls(row.getParts());
                String text = extractText(row.getParts());
                if (!toolCalls.isEmpty() || !text.isEmpty()) {
                    messages.add(
                            new ChatMessage(
                                    "assistant",
                                    text,
                                    null,
                                    toolCalls.isEmpty() ? null : toolCalls));
                }
            } else if ("tool".equals(row.getRole()) && row.getToolCallId() != null) {
                messages.add(
                        ChatMessage.ofToolResult(row.getToolCallId(), extractText(row.getParts())));
            }
        }
    }

    /**
     * 从工具调用发起时的 execution_message 中恢复原始 arguments JSON。
     */
    private String resolveCallArgumentsJson(RunToolCallEntity entity) {
        if (entity.getCallMessageId() == null) {
            return "{}";
        }
        ExecutionMessageEntity callMsg = executionMessageMapper.selectById(entity.getCallMessageId());
        if (callMsg == null || callMsg.getParts() == null) {
            return "{}";
        }
        for (Map<String, Object> tc : extractToolCalls(callMsg.getParts())) {
            Object id = tc.get("id");
            if (entity.getToolCallId() != null && entity.getToolCallId().equals(id)) {
                Object fnObj = tc.get("function");
                if (fnObj instanceof Map<?, ?> fnMap) {
                    Object args = fnMap.get("arguments");
                    if (args instanceof String s && !s.isBlank()) {
                        return s;
                    }
                }
            }
        }
        return "{}";
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> extractToolCalls(List<Object> parts) {
        if (parts == null || parts.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object part : parts) {
            if (part instanceof Map<?, ?> map && "tool_calls".equals(map.get("type"))) {
                Object tcList = map.get("tool_calls");
                if (tcList instanceof List<?> list) {
                    for (Object item : list) {
                        if (item instanceof Map<?, ?> tcMap) {
                            result.add((Map<String, Object>) tcMap);
                        }
                    }
                }
            }
        }
        return result;
    }

    private int resolveStreamTotalTimeoutSeconds(RunEntity run, RuntimeModelProfile runtime) {
        int profileCap =
                Math.max(
                        1,
                        Math.max(
                                runtime.requestTimeoutSeconds(),
                                runtime.executionTimeoutSeconds()));
        if (run.getExecutionDeadlineAt() == null) {
            return profileCap;
        }
        long remainingSec =
                Duration.between(clock.instant(), run.getExecutionDeadlineAt()).getSeconds();
        long boundedRemaining = Math.max(1L, remainingSec);
        return (int) Math.min((long) profileCap, boundedRemaining);
    }

    private boolean isCancellingOrCancelled(String runId) {
        String status = runMapper.selectStatusById(runId);
        return RunModels.STATUS_CANCELLING.equals(status)
                || RunModels.STATUS_CANCELLED.equals(status);
    }

    private long resolveNextExecSequence(String runId) {
        ExecutionMessageEntity last =
                executionMessageMapper.selectOne(
                        new LambdaQueryWrapper<ExecutionMessageEntity>()
                                .eq(ExecutionMessageEntity::getRunId, runId)
                                .orderByDesc(ExecutionMessageEntity::getSequence)
                                .last("LIMIT 1"));
        return (last != null && last.getSequence() != null ? last.getSequence() : 0L) + 1L;
    }

    private static String extractText(List<Object> parts) {
        if (parts == null || parts.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Object part : parts) {
            if (part instanceof Map<?, ?> map) {
                Object text = map.get("text");
                if (text instanceof String s) {
                    if (!sb.isEmpty()) {
                        sb.append('\n');
                    }
                    sb.append(s);
                }
            }
        }
        return sb.toString();
    }
}
