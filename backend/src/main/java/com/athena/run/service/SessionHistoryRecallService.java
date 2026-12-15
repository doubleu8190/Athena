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
import com.athena.run.service.SessionHistoryRecallSupport.ToolCallMatch;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.tool.runtime.SessionHistoryRecallPort;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * 会话历史与工具调用原值按需回查服务（仅限当前会话归属人访问，包含同会话子智能体执行记录）。
 * v2 扩展：支持按 startSeq/endSeq 展开原始对话消息、联合检索 session_context_episodes.payload_json，
 * 以及 getToolCallResult 关键词命中片段检索（最多 20 条，前后各 2 行上下文）。
 */
@Service
public class SessionHistoryRecallService implements SessionHistoryRecallPort {

    public static final int MAX_SEARCH_LIMIT = 20;
    public static final int MAX_RESULT_LENGTH = 16000;
    private static final int MAX_ARGUMENTS_CHARS = 8000;
    private static final int EXEC_MSG_BATCH_SIZE = 100;

    public static final Set<String> RECALL_TOOL_IDENTIFIERS = Set.of(
            "builtin_session_history_search",
            "search_session_history",
            "builtin_tool_call_result_get",
            "get_tool_call_result");

    private final SessionMapper sessionMapper;
    private final RunMapper runMapper;
    private final ConversationMessageMapper conversationMessageMapper;
    private final ExecutionMessageMapper executionMessageMapper;
    private final RunToolCallMapper runToolCallMapper;
    private final SessionContextEpisodeMapper episodeMapper;
    private final ToolProperties toolProperties;

    public SessionHistoryRecallService(
            SessionMapper sessionMapper,
            RunMapper runMapper,
            ConversationMessageMapper conversationMessageMapper,
            ExecutionMessageMapper executionMessageMapper,
            RunToolCallMapper runToolCallMapper) {
        this(sessionMapper, runMapper, conversationMessageMapper, executionMessageMapper,
                runToolCallMapper, (SessionContextEpisodeMapper) null, new ToolProperties());
    }

    public SessionHistoryRecallService(
            SessionMapper sessionMapper,
            RunMapper runMapper,
            ConversationMessageMapper conversationMessageMapper,
            ExecutionMessageMapper executionMessageMapper,
            RunToolCallMapper runToolCallMapper,
            ToolProperties toolProperties) {
        this(sessionMapper, runMapper, conversationMessageMapper, executionMessageMapper,
                runToolCallMapper, (SessionContextEpisodeMapper) null, toolProperties);
    }

    @Autowired
    public SessionHistoryRecallService(
            SessionMapper sessionMapper,
            RunMapper runMapper,
            ConversationMessageMapper conversationMessageMapper,
            ExecutionMessageMapper executionMessageMapper,
            RunToolCallMapper runToolCallMapper,
            ObjectProvider<SessionContextEpisodeMapper> episodeMapperProvider,
            ToolProperties toolProperties) {
        this(sessionMapper, runMapper, conversationMessageMapper, executionMessageMapper,
                runToolCallMapper,
                episodeMapperProvider != null ? episodeMapperProvider.getIfAvailable() : null,
                toolProperties);
    }

