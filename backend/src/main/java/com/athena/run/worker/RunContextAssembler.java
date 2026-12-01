package com.athena.run.worker;

import com.athena.common.Ids;
import com.athena.llm.client.OpenAiStreamingClient;
import com.athena.llm.client.OpenAiStreamingClient.ChatCompletionRequest;
import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.llm.client.OpenAiStreamingClient.CompleteResult;
import com.athena.llm.client.OpenAiStreamingClient.LlmClientException;
import com.athena.llm.client.TokenCounter;
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.service.ModelProfileService;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.entity.ExecutionMessageEntity;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.mapper.ExecutionMessageMapper;
import com.athena.message.model.MessageModels;
import com.athena.preference.service.PreferenceService;
import com.athena.project.entity.ProjectEntity;
import com.athena.project.mapper.ProjectMapper;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.entity.SessionContextSummaryEntity;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.mapper.SessionContextSummaryMapper;
import com.athena.session.entity.SessionEntity;
import com.athena.systemprompt.entity.SystemPromptVersionEntity;
import com.athena.systemprompt.mapper.SystemPromptVersionMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Run 执行上下文装配器：负责系统提示拼接、历史对话检索与自动压缩、已落库执行轨迹恢复及工具参数还原。
 */
@Component
public class RunContextAssembler {

    private static final Logger log = LoggerFactory.getLogger(RunContextAssembler.class);

    private final ProjectMapper projectMapper;
    private final ConversationMessageMapper conversationMessageMapper;
    private final ExecutionMessageMapper executionMessageMapper;
    private final RunToolCallMapper runToolCallMapper;
    private final SessionContextSummaryMapper summaryMapper;
    private final SystemPromptVersionMapper systemPromptVersionMapper;
    private final PreferenceService preferenceService;
    private final ModelProfileService modelProfileService;
    private final TokenCounter tokenCounter;
    private final OpenAiStreamingClient llmClient;
    private final Clock clock;

    @Autowired
    public RunContextAssembler(
            ProjectMapper projectMapper,
            ConversationMessageMapper conversationMessageMapper,
            ExecutionMessageMapper executionMessageMapper,
            RunToolCallMapper runToolCallMapper,
            SessionContextSummaryMapper summaryMapper,
            SystemPromptVersionMapper systemPromptVersionMapper,
            PreferenceService preferenceService,
            ModelProfileService modelProfileService,
            TokenCounter tokenCounter,
            OpenAiStreamingClient llmClient,
            Clock clock) {
        this.projectMapper = projectMapper;
        this.conversationMessageMapper = conversationMessageMapper;
        this.executionMessageMapper = executionMessageMapper;
        this.runToolCallMapper = runToolCallMapper;
        this.summaryMapper = summaryMapper;
        this.systemPromptVersionMapper = systemPromptVersionMapper;
        this.preferenceService = preferenceService;
        this.modelProfileService = modelProfileService;
        this.tokenCounter = tokenCounter;
        this.llmClient = llmClient;
        this.clock = clock;
    }

    /**
     * 为当前 Run 构建初始模型消息序列（区分主 Run 与子智能体 Run）。
     */
    public List<ChatMessage> buildInitialMessages(
            RunEntity run, RuntimeModelProfile runtime, SessionEntity session) {
        String runId = run.getId();
        boolean subagentRun = run.getDepth() != null && run.getDepth() > 0;
        String systemPrompt =
                subagentRun
                        ? (run.getSubagentSystemPrompt() != null
                                ? run.getSubagentSystemPrompt().strip()
                                : "")
                        : buildSystemPrompt(run, session);
        if (subagentRun) {
            return buildSubagentMessages(runId, systemPrompt);
        }
        List<ChatMessage> messages =
                buildContextMessagesWithCompression(run, runtime, systemPrompt);
        appendPersistedExecutionMessages(runId, messages, false);
        return messages;
    }

