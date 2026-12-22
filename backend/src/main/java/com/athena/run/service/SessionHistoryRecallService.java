package com.athena.run.service;

import com.athena.config.properties.ToolProperties;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.entity.ExecutionMessageEntity;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.mapper.ExecutionMessageMapper;
import com.athena.message.model.MessageModels;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.entity.SessionContextEpisodeEntity;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.mapper.SessionContextEpisodeMapper;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.tool.runtime.SessionHistoryRecallPort;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/**
 * 会话历史与工具调用原值按需回查服务（仅限当前会话归属人访问，包含同会话子智能体执行记录）。
 * v2 扩展：支持按 startSeq/endSeq 展开原始对话消息、联合检索
 * session_context_episodes.payload_json，
 * 以及 getToolCallResult 关键词命中片段检索（最多 20 条，前后各 2 行上下文）。
 */
@Service
public class SessionHistoryRecallService implements SessionHistoryRecallPort {
    private static final Logger log = LoggerFactory.getLogger(SessionHistoryRecallService.class);
    private static final int MAX_ARGUMENTS_CHARS = 8000;
    private static final int SCAN_PAGE_SIZE = 100;
    static final int DEFAULT_MAX_SCAN_PAGES = 100;
    private static final int MAX_SNIPPET_CHARS = 300;
    private static final int MAX_TOOL_QUERY_MATCHES = 20;
    private static final int CONTEXT_LINES_AROUND = 2;
    private static final int MAX_QUERY_LINE_CHARS = 500;
    private static final int LONG_LINE_SNIPPET_CHARS = 400;

    public static final Set<String> RECALL_TOOL_IDENTIFIERS = Set.of(
            "builtin_session_history_search",
            "search_session_history",
            "builtin_tool_call_result_get",
            "get_tool_call_result");

    private record ToolCallMatch(String matchedIn, String snippet) {
    }

    private record MatchedToolCall(RunToolCallEntity call, ToolCallMatch match) {
    }

    private final SessionMapper sessionMapper;
    private final RunMapper runMapper;
    private final ConversationMessageMapper conversationMessageMapper;
    private final ExecutionMessageMapper executionMessageMapper;
    private final RunToolCallMapper runToolCallMapper;
    private final SessionContextEpisodeMapper episodeMapper;
    private final ToolProperties toolProperties;
    private final int maxScanPages;

    @Autowired
    public SessionHistoryRecallService(
            SessionMapper sessionMapper,
            RunMapper runMapper,
            ConversationMessageMapper conversationMessageMapper,
            ExecutionMessageMapper executionMessageMapper,
            RunToolCallMapper runToolCallMapper,
            @Nullable SessionContextEpisodeMapper episodeMapper,
            ToolProperties toolProperties) {
        this(
                sessionMapper,
                runMapper,
                conversationMessageMapper,
                executionMessageMapper,
                runToolCallMapper,
                episodeMapper,
                toolProperties,
                DEFAULT_MAX_SCAN_PAGES);
    }

    public SessionHistoryRecallService(
            SessionMapper sessionMapper,
            RunMapper runMapper,
            ConversationMessageMapper conversationMessageMapper,
            ExecutionMessageMapper executionMessageMapper,
            RunToolCallMapper runToolCallMapper,
            @Nullable SessionContextEpisodeMapper episodeMapper,
            ToolProperties toolProperties,
            int maxScanPages) {
        this.sessionMapper = sessionMapper;
        this.runMapper = runMapper;
        this.conversationMessageMapper = conversationMessageMapper;
        this.executionMessageMapper = executionMessageMapper;
        this.runToolCallMapper = runToolCallMapper;
        this.episodeMapper = episodeMapper;
        this.toolProperties = toolProperties != null ? toolProperties : ToolProperties.defaults();
        this.maxScanPages = Math.max(1, maxScanPages);
    }

    @Override
    public Map<String, Object> search(
            String sessionId, String ownerId, String query, String scope, int limit) {
        return search(sessionId, ownerId, query, scope, limit, null, null);
    }