    public SessionHistoryRecallService(
            SessionMapper sessionMapper,
            RunMapper runMapper,
            ConversationMessageMapper conversationMessageMapper,
            ExecutionMessageMapper executionMessageMapper,
            RunToolCallMapper runToolCallMapper,
            SessionContextEpisodeMapper episodeMapper,
            ToolProperties toolProperties) {
        this.sessionMapper = sessionMapper;
        this.runMapper = runMapper;
        this.conversationMessageMapper = conversationMessageMapper;
        this.executionMessageMapper = executionMessageMapper;
        this.runToolCallMapper = runToolCallMapper;
        this.episodeMapper = episodeMapper;
        this.toolProperties = toolProperties != null ? toolProperties : new ToolProperties();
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
        String normalizedScope = SessionHistoryRecallSupport.normalizeScope(scope);
        int boundedLimit = Math.max(1, Math.min(limit, toolProperties.effectiveHistorySearchMaxLimit()));
        String normalizedQuery = query != null ? query.trim() : "";

        if (startSeq != null || endSeq != null) {
            return expandMessagesBySeqRange(sessionId, startSeq, endSeq, boundedLimit);
        }

        Map<String, Boolean> subagentByRunId = loadSubagentMap(sessionId);
        List<RunToolCallEntity> toolCalls = loadSessionToolCalls(sessionId);
        if (normalizedQuery.isEmpty()) {
            return listRecentHistory(sessionId, normalizedScope, boundedLimit, subagentByRunId, toolCalls);
        }

        String lowerQuery = normalizedQuery.toLowerCase(Locale.ROOT);
        List<Map<String, Object>> matchedItems = new ArrayList<>();
        if ("all".equals(normalizedScope) || "tool_calls".equals(normalizedScope)) {
            collectMatchedToolCalls(toolCalls, subagentByRunId, lowerQuery, matchedItems);
        }
        if ("all".equals(normalizedScope) || "messages".equals(normalizedScope)) {
            collectMatchedMessages(sessionId, normalizedQuery, lowerQuery, matchedItems);
            collectMatchedEpisodes(sessionId, normalizedQuery, boundedLimit, matchedItems);
        }

        int totalMatched = matchedItems.size();
        List<Map<String, Object>> limited = totalMatched > boundedLimit
                ? matchedItems.subList(0, boundedLimit)
                : matchedItems;
        return SessionHistoryRecallSupport.buildSearchResponse(new ArrayList<>(limited), totalMatched);
    }


