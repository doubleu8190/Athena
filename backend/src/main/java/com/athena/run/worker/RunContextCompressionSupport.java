package com.athena.run.worker;

import com.athena.common.Ids;
import com.athena.config.properties.LlmProperties;
import com.athena.llm.client.OpenAiStreamingClient;
import com.athena.llm.client.OpenAiStreamingClient.ChatCompletionRequest;
import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.llm.client.OpenAiStreamingClient.CompleteResult;
import com.athena.llm.client.OpenAiStreamingClient.LlmClientException;
import com.athena.llm.client.TokenCounter;
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.service.ModelProfileService;
import com.athena.memory.service.MemoryService;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.enums.ConversationMessageRole;
import com.athena.message.enums.ConversationMessageStatus;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.mapper.ExecutionMessageMapper;
import com.athena.project.entity.ProjectEntity;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.entity.SessionContextSummaryEntity;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.mapper.SessionContextSummaryMapper;
import com.athena.run.worker.ContextBudgetCalculator.BudgetSpec;
import com.athena.run.worker.RunContextAssembler.CompressionEventListener;
import com.athena.run.worker.RunContextAssembler.MidRunSummaryResult;
import com.athena.run.worker.RunExecutionOptions.PromptOptions;
import com.athena.session.entity.SessionEntity;
import com.athena.systemprompt.entity.SystemPromptVersionEntity;
import com.athena.systemprompt.enums.SystemPromptKind;
import com.athena.systemprompt.mapper.SystemPromptVersionMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Run 历史对话压缩与执行态摘要辅助组件，负责跨轮历史压缩、确定性裁剪降级与 Run 内 Tier 2 摘要生成。
 */
final class RunContextCompressionSupport {

    private static final Logger log = LoggerFactory.getLogger(RunContextCompressionSupport.class);

    private record CompressionAttemptOutcome(
            SessionContextSummaryEntity summary, int promptTokens, int completionTokens) {
    }

    private record HistoryState(
            SessionContextSummaryEntity latestSummary,
            List<ConversationMessageEntity> history,
            String referenceContextText,
            int totalTokens,
            boolean compressedByLlm) {
    }

    private final ConversationMessageMapper conversationMessageMapper;
    private final SessionContextSummaryMapper summaryMapper;
    private final SystemPromptVersionMapper systemPromptVersionMapper;
    private final ModelProfileService modelProfileService;
    private final TokenCounter tokenCounter;
    private final OpenAiStreamingClient llmClient;
    private final Clock clock;
    private final MemoryService memoryService;
    private final RunPromptContextSupport promptSupport;
    private final RunContextTranscriptSupport transcriptSupport;
    private final LlmProperties llmProperties;

    RunContextCompressionSupport(
            ConversationMessageMapper conversationMessageMapper,
            ExecutionMessageMapper executionMessageMapper,
            RunToolCallMapper runToolCallMapper,
            SessionContextSummaryMapper summaryMapper,
            SystemPromptVersionMapper systemPromptVersionMapper,
            ModelProfileService modelProfileService,
            TokenCounter tokenCounter,
            OpenAiStreamingClient llmClient,
            Clock clock,
            MemoryService memoryService,
            RunPromptContextSupport promptSupport,
            LlmProperties llmProperties) {
        this.conversationMessageMapper = conversationMessageMapper;
        this.summaryMapper = summaryMapper;
        this.systemPromptVersionMapper = systemPromptVersionMapper;
        this.modelProfileService = modelProfileService;
        this.tokenCounter = tokenCounter;
        this.llmClient = llmClient;
        this.clock = clock;
        this.memoryService = memoryService;
        this.promptSupport = promptSupport;
        this.transcriptSupport = new RunContextTranscriptSupport(executionMessageMapper, runToolCallMapper);
        this.llmProperties = llmProperties;
    }