    @Override
    public Map<String, Object> search(
            String sessionId,
            String ownerId,
            String query,
            String scope,
            int limit,
            Long startSeq,
            Long endSeq) {
        requireOwnedSession(sessionId, ownerId);
        String normalizedScope = normalizeScope(scope);
        int boundedLimit = Math.max(1, Math.min(limit, toolProperties.effectiveHistorySearchMaxLimit()));
        String normalizedQuery = query != null ? query.trim() : "";

        if (startSeq != null || endSeq != null) {
            return expandMessagesBySeqRange(sessionId, startSeq, endSeq, boundedLimit);
        }

        if (normalizedQuery.isEmpty()) {
            return listRecentHistory(sessionId, normalizedScope, boundedLimit);
        }

        return searchByKeyword(sessionId, normalizedScope, normalizedQuery, boundedLimit);
    }

    private Map<String, Object> searchByKeyword(
            String sessionId, String normalizedScope, String normalizedQuery, int boundedLimit) {
        String lowerQuery = normalizedQuery.toLowerCase(Locale.ROOT);
        int maxMatches = boundedLimit < Integer.MAX_VALUE ? boundedLimit + 1 : Integer.MAX_VALUE;
        boolean includeToolCalls =
                "all".equals(normalizedScope) || "tool_calls".equals(normalizedScope);
        boolean includeMessages = "all".equals(normalizedScope) || "messages".equals(normalizedScope);
        List<Map<String, Object>> matchedItems = new ArrayList<>();
        boolean scanTruncated = false;
        if (includeToolCalls) {
            List<MatchedToolCall> toolCallMatches = new ArrayList<>();
            scanTruncated = collectMatchedToolCalls(
                    sessionId, lowerQuery, maxMatches, toolCallMatches);
            appendMatchedToolCalls(sessionId, toolCallMatches, matchedItems);
        }
        if (includeMessages && matchedItems.size() < maxMatches) {
            scanTruncated |= collectMatchedMessages(
                    sessionId,
                    normalizedQuery,
                    lowerQuery,
                    maxMatches - matchedItems.size(),
                    matchedItems);
        }
        if (includeMessages && matchedItems.size() < maxMatches) {
            collectMatchedEpisodes(
                    sessionId, normalizedQuery, maxMatches - matchedItems.size(), matchedItems);
        }

        int totalMatched = matchedItems.size();
        List<Map<String, Object>> limited = totalMatched > boundedLimit
                ? matchedItems.subList(0, boundedLimit)
                : matchedItems;
        return buildSearchResponse(new ArrayList<>(limited), totalMatched, scanTruncated);
    }

    private Map<String, Object> expandMessagesBySeqRange(
            String sessionId, Long startSeq, Long endSeq, int boundedLimit) {
        long from = startSeq != null ? Math.max(1L, startSeq) : 1L;
        Long to = endSeq != null ? Math.max(from, endSeq) : null;
        if (startSeq != null && endSeq != null && startSeq > endSeq) {
            throw new DomainException(HttpStatus.BAD_REQUEST, "session_history_seq_range_invalid");
        }
        List<ConversationMessageEntity> rows = conversationMessageMapper.listCompletedAsc(
                sessionId, from, to, boundedLimit);
        long totalMatched = conversationMessageMapper.countCompleted(sessionId, from, to);
        List<Map<String, Object>> items = new ArrayList<>();
        if (rows != null) {
            for (ConversationMessageEntity msg : rows) {
                items.add(toMessageItem(msg, MessageModels.extractText(msg.getParts())));
            }
        }
        return buildSearchResponse(items, toIntCount(totalMatched));
    }

    private void collectMatchedEpisodes(
            String sessionId, String query, int limit, List<Map<String, Object>> matchedItems) {
        if (episodeMapper == null || query == null || query.isBlank()) {
            return;
        }
        List<SessionContextEpisodeEntity> episodes = episodeMapper.searchByPayloadKeyword(
                sessionId, query, Math.max(1, limit));
        if (episodes == null || episodes.isEmpty()) {
            return;
        }
        String lower = query.toLowerCase(Locale.ROOT);
        for (SessionContextEpisodeEntity ep : episodes) {
            String rawPayload = ep.getPayloadJson() != null ? ep.getPayloadJson().toString() : "";
            int idx = indexOfIgnoreCase(rawPayload, lower);
            String snippet = idx >= 0
                    ? extractSnippetAround(rawPayload, idx, query.length(), MAX_SNIPPET_CHARS)
                    : truncate(rawPayload, MAX_SNIPPET_CHARS);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("kind", "episode");
            item.put("episode_id", ep.getId());
            item.put("level", ep.getLevel());
            item.put("start_seq", ep.getStartSeq());
            item.put("end_seq", ep.getEndSeq());
            item.put("verification_status", ep.getVerificationStatus());
            item.put("snippet", snippet);
            matchedItems.add(item);
        }
    }

