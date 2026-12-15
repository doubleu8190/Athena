package com.athena.run.worker;

import com.athena.common.Ids;
import com.athena.config.properties.LlmProperties;
import com.athena.llm.client.OpenAiStreamingClient;
import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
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
import com.athena.run.entity.SessionContextEpisodeEntity;
import com.athena.run.entity.SessionContextLedgerEntity;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.mapper.SessionContextEpisodeMapper;
import com.athena.run.mapper.SessionContextLedgerMapper;
import com.athena.run.worker.ContextBudgetCalculator.BudgetSpec;
import com.athena.run.worker.RunContextAssembler.CompressionEventListener;
import com.athena.run.worker.RunExecutionOptions.PromptOptions;
import com.athena.run.worker.compression.CompressionModels;
import com.athena.run.worker.compression.CompressionModels.EpisodePayload;
import com.athena.run.worker.compression.CompressionModels.WorkingStateLedger;
import com.athena.run.worker.compression.ContextEpisodeEngine;
import com.athena.run.worker.compression.ContextEpisodeEngine.CompressionBatchResult;
import com.athena.run.worker.compression.ContextEpisodeEngine.CompressionStats;
import com.athena.run.worker.compression.ContextEpisodeEngine.FoldOutcome;
import com.athena.run.worker.compression.ContextEpisodeEngine.TurnSlice;
import com.athena.run.worker.compression.ToolOutputIngressSupport;
import com.athena.session.entity.SessionEntity;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Run 跨轮次上下文压缩与 Append-Only 四段装配辅助组件：
 * 基于 Ledger + L0/L1 Episodes 双表、recentBudgetTokens 原文保留、双水位迟滞与 4 级硬上限守卫。
 */
final class RunContextCompressionSupport {

    private static final String OFFLOADED_EPISODE_PREFIX = "[已卸载正文 | ";

    private final ConversationMessageMapper conversationMessageMapper;
    private final SessionContextLedgerMapper ledgerMapper;
    private final SessionContextEpisodeMapper episodeMapper;
    private final ModelProfileService modelProfileService;
    private final TokenCounter tokenCounter;
    private final OpenAiStreamingClient llmClient;
    private final Clock clock;
    private final MemoryService memoryService;
    private final RunPromptContextSupport promptSupport;
    private final RunContextTranscriptSupport transcriptSupport;
    private final LlmProperties llmProperties;
    private final TransactionTemplate transactionTemplate;