    List<ChatMessage> buildContextMessagesWithCompression(
            RunEntity run,
            RuntimeModelProfile runtime,
            SessionEntity session,
            String systemPrompt,
            PromptOptions options,
            List<Map<String, Object>> tools,
            CompressionEventListener eventListener) {
        String sessionId = run.getSessionId();
        SessionContextSummaryEntity latestSummary = summaryMapper.selectLatestBySessionId(sessionId);
        long afterSeq = latestSummary != null && latestSummary.getCoveredThroughSequence() != null
                ? latestSummary.getCoveredThroughSequence()
                : 0L;

        List<ConversationMessageEntity> history = loadMainHistory(sessionId, afterSeq, run.getContextCutoffSequence());
        ProjectEntity activeProject = promptSupport.resolveActiveProject(session);
        String latestUserQuery = RunPromptContextSupport.extractLatestUserQuery(history);
        MemoryService.MemoryPromptSections memorySections = loadMemorySections(run, activeProject, latestUserQuery);

        String pinnedMemoryContext = memorySections.pinnedSection();
        String dynamicRecalledText = RunPromptContextSupport.buildDynamicRecalledMemoryMessageText(
                memorySections.recalledSection());
        String referenceContextText = promptSupport.buildReferenceContextMessageText(
                run, session, latestSummary, pinnedMemoryContext, options, null);
        Map<String, List<RunToolCallEntity>> callsByRunId = transcriptSupport.loadToolCallsByRunId(history);

        String encoding = resolveEncoding(runtime);
        int toolsTokens = ContextBudgetCalculator.countToolsTokens(tools, tokenCounter, encoding);
        LlmCompressionPolicyVersionEntity policy = modelProfileService
                .getCompressionPolicyEntity(run.getCompressionPolicyVersionId());
        BudgetSpec budget = ContextBudgetCalculator.computeBudget(runtime, policy, llmProperties);
        int totalTokens = countContextTokens(
                systemPrompt, referenceContextText, dynamicRecalledText, history, callsByRunId, toolsTokens, encoding);
        CompressionEventListener listener = eventListener != null ? eventListener : CompressionEventListener.NOOP;

        HistoryState state = new HistoryState(latestSummary, history, referenceContextText, totalTokens, false);
        state = applyLlmCompressionIfNeeded(
                run, session, systemPrompt, options, pinnedMemoryContext, dynamicRecalledText,
                callsByRunId, toolsTokens, encoding, policy, budget, listener, state);
        state = applyDeterministicFallbackIfNeeded(
                run, session, systemPrompt, options, pinnedMemoryContext, dynamicRecalledText,
                callsByRunId, toolsTokens, encoding, budget, listener, state);

        return assembleMainChatMessages(
                systemPrompt, state.referenceContextText(), dynamicRecalledText, state.history(), callsByRunId);
    }

    @SuppressWarnings("null")
    private List<ConversationMessageEntity> loadMainHistory(String sessionId, long afterSeq, Long cutoffSeq) {
        return conversationMessageMapper.selectList(
                new LambdaQueryWrapper<ConversationMessageEntity>()
                        .eq(ConversationMessageEntity::getSessionId, sessionId)
                        .gt(ConversationMessageEntity::getSequence, afterSeq)
                        .le(ConversationMessageEntity::getSequence, cutoffSeq)
                        .eq(ConversationMessageEntity::getStatus, ConversationMessageStatus.COMPLETED)
                        .apply("EXISTS (SELECT 1 FROM runs r WHERE r.id = conversation_messages.run_id AND r.depth = 0)")
                        .orderByAsc(ConversationMessageEntity::getSequence));
    }

    private MemoryService.MemoryPromptSections loadMemorySections(
            RunEntity run, ProjectEntity activeProject, String latestUserQuery) {
        if (run.getOwnerId() == null) {
            return MemoryService.MemoryPromptSections.empty();
        }
        return memoryService.buildMemoryPromptSections(
                run.getOwnerId(),
                activeProject != null ? activeProject.getId() : null,
                latestUserQuery,
                run.getEvalTrialId());
    }

    private static String resolveEncoding(RuntimeModelProfile runtime) {
        return runtime != null && runtime.tokenizerEncoding() != null
                ? runtime.tokenizerEncoding().value()
                : TokenizerEncoding.O200K_BASE.value();
    }