    private Map<String, Object> listRecentHistory(
            String sessionId, String normalizedScope, int boundedLimit) {
        if ("messages".equals(normalizedScope)) {
            List<ConversationMessageEntity> recentMsgs = conversationMessageMapper.listCompletedDesc(
                    sessionId, null, boundedLimit);
            List<Map<String, Object>> items = new ArrayList<>();
            if (recentMsgs != null) {
                for (ConversationMessageEntity msg : recentMsgs) {
                    items.add(toMessageItem(
                            msg,
                            truncate(MessageModels.extractText(msg.getParts()), MAX_SNIPPET_CHARS)));
                }
            }
            long totalMatched = conversationMessageMapper.countCompleted(sessionId, null, null);
            return buildSearchResponse(items, toIntCount(totalMatched));
        }
        List<RunToolCallEntity> toolCalls = runToolCallMapper.listSessionCallsForRecall(
                sessionId, RECALL_TOOL_IDENTIFIERS, null, null, null, boundedLimit);
        List<Map<String, Object>> items = new ArrayList<>();
        if (toolCalls != null) {
            Set<String> subagentRunIds = loadSubagentRunIds(sessionId, runIdsOf(toolCalls));
            for (RunToolCallEntity call : toolCalls) {
                items.add(toToolCallListItem(call, subagentRunIds.contains(call.getRunId())));
            }
        }
        long totalMatched = runToolCallMapper.countSessionCallsForRecall(sessionId, RECALL_TOOL_IDENTIFIERS);
        return buildSearchResponse(items, toIntCount(totalMatched));
    }

    private boolean collectMatchedToolCalls(
            String sessionId, String lowerQuery, int maxMatches, List<MatchedToolCall> matches) {
        Instant cursorApprovalRequestedAt = null;
        Long cursorOrdinal = null;
        String cursorId = null;
        for (int pagesScanned = 0; pagesScanned < maxScanPages && matches.size() < maxMatches;
                pagesScanned++) {
            List<RunToolCallEntity> page = runToolCallMapper.listSessionCallsForRecall(
                    sessionId,
                    RECALL_TOOL_IDENTIFIERS,
                    cursorApprovalRequestedAt,
                    cursorOrdinal,
                    cursorId,
                    SCAN_PAGE_SIZE);
            if (page == null || page.isEmpty()) {
                return false;
            }
            Map<String, ExecutionMessageEntity> pageMessages = loadExecutionMessages(page);
            for (RunToolCallEntity call : page) {
                ToolCallMatch match = matchToolCall(call, lowerQuery, pageMessages);
                if (match != null) {
                    matches.add(new MatchedToolCall(call, match));
                    if (matches.size() >= maxMatches) {
                        return false;
                    }
                }
            }
            if (page.size() < SCAN_PAGE_SIZE) {
                return false;
            }
            RunToolCallEntity last = page.get(page.size() - 1);
            cursorApprovalRequestedAt = last.getApprovalRequestedAt();
            cursorOrdinal = last.getOrdinal();
            cursorId = last.getId();
            if (pagesScanned + 1 >= maxScanPages) {
                log.warn(
                        "session_history_recall_scan_limit_reached session_id={} scan=tool_calls max_pages={}",
                        sessionId,
                        maxScanPages);
                return true;
            }
        }
        return false;
    }

    private void appendMatchedToolCalls(
            String sessionId,
            List<MatchedToolCall> toolCallMatches,
            List<Map<String, Object>> matchedItems) {
        if (toolCallMatches.isEmpty()) {
            return;
        }
        List<RunToolCallEntity> calls = new ArrayList<>(toolCallMatches.size());
        for (MatchedToolCall toolCallMatch : toolCallMatches) {
            calls.add(toolCallMatch.call());
        }
        Set<String> subagentRunIds = loadSubagentRunIds(sessionId, runIdsOf(calls));
        for (MatchedToolCall toolCallMatch : toolCallMatches) {
            matchedItems.add(toMatchedToolCallItem(
                    toolCallMatch.call(),
                    subagentRunIds.contains(toolCallMatch.call().getRunId()),
                    toolCallMatch.match().matchedIn(),
                    toolCallMatch.match().snippet()));
        }
    }