    RunContextCompressionSupport(
            ConversationMessageMapper conversationMessageMapper,
            ExecutionMessageMapper executionMessageMapper,
            RunToolCallMapper runToolCallMapper,
            SessionContextLedgerMapper ledgerMapper,
            SessionContextEpisodeMapper episodeMapper,
            ModelProfileService modelProfileService,
            TokenCounter tokenCounter,
            OpenAiStreamingClient llmClient,
            Clock clock,
            MemoryService memoryService,
            RunPromptContextSupport promptSupport,
            LlmProperties llmProperties,
            TransactionTemplate transactionTemplate) {
        this.conversationMessageMapper = conversationMessageMapper;
        this.ledgerMapper = ledgerMapper;
        this.episodeMapper = episodeMapper;
        this.modelProfileService = modelProfileService;
        this.tokenCounter = tokenCounter;
        this.llmClient = llmClient;
        this.clock = clock;
        this.memoryService = memoryService;
        this.promptSupport = promptSupport;
        this.transcriptSupport = new RunContextTranscriptSupport(executionMessageMapper, runToolCallMapper);
        this.llmProperties = llmProperties != null ? llmProperties : new LlmProperties();
        this.transactionTemplate = transactionTemplate;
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
        SessionContextLedgerEntity latestLedgerEntity = ledgerMapper.selectLatestBySessionId(sessionId);
        WorkingStateLedger ledger = latestLedgerEntity != null
                ? CompressionModels.fromLedgerJson(latestLedgerEntity.getLedgerJson())
                : WorkingStateLedger.empty();
        List<SessionContextEpisodeEntity> activeEpisodes = loadActiveEpisodes(sessionId, latestLedgerEntity);
        long afterSeq = latestLedgerEntity != null && latestLedgerEntity.getCoveredThroughSequence() != null
                ? latestLedgerEntity.getCoveredThroughSequence()
                : 0L;

        List<ConversationMessageEntity> history = loadMainHistory(sessionId, afterSeq, run.getContextCutoffSequence());
        ProjectEntity activeProject = promptSupport.resolveActiveProject(session);
        String pinnedMemoryContext = loadPinnedMemorySection(run, activeProject);
        Map<String, List<RunToolCallEntity>> callsByRunId = transcriptSupport.loadToolCallsByRunId(history);

        String encoding = resolveEncoding(runtime);
        int toolsTokens = ContextBudgetCalculator.countToolsTokens(tools, tokenCounter, encoding);
        LlmCompressionPolicyVersionEntity policy = modelProfileService
                .getCompressionPolicyEntity(run.getCompressionPolicyVersionId());
        BudgetSpec budget = ContextBudgetCalculator.computeBudget(runtime, policy, llmProperties);
        CompressionEventListener listener = eventListener != null ? eventListener : CompressionEventListener.NOOP;

        WorkingState working = new WorkingState(
                latestLedgerEntity, ledger, new ArrayList<>(activeEpisodes),
                partitionIntoTurns(history), new HashMap<>(), null);
        working.referenceText = renderRef(run, session, working, pinnedMemoryContext, options);
        int totalTokens = countContextTokens(systemPrompt, working, callsByRunId, toolsTokens, encoding);

        if (policy != null && working.turns.size() > 1 && totalTokens > budget.effectiveTriggerTokens()) {
            totalTokens = compressToTargetLevel(
                    run, session, systemPrompt, options, pinnedMemoryContext, callsByRunId,
                    toolsTokens, encoding, policy, budget, listener, working, totalTokens);
        }

        if (totalTokens > budget.hardInputLimitTokens()) {
            applyHardLimitGuard(
                    run, session, systemPrompt, options, pinnedMemoryContext, callsByRunId,
                    toolsTokens, encoding, policy, budget, listener, working, totalTokens);
        }

        return assembleAppendOnlyMessages(systemPrompt, working, callsByRunId);
    }

