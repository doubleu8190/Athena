package com.athena.run.worker;

import com.athena.common.Ids;
import com.athena.config.AthenaProperties;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.service.ModelProfileService;
import com.athena.llm.client.OpenAiStreamingClient;
import com.athena.llm.client.OpenAiStreamingClient.ChatCompletionRequest;
import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.llm.client.OpenAiStreamingClient.LlmClientException;
import com.athena.llm.client.OpenAiStreamingClient.MergedToolCall;
import com.athena.llm.client.OpenAiStreamingClient.StreamListener;
import com.athena.llm.client.OpenAiStreamingClient.StreamResult;
import com.athena.llm.client.OpenAiStreamingClient.UsageInfo;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.model.MessageModels;
import com.athena.message.service.ExecutionMessageWriter;
import com.athena.run.worker.ToolExecutionBridge.ToolCallInspection;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionContext;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionResult;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels;
import com.athena.run.service.AutoTitleService;
import com.athena.run.service.RunEventPublisher;
import com.athena.run.service.RunReasoningService;
import com.athena.run.worker.SubagentRunCoordinator.DispatchOutcome;
import com.athena.run.worker.SubagentRunCoordinator.DispatchStatus;
import com.athena.run.worker.SubagentRunCoordinator.PendingSubagentDispatch;
import com.athena.run.worker.SubagentRunCoordinator.PreparedSubagentDispatch;
import com.athena.run.worker.SubagentRunCoordinator.RejectedDispatchMessage;
import com.athena.subagent.model.SubagentModels;
import com.athena.web.DomainException;

/**
 * Run 单次异步执行引擎：组装系统提示词、上下文预算检查与压缩、OpenAI 流式推流、工具桥接及结果落库。
 */
@Component
public class RunExecutor {

    private static final Logger log = LoggerFactory.getLogger(RunExecutor.class);

    private final RunMapper runMapper;
    private final RunToolCallMapper runToolCallMapper;
    private final SessionMapper sessionMapper;
    private final ConversationMessageMapper conversationMessageMapper;
    private final ExecutionMessageWriter executionMessageWriter;
    private final ModelProfileService modelProfileService;
    private final OpenAiStreamingClient llmClient;
    private final ToolExecutionBridge toolBridge;
    private final RunEventPublisher eventPublisher;
    private final AutoTitleService autoTitleService;
    private final Clock clock;
    private final Duration cancelPollInterval;
    private final SubagentRunCoordinator subagentRunCoordinator;
    private final RunContextAssembler contextAssembler;
    private final RunReasoningService reasoningService;

    @Autowired
    public RunExecutor(
            RunMapper runMapper,
            RunToolCallMapper runToolCallMapper,
            SessionMapper sessionMapper,
            ConversationMessageMapper conversationMessageMapper,
            ExecutionMessageWriter executionMessageWriter,
            ModelProfileService modelProfileService,
            OpenAiStreamingClient llmClient,
            ToolExecutionBridge toolBridge,
            RunEventPublisher eventPublisher,
            AutoTitleService autoTitleService,
            Clock clock,
            AthenaProperties properties,
            SubagentRunCoordinator subagentRunCoordinator,
            RunContextAssembler contextAssembler,
            RunReasoningService reasoningService) {
        this.runMapper = runMapper;
        this.runToolCallMapper = runToolCallMapper;
        this.sessionMapper = sessionMapper;
        this.conversationMessageMapper = conversationMessageMapper;
        this.executionMessageWriter = executionMessageWriter;
        this.modelProfileService = modelProfileService;
        this.llmClient = llmClient;
        this.toolBridge = toolBridge;
        this.eventPublisher = eventPublisher;
        this.autoTitleService = autoTitleService;
        this.clock = clock;
        this.cancelPollInterval = resolveCancelPollInterval(properties);
        this.subagentRunCoordinator = subagentRunCoordinator;
        this.contextAssembler = contextAssembler;
        this.reasoningService = reasoningService;
    }