    private Map<String, ExecutionMessageEntity> loadExecutionMessages(
            List<RunToolCallEntity> calls) {
        Set<String> messageIds = new HashSet<>();
        for (RunToolCallEntity call : calls) {
            if (call == null) {
                continue;
            }
            addMessageId(messageIds, call.getResultMessageId());
            addMessageId(messageIds, call.getCallMessageId());
        }
        if (messageIds.isEmpty()) {
            return Map.of();
        }
        List<ExecutionMessageEntity> messages = executionMessageMapper.selectByIds(messageIds);
        if (messages == null || messages.isEmpty()) {
            return Map.of();
        }
        Map<String, ExecutionMessageEntity> byId = new HashMap<>();
        for (ExecutionMessageEntity message : messages) {
            if (message != null && message.getId() != null) {
                byId.put(message.getId(), message);
            }
        }
        return byId;
    }

    private static void addMessageId(Set<String> messageIds, String messageId) {
        if (messageId != null && !messageId.isBlank()) {
            messageIds.add(messageId);
        }
    }

    private boolean collectMatchedMessages(
            String sessionId,
            String normalizedQuery,
            String lowerQuery,
            int maxNewMatches,
            List<Map<String, Object>> matchedItems) {
        Long beforeSequence = null;
        int added = 0;
        for (int pagesScanned = 0; pagesScanned < maxScanPages && added < maxNewMatches;
                pagesScanned++) {
            List<ConversationMessageEntity> page = conversationMessageMapper.listCompletedDesc(
                    sessionId, beforeSequence, SCAN_PAGE_SIZE);
            if (page == null || page.isEmpty()) {
                return false;
            }
            for (ConversationMessageEntity msg : page) {
                String text = MessageModels.extractText(msg.getParts());
                int idx = indexOfIgnoreCase(text, lowerQuery);
                if (idx >= 0) {
                    matchedItems.add(toMessageItem(
                            msg,
                            extractSnippetAround(text, idx, normalizedQuery.length(), MAX_SNIPPET_CHARS)));
                    added++;
                    if (added >= maxNewMatches) {
                        return false;
                    }
                }
            }
            if (page.size() < SCAN_PAGE_SIZE) {
                return false;
            }
            beforeSequence = page.get(page.size() - 1).getSequence();
            if (pagesScanned + 1 >= maxScanPages) {
                log.warn(
                        "session_history_recall_scan_limit_reached session_id={} scan=messages max_pages={}",
                        sessionId,
                        maxScanPages);
                return true;
            }
        }
        return false;
    }

    public Map<String, Object> getToolCallResult(
            String sessionId, String ownerId, String toolCallId,
            boolean includeArguments, int offset, int length) {
        return getToolCallResult(sessionId, ownerId, toolCallId, "result", includeArguments, offset, length, null);
    }

    @Override
    public Map<String, Object> getToolCallResult(
            String sessionId, String ownerId, String toolCallId,
            String part, boolean includeArguments, int offset, int length) {
        return getToolCallResult(sessionId, ownerId, toolCallId, part, includeArguments, offset, length, null);
    }

    @Override
    public Map<String, Object> getToolCallResult(
            String sessionId, String ownerId, String toolCallId, String part,
            boolean includeArguments, int offset, int length, String query) {
        requireOwnedSession(sessionId, ownerId);
        String normalizedPart = normalizePart(part);
        RunToolCallEntity call = findRequiredToolCall(sessionId, toolCallId);
        Map<String, Object> data = buildToolCallBasePayload(call, normalizedPart);

        if (query != null && !query.isBlank()) {
            String targetText = "arguments".equals(normalizedPart) ? resolveArgumentsJson(call)
                    : loadRawResultText(call);
            appendQueryMatches(data, targetText, query.trim());
            return data;
        }

        int boundedOffset = Math.max(0, offset);
        int boundedLength = Math.max(1, Math.min(length, toolProperties.effectiveToolCallResultMaxLength()));
        if ("arguments".equals(normalizedPart)) {
            appendArgumentsSlice(data, call, boundedOffset, boundedLength);
            return data;
        }
        appendResultSlice(data, call, includeArguments, boundedOffset, boundedLength);
        return data;
    }