    private int compressToTargetLevel(
            RunEntity run,
            SessionEntity session,
            String systemPrompt,
            PromptOptions options,
            String pinnedMemoryContext,
            Map<String, List<RunToolCallEntity>> callsByRunId,
            int toolsTokens,
            String encoding,
            LlmCompressionPolicyVersionEntity policy,
            BudgetSpec budget,
            CompressionEventListener listener,
            WorkingState working,
            int tokensBefore) {
        long startMs = System.currentTimeMillis();
        listener.onCompressionStarted("cross_turn", "episode_v2", tokensBefore, budget.effectiveTriggerTokens());

        RuntimeModelProfile compProfile = modelProfileService.resolveRuntimeCredentials(
                policy.getCompressionModelProfileId());
        int keepStartTurnIdx = computeRecentKeepStartTurnIndex(working.turns, callsByRunId, budget.recentBudgetTokens(), encoding);
        if (keepStartTurnIdx <= 0) {
            keepStartTurnIdx = Math.max(1, working.turns.size() - 1);
        }

        List<SessionContextEpisodeEntity> newlyCreated = new ArrayList<>();
        List<String> foldedChildIds = new ArrayList<>();
        Map<String, String> foldedIntoByChild = new HashMap<>();
        CompressionStats stats = CompressionStats.empty();
        Instant now = clock.instant();

        int currentTokens = tokensBefore;
        while (currentTokens > budget.effectiveTargetTokens() && working.turns.size() > 1) {
            int slideCount = Math.max(1, Math.min(keepStartTurnIdx, working.turns.size() - 1));
            List<List<ConversationMessageEntity>> toSlide = new ArrayList<>(working.turns.subList(0, slideCount));
            List<TurnSlice> slices = transcriptSupport.buildTurnSlices(toSlide, callsByRunId, tokenCounter, encoding);

            CompressionBatchResult batchRes = ContextEpisodeEngine.compressCrossTurn(
                    run.getSessionId(), run.getOwnerId(), run.getId(),
                    working.ledger, slices, compProfile, llmProperties, tokenCounter, llmClient, now);
            working.ledger = batchRes.updatedLedger();
            working.activeEpisodes.addAll(batchRes.createdEpisodes());
            newlyCreated.addAll(batchRes.createdEpisodes());
            stats = stats.merge(batchRes.stats());

            working.turns = new ArrayList<>(working.turns.subList(slideCount, working.turns.size()));
            keepStartTurnIdx = 1;

            Optional<FoldOutcome> foldOpt = ContextEpisodeEngine.foldOldestEpisodesIfNeeded(
                    run.getSessionId(), run.getOwnerId(), run.getId(),
                    working.activeEpisodes, budget.summaryBudgetTokens(), false,
                    compProfile, llmProperties, tokenCounter, llmClient, now);
            if (foldOpt.isPresent()) {
                applyFoldToWorking(working, foldOpt.get(), newlyCreated, foldedChildIds, foldedIntoByChild);
                stats = stats.merge(foldOpt.get().stats());
            }

            working.referenceText = renderRef(run, session, working, pinnedMemoryContext, options);
            currentTokens = countContextTokens(systemPrompt, working, callsByRunId, toolsTokens, encoding);
        }

        if (!newlyCreated.isEmpty()) {
            SessionContextLedgerEntity savedLedger = commitCompressionTransaction(
                    run, policy, working, newlyCreated, foldedChildIds, foldedIntoByChild, encoding, now);
            working.latestLedgerEntity = savedLedger;
        }

        long durationMs = Math.max(0L, System.currentTimeMillis() - startMs);
        boolean fallbackUsed = stats.extractiveFallbackCount() > 0;
        RunContextAssembler.logCompressionEvent(
                run, "cross_turn", "episode_v2", tokensBefore, currentTokens,
                budget, durationMs, fallbackUsed,
                stats.compPromptTokens(), stats.compCompletionTokens(), stats, 0);
        listener.onCompressionCompleted("cross_turn", "episode_v2", tokensBefore, currentTokens, durationMs, fallbackUsed);
        return currentTokens;
    }