    /**
     * 拼接主系统提示、项目指令与用户长期记忆偏好上下文。
     */
    public String buildSystemPrompt(RunEntity run, SessionEntity session) {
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

    /**
     * 构建带摘要压缩的主对话历史消息列表（仅纳入 depth = 0 的主对话消息）。
     */
    public List<ChatMessage> buildContextMessagesWithCompression(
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
                                .apply(
                                        "EXISTS (SELECT 1 FROM runs r WHERE r.id = conversation_messages.run_id AND r.depth = 0)")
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
                                m.getRole(),
                                MessageModels.extractText(m.getParts()),
                                runtime.tokenizerEncoding());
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
        if (latestSummary != null
                && latestSummary.getText() != null
                && !latestSummary.getText().isBlank()) {
            result.add(
                    ChatMessage.ofText(
                            "system", "【历史对话摘要】\n" + latestSummary.getText().strip()));
        }
        for (ConversationMessageEntity m : history) {
            result.add(ChatMessage.ofText(m.getRole(), MessageModels.extractText(m.getParts())));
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
                        .append(MessageModels.extractText(m.getParts()))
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

    private List<ChatMessage> buildSubagentMessages(String runId, String systemPrompt) {
        List<ChatMessage> result = new ArrayList<>();
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            result.add(ChatMessage.ofText("system", systemPrompt));
        }
        appendPersistedExecutionMessages(runId, result, true);
        return result;
    }

    /**
     * 加载当前 Run 在 execution_messages 中已落库的执行轨迹消息（含审批/子智能体恢复前的上下文，并补齐被拒审批的工具回执）。
     */
    public void appendPersistedExecutionMessages(
            String runId, List<ChatMessage> messages, boolean includeUserMessages) {
        List<String> roles =
                includeUserMessages
                        ? List.of("user", "assistant", "tool")
                        : List.of("assistant", "tool");
        List<ExecutionMessageEntity> execRows =
                executionMessageMapper.selectList(
                        new LambdaQueryWrapper<ExecutionMessageEntity>()
                                .eq(ExecutionMessageEntity::getRunId, runId)
                                .in(ExecutionMessageEntity::getRole, roles)
                                .orderByAsc(ExecutionMessageEntity::getSequence));
        Set<String> seenToolResultIds = new HashSet<>();
        if (execRows != null) {
            for (ExecutionMessageEntity row : execRows) {
                if ("user".equals(row.getRole())) {
                    messages.add(
                            ChatMessage.ofText("user", MessageModels.extractText(row.getParts())));
                } else if ("assistant".equals(row.getRole())) {
                    List<Map<String, Object>> toolCalls =
                            MessageModels.extractToolCalls(row.getParts());
                    String text = MessageModels.extractText(row.getParts());
                    if (!toolCalls.isEmpty() || !text.isEmpty()) {
                        messages.add(
                                new ChatMessage(
                                        "assistant",
                                        text,
                                        null,
                                        toolCalls.isEmpty() ? null : toolCalls));
                    }
                } else if ("tool".equals(row.getRole()) && row.getToolCallId() != null) {
                    seenToolResultIds.add(row.getToolCallId());
                    messages.add(
                            ChatMessage.ofToolResult(
                                    row.getToolCallId(),
                                    MessageModels.extractText(row.getParts())));
                }
            }
        }
        List<RunToolCallEntity> rejectedWithoutResult =
                runToolCallMapper.selectCancelledCallsWithoutResult(runId);
        if (rejectedWithoutResult != null) {
            for (RunToolCallEntity rejected : rejectedWithoutResult) {
                String tcId = rejected.getToolCallId();
                if (tcId != null && seenToolResultIds.add(tcId)) {
                    messages.add(ChatMessage.ofToolResult(tcId, "用户已拒绝执行该工具。"));
                }
            }
        }
    }

    /**
     * 从工具调用发起时的 execution_message 中恢复原始 arguments JSON。
     */
    public String resolveCallArgumentsJson(RunToolCallEntity entity) {
        if (entity == null || entity.getCallMessageId() == null) {
            return "{}";
        }
        ExecutionMessageEntity callMsg =
                executionMessageMapper.selectById(entity.getCallMessageId());
        if (callMsg == null || callMsg.getParts() == null) {
            return "{}";
        }
        String argsJson =
                MessageModels.findToolCallArgumentsJson(callMsg.getParts(), entity.getToolCallId());
        return argsJson != null && !argsJson.isBlank() ? argsJson : "{}";
    }
}