    @SuppressWarnings("null")
    private RunToolCallEntity findRequiredToolCall(String sessionId, String toolCallId) {
        if (toolCallId == null || toolCallId.isBlank()) {
            throw new DomainException(HttpStatus.BAD_REQUEST, "tool_call_not_found");
        }
        String trimmedCallId = toolCallId.trim();
        List<RunToolCallEntity> calls = runToolCallMapper.selectList(
                new LambdaQueryWrapper<RunToolCallEntity>()
                        .eq(RunToolCallEntity::getSessionId, sessionId)
                        .and(w -> w.eq(RunToolCallEntity::getProtocolToolCallId, trimmedCallId)
                                .or()
                                .eq(RunToolCallEntity::getId, trimmedCallId))
                        .orderByDesc(RunToolCallEntity::getApprovalRequestedAt)
                        .orderByDesc(RunToolCallEntity::getOrdinal)
                        .last("LIMIT 1"));
        if (calls == null || calls.isEmpty()) {
            throw new DomainException(HttpStatus.NOT_FOUND, "tool_call_not_found");
        }
        return calls.get(0);
    }

    private Map<String, Object> buildToolCallBasePayload(RunToolCallEntity call, String normalizedPart) {
        boolean isSubagent = false;
        if (call.getRunId() != null) {
            RunEntity run = runMapper.selectById(call.getRunId());
            isSubagent = run != null && run.isSubagent();
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("protocol_tool_call_id", call.getProtocolToolCallId());
        data.put("run_id", call.getRunId());
        data.put("tool_name", resolveToolName(call));
        data.put("status", call.getStatus());
        data.put("error_code", call.getErrorCode());
        data.put("subagent", isSubagent);
        data.put("part", normalizedPart);
        return data;
    }

    private void appendArgumentsSlice(Map<String, Object> data, RunToolCallEntity call, int offset, int length) {
        String argsJson = resolveArgumentsJson(call);
        boolean hasMore = appendTextSlice(data, "arguments", argsJson, offset, length);
        data.put("arguments_total_chars", argsJson.length());
        data.put("arguments_truncated", hasMore);
    }

    private void appendResultSlice(
            Map<String, Object> data, RunToolCallEntity call, boolean includeArguments, int offset, int length) {
        String rawResult = loadRawResultText(call);
        if (includeArguments) {
            appendOptionalArguments(data, call);
        }
        appendTextSlice(data, "result", rawResult, offset, length);
    }

    private static boolean appendTextSlice(
            Map<String, Object> data, String fieldName, String fullText, int offset, int length) {
        int totalChars = fullText.length();
        if (offset > totalChars) {
            throw new DomainException(HttpStatus.BAD_REQUEST, "tool_call_offset_invalid");
        }
        int end = Math.min(totalChars, offset + length);
        String slice = fullText.substring(offset, end);
        boolean hasMore = end < totalChars;
        data.put(fieldName, slice);
        data.put("offset", offset);
        data.put("length", slice.length());
        data.put("total_chars", totalChars);
        data.put("has_more", hasMore);
        data.put("next_offset", hasMore ? end : null);
        return hasMore;
    }

    private String loadRawResultText(RunToolCallEntity call) {
        if (call.getResultMessageId() == null || call.getResultMessageId().isBlank()) {
            return "";
        }
        ExecutionMessageEntity resMsg = executionMessageMapper.selectById(call.getResultMessageId());
        return resMsg != null ? MessageModels.extractText(resMsg.getParts()) : "";
    }

    private void appendOptionalArguments(Map<String, Object> data, RunToolCallEntity call) {
        String argsJson = resolveArgumentsJson(call);
        data.put("arguments_total_chars", argsJson.length());
        if (argsJson.length() > MAX_ARGUMENTS_CHARS) {
            data.put("arguments", argsJson.substring(0, MAX_ARGUMENTS_CHARS) + "...[truncated]");
            data.put("arguments_truncated", true);
        } else {
            data.put("arguments", argsJson);
            data.put("arguments_truncated", false);
        }
    }

    public static boolean isRecallTool(RunToolCallEntity call) {
        if (call == null) {
            return false;
        }
        String fn = call.getFunctionName();
        String tid = call.getToolId();
        return (fn != null && RECALL_TOOL_IDENTIFIERS.contains(fn.trim()))
                || (tid != null && RECALL_TOOL_IDENTIFIERS.contains(tid.trim()));
    }

    private SessionEntity requireOwnedSession(String sessionId, String ownerId) {
        if (sessionId == null || sessionId.isBlank() || ownerId == null || ownerId.isBlank()) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_history_not_found");
        }
        SessionEntity session = sessionMapper.selectById(sessionId);
        if (session == null || session.getDeletedAt() != null || !ownerId.equals(session.getOwnerId())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_history_not_found");
        }
        return session;
    }