    private void applyHardLimitGuard(
            RunEntity run,
            SessionEntity session,
            String systemPrompt,
            PromptOptions options,
            String pinnedMemoryContext,
            Map<String, List<RunToolCallEntity>> callsByRunId,
            int toolsTokens,
            String encoding,
            LlmCompressionPolicyVersionEntity policy,
            BudgetSpec budget,
            CompressionEventListener listener,
            WorkingState working,
            int tokensBefore) {
        long startMs = System.currentTimeMillis();
        RuntimeModelProfile compProfile = policy != null
                ? modelProfileService.resolveRuntimeCredentials(policy.getCompressionModelProfileId())
                : null;
        CompressionStats[] guardStats = {CompressionStats.empty()};

        int guardLevel = ContextEpisodeEngine.enforceHardLimitGuard(
                () -> countContextTokens(systemPrompt, working, callsByRunId, toolsTokens, encoding),
                budget.hardInputLimitTokens(),
                () -> {
                    if (compProfile == null) {
                        return false;
                    }
                    Optional<FoldOutcome> fold = ContextEpisodeEngine.foldOldestEpisodesIfNeeded(
                            run.getSessionId(), run.getOwnerId(), run.getId(),
                            working.activeEpisodes, budget.summaryBudgetTokens(), true,
                            compProfile, llmProperties, tokenCounter, llmClient, clock.instant());
                    if (fold.isEmpty()) {
                        return false;
                    }
                    List<SessionContextEpisodeEntity> created = new ArrayList<>();
                    List<String> foldedIds = new ArrayList<>();
                    Map<String, String> foldedMap = new HashMap<>();
                    applyFoldToWorking(working, fold.get(), created, foldedIds, foldedMap);
                    working.latestLedgerEntity = commitCompressionTransaction(
                            run, policy, working, created, foldedIds, foldedMap, encoding, clock.instant());
                    guardStats[0] = guardStats[0].merge(fold.get().stats());
                    working.referenceText = renderRef(run, session, working, pinnedMemoryContext, options);
                    return true;
                },
                () -> {
                    if (working.turns.size() <= 1) {
                        return false;
                    }
                    working.turns.remove(0);
                    working.omissionNotice = RunContextAssembler.HISTORY_FALLBACK_OMISSION_NOTICE;
                    working.referenceText = renderRef(run, session, working, pinnedMemoryContext, options);
                    return true;
                },
                () -> offloadOldestEpisodeBody(run, session, pinnedMemoryContext, options, working),
                () -> truncateLargestKeptMessage(working, callsByRunId));

        int tokensAfter = countContextTokens(systemPrompt, working, callsByRunId, toolsTokens, encoding);
        long durationMs = Math.max(0L, System.currentTimeMillis() - startMs);
        RunContextAssembler.logCompressionEvent(
                run, "cross_turn", "hard_limit_guard", tokensBefore, tokensAfter,
                budget, durationMs, true,
                guardStats[0].compPromptTokens(), guardStats[0].compCompletionTokens(),
                guardStats[0], guardLevel);
        listener.onCompressionCompleted("cross_turn", "hard_limit_guard", tokensBefore, tokensAfter, durationMs, true);
    }

    private boolean offloadOldestEpisodeBody(
            RunEntity run, SessionEntity session, String pinnedMemory, PromptOptions options, WorkingState working) {
        for (int i = 0; i < working.activeEpisodes.size(); i++) {
            SessionContextEpisodeEntity ep = working.activeEpisodes.get(i);
            EpisodePayload payload = CompressionModels.fromEpisodePayloadJson(ep.getPayloadJson());
            if (payload.summary().startsWith(OFFLOADED_EPISODE_PREFIX)) {
                continue;
            }
            if (!payload.facts().isEmpty() || payload.summary().length() > 80) {
                String stubSummary = OFFLOADED_EPISODE_PREFIX + "id:" + ep.getId() + " | seq:" + ep.getStartSeq() + ".." + ep.getEndSeq()
                        + " | 如需回查请调用 search_session_history(start_seq=" + ep.getStartSeq() + ", end_seq=" + ep.getEndSeq() + ")]";
                SessionContextEpisodeEntity stub = new SessionContextEpisodeEntity();
                stub.setId(ep.getId());
                stub.setLevel(ep.getLevel());
                stub.setStartSeq(ep.getStartSeq());
                stub.setEndSeq(ep.getEndSeq());
                stub.setChildEpisodeIds(ep.getChildEpisodeIds());
                stub.setPayloadJson(CompressionModels.toJsonNode(
                        new EpisodePayload(stubSummary, List.of(), payload.toolIndex(), payload.evidenceRefs())));
                working.activeEpisodes.set(i, stub);
                working.referenceText = renderRef(run, session, working, pinnedMemory, options);
                return true;
            }
        }
        return false;
    }