    private HistoryState applyLlmCompressionIfNeeded(
            RunEntity run,
            SessionEntity session,
            String systemPrompt,
            PromptOptions options,
            String pinnedMemoryContext,
            String dynamicRecalledText,
            Map<String, List<RunToolCallEntity>> callsByRunId,
            int toolsTokens,
            String encoding,
            LlmCompressionPolicyVersionEntity policy,
            BudgetSpec budget,
            CompressionEventListener listener,
            HistoryState state) {
        if (policy == null
                || state.history().size() <= 1
                || state.totalTokens() <= budget.effectiveTriggerTokens()) {
            return state;
        }
        int splitIdx = findLatestUserIndex(state.history());
        if (splitIdx <= 0 || splitIdx >= state.history().size()) {
            return state;
        }
        long startMs = System.currentTimeMillis();
        listener.onCompressionStarted(
                "cross_turn", "llm_summary", state.totalTokens(), budget.effectiveTriggerTokens());
        CompressionAttemptOutcome outcome = tryCompressHistory(
                run, policy, budget, state.latestSummary(), state.history(), splitIdx, callsByRunId);
        if (outcome == null || outcome.summary() == null) {
            return state;
        }
        SessionContextSummaryEntity newSummary = outcome.summary();
        long newCutoff = newSummary.getCoveredThroughSequence();
        List<ConversationMessageEntity> trimmedHistory = state.history().stream()
                .filter(m -> m.getSequence() > newCutoff)
                .toList();
        String newRefText = promptSupport.buildReferenceContextMessageText(
                run, session, newSummary, pinnedMemoryContext, options, null);
        int tokensAfter = countContextTokens(
                systemPrompt, newRefText, dynamicRecalledText, trimmedHistory, callsByRunId, toolsTokens, encoding);
        long durationMs = Math.max(0L, System.currentTimeMillis() - startMs);
        RunContextAssembler.logCompressionEvent(
                run, "cross_turn", "llm_summary", state.totalTokens(), tokensAfter,
                budget, durationMs, false, outcome.promptTokens(), outcome.completionTokens());
        listener.onCompressionCompleted(
                "cross_turn", "llm_summary", state.totalTokens(), tokensAfter, durationMs, false);
        return new HistoryState(newSummary, trimmedHistory, newRefText, tokensAfter, true);
    }

    private HistoryState applyDeterministicFallbackIfNeeded(
            RunEntity run,
            SessionEntity session,
            String systemPrompt,
            PromptOptions options,
            String pinnedMemoryContext,
            String dynamicRecalledText,
            Map<String, List<RunToolCallEntity>> callsByRunId,
            int toolsTokens,
            String encoding,
            BudgetSpec budget,
            CompressionEventListener listener,
            HistoryState state) {
        if (state.compressedByLlm()
                || state.totalTokens() <= budget.hardInputLimitTokens()
                || state.history().size() <= 1) {
            return state;
        }
        long startMs = System.currentTimeMillis();
        int tokensBefore = state.totalTokens();
        int latestUserIdx = findLatestUserIndex(state.history());
        int minKeepIdx = latestUserIdx >= 0 ? latestUserIdx : state.history().size() - 1;
        List<ConversationMessageEntity> pruned = new ArrayList<>(state.history());
        String candidateRefText = promptSupport.buildReferenceContextMessageText(
                run, session, state.latestSummary(), pinnedMemoryContext, options,
                RunContextAssembler.HISTORY_FALLBACK_OMISSION_NOTICE);
        boolean droppedAny = false;
        int totalTokens = tokensBefore;
        while (pruned.size() > 1) {
            int currentTokens = countContextTokens(
                    systemPrompt, candidateRefText, dynamicRecalledText, pruned, callsByRunId, toolsTokens, encoding);
            if (currentTokens <= budget.hardInputLimitTokens()) {
                totalTokens = currentTokens;
                break;
            }
            int dropCount = findNextUserTurnDropCount(pruned, minKeepIdx);
            if (dropCount <= 0) {
                totalTokens = currentTokens;
                break;
            }
            pruned = new ArrayList<>(pruned.subList(dropCount, pruned.size()));
            minKeepIdx = Math.max(0, minKeepIdx - dropCount);
            droppedAny = true;
            totalTokens = countContextTokens(
                    systemPrompt, candidateRefText, dynamicRecalledText, pruned, callsByRunId, toolsTokens, encoding);
        }
        if (!droppedAny) {
            return state;
        }
        long durationMs = Math.max(0L, System.currentTimeMillis() - startMs);
        RunContextAssembler.logCompressionEvent(
                run, "cross_turn", "deterministic_fallback", tokensBefore, totalTokens,
                budget, durationMs, true, 0, 0);
        listener.onCompressionCompleted(
                "cross_turn", "deterministic_fallback", tokensBefore, totalTokens, durationMs, true);
        return new HistoryState(state.latestSummary(), pruned, candidateRefText, totalTokens, false);
    }