    private static Collection<String> runIdsOf(Collection<RunToolCallEntity> calls) {
        Set<String> runIds = new HashSet<>();
        for (RunToolCallEntity call : calls) {
            if (call != null && call.getRunId() != null) {
                runIds.add(call.getRunId());
            }
        }
        return runIds;
    }

    private Set<String> loadSubagentRunIds(String sessionId, Collection<String> runIds) {
        if (runIds.isEmpty()) {
            return Set.of();
        }
        List<String> subagentRunIds =
                runMapper.selectSubagentRunIds(sessionId, runIds, runIds.size());
        return subagentRunIds != null ? new HashSet<>(subagentRunIds) : Set.of();
    }

    private static int toIntCount(long count) {
        return (int) Math.min(Integer.MAX_VALUE, Math.max(0L, count));
    }

    private String resolveArgumentsJson(RunToolCallEntity call) {
        if (call.getCallMessageId() == null || call.getCallMessageId().isBlank()) {
            return "{}";
        }
        ExecutionMessageEntity callMsg = executionMessageMapper.selectById(call.getCallMessageId());
        if (callMsg == null || callMsg.getParts() == null) {
            return "{}";
        }
        String argsJson = MessageModels.findToolCallArgumentsJson(callMsg.getParts(), call.getProtocolToolCallId());
        return argsJson != null && !argsJson.isBlank() ? argsJson : "{}";
    }

    private static String normalizeScope(String scope) {
        if (scope == null || scope.isBlank()) {
            return "all";
        }
        String n = scope.trim().toLowerCase(Locale.ROOT);
        if (!"all".equals(n) && !"tool_calls".equals(n) && !"messages".equals(n)) {
            throw new DomainException(HttpStatus.BAD_REQUEST, "session_history_scope_invalid");
        }
        return n;
    }

    private static String normalizePart(String part) {
        if (part == null || part.isBlank()) {
            return "result";
        }
        String n = part.trim().toLowerCase(Locale.ROOT);
        if (!"result".equals(n) && !"arguments".equals(n)) {
            throw new DomainException(HttpStatus.BAD_REQUEST, "tool_call_part_invalid");
        }
        return n;
    }

    private static void appendQueryMatches(Map<String, Object> data, String targetText, String query) {
        List<String> tokens = tokenizeQuery(query);
        String[] lines = targetText.split("\\r?\\n", -1);
        List<Map<String, Object>> matches = new ArrayList<>();
        int totalHits = 0;
        for (int i = 0; i < lines.length; i++) {
            if (!lineMatchesAllTokens(lines[i], tokens)) {
                continue;
            }
            if (lines[i].length() > MAX_QUERY_LINE_CHARS) {
                totalHits += collectLongLineMatches(lines[i], i, tokens, matches);
                continue;
            }
            totalHits++;
            if (matches.size() < MAX_TOOL_QUERY_MATCHES) {
                matches.add(buildLineSnippetMatch(lines, i));
            }
        }
        data.put("query", query);
        data.put("matches", matches);
        data.put("total_matches", totalHits);
        data.put("truncated", totalHits > matches.size());
        data.put("total_chars", targetText.length());
    }

    private static int collectLongLineMatches(
            String line, int lineIndex, List<String> tokens, List<Map<String, Object>> matches) {
        String lower = line.toLowerCase(Locale.ROOT);
        String anchor = tokens.get(0);
        int hits = scanLongLineWindows(line, lower, lineIndex, anchor, tokens, true, matches);
        if (hits == 0 && tokens.size() > 1) {
            hits = scanLongLineWindows(line, lower, lineIndex, anchor, tokens, false, matches);
        }
        return hits;
    }