    private boolean truncateLargestKeptMessage(
            WorkingState working, Map<String, List<RunToolCallEntity>> callsByRunId) {
        ConversationMessageEntity largest = null;
        int maxLen = 400;
        for (List<ConversationMessageEntity> turn : working.turns) {
            for (ConversationMessageEntity msg : turn) {
                String text = working.truncatedOverrides.getOrDefault(
                        msg.getId(), RunContextTranscriptSupport.formatHistoryMessageText(msg, callsByRunId));
                if (text.length() > maxLen) {
                    maxLen = text.length();
                    largest = msg;
                }
            }
        }
        if (largest == null) {
            return false;
        }
        String current = working.truncatedOverrides.getOrDefault(
                largest.getId(), RunContextTranscriptSupport.formatHistoryMessageText(largest, callsByRunId));
        int nextLimit = Math.max(200, current.length() / 2);
        working.truncatedOverrides.put(
                largest.getId(), ToolOutputIngressSupport.truncateForContext(null, current, nextLimit, true));
        return true;
    }

    private void applyFoldToWorking(
            WorkingState working,
            FoldOutcome fold,
            List<SessionContextEpisodeEntity> newlyCreated,
            List<String> foldedChildIds,
            Map<String, String> foldedIntoByChild) {
        SessionContextEpisodeEntity l1 = fold.foldedEpisode();
        newlyCreated.add(l1);
        for (String cid : fold.foldedChildIds()) {
            foldedChildIds.add(cid);
            foldedIntoByChild.put(cid, l1.getId());
        }
        int insertIdx = -1;
        for (int i = 0; i < working.activeEpisodes.size(); i++) {
            if (fold.foldedChildIds().contains(working.activeEpisodes.get(i).getId())) {
                insertIdx = i;
                break;
            }
        }
        working.activeEpisodes.removeIf(ep -> fold.foldedChildIds().contains(ep.getId()));
        if (insertIdx < 0 || insertIdx > working.activeEpisodes.size()) {
            insertIdx = working.activeEpisodes.size();
        }
        working.activeEpisodes.add(insertIdx, l1);
    }

    /** 短事务原子提交：写入新 L0/L1 分块、更新旧 L0 折叠血缘并写入新 Ledger 版本（事务内零 LLM HTTP 调用）。 */
    private SessionContextLedgerEntity commitCompressionTransaction(
            RunEntity run,
            LlmCompressionPolicyVersionEntity policy,
            WorkingState working,
            List<SessionContextEpisodeEntity> newlyCreated,
            List<String> foldedChildIds,
            Map<String, String> foldedIntoByChild,
            String encoding,
            Instant now) {
        List<String> activeIds = working.activeEpisodes.stream().map(SessionContextEpisodeEntity::getId).toList();
        SessionContextLedgerEntity ledgerEntity = new SessionContextLedgerEntity();
        ledgerEntity.setId(Ids.newId("ctxldg"));
        ledgerEntity.setSessionId(run.getSessionId());
        ledgerEntity.setOwnerId(run.getOwnerId());
        ledgerEntity.setCoveredThroughSequence(Math.max(1L, working.ledger.coveredThroughSequence()));
        ledgerEntity.setParentLedgerId(working.latestLedgerEntity != null ? working.latestLedgerEntity.getId() : null);
        ledgerEntity.setLedgerJson(CompressionModels.toJsonNode(working.ledger));
        ledgerEntity.setActiveEpisodeIds(activeIds);
        ledgerEntity.setTokenCount(Math.max(0, tokenCounter.countTokens(ledgerEntity.getLedgerJson().toString(), encoding)));
        ledgerEntity.setRunId(run.getId());
        ledgerEntity.setIdempotencyKey(Ids.newId("cmpop"));
        ledgerEntity.setPolicyVersionId(policy.getId());
        ledgerEntity.setCreatedAt(now);

        Runnable writeOp = () -> {
            for (SessionContextEpisodeEntity ep : newlyCreated) {
                episodeMapper.insert(ep);
            }
            if (!foldedChildIds.isEmpty()) {
                Map<String, List<String>> childrenByParent = new HashMap<>();
                for (String cid : foldedChildIds) {
                    String pid = foldedIntoByChild.get(cid);
                    if (pid != null) {
                        childrenByParent.computeIfAbsent(pid, k -> new ArrayList<>()).add(cid);
                    }
                }
                for (Map.Entry<String, List<String>> e : childrenByParent.entrySet()) {
                    episodeMapper.markFoldedInto(run.getSessionId(), e.getValue(), e.getKey());
                }
            }
            ledgerMapper.insert(ledgerEntity);
        };
        if (transactionTemplate != null) {
            transactionTemplate.executeWithoutResult(status -> writeOp.run());
        } else {
            writeOp.run();
        }
        return ledgerEntity;
    }