    private static Duration resolveCancelPollInterval(AthenaProperties properties) {
        if (properties == null
                || properties.getWorkers() == null
                || properties.getWorkers().getRun() == null) {
            return OpenAiStreamingClient.DEFAULT_CANCEL_POLL_INTERVAL;
        }
        return properties.getWorkers().getRun().resolveCancelPollInterval();
    }

    /**
     * 执行已抢占的 Run，直到完成、等待人工交互/审批、等待子智能体、取消或失败。
     */
    public void execute(RunEntity run) {
        execute(run, false);
    }

    /** Executes a claimed Run, with ephemeral streaming enabled only after successful epoch registration. */
    public void execute(RunEntity run, boolean streamAllowed) {
        String runId = run.getId();
        String sessionId = run.getSessionId();
        boolean subagentRun = isSubagentRun(run);
        String workerId = run.getWorkerId();
        long epoch = run.getExecutionEpoch() != null ? run.getExecutionEpoch() : 1L;
        long usedRounds = resolveUsedRounds(run);
        UsageAccumulator usage = UsageAccumulator.fromRun(run, usedRounds);
        boolean llmCallInFlight = false;
        final long[] deltaSequence = {0L};
        final boolean[] streamOpen = {!subagentRun && streamAllowed};
        try {
            eventPublisher.publish(
                    runId,
                    sessionId,
                    "run_started",
                    Map.of(
                            "run_id",
                            runId,
                            "execution_epoch",
                            epoch));

            if (isRunOrParentCancelled(run)) {
                markCancelled(run);
                return;
            }
            int maxRounds = resolveMaxRounds(run);
            int remainingRounds = (int) Math.max(0L, maxRounds - usedRounds);
            if (remainingRounds <= 0) {
                log.warn(
                        "run_max_llm_requests_exceeded_on_resume run_id={} used={} max={}",
                        runId,
                        usedRounds,
                        maxRounds);
                markFailed(run, RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED);
                return;
            }
            if (subagentRun) {
                subagentRunCoordinator.notifyParentSubagentStatusChanged(
                        run, RunModels.STATUS_RUNNING);
            }

            RuntimeModelProfile runtime =
                    modelProfileService.resolveRuntimeCredentials(run.getModelConfigVersionId());
            SessionEntity session = subagentRun ? null : sessionMapper.selectById(sessionId);

            // 检查已批准待执行的工具调用（审批恢复场景）
            List<RunToolCallEntity> approvedPending = runToolCallMapper.selectApprovedCalls(runId);
            if (!approvedPending.isEmpty()) {
                ToolRoundOutcome approvedOutcome = executeApprovedTools(run, approvedPending);
                if (approvedOutcome == ToolRoundOutcome.CANCELLED) {
                    markCancelled(run);
                    return;
                }
                if (approvedOutcome == ToolRoundOutcome.WAITING_FOR_SUBAGENTS
                        || approvedOutcome == ToolRoundOutcome.LEASE_LOST) {
                    return;
                }
            }

            // 构建历史上下文（主 Run 过滤 depth=0 并检查压缩，子 Run 仅使用自身系统提示与执行轨迹）
            List<ChatMessage> messages =
                    contextAssembler.buildInitialMessages(run, runtime, session);

            List<Map<String, Object>> tools = toolBridge.listToolsForRun(run);

            String finalAnswerText = "";
            boolean completedWithAnswer = false;
            for (int i = 0; i < remainingRounds; i++) {
                int round = (int) usedRounds;
                if (isRunOrParentCancelled(run)) {
                    flushUsageIfDirtySafely(run, workerId, epoch, usage);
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
                usedRounds++;
                run.setLlmRequestCount(usedRounds);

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

                StreamListener listener =
                        subagentRun || !streamAllowed
                                ? new StreamListener() {}
                                : new StreamListener() {
                                    @Override
                                    public void onContentDelta(String delta) {
                                        if (!streamOpen[0] || delta == null || delta.isEmpty()) {
                                            return;
                                        }
                                        long seq = ++deltaSequence[0];
                                        if (!eventPublisher.publishEphemeral(
                                                runId, epoch, round + 1, seq, "text_delta", delta)) {
                                            streamOpen[0] = false;
                                        }
                                    }

                                    @Override
                                    public void onReasoningDelta(String delta) {
                                        if (!streamOpen[0] || delta == null || delta.isEmpty()) {
                                            return;
                                        }
                                        long seq = ++deltaSequence[0];
                                        if (!eventPublisher.publishEphemeral(
                                                runId,
                                                epoch,
                                                round + 1,
                                                seq,
                                                "reasoning_delta",
                                                delta)) {
                                            streamOpen[0] = false;
                                        }
                                    }
                                };

                llmCallInFlight = true;
                StreamResult result =
                        llmClient.stream(
                                runtime,
                                req,
                                listener,
                                () -> isRunOrParentCancelled(run),
                                cancelPollInterval);
                llmCallInFlight = false;

                usage.record(result.usage());
                run.setUsage(usage.toMap());

                // 在任何工具调用、挂起或终态之前保存已结束的主 Run 思考轮次。
                if (!subagentRun && result.reasoningContent() != null
                        && !result.reasoningContent().isBlank()
                        && !reasoningService.saveRound(runId, workerId, epoch, round + 1, result.reasoningContent())) {
                    if (isRunOrParentCancelled(run)) {
                        flushUsageIfDirtySafely(run, workerId, epoch, usage);
                        markCancelled(run);
                    }
                    return;
                }

                if (result.toolCalls() == null || result.toolCalls().isEmpty()) {
                    finalAnswerText = result.content() != null ? result.content() : "";
                    completedWithAnswer = true;
                    break;
                }

                // 非终态轮次（工具调用/挂起/触及上限）立即持久化累计用量，避免挂起或异常后丢失前段消耗
                if (!persistUsageCheckpoint(run, workerId, epoch, usage)) {
                    return;
                }

                if (usedRounds >= maxRounds) {
                    log.warn(
                            "run_max_llm_requests_exceeded run_id={} used={} max={}",
                            runId,
                            usedRounds,
                            maxRounds);
                    markFailed(run, RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED);
                    return;
                }

                // 处理工具调用轮次
                ToolRoundOutcome roundOutcome =
                        handleToolCallRound(run, result, messages, round);
                if (roundOutcome == ToolRoundOutcome.WAITING_FOR_APPROVAL
                        || roundOutcome == ToolRoundOutcome.WAITING_FOR_SUBAGENTS
                        || roundOutcome == ToolRoundOutcome.LEASE_LOST) {
                    return;
                }
                if (roundOutcome == ToolRoundOutcome.CANCELLED) {
                    markCancelled(run);
                    return;
                }
            }

            if (isRunOrParentCancelled(run)) {
                flushUsageIfDirtySafely(run, workerId, epoch, usage);
                markCancelled(run);
                return;
            }
            if (!completedWithAnswer) {
                log.warn(
                        "run_max_llm_requests_exceeded run_id={} used={} max={}",
                        runId,
                        usedRounds,
                        maxRounds);
                flushUsageIfDirtySafely(run, workerId, epoch, usage);
                markFailed(run, RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED);
                return;
            }

            // 落库助手最终回复到 conversation_messages（仅主 Run）与 execution_messages
            completeRunWithAnswer(run, session, finalAnswerText, usage);

        } catch (LlmClientException e) {
            if ("llm_interrupted".equals(e.getErrorCode())) {
                // 在访问 DB 与 Redis 发布取消事件前必须先清除线程中断标志，避免 Lettuce/JDBC 触发二次中断异常而误走 markFailed
                Thread.interrupted();
                if (isRunOrParentCancelled(run)) {
                    log.info("run_llm_cancelled_after_interrupt run_id={}", runId);
                    if (llmCallInFlight) {
                        usage.markIncompleteIfRecorded();
                    }
                    flushUsageIfDirtySafely(run, workerId, epoch, usage);
                    markCancelled(run);
                } else {
                    // 非取消场景的中断（如心跳发现租约丢失并主动中断工作线程）：直接退出，严禁 markFailed 覆盖新 owner
                    log.warn(
                            "run_llm_interrupted_abort run_id={} worker_id={} epoch={}",
                            runId,
                            workerId,
                            epoch);
                }
                return;
            }
            if (llmCallInFlight) {
                usage.markIncompleteIfRecorded();
            }
            flushUsageIfDirtySafely(run, workerId, epoch, usage);
            if ("llm_cancelled".equals(e.getErrorCode())) {
                // 流中命中取消请求：按 owner 条件落库 cancelled 终态
                log.info("run_llm_cancelled run_id={} code={}", runId, e.getErrorCode());
                markCancelled(run);
                return;
            }
            log.warn("run_llm_failed run_id={} code={}", runId, e.getErrorCode());
            markFailed(run, e.getErrorCode());
        } catch (DomainException de) {
            if (llmCallInFlight) {
                usage.markIncompleteIfRecorded();
            }
            flushUsageIfDirtySafely(run, workerId, epoch, usage);
            log.warn("run_domain_failed run_id={} code={}", runId, de.getCode());
            markFailed(run, de.getCode());
        } catch (Exception e) {
            if (llmCallInFlight) {
                usage.markIncompleteIfRecorded();
            }
            flushUsageIfDirtySafely(run, workerId, epoch, usage);
            log.error("run_execution_unexpected_error run_id={}", runId, e);
            markFailed(run, "run_execution_failed");
        }
    }

    private enum ToolRoundOutcome {
        CONTINUE,
        WAITING_FOR_APPROVAL,
        WAITING_FOR_SUBAGENTS,
        LEASE_LOST,
        CANCELLED
    }

    private ToolRoundOutcome handleToolCallRound(
            RunEntity run, StreamResult result, List<ChatMessage> messages, int round) {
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

        String callMsgId =
                executionMessageWriter.writeParts(
                        null,
                        sessionId,
                        runId,
                        "assistant",
                        List.of(Map.of("type", "tool_calls", "tool_calls", serializedToolCalls)),
                        null,
                        null,
                        now);

        messages.add(
                new ChatMessage(
                        "assistant",
                        result.content() != null ? result.content() : "",
                        null,
                        serializedToolCalls));

        long nextOrdinal = runToolCallMapper.selectMaxOrdinal(runId) + 1L;
        boolean waitingApproval = false;
        List<PendingSubagentDispatch> pendingSubagentDispatches = new ArrayList<>();

        for (MergedToolCall tc : result.toolCalls()) {
            if (isRunOrParentCancelled(run)) {
                subagentRunCoordinator.cancelPendingDispatches(pendingSubagentDispatches);
                return ToolRoundOutcome.CANCELLED;
            }
            ToolExecutionContext toolCtx =
                    new ToolExecutionContext(
                            runId, sessionId, run.getOwnerId(), tc.id(), tc.name(), tc.arguments());
            ToolCallInspection rawInspection = toolBridge.inspectToolCall(run, toolCtx);
            ToolCallInspection inspection =
                    rawInspection != null
                            ? rawInspection
                            : ToolCallInspection.ok(null, "builtin", false);
            boolean needsApproval = inspection.requiresApproval();
            RunToolCallEntity entity = new RunToolCallEntity();
            entity.setId(Ids.newId("rtcall"));
            entity.setRunId(runId);
            entity.setSessionId(sessionId);
            entity.setToolCallId(tc.id());
            entity.setOrdinal(nextOrdinal++);
            entity.setToolId(inspection.toolId());
            entity.setToolKind(
                    inspection.toolKind() != null ? inspection.toolKind() : "builtin");
            entity.setModelName(tc.name());
            entity.setExecutionEpoch(epoch);
            entity.setCallMessageId(callMsgId);
            entity.setRequiresApproval(needsApproval);
            entity.setRound((long) round);
            if (inspection.safeSkillProjection() != null) {
                entity.setSafeSkillProjection(inspection.safeSkillProjection());
            }

            if (isDispatchSubagentsCall(tc.name(), inspection.toolId())) {
                stageSubagentDispatch(
                        run,
                        entity,
                        tc.arguments(),
                        inspection,
                        true,
                        messages,
                        pendingSubagentDispatches);
                continue;
            }

            if (!inspection.isValid()) {
                // 参数/权限预检失败时直接标记 failed 并回传错误给模型重试，避免触发无效审批或无意义执行
                recordImmediateFailedToolCall(
                        run, entity, inspection.validationError(), true, messages);
                continue;
            }

            if (needsApproval) {
                // 需要审批的工具调用此时先落库为 pending_approval 状态，等待人工审批后再执行
                entity.setStatus("pending_approval");
                entity.setRequestedAt(now);
                runToolCallMapper.insert(entity);
                waitingApproval = true;
                continue;
            }

            ToolExecutionResult toolRes = executeAndRecordToolCall(run, entity, tc.arguments(), true);
            messages.add(
                    ChatMessage.ofToolResult(
                            tc.id(), toolRes.outputText() != null ? toolRes.outputText() : ""));
        }

        if (isRunOrParentCancelled(run)) {
            subagentRunCoordinator.cancelPendingDispatches(pendingSubagentDispatches);
            return ToolRoundOutcome.CANCELLED;
        }

        if (waitingApproval) {
            // 同轮混合需审批工具与子智能体委派时，暂缓子智能体派发并直接落库为 approved，待审批恢复后统一派发
            for (PendingSubagentDispatch pendingDispatch : pendingSubagentDispatches) {
                RunToolCallEntity call = pendingDispatch.toolCall();
                call.setStatus("approved");
                call.setStartedAt(null);
                if (pendingDispatch.persistedBeforeDispatch()) {
                    runToolCallMapper.updateById(call);
                } else {
                    runToolCallMapper.insert(call);
                }
            }
            int updated =
                    runMapper.markWaitingForApprovalIfOwner(
                            runId, run.getWorkerId(), epoch, clock.instant());
            if (updated == 0) {
                log.warn(
                        "run_lease_lost_before_waiting_approval run_id={} worker_id={} epoch={}",
                        runId,
                        run.getWorkerId(),
                        epoch);
                return ToolRoundOutcome.WAITING_FOR_APPROVAL;
            }
            eventPublisher.publish(
                    runId,
                    sessionId,
                    "run_waiting_for_approval",
                    Map.of("run_id", runId, "status", RunModels.STATUS_WAITING_FOR_APPROVAL));
            if (isSubagentRun(run)) {
                subagentRunCoordinator.notifyParentSubagentStatusChanged(
                        run, RunModels.STATUS_WAITING_FOR_APPROVAL);
            } else {
                eventPublisher.applyTerminalRetention(runId);
            }
            return ToolRoundOutcome.WAITING_FOR_APPROVAL;
        }

        return dispatchPendingSubagentsOrContinue(
                run,
                epoch,
                pendingSubagentDispatches,
                messages,
                "run_lease_lost_before_waiting_subagents");
    }

    private ToolRoundOutcome executeApprovedTools(RunEntity run, List<RunToolCallEntity> approved) {
        long epoch = run.getExecutionEpoch() != null ? run.getExecutionEpoch() : 1L;
        List<PendingSubagentDispatch> pendingSubagentDispatches = new ArrayList<>();
        for (RunToolCallEntity entity : approved) {
            if (isRunOrParentCancelled(run)) {
                subagentRunCoordinator.cancelPendingDispatches(pendingSubagentDispatches);
                return ToolRoundOutcome.CANCELLED;
            }
            String argumentsJson = contextAssembler.resolveCallArgumentsJson(entity);
            if (isDispatchSubagentsCall(entity.getModelName(), entity.getToolId())) {
                stageSubagentDispatch(
                        run,
                        entity,
                        argumentsJson,
                        null,
                        false,
                        null,
                        pendingSubagentDispatches);
                continue;
            }

            if (com.athena.sandbox.SandboxModels.isSandboxExecuteCall(
                            entity.getToolId(), entity.getModelName())
                    && (entity.getApprovedPayloadSha256() == null
                            || entity.getApprovedPayloadSha256().isBlank())) {
                recordImmediateFailedToolCall(
                        run,
                        entity,
                        ToolExecutionResult.error(
                                "sandbox_approval_hash_mismatch",
                                "待执行脚本缺少有效审批签名，已拒绝执行。"),
                        false,
                        null);
                continue;
            }

            executeAndRecordToolCall(run, entity, argumentsJson, false);
        }
        if (isRunOrParentCancelled(run)) {
            subagentRunCoordinator.cancelPendingDispatches(pendingSubagentDispatches);
            return ToolRoundOutcome.CANCELLED;
        }
        return dispatchPendingSubagentsOrContinue(
                run,
                epoch,
                pendingSubagentDispatches,
                null,
                "run_lease_lost_before_waiting_subagents_after_approval");
    }

    private ToolExecutionResult executeAndRecordToolCall(
            RunEntity run, RunToolCallEntity entity, String argumentsJson, boolean insertBeforeExecute) {
        entity.setStatus("executing");
        entity.setStartedAt(clock.instant());
        if (insertBeforeExecute) {
            runToolCallMapper.insert(entity);
        } else {
            runToolCallMapper.updateById(entity);
        }

        ToolExecutionContext context =
                new ToolExecutionContext(
                        run.getId(),
                        run.getSessionId(),
                        run.getOwnerId(),
                        entity.getToolCallId(),
                        entity.getModelName(),
                        argumentsJson,
                        entity.getId(),
                        entity.getApprovedPayloadSha256());
        ToolExecutionResult toolRes = toolBridge.executeToolCall(context);
        Instant finishedAt = clock.instant();
        String resultMsgId =
                executionMessageWriter.writeToolResult(
                        null,
                        run.getSessionId(),
                        run.getId(),
                        entity.getToolCallId(),
                        toolRes.outputText(),
                        finishedAt);

        entity.setResultMessageId(resultMsgId);
        entity.setFinishedAt(finishedAt);
        entity.setStatus(toolRes.success() ? "completed" : "failed");
        entity.setSafeErrorCode(toolRes.errorCode());
        entity.setOutcome(toolRes.outcome());
        runToolCallMapper.updateById(entity);
        return toolRes;
    }

    private void stageSubagentDispatch(
            RunEntity run,
            RunToolCallEntity entity,
            String argumentsJson,
            ToolCallInspection inspection,
            boolean isNewEntity,
            List<ChatMessage> messages,
            List<PendingSubagentDispatch> pendingDispatches) {
        if (inspection != null && !inspection.isValid()) {
            recordImmediateFailedToolCall(
                    run, entity, inspection.validationError(), isNewEntity, messages);
            return;
        }
        PreparedSubagentDispatch prep =
                subagentRunCoordinator.prepareSubagentDispatch(run, argumentsJson);
        if (!prep.valid()) {
            recordImmediateFailedToolCall(run, entity, prep.failure(), isNewEntity, messages);
            return;
        }
        pendingDispatches.add(new PendingSubagentDispatch(entity, prep, !isNewEntity));
    }

    private ToolRoundOutcome dispatchPendingSubagentsOrContinue(
            RunEntity run,
            long epoch,
            List<PendingSubagentDispatch> pendingDispatches,
            List<ChatMessage> messages,
            String leaseLostLogEvent) {
        if (pendingDispatches.isEmpty()) {
            return ToolRoundOutcome.CONTINUE;
        }
        DispatchOutcome outcome =
                subagentRunCoordinator.dispatchSubRunsAndSuspendParent(
                        run, epoch, pendingDispatches);
        if (outcome == null || outcome.status() == DispatchStatus.LEASE_LOST_OR_CANCELLED) {
            if (isRunOrParentCancelled(run)) {
                subagentRunCoordinator.cancelPendingDispatches(pendingDispatches);
                return ToolRoundOutcome.CANCELLED;
            }
            log.warn(
                    "{} run_id={} worker_id={} epoch={}",
                    leaseLostLogEvent,
                    run.getId(),
                    run.getWorkerId(),
                    epoch);
            return ToolRoundOutcome.LEASE_LOST;
        }
        if (outcome.status() == DispatchStatus.ALL_REJECTED_CONTINUE) {
            if (messages != null) {
                for (RejectedDispatchMessage rejected : outcome.rejectedMessages()) {
                    messages.add(
                            ChatMessage.ofToolResult(
                                    rejected.toolCallId(),
                                    rejected.outputText() != null ? rejected.outputText() : ""));
                }
            }
            return ToolRoundOutcome.CONTINUE;
        }
        return ToolRoundOutcome.WAITING_FOR_SUBAGENTS;
    }

    private void recordImmediateFailedToolCall(
            RunEntity run,
            RunToolCallEntity entity,
            ToolExecutionResult failure,
            boolean isNewEntity,
            List<ChatMessage> messages) {
        Instant failedAt = clock.instant();
        String resultMsgId =
                executionMessageWriter.writeToolResult(
                        null,
                        run.getSessionId(),
                        run.getId(),
                        entity.getToolCallId(),
                        failure.outputText(),
                        failedAt);
        entity.setStartedAt(failedAt);
        entity.setFinishedAt(failedAt);
        entity.setResultMessageId(resultMsgId);
        entity.setStatus("failed");
        entity.setSafeErrorCode(failure.errorCode());
        entity.setOutcome(failure.outcome());
        if (isNewEntity) {
            runToolCallMapper.insert(entity);
        } else {
            runToolCallMapper.updateById(entity);
        }
        if (messages != null) {
            messages.add(
                    ChatMessage.ofToolResult(
                            entity.getToolCallId(),
                            failure.outputText() != null ? failure.outputText() : ""));
        }
    }

    private boolean isRunOrParentCancelled(RunEntity run) {
        if (isCancellingOrCancelled(run.getId())) {
            return true;
        }
        return isSubagentRun(run)
                && run.getParentRunId() != null
                && isCancellingOrCancelled(run.getParentRunId());
    }

    private static int resolveMaxRounds(RunEntity run) {
        Integer configured = run.getMaxLlmRequests();
        if (configured == null || configured <= 0) {
            return RunModels.MAX_LLM_REQUESTS_PER_RUN;
        }
        return Math.min(configured, RunModels.MAX_LLM_REQUESTS_PER_RUN);
    }

    private static long resolveUsedRounds(RunEntity run) {
        return run.getLlmRequestCount() != null ? Math.max(0L, run.getLlmRequestCount()) : 0L;
    }

    private static boolean isSubagentRun(RunEntity run) {
        return run != null && run.getDepth() != null && run.getDepth() > 0;
    }

    private static boolean isDispatchSubagentsCall(String modelName, String toolId) {
        return SubagentModels.DISPATCH_SUBAGENTS_MODEL_NAME.equals(modelName)
                || SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID.equals(modelName)
                || SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID.equals(toolId);
    }

    private boolean persistUsageCheckpoint(
            RunEntity run, String workerId, long epoch, UsageAccumulator usage) {
        Map<String, Object> usageMap = usage.toMap();
        run.setUsage(usageMap);
        int updated =
                runMapper.updateUsageIfOwner(
                        run.getId(), workerId, epoch, usageMap, clock.instant());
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

    private void flushUsageIfDirtySafely(
            RunEntity run, String workerId, long epoch, UsageAccumulator usage) {
        if (usage == null || !usage.isDirty()) {
            return;
        }
        try {
            persistUsageCheckpoint(run, workerId, epoch, usage);
        } catch (Exception e) {
            log.warn(
                    "run_usage_flush_failed run_id={} err={}",
                    run.getId(),
                    e.getMessage());
        }
    }

    private static final class UsageAccumulator {

        private long inputTokens;
        private long outputTokens;
        private boolean complete;
        private boolean hasRecordedUsage;
        private boolean dirty;

        private UsageAccumulator(
                long inputTokens,
                long outputTokens,
                boolean complete,
                boolean hasRecordedUsage) {
            this.inputTokens = inputTokens;
            this.outputTokens = outputTokens;
            this.complete = complete;
            this.hasRecordedUsage = hasRecordedUsage;
            this.dirty = false;
        }

        static UsageAccumulator fromRun(RunEntity run, long usedRounds) {
            Map<String, Object> persisted = run != null ? run.getUsage() : null;
            if (persisted == null || persisted.isEmpty()) {
                return new UsageAccumulator(0L, 0L, usedRounds == 0L, false);
            }
            Object rawInput = persisted.get("input_tokens");
            Object rawOutput = persisted.get("output_tokens");
            boolean hasNumbers = rawInput instanceof Number && rawOutput instanceof Number;
            long input = rawInput instanceof Number n ? Math.max(0L, n.longValue()) : 0L;
            long output = rawOutput instanceof Number n ? Math.max(0L, n.longValue()) : 0L;
            boolean complete = hasNumbers && Boolean.TRUE.equals(persisted.get("complete"));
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

        Map<String, Object> toMap() {
            Map<String, Object> usageMap = new LinkedHashMap<>();
            usageMap.put("input_tokens", inputTokens);
            usageMap.put("output_tokens", outputTokens);
            usageMap.put("total_tokens", inputTokens + outputTokens);
            usageMap.put("complete", complete);
            usageMap.put("attempts", List.of());
            return usageMap;
        }
    }

    private void completeRunWithAnswer(
            RunEntity run,
            SessionEntity session,
            String answerText,
            UsageAccumulator usage) {
        Instant now = clock.instant();
        String runId = run.getId();
        String sessionId = run.getSessionId();
        boolean subagentRun = isSubagentRun(run);
        List<Object> parts = List.of(Map.of("type", "text", "text", answerText));

        String assistantMsgId = null;
        if (!subagentRun) {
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

            assistantMsgId = Ids.newId("msg");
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
        }

        executionMessageWriter.writeParts(
                null, sessionId, runId, "assistant", parts, null, assistantMsgId, now);

        Map<String, Object> usageMap = usage.toMap();
        run.setUsage(usageMap);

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
        usage.markPersisted();

        Map<String, Object> completedPayload =
                assistantMsgId != null
                        ? Map.of(
                                "run_id",
                                runId,
                                "status",
                                RunModels.STATUS_COMPLETED,
                                "report_message_id",
                                assistantMsgId)
                        : Map.of("run_id", runId, "status", RunModels.STATUS_COMPLETED);
        eventPublisher.publish(runId, sessionId, "run_completed", completedPayload);

        if (subagentRun) {
            subagentRunCoordinator.onSubRunTerminal(
                    run, RunModels.STATUS_COMPLETED, answerText, null);
            return;
        }
        eventPublisher.applyTerminalRetention(runId);

        // 仅主 Run 且会话标题为空时触发异步自动标题生成
        if (session != null && session.getTitle() == null) {
            ConversationMessageEntity triggerMsg =
                    conversationMessageMapper.selectById(run.getTriggerMessageId());
            if (triggerMsg != null) {
                String userText = MessageModels.extractText(triggerMsg.getParts());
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
        if (isSubagentRun(run)) {
            subagentRunCoordinator.onSubRunTerminal(
                    run, RunModels.STATUS_CANCELLED, null, "run_cancelled");
        } else {
            eventPublisher.applyTerminalRetention(run.getId());
        }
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
        if (isSubagentRun(run)) {
            subagentRunCoordinator.onSubRunTerminal(run, RunModels.STATUS_FAILED, null, safeCode);
        } else {
            eventPublisher.applyTerminalRetention(run.getId());
        }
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
}