    private static int scanLongLineWindows(
            String line,
            String lower,
            int lineIndex,
            String anchor,
            List<String> tokens,
            boolean requireAllInWindow,
            List<Map<String, Object>> matches) {
        int hits = 0;
        int cursor = 0;
        while (cursor < lower.length()) {
            int idx = lower.indexOf(anchor, cursor);
            if (idx < 0) {
                break;
            }
            int start = Math.max(0, idx - (LONG_LINE_SNIPPET_CHARS - anchor.length()) / 2);
            int end = Math.min(line.length(), start + LONG_LINE_SNIPPET_CHARS);
            if (end - start < LONG_LINE_SNIPPET_CHARS) {
                start = Math.max(0, end - LONG_LINE_SNIPPET_CHARS);
            }
            String windowLower = lower.substring(start, end);
            if (!requireAllInWindow || containsAllTokens(windowLower, tokens)) {
                hits++;
                if (matches.size() < MAX_TOOL_QUERY_MATCHES) {
                    String snippet = (start > 0 ? "..." : "")
                            + line.substring(start, end)
                            + (end < line.length() ? "..." : "");
                    matches.add(Map.of(
                            "line_number", lineIndex + 1,
                            "start_line", lineIndex + 1,
                            "end_line", lineIndex + 1,
                            "offset", start,
                            "snippet", snippet));
                }
                cursor = Math.max(idx + anchor.length(), end);
            } else {
                cursor = idx + anchor.length();
            }
        }
        return hits;
    }

    private static boolean containsAllTokens(String lowerText, List<String> tokens) {
        for (String token : tokens) {
            if (!lowerText.contains(token)) {
                return false;
            }
        }
        return true;
    }

    private static List<String> tokenizeQuery(String query) {
        String[] rawTokens = query.toLowerCase(Locale.ROOT).split("\\s+");
        List<String> tokens = new ArrayList<>();
        for (String t : rawTokens) {
            if (!t.isBlank()) {
                tokens.add(t);
            }
        }
        return tokens;
    }

    private static boolean lineMatchesAllTokens(String line, List<String> tokens) {
        if (line == null || tokens.isEmpty()) {
            return false;
        }
        return containsAllTokens(line.toLowerCase(Locale.ROOT), tokens);
    }

    private static Map<String, Object> buildLineSnippetMatch(String[] lines, int lineIndex) {
        int start = Math.max(0, lineIndex - CONTEXT_LINES_AROUND);
        int end = Math.min(lines.length - 1, lineIndex + CONTEXT_LINES_AROUND);
        StringBuilder ctx = new StringBuilder();
        for (int j = start; j <= end; j++) {
            if (j > start) {
                ctx.append("\n");
            }
            String current = lines[j];
            ctx.append(j != lineIndex && current.length() > MAX_QUERY_LINE_CHARS
                    ? truncate(current, MAX_SNIPPET_CHARS)
                    : current);
        }
        return Map.of(
                "line_number", lineIndex + 1,
                "start_line", start + 1,
                "end_line", end + 1,
                "snippet", ctx.toString());
    }

    private ToolCallMatch matchToolCall(
            RunToolCallEntity call,
            String lowerQuery,
            Map<String, ExecutionMessageEntity> pageMessages) {
        String toolName = resolveToolName(call);
        if (containsIgnoreCase(call.getProtocolToolCallId(), lowerQuery)
                || containsIgnoreCase(toolName, lowerQuery)
                || containsIgnoreCase(call.getToolId(), lowerQuery)
                || containsIgnoreCase(call.getErrorCode(), lowerQuery)) {
            return new ToolCallMatch("meta", "tool=" + toolName + ", status=" + call.getStatus()
                    + (call.getErrorCode() != null ? ", error=" + call.getErrorCode() : ""));
        }
        if (call.getResultMessageId() != null) {
            ExecutionMessageEntity resMsg = pageMessages.get(call.getResultMessageId());
            if (resMsg != null) {
                String resText = MessageModels.extractText(resMsg.getParts());
                int idx = indexOfIgnoreCase(resText, lowerQuery);
                if (idx >= 0) {
                    return new ToolCallMatch("result",
                            extractSnippetAround(resText, idx, lowerQuery.length(), MAX_SNIPPET_CHARS));
                }
            }
        }
        if (call.getCallMessageId() != null) {
            ExecutionMessageEntity callMsg = pageMessages.get(call.getCallMessageId());
            if (callMsg != null) {
                String argsJson = MessageModels.findToolCallArgumentsJson(
                        callMsg.getParts(), call.getProtocolToolCallId());
                if (argsJson != null) {
                    int idx = indexOfIgnoreCase(argsJson, lowerQuery);
                    if (idx >= 0) {
                        return new ToolCallMatch("arguments",
                                extractSnippetAround(argsJson, idx, lowerQuery.length(), MAX_SNIPPET_CHARS));
                    }
                }
            }
        }
        return null;
    }