    private List<SessionContextEpisodeEntity> loadActiveEpisodes(
            String sessionId, SessionContextLedgerEntity latestLedger) {
        if (latestLedger == null || latestLedger.getActiveEpisodeIds() == null || latestLedger.getActiveEpisodeIds().isEmpty()) {
            return List.of();
        }
        List<SessionContextEpisodeEntity> rows = episodeMapper.selectBySessionAndIds(
                sessionId, latestLedger.getActiveEpisodeIds());
        return rows != null ? rows : List.of();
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

    /** 仅加载冻结基线 `<user_pinned_memories>`，取消瞬态 `<user_recalled_memories>` 自动注入。 */
    private String loadPinnedMemorySection(RunEntity run, ProjectEntity activeProject) {
        if (run.getOwnerId() == null) {
            return null;
        }
        MemoryService.MemoryPromptSections sections = memoryService.buildMemoryPromptSections(
                run.getOwnerId(),
                activeProject != null ? activeProject.getId() : null,
                null,
                run.getEvalTrialId());
        return sections != null ? sections.pinnedSection() : null;
    }

    private String renderRef(
            RunEntity run, SessionEntity session, WorkingState working, String pinnedMemory, PromptOptions options) {
        return promptSupport.buildReferenceContextMessageText(
                run, session, working.ledger, working.activeEpisodes, pinnedMemory, options, working.omissionNotice);
    }

    /** 按严格 4 段 Append-Only 顺序组装主对话消息：system -> 静态参考上下文 + ACK -> 近期完整轮次 -> 最新 user 提问。 */
    private List<ChatMessage> assembleAppendOnlyMessages(
            String systemPrompt, WorkingState working, Map<String, List<RunToolCallEntity>> callsByRunId) {
        List<ChatMessage> result = new ArrayList<>();
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            result.add(ChatMessage.ofText("system", systemPrompt));
        }
        List<ConversationMessageEntity> flat = flattenTurns(working.turns);
        if (working.referenceText != null && !working.referenceText.isBlank()) {
            result.add(ChatMessage.ofText("user", working.referenceText));
            if (needsReferenceContextAck(flat)) {
                result.add(ChatMessage.ofText("assistant", RunContextAssembler.REFERENCE_CONTEXT_ACK));
            }
        }
        for (ConversationMessageEntity m : flat) {
            String text = working.truncatedOverrides.getOrDefault(
                    m.getId(), RunContextTranscriptSupport.formatHistoryMessageText(m, callsByRunId));
            result.add(ChatMessage.ofText(m.getRole() != null ? m.getRole().value() : null, text));
        }
        return result;
    }

    private int countContextTokens(
            String systemPrompt,
            WorkingState working,
            Map<String, List<RunToolCallEntity>> callsByRunId,
            int toolsTokens,
            String encoding) {
        int total = toolsTokens + tokenCounter.countTokens(systemPrompt, encoding);
        List<ConversationMessageEntity> flat = flattenTurns(working.turns);
        if (working.referenceText != null && !working.referenceText.isBlank()) {
            total += tokenCounter.countMessageTokens("user", working.referenceText, encoding);
            if (needsReferenceContextAck(flat)) {
                total += tokenCounter.countMessageTokens("assistant", RunContextAssembler.REFERENCE_CONTEXT_ACK, encoding);
            }
        }
        for (ConversationMessageEntity m : flat) {
            String text = working.truncatedOverrides.getOrDefault(
                    m.getId(), RunContextTranscriptSupport.formatHistoryMessageText(m, callsByRunId));
            total += tokenCounter.countMessageTokens(m.getRole() != null ? m.getRole().value() : null, text, encoding);
        }
        return total;
    }