    private Map<String, Object> expandMessagesBySeqRange(
            String sessionId, Long startSeq, Long endSeq, int boundedLimit) {
        long from = startSeq != null ? Math.max(1L, startSeq) : 1L;
        long to = endSeq != null ? Math.max(from, endSeq) : Long.MAX_VALUE;
        if (startSeq != null && endSeq != null && startSeq > endSeq) {
            throw new DomainException(HttpStatus.BAD_REQUEST, "session_history_seq_range_invalid");
        }
        LambdaQueryWrapper<ConversationMessageEntity> wrapper = new LambdaQueryWrapper<ConversationMessageEntity>()
                .eq(ConversationMessageEntity::getSessionId, sessionId)
                .eq(ConversationMessageEntity::getStatus, "completed")
                .ge(ConversationMessageEntity::getSequence, from)
                .orderByAsc(ConversationMessageEntity::getSequence);
        if (endSeq != null) {
            wrapper.le(ConversationMessageEntity::getSequence, to);
        }
        List<ConversationMessageEntity> rows = conversationMessageMapper.selectList(wrapper);
        List<ConversationMessageEntity> safeRows = rows != null ? rows : List.of();
        List<Map<String, Object>> items = new ArrayList<>();
        for (ConversationMessageEntity msg : safeRows) {
            if (items.size() >= boundedLimit) {
                break;
            }
            items.add(SessionHistoryRecallSupport.toMessageItem(msg, MessageModels.extractText(msg.getParts())));
        }
        return SessionHistoryRecallSupport.buildSearchResponse(items, safeRows.size());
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
            int idx = SessionHistoryRecallSupport.indexOfIgnoreCase(rawPayload, lower);
            String snippet = idx >= 0
                    ? SessionHistoryRecallSupport.extractSnippetAround(
                            rawPayload, idx, query.length(), SessionHistoryRecallSupport.MAX_SNIPPET_CHARS)
                    : SessionHistoryRecallSupport.truncate(rawPayload, SessionHistoryRecallSupport.MAX_SNIPPET_CHARS);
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
            String sessionId, String normalizedScope, int boundedLimit,
            Map<String, Boolean> subagentByRunId, List<RunToolCallEntity> toolCalls) {
        if ("messages".equals(normalizedScope)) {
            List<ConversationMessageEntity> recentMsgs = loadSessionMessages(sessionId);
            List<Map<String, Object>> items = new ArrayList<>();
            for (ConversationMessageEntity msg : recentMsgs) {
                if (items.size() >= boundedLimit) {
                    break;
                }
                items.add(SessionHistoryRecallSupport.toMessageItem(
                        msg, SessionHistoryRecallSupport.truncate(
                                MessageModels.extractText(msg.getParts()),
                                SessionHistoryRecallSupport.MAX_SNIPPET_CHARS)));
            }
            return SessionHistoryRecallSupport.buildSearchResponse(items, recentMsgs.size());
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (RunToolCallEntity call : toolCalls) {
            if (items.size() >= boundedLimit) {
                break;
            }
            items.add(SessionHistoryRecallSupport.toToolCallListItem(
                    call, Boolean.TRUE.equals(subagentByRunId.get(call.getRunId()))));
        }
        return SessionHistoryRecallSupport.buildSearchResponse(items, toolCalls.size());
    }

    private void collectMatchedToolCalls(
            List<RunToolCallEntity> toolCalls, Map<String, Boolean> subagentByRunId,
            String lowerQuery, List<Map<String, Object>> matchedItems) {
        for (int start = 0; start < toolCalls.size(); start += EXEC_MSG_BATCH_SIZE) {
            List<RunToolCallEntity> batch = toolCalls.subList(
                    start, Math.min(toolCalls.size(), start + EXEC_MSG_BATCH_SIZE));
            Map<String, ExecutionMessageEntity> execMsgById = loadExecutionMessagesForCalls(batch);
            for (RunToolCallEntity call : batch) {
                ToolCallMatch match = SessionHistoryRecallSupport.matchToolCall(call, execMsgById, lowerQuery);
                if (match != null) {
                    matchedItems.add(SessionHistoryRecallSupport.toMatchedToolCallItem(
                            call, Boolean.TRUE.equals(subagentByRunId.get(call.getRunId())),
                            match.matchedIn(), match.snippet()));
                }
            }
        }
    }

    private void collectMatchedMessages(
            String sessionId, String normalizedQuery, String lowerQuery, List<Map<String, Object>> matchedItems) {
        for (ConversationMessageEntity msg : loadSessionMessages(sessionId)) {
            String text = MessageModels.extractText(msg.getParts());
            int idx = SessionHistoryRecallSupport.indexOfIgnoreCase(text, lowerQuery);
            if (idx >= 0) {
                matchedItems.add(SessionHistoryRecallSupport.toMessageItem(
                        msg, SessionHistoryRecallSupport.extractSnippetAround(
                                text, idx, normalizedQuery.length(), SessionHistoryRecallSupport.MAX_SNIPPET_CHARS)));
            }
        }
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
        String normalizedPart = SessionHistoryRecallSupport.normalizePart(part);
        RunToolCallEntity call = findRequiredToolCall(sessionId, toolCallId);
        Map<String, Object> data = buildToolCallBasePayload(call, normalizedPart);

        if (query != null && !query.isBlank()) {
            String targetText = "arguments".equals(normalizedPart) ? resolveArgumentsJson(call) : loadRawResultText(call);
            SessionHistoryRecallSupport.appendQueryMatches(data, targetText, query.trim());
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
                        .orderByDesc(RunToolCallEntity::getOrdinal));
        if (calls == null || calls.isEmpty()) {
            throw new DomainException(HttpStatus.NOT_FOUND, "tool_call_not_found");
        }
        return calls.get(0);
    }

    private Map<String, Object> buildToolCallBasePayload(RunToolCallEntity call, String normalizedPart) {
        boolean isSubagent = false;
        if (call.getRunId() != null) {
            RunEntity run = runMapper.selectById(call.getRunId());
            isSubagent = run != null && run.getDepth() != null && run.getDepth() > 0;
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("protocol_tool_call_id", call.getProtocolToolCallId());
        data.put("run_id", call.getRunId());
        data.put("tool_name", SessionHistoryRecallSupport.resolveToolName(call));
        data.put("status", call.getStatus());
        data.put("error_code", call.getErrorCode());
        data.put("subagent", isSubagent);
        data.put("part", normalizedPart);
        return data;
    }

    private void appendArgumentsSlice(Map<String, Object> data, RunToolCallEntity call, int offset, int length) {
        String argsJson = resolveArgumentsJson(call);
        int totalChars = argsJson.length();
        if (offset > totalChars) {
            throw new DomainException(HttpStatus.BAD_REQUEST, "tool_call_offset_invalid");
        }
        int end = Math.min(totalChars, offset + length);
        String slice = argsJson.substring(offset, end);
        boolean hasMore = end < totalChars;
        data.put("arguments", slice);
        data.put("arguments_total_chars", totalChars);
        data.put("arguments_truncated", hasMore);
        data.put("offset", offset);
        data.put("length", slice.length());
        data.put("total_chars", totalChars);
        data.put("has_more", hasMore);
        data.put("next_offset", hasMore ? end : null);
    }

    private void appendResultSlice(
            Map<String, Object> data, RunToolCallEntity call, boolean includeArguments, int offset, int length) {
        String rawResult = loadRawResultText(call);
        int totalChars = rawResult.length();
        if (offset > totalChars) {
            throw new DomainException(HttpStatus.BAD_REQUEST, "tool_call_offset_invalid");
        }
        int end = Math.min(totalChars, offset + length);
        String slice = rawResult.substring(offset, end);
        boolean hasMore = end < totalChars;
        if (includeArguments) {
            appendOptionalArguments(data, call);
        }
        data.put("result", slice);
        data.put("offset", offset);
        data.put("length", slice.length());
        data.put("total_chars", totalChars);
        data.put("has_more", hasMore);
        data.put("next_offset", hasMore ? end : null);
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

    @SuppressWarnings("null")
    private Map<String, Boolean> loadSubagentMap(String sessionId) {
        List<RunEntity> runs = runMapper.selectList(
                new LambdaQueryWrapper<RunEntity>().eq(RunEntity::getSessionId, sessionId));
        Map<String, Boolean> map = new HashMap<>();
        if (runs != null) {
            for (RunEntity run : runs) {
                if (run != null && run.getId() != null) {
                    map.put(run.getId(), run.getDepth() != null && run.getDepth() > 0);
                }
            }
        }
        return map;
    }

    @SuppressWarnings("null")
    private List<RunToolCallEntity> loadSessionToolCalls(String sessionId) {
        List<RunToolCallEntity> raw = runToolCallMapper.selectList(
                new LambdaQueryWrapper<RunToolCallEntity>()
                        .eq(RunToolCallEntity::getSessionId, sessionId)
                        .orderByDesc(RunToolCallEntity::getApprovalRequestedAt)
                        .orderByDesc(RunToolCallEntity::getOrdinal));
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<RunToolCallEntity> filtered = new ArrayList<>();
        for (RunToolCallEntity call : raw) {
            if (call != null && !isRecallTool(call)) {
                filtered.add(call);
            }
        }
        return filtered;
    }

    @SuppressWarnings("null")
    private List<ConversationMessageEntity> loadSessionMessages(String sessionId) {
        List<ConversationMessageEntity> raw = conversationMessageMapper.selectList(
                new LambdaQueryWrapper<ConversationMessageEntity>()
                        .eq(ConversationMessageEntity::getSessionId, sessionId)
                        .eq(ConversationMessageEntity::getStatus, "completed")
                        .orderByDesc(ConversationMessageEntity::getSequence));
        return raw != null ? raw : List.of();
    }

    @SuppressWarnings("null")
    private Map<String, ExecutionMessageEntity> loadExecutionMessagesForCalls(Collection<RunToolCallEntity> calls) {
        Set<String> msgIds = new LinkedHashSet<>();
        for (RunToolCallEntity call : calls) {
            if (call.getCallMessageId() != null && !call.getCallMessageId().isBlank()) {
                msgIds.add(call.getCallMessageId());
            }
            if (call.getResultMessageId() != null && !call.getResultMessageId().isBlank()) {
                msgIds.add(call.getResultMessageId());
            }
        }
        if (msgIds.isEmpty()) {
            return Map.of();
        }
        List<ExecutionMessageEntity> rows = executionMessageMapper.selectList(
                new LambdaQueryWrapper<ExecutionMessageEntity>().in(ExecutionMessageEntity::getId, msgIds));
        Map<String, ExecutionMessageEntity> byId = new HashMap<>();
        if (rows != null) {
            for (ExecutionMessageEntity row : rows) {
                if (row != null && row.getId() != null) {
                    byId.put(row.getId(), row);
                }
            }
        }
        return byId;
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
}
