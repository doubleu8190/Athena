package com.athena.run.service;

import com.athena.config.properties.ToolProperties;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.entity.ExecutionMessageEntity;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.mapper.ExecutionMessageMapper;
import com.athena.message.model.MessageModels;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * 会话历史与工具调用原值按需回查服务（仅限当前会话归属人访问，包含同会话子智能体执行记录）。
 */
@Service
public class SessionHistoryRecallService implements SessionHistoryRecallPort {

    public static final int MAX_SEARCH_LIMIT = 20;
    public static final int MAX_RESULT_LENGTH = 16000;
    private static final int MAX_SNIPPET_CHARS = 300;
    private static final int MAX_ARGUMENTS_CHARS = 8000;
    private static final int EXEC_MSG_BATCH_SIZE = 100;

    /**
     * 历史回查内置工具自身标识集合，检索与上下文工具索引均需排除，避免套娃。
     */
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
    private final ToolProperties toolProperties;

    public SessionHistoryRecallService(
            SessionMapper sessionMapper,
            RunMapper runMapper,
            ConversationMessageMapper conversationMessageMapper,
            ExecutionMessageMapper executionMessageMapper,
            RunToolCallMapper runToolCallMapper) {
        this(sessionMapper, runMapper, conversationMessageMapper,
                executionMessageMapper, runToolCallMapper, new ToolProperties());
    }

    @Autowired
    public SessionHistoryRecallService(
            SessionMapper sessionMapper,
            RunMapper runMapper,
            ConversationMessageMapper conversationMessageMapper,
            ExecutionMessageMapper executionMessageMapper,
            RunToolCallMapper runToolCallMapper,
            ToolProperties toolProperties) {
        this.sessionMapper = sessionMapper;
        this.runMapper = runMapper;
        this.conversationMessageMapper = conversationMessageMapper;
        this.executionMessageMapper = executionMessageMapper;
        this.runToolCallMapper = runToolCallMapper;
        this.toolProperties = toolProperties != null ? toolProperties : new ToolProperties();
    }

    /**
     * 检索当前会话的历史消息与工具调用记录；query 为空时倒序列出最近的工具调用清单。
     */
    public Map<String, Object> search(
            String sessionId, String ownerId, String query, String scope, int limit) {
        requireOwnedSession(sessionId, ownerId);
        String normalizedScope = normalizeScope(scope);
        int boundedLimit = Math.max(1, Math.min(limit, toolProperties.effectiveHistorySearchMaxLimit()));
        String normalizedQuery = query != null ? query.trim() : "";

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
        }