    /** 从倒数第二轮向前按 recentBudgetTokens 保留完整轮次，无条件保留最新 1 轮。 */
    private int computeRecentKeepStartTurnIndex(
            List<List<ConversationMessageEntity>> turns,
            Map<String, List<RunToolCallEntity>> callsByRunId,
            int recentBudgetTokens,
            String encoding) {
        if (turns.size() <= 1) {
            return 0;
        }
        int used = 0;
        int keepStart = turns.size() - 1;
        for (int i = turns.size() - 2; i >= 0; i--) {
            int turnTokens = countTurnTokens(turns.get(i), callsByRunId, encoding);
            if (used + turnTokens > recentBudgetTokens) {
                break;
            }
            used += turnTokens;
            keepStart = i;
        }
        return keepStart;
    }

    private int countTurnTokens(
            List<ConversationMessageEntity> turn, Map<String, List<RunToolCallEntity>> callsByRunId, String encoding) {
        int sum = 0;
        for (ConversationMessageEntity m : turn) {
            sum += tokenCounter.countMessageTokens(
                    m.getRole() != null ? m.getRole().value() : null,
                    RunContextTranscriptSupport.formatHistoryMessageText(m, callsByRunId),
                    encoding);
        }
        return sum;
    }

    private static List<List<ConversationMessageEntity>> partitionIntoTurns(List<ConversationMessageEntity> history) {
        List<List<ConversationMessageEntity>> turns = new ArrayList<>();
        if (history == null || history.isEmpty()) {
            return turns;
        }
        List<ConversationMessageEntity> current = new ArrayList<>();
        for (ConversationMessageEntity msg : history) {
            if (msg.getRole() == ConversationMessageRole.USER && !current.isEmpty()) {
                turns.add(current);
                current = new ArrayList<>();
            }
            current.add(msg);
        }
        if (!current.isEmpty()) {
            turns.add(current);
        }
        return turns;
    }

    private static List<ConversationMessageEntity> flattenTurns(List<List<ConversationMessageEntity>> turns) {
        List<ConversationMessageEntity> out = new ArrayList<>();
        for (List<ConversationMessageEntity> t : turns) {
            out.addAll(t);
        }
        return out;
    }

    private static String resolveEncoding(RuntimeModelProfile runtime) {
        return runtime != null && runtime.tokenizerEncoding() != null
                ? runtime.tokenizerEncoding().value()
                : TokenizerEncoding.O200K_BASE.value();
    }

    private static boolean needsReferenceContextAck(List<ConversationMessageEntity> history) {
        return history == null || history.isEmpty() || history.get(0).getRole() != ConversationMessageRole.ASSISTANT;
    }

    private static final class WorkingState {
        SessionContextLedgerEntity latestLedgerEntity;
        WorkingStateLedger ledger;
        List<SessionContextEpisodeEntity> activeEpisodes;
        List<List<ConversationMessageEntity>> turns;
        final Map<String, String> truncatedOverrides;
        String omissionNotice;
        String referenceText;

        WorkingState(
                SessionContextLedgerEntity latestLedgerEntity,
                WorkingStateLedger ledger,
                List<SessionContextEpisodeEntity> activeEpisodes,
                List<List<ConversationMessageEntity>> turns,
                Map<String, String> truncatedOverrides,
                String omissionNotice) {
            this.latestLedgerEntity = latestLedgerEntity;
            this.ledger = ledger;
            this.activeEpisodes = activeEpisodes;
            this.turns = turns;
            this.truncatedOverrides = truncatedOverrides;
            this.omissionNotice = omissionNotice;
        }
    }
}