    private List<ChatMessage> assembleMainChatMessages(
            String systemPrompt,
            String referenceContextText,
            String dynamicRecalledText,
            List<ConversationMessageEntity> history,
            Map<String, List<RunToolCallEntity>> callsByRunId) {
        List<ChatMessage> result = new ArrayList<>();
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            result.add(ChatMessage.ofText("system", systemPrompt));
        }
        if (referenceContextText != null && !referenceContextText.isBlank()) {
            result.add(ChatMessage.ofText("user", referenceContextText));
            if (needsReferenceContextAck(history)) {
                result.add(ChatMessage.ofText("assistant", RunContextAssembler.REFERENCE_CONTEXT_ACK));
            }
        }
        int latestUserIdx = dynamicRecalledText != null ? findLatestUserIndex(history) : -1;
        for (int i = 0; i < history.size(); i++) {
            if (i == latestUserIdx && dynamicRecalledText != null) {
                result.add(ChatMessage.ofText("user", dynamicRecalledText));
                result.add(ChatMessage.ofText("assistant", RunContextAssembler.REFERENCE_CONTEXT_ACK));
            }
            ConversationMessageEntity m = history.get(i);
            result.add(ChatMessage.ofText(
                    m.getRole() != null ? m.getRole().value() : null,
                    RunContextTranscriptSupport.formatHistoryMessageText(m, callsByRunId)));
        }
        return result;
    }

    private int countContextTokens(
            String systemPrompt,
            String referenceContextText,
            String dynamicRecalledText,
            List<ConversationMessageEntity> history,
            Map<String, List<RunToolCallEntity>> callsByRunId,
            int toolsTokens,
            String encoding) {
        int totalTokens = toolsTokens + tokenCounter.countTokens(systemPrompt, encoding);
        if (referenceContextText != null && !referenceContextText.isBlank()) {
            totalTokens += tokenCounter.countMessageTokens("user", referenceContextText, encoding);
            if (needsReferenceContextAck(history)) {
                totalTokens += tokenCounter.countMessageTokens(
                        "assistant", RunContextAssembler.REFERENCE_CONTEXT_ACK, encoding);
            }
        }
        if (dynamicRecalledText != null && !dynamicRecalledText.isBlank()) {
            totalTokens += tokenCounter.countMessageTokens("user", dynamicRecalledText, encoding);
            totalTokens += tokenCounter.countMessageTokens(
                    "assistant", RunContextAssembler.REFERENCE_CONTEXT_ACK, encoding);
        }
        for (ConversationMessageEntity m : history) {
            totalTokens += tokenCounter.countMessageTokens(
                    m.getRole() != null ? m.getRole().value() : null,
                    RunContextTranscriptSupport.formatHistoryMessageText(m, callsByRunId),
                    encoding);
        }
        return totalTokens;
    }

    private CompressionAttemptOutcome tryCompressHistory(
            RunEntity run,
            LlmCompressionPolicyVersionEntity policy,
            BudgetSpec budget,
            SessionContextSummaryEntity parentSummary,
            List<ConversationMessageEntity> history,
            int splitIdx,
            Map<String, List<RunToolCallEntity>> callsByRunId) {
        try {
            List<ConversationMessageEntity> toCompress = history.subList(0, splitIdx);
            long coveredSeq = toCompress.get(toCompress.size() - 1).getSequence();
            RuntimeModelProfile compRuntime = modelProfileService.resolveRuntimeCredentials(
                    policy.getCompressionModelProfileId());
            int targetSummaryTokens = resolveTargetSummaryTokens(budget.summaryBudgetTokens(), compRuntime);
            String sysText = buildCompressionSystemText(
                    run.getCompressionPromptVersionId(),
                    "请将以下历史对话压缩为简洁准确的状态摘要，保留关键事实、决策与待办。",
                    targetSummaryTokens);
            String wrappedTranscript = transcriptSupport.buildHistoryCompressionTranscript(
                    parentSummary, toCompress, callsByRunId);
            if (exceedsCompressionWindow(compRuntime, sysText, wrappedTranscript, run.getId(), "context_compression")) {
                return null;
            }
            CompleteResult compResult = invokeCompressionModel(compRuntime, sysText, wrappedTranscript,
                    targetSummaryTokens);
            if (compResult.content() == null || compResult.content().isBlank()) {
                return null;
            }
            SessionContextSummaryEntity summary = persistSummary(
                    run, policy, parentSummary, coveredSeq, compResult.content().strip());
            return new CompressionAttemptOutcome(
                    summary, extractInputTokens(compResult), extractOutputTokens(compResult));
        } catch (LlmClientException lce) {
            if ("llm_interrupted".equals(lce.getErrorCode()) || Thread.currentThread().isInterrupted()) {
                throw lce;
            }
            log.warn("context_compression_failed run_id={} err={}", run.getId(), lce.getMessage());
            return null;
        } catch (Exception e) {
            if (Thread.currentThread().isInterrupted()) {
                throw new LlmClientException("llm_interrupted", 0, "Context compression interrupted", e);
            }
            log.warn("context_compression_failed run_id={} err={}", run.getId(), e.getMessage());
            return null;
        }
    }

    Optional<MidRunSummaryResult> summarizeMidRunTrajectory(
            RunEntity run,
            LlmCompressionPolicyVersionEntity policy,
            String previousSummary,
            List<ChatMessage> toSummarize,
            int summaryBudget) {
        if (run == null || policy == null || toSummarize == null || toSummarize.isEmpty()) {
            return Optional.empty();
        }
        try {
            RuntimeModelProfile compRuntime = modelProfileService.resolveRuntimeCredentials(
                    policy.getCompressionModelProfileId());
            int targetSummaryTokens = resolveTargetSummaryTokens(summaryBudget, compRuntime);
            String sysText = buildCompressionSystemText(
                    run.getCompressionPromptVersionId(),
                    "请将以下执行轨迹压缩为简洁准确的状态摘要，保留关键发现、已执行变更与待办。",
                    targetSummaryTokens);
            String wrappedTranscript = RunContextTranscriptSupport.buildMidRunTranscript(previousSummary, toSummarize);
            if (exceedsCompressionWindow(compRuntime, sysText, wrappedTranscript, run.getId(), "mid_run_compression")) {
                return Optional.empty();
            }
            CompleteResult compResult = invokeCompressionModel(compRuntime, sysText, wrappedTranscript,
                    targetSummaryTokens);
            if (compResult.content() == null || compResult.content().isBlank()) {
                return Optional.empty();
            }
            return Optional.of(new MidRunSummaryResult(
                    compResult.content().strip(), extractInputTokens(compResult), extractOutputTokens(compResult)));
        } catch (LlmClientException lce) {
            if ("llm_interrupted".equals(lce.getErrorCode()) || Thread.currentThread().isInterrupted()) {
                throw lce;
            }
            log.warn("mid_run_compression_failed run_id={} err={}", run.getId(), lce.getMessage());
            return Optional.empty();
        } catch (Exception e) {
            if (Thread.currentThread().isInterrupted()) {
                throw new LlmClientException("llm_interrupted", 0, "Mid-run context compression interrupted", e);
            }
            log.warn("mid_run_compression_failed run_id={} err={}", run.getId(), e.getMessage());
            return Optional.empty();
        }
    }

    private int resolveTargetSummaryTokens(int summaryBudget, RuntimeModelProfile compRuntime) {
        return Math.max(1, Math.min(summaryBudget, Math.max(1, compRuntime.maxOutputTokens())));
    }

    private String buildCompressionSystemText(
            String compressionPromptVersionId, String defaultPrompt, int targetSummaryTokens) {
        SystemPromptVersionEntity compPrompt = systemPromptVersionMapper.selectByIdAndKind(
                compressionPromptVersionId, SystemPromptKind.COMPRESSION);
        String baseSysText = compPrompt != null && compPrompt.getContent() != null
                ? compPrompt.getContent().strip()
                : defaultPrompt;
        return baseSysText
                + RunContextAssembler.UNIFIED_SUMMARY_TEMPLATE
                + RunContextAssembler.COMPRESSION_FACT_RETENTION_NOTICE
                + RunContextAssembler.COMPRESSION_SAFETY_NOTICE
                + "\n\n输出长度约束：请将摘要严格控制在约 "
                + targetSummaryTokens
                + " Token 以内。";
    }

    private boolean exceedsCompressionWindow(
            RuntimeModelProfile compRuntime,
            String sysText,
            String wrappedTranscript,
            String runId,
            String logPrefix) {
        int compUsableWindow = ContextBudgetCalculator.computeUsableInputWindow(compRuntime);
        String enc = compRuntime.tokenizerEncoding().value();
        int compInputTokens = tokenCounter.countMessageTokens("system", sysText, enc)
                + tokenCounter.countMessageTokens("user", wrappedTranscript, enc);
        if (compInputTokens > compUsableWindow) {
            log.warn(
                    "{}_skipped_comp_window_exceeded run_id={} comp_input_tokens={} comp_usable_window={}",
                    logPrefix, runId, compInputTokens, compUsableWindow);
            return true;
        }
        return false;
    }

    private CompleteResult invokeCompressionModel(
            RuntimeModelProfile compRuntime,
            String sysText,
            String wrappedTranscript,
            int targetSummaryTokens) {
        return llmClient.complete(
                compRuntime,
                new ChatCompletionRequest(
                        List.of(
                                ChatMessage.ofText("system", sysText),
                                ChatMessage.ofText("user", wrappedTranscript)),
                        null, null, targetSummaryTokens, 0.1, compRuntime.requestTimeoutSeconds()));
    }

    private SessionContextSummaryEntity persistSummary(
            RunEntity run,
            LlmCompressionPolicyVersionEntity policy,
            SessionContextSummaryEntity parentSummary,
            long coveredSeq,
            String content) {
        SessionContextSummaryEntity summary = new SessionContextSummaryEntity();
        summary.setId(Ids.newId("ctxsum"));
        summary.setSessionId(run.getSessionId());
        summary.setOwnerId(run.getOwnerId());
        summary.setCoveredThroughSequence(coveredSeq);
        summary.setParentSummaryId(parentSummary != null ? parentSummary.getId() : null);
        summary.setContent(content);
        summary.setRunId(run.getId());
        summary.setExecutionEpoch(run.getExecutionEpoch() != null ? run.getExecutionEpoch() : 1L);
        summary.setIdempotencyKey(Ids.newId("cmpop"));
        summary.setPolicyVersionId(policy.getId());
        summary.setCompressionModelProfileId(policy.getCompressionModelProfileId());
        summary.setCompressionPromptVersionId(run.getCompressionPromptVersionId());
        summary.setCreatedAt(clock.instant());
        summaryMapper.insert(summary);
        return summary;
    }

    private static int extractInputTokens(CompleteResult result) {
        return result.usage() != null && result.usage().inputTokens() != null ? result.usage().inputTokens() : 0;
    }

    private static int extractOutputTokens(CompleteResult result) {
        return result.usage() != null && result.usage().outputTokens() != null ? result.usage().outputTokens() : 0;
    }

    private static boolean needsReferenceContextAck(List<ConversationMessageEntity> history) {
        return history == null || history.isEmpty() || history.get(0).getRole() != ConversationMessageRole.ASSISTANT;
    }

    private static int findLatestUserIndex(List<ConversationMessageEntity> history) {
        if (history == null || history.isEmpty()) {
            return -1;
        }
        for (int i = history.size() - 1; i >= 0; i--) {
            if (history.get(i).getRole() == ConversationMessageRole.USER) {
                return i;
            }
        }
        return -1;
    }

    private static int findNextUserTurnDropCount(List<ConversationMessageEntity> history, int minKeepIdx) {
        if (history == null || history.size() <= 1 || minKeepIdx <= 0) {
            return 0;
        }
        for (int i = 1; i <= minKeepIdx; i++) {
            if (history.get(i).getRole() == ConversationMessageRole.USER) {
                return i;
            }
        }
        return minKeepIdx;
    }
}