    private static Map<String, Object> buildSearchResponse(List<Map<String, Object>> items, int totalMatched) {
        return buildSearchResponse(items, totalMatched, false);
    }

    private static Map<String, Object> buildSearchResponse(
            List<Map<String, Object>> items, int totalMatched, boolean scanTruncated) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("items", items);
        response.put("total_matched", totalMatched);
        response.put("truncated", scanTruncated || totalMatched > items.size());
        if (scanTruncated) {
            response.put("scan_truncated", true);
        }
        return response;
    }

    private static Map<String, Object> toToolCallListItem(RunToolCallEntity call, boolean subagent) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("kind", "tool_call");
        item.put("protocol_tool_call_id", call.getProtocolToolCallId());
        item.put("run_id", call.getRunId());
        item.put("tool_name", resolveToolName(call));
        item.put("status", call.getStatus());
        item.put("error_code", call.getErrorCode());
        item.put("subagent", subagent);
        item.put("approval_requested_at",
                call.getApprovalRequestedAt() != null ? call.getApprovalRequestedAt().toString() : null);
        item.put("finished_at", call.getFinishedAt() != null ? call.getFinishedAt().toString() : null);
        return item;
    }

    private static Map<String, Object> toMatchedToolCallItem(
            RunToolCallEntity call, boolean subagent, String matchedIn, String snippet) {
        Map<String, Object> item = toToolCallListItem(call, subagent);
        item.put("matched_in", matchedIn);
        item.put("snippet", snippet);
        return item;
    }

    private static Map<String, Object> toMessageItem(ConversationMessageEntity msg, String snippet) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("kind", "message");
        item.put("message_id", msg.getId());
        item.put("run_id", msg.getRunId());
        item.put("sequence", msg.getSequence());
        item.put("role", msg.getRole());
        item.put("snippet", snippet);
        item.put("created_at", msg.getCreatedAt() != null ? msg.getCreatedAt().toString() : null);
        return item;
    }

    private static String resolveToolName(RunToolCallEntity call) {
        return call.getFunctionName() != null && !call.getFunctionName().isBlank()
                ? call.getFunctionName()
                : (call.getToolId() != null ? call.getToolId() : "");
    }

    private static boolean containsIgnoreCase(String text, String lowerQuery) {
        return text != null && text.toLowerCase(Locale.ROOT).contains(lowerQuery);
    }

    private static int indexOfIgnoreCase(String text, String lowerQuery) {
        return (text == null || text.isEmpty() || lowerQuery.isEmpty())
                ? -1
                : text.toLowerCase(Locale.ROOT).indexOf(lowerQuery);
    }

    private static String extractSnippetAround(String text, int matchIndex, int matchLength, int maxChars) {
        if (text == null) {
            return "";
        }
        if (text.length() <= maxChars) {
            return text;
        }
        int start = Math.max(0, matchIndex - Math.max(0, maxChars - matchLength) / 2);
        int end = Math.min(text.length(), start + maxChars);
        if (end - start < maxChars) {
            start = Math.max(0, end - maxChars);
        }
        return (start > 0 ? "..." : "") + text.substring(start, end) + (end < text.length() ? "..." : "");
    }

    private static String truncate(String text, int maxChars) {
        return text == null ? "" : (text.length() <= maxChars ? text : text.substring(0, maxChars) + "...");
    }
}