        int totalMatched = matchedItems.size();
        List<Map<String, Object>> limited = totalMatched > boundedLimit
                ? matchedItems.subList(0, boundedLimit)
                : matchedItems;
        return buildSearchResponse(new ArrayList<>(limited), totalMatched);
    }

    private Map<String, Object> listRecentHistory(
            String sessionId,
            String normalizedScope,
            int boundedLimit,
            Map<String, Boolean> subagentByRunId,
            List<RunToolCallEntity> toolCalls) {
        if ("messages".equals(normalizedScope)) {
            List<ConversationMessageEntity> recentMsgs = loadSessionMessages(sessionId);
            List<Map<String, Object>> items = new ArrayList<>();
            for (ConversationMessageEntity msg : recentMsgs) {
                if (items.size() >= boundedLimit) {
                    break;
                }
                String text = MessageModels.extractText(msg.getParts());
                items.add(toMessageItem(msg, truncate(text, MAX_SNIPPET_CHARS)));
            }
            return buildSearchResponse(items, recentMsgs.size());
        }

        List<Map<String, Object>> items = new ArrayList<>();
        for (RunToolCallEntity call : toolCalls) {
            if (items.size() >= boundedLimit) {
                break;
            }
            boolean isSubagent = Boolean.TRUE.equals(subagentByRunId.get(call.getRunId()));
            items.add(toToolCallListItem(call, isSubagent));
        }
        return buildSearchResponse(items, toolCalls.size());
    }

    private void collectMatchedToolCalls(
            List<RunToolCallEntity> toolCalls,
            Map<String, Boolean> subagentByRunId,
            String lowerQuery,
            List<Map<String, Object>> matchedItems) {
        for (int start = 0; start < toolCalls.size(); start += EXEC_MSG_BATCH_SIZE) {
            int end = Math.min(toolCalls.size(), start + EXEC_MSG_BATCH_SIZE);
            List<RunToolCallEntity> batch = toolCalls.subList(start, end);
            Map<String, ExecutionMessageEntity> execMsgById = loadExecutionMessagesForCalls(batch);
            for (RunToolCallEntity call : batch) {
                ToolCallMatch match = matchToolCall(call, execMsgById, lowerQuery);
                if (match != null) {
                    boolean isSubagent = Boolean.TRUE.equals(subagentByRunId.get(call.getRunId()));
                    matchedItems.add(
                            toMatchedToolCallItem(
                                    call, isSubagent, match.matchedIn(), match.snippet()));
                }
            }
        }
    }

    private void collectMatchedMessages(
            String sessionId,
            String normalizedQuery,
            String lowerQuery,
            List<Map<String, Object>> matchedItems) {
        List<ConversationMessageEntity> messages = loadSessionMessages(sessionId);
        for (ConversationMessageEntity msg : messages) {
            String text = MessageModels.extractText(msg.getParts());
            int idx = indexOfIgnoreCase(text, lowerQuery);
            if (idx >= 0) {
                String snippet = extractSnippetAround(text, idx, normalizedQuery.length(), MAX_SNIPPET_CHARS);
                matchedItems.add(toMessageItem(msg, snippet));
            }
        }
    }

    /**
     * 按 tool_call_id 读取同一会话下指定工具调用的原始入参及分片返回结果（默认读取 result 分片）。
     */
    public Map<String, Object> getToolCallResult(
            String sessionId,
            String ownerId,
            String toolCallId,
            boolean includeArguments,
            int offset,
            int length) {
        return getToolCallResult(
                sessionId, ownerId, toolCallId, "result", includeArguments, offset, length);
    }

    /**
     * 按 tool_call_id 读取同一会话下指定工具调用的原始入参或返回结果，支持按 part（result / arguments）分片读取。
     */
    @SuppressWarnings("null")
    public Map<String, Object> getToolCallResult(
            String sessionId,
            String ownerId,
            String toolCallId,
            String part,
            boolean includeArguments,
            int offset,
            int length) {
        requireOwnedSession(sessionId, ownerId);
        String normalizedPart = normalizePart(part);
        RunToolCallEntity call = findRequiredToolCall(sessionId, toolCallId);
        int boundedOffset = Math.max(0, offset);
        int boundedLength = Math.max(
                1, Math.min(length, toolProperties.effectiveToolCallResultMaxLength()));

        Map<String, Object> data = buildToolCallBasePayload(call, normalizedPart);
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
                        .and(
                                w -> w.eq(RunToolCallEntity::getProtocolToolCallId, trimmedCallId)
                                        .or()
                                        .eq(RunToolCallEntity::getId, trimmedCallId))
                        .orderByDesc(RunToolCallEntity::getApprovalRequestedAt)
                        .orderByDesc(RunToolCallEntity::getOrdinal));
        if (calls == null || calls.isEmpty()) {
            throw new DomainException(HttpStatus.NOT_FOUND, "tool_call_not_found");
        }
        return calls.get(0);
    }

    private Map<String, Object> buildToolCallBasePayload(
            RunToolCallEntity call, String normalizedPart) {
        boolean isSubagent = false;
        if (call.getRunId() != null) {
            RunEntity run = runMapper.selectById(call.getRunId());
            isSubagent = run != null && run.getDepth() != null && run.getDepth() > 0;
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

    private void appendArgumentsSlice(
            Map<String, Object> data, RunToolCallEntity call, int boundedOffset, int boundedLength) {
        String argsJson = resolveArgumentsJson(call);
        int totalChars = argsJson.length();
        if (boundedOffset > totalChars) {
            throw new DomainException(HttpStatus.BAD_REQUEST, "tool_call_offset_invalid");
        }
        int end = Math.min(totalChars, boundedOffset + boundedLength);
        String argsSlice = argsJson.substring(boundedOffset, end);
        boolean hasMore = end < totalChars;
        data.put("arguments", argsSlice);
        data.put("arguments_total_chars", totalChars);
        data.put("arguments_truncated", hasMore);
        data.put("offset", boundedOffset);
        data.put("length", argsSlice.length());
        data.put("total_chars", totalChars);
        data.put("has_more", hasMore);
        data.put("next_offset", hasMore ? end : null);
    }

    private void appendResultSlice(
            Map<String, Object> data,
            RunToolCallEntity call,
            boolean includeArguments,
            int boundedOffset,
            int boundedLength) {
        String rawResult = loadRawResultText(call);
        int totalChars = rawResult.length();
        if (boundedOffset > totalChars) {
            throw new DomainException(HttpStatus.BAD_REQUEST, "tool_call_offset_invalid");
        }
        int end = Math.min(totalChars, boundedOffset + boundedLength);
        String resultSlice = rawResult.substring(boundedOffset, end);
        boolean hasMore = end < totalChars;

        if (includeArguments) {
            appendOptionalArguments(data, call);
        }
        data.put("result", resultSlice);
        data.put("offset", boundedOffset);
        data.put("length", resultSlice.length());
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

    /**
     * 判断工具标识是否属于历史回查工具自身。
     */
    public static boolean isRecallTool(RunToolCallEntity call) {
        if (call == null) {
            return false;
        }
        String functionName = call.getFunctionName();
        String toolId = call.getToolId();
        return (functionName != null && RECALL_TOOL_IDENTIFIERS.contains(functionName.trim()))
                || (toolId != null && RECALL_TOOL_IDENTIFIERS.contains(toolId.trim()));
    }

    private SessionEntity requireOwnedSession(String sessionId, String ownerId) {
        if (sessionId == null || sessionId.isBlank() || ownerId == null || ownerId.isBlank()) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_history_not_found");
        }
        SessionEntity session = sessionMapper.selectById(sessionId);
        if (session == null
                || session.getDeletedAt() != null
                || !ownerId.equals(session.getOwnerId())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_history_not_found");
        }
        return session;
    }

    private static String normalizeScope(String scope) {
        if (scope == null || scope.isBlank()) {
            return "all";
        }
        String normalized = scope.trim().toLowerCase(Locale.ROOT);
        if (!"all".equals(normalized)
                && !"tool_calls".equals(normalized)
                && !"messages".equals(normalized)) {
            throw new DomainException(HttpStatus.BAD_REQUEST, "session_history_scope_invalid");
        }
        return normalized;
    }

    private static String normalizePart(String part) {
        if (part == null || part.isBlank()) {
            return "result";
        }
        String normalized = part.trim().toLowerCase(Locale.ROOT);
        if (!"result".equals(normalized) && !"arguments".equals(normalized)) {
            throw new DomainException(HttpStatus.BAD_REQUEST, "tool_call_part_invalid");
        }
        return normalized;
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
    private Map<String, ExecutionMessageEntity> loadExecutionMessagesForCalls(
            Collection<RunToolCallEntity> calls) {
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
                new LambdaQueryWrapper<ExecutionMessageEntity>()
                        .in(ExecutionMessageEntity::getId, msgIds));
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

    private ToolCallMatch matchToolCall(
            RunToolCallEntity call,
            Map<String, ExecutionMessageEntity> execMsgById,
            String lowerQuery) {
        String toolName = resolveToolName(call);
        if (containsIgnoreCase(call.getProtocolToolCallId(), lowerQuery)
                || containsIgnoreCase(toolName, lowerQuery)
                || containsIgnoreCase(call.getToolId(), lowerQuery)
                || containsIgnoreCase(call.getErrorCode(), lowerQuery)) {
            String metaSummary = "tool=" + toolName + ", status=" + call.getStatus()
                    + (call.getErrorCode() != null ? ", error=" + call.getErrorCode() : "");
            return new ToolCallMatch("meta", metaSummary);
        }

        if (call.getResultMessageId() != null) {
            ExecutionMessageEntity resMsg = execMsgById.get(call.getResultMessageId());
            if (resMsg != null) {
                String resText = MessageModels.extractText(resMsg.getParts());
                int idx = indexOfIgnoreCase(resText, lowerQuery);
                if (idx >= 0) {
                    return new ToolCallMatch(
                            "result",
                            extractSnippetAround(resText, idx, lowerQuery.length(), MAX_SNIPPET_CHARS));
                }
            }
        }

        if (call.getCallMessageId() != null) {
            ExecutionMessageEntity callMsg = execMsgById.get(call.getCallMessageId());
            if (callMsg != null) {
                String argsJson = MessageModels.findToolCallArgumentsJson(
                        callMsg.getParts(), call.getProtocolToolCallId());
                if (argsJson != null) {
                    int idx = indexOfIgnoreCase(argsJson, lowerQuery);
                    if (idx >= 0) {
                        return new ToolCallMatch(
                                "arguments",
                                extractSnippetAround(
                                        argsJson, idx, lowerQuery.length(), MAX_SNIPPET_CHARS));
                    }
                }
            }
        }
        return null;
    }

    private static Map<String, Object> buildSearchResponse(
            List<Map<String, Object>> items, int totalMatched) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("items", items);
        data.put("total_matched", totalMatched);
        data.put("truncated", totalMatched > items.size());
        return data;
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

    private static Map<String, Object> toMessageItem(
            ConversationMessageEntity msg, String snippet) {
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

    private static String extractSnippetAround(
            String text, int matchIndex, int matchLength, int maxChars) {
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
        if (text == null) {
            return "";
        }
        return text.length() <= maxChars ? text : text.substring(0, maxChars) + "...";
    }

    private record ToolCallMatch(String matchedIn, String snippet) {
    }
}
