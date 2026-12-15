package com.athena.run.service;

import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.entity.ExecutionMessageEntity;
import com.athena.message.model.MessageModels;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.web.DomainException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.http.HttpStatus;

/**
 * 会话历史回查服务的纯文本匹配、片段裁剪与响应映射辅助工具。
 */
final class SessionHistoryRecallSupport {

    static final int MAX_SNIPPET_CHARS = 300;
    private static final int MAX_TOOL_QUERY_MATCHES = 20;
    private static final int CONTEXT_LINES_AROUND = 2;

    private SessionHistoryRecallSupport() {
    }

    static String normalizeScope(String scope) {
        if (scope == null || scope.isBlank()) {
            return "all";
        }
        String n = scope.trim().toLowerCase(Locale.ROOT);
        if (!"all".equals(n) && !"tool_calls".equals(n) && !"messages".equals(n)) {
            throw new DomainException(HttpStatus.BAD_REQUEST, "session_history_scope_invalid");
        }
        return n;
    }

    static String normalizePart(String part) {
        if (part == null || part.isBlank()) {
            return "result";
        }
        String n = part.trim().toLowerCase(Locale.ROOT);
        if (!"result".equals(n) && !"arguments".equals(n)) {
            throw new DomainException(HttpStatus.BAD_REQUEST, "tool_call_part_invalid");
        }
        return n;
    }

    static void appendQueryMatches(Map<String, Object> data, String targetText, String query) {
        List<String> tokens = tokenizeQuery(query);
        String[] lines = targetText.split("\\r?\\n", -1);
        List<Map<String, Object>> matches = new ArrayList<>();
        int totalHits = 0;
        for (int i = 0; i < lines.length; i++) {
            if (!lineMatchesAllTokens(lines[i], tokens)) {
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
        String lower = line.toLowerCase(Locale.ROOT);
        for (String token : tokens) {
            if (!lower.contains(token)) {
                return false;
            }
        }
        return true;
    }

    private static Map<String, Object> buildLineSnippetMatch(String[] lines, int lineIndex) {
        int start = Math.max(0, lineIndex - CONTEXT_LINES_AROUND);
        int end = Math.min(lines.length - 1, lineIndex + CONTEXT_LINES_AROUND);
        StringBuilder ctx = new StringBuilder();
        for (int j = start; j <= end; j++) {
            if (j > start) {
                ctx.append("\n");
            }
            ctx.append(lines[j]);
        }
        Map<String, Object> hit = new LinkedHashMap<>();
        hit.put("line_number", lineIndex + 1);
        hit.put("start_line", start + 1);
        hit.put("end_line", end + 1);
        hit.put("snippet", ctx.toString());
        return hit;
    }

    static ToolCallMatch matchToolCall(
            RunToolCallEntity call, Map<String, ExecutionMessageEntity> execMsgById, String lowerQuery) {
        String toolName = resolveToolName(call);
        if (containsIgnoreCase(call.getProtocolToolCallId(), lowerQuery)
                || containsIgnoreCase(toolName, lowerQuery)
                || containsIgnoreCase(call.getToolId(), lowerQuery)
                || containsIgnoreCase(call.getErrorCode(), lowerQuery)) {
            return new ToolCallMatch("meta", "tool=" + toolName + ", status=" + call.getStatus()
                    + (call.getErrorCode() != null ? ", error=" + call.getErrorCode() : ""));
        }
        if (call.getResultMessageId() != null) {
            ExecutionMessageEntity resMsg = execMsgById.get(call.getResultMessageId());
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
            ExecutionMessageEntity callMsg = execMsgById.get(call.getCallMessageId());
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

    static Map<String, Object> buildSearchResponse(List<Map<String, Object>> items, int totalMatched) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("items", items);
        data.put("total_matched", totalMatched);
        data.put("truncated", totalMatched > items.size());
        return data;
    }

    static Map<String, Object> toToolCallListItem(RunToolCallEntity call, boolean subagent) {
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

    static Map<String, Object> toMatchedToolCallItem(
            RunToolCallEntity call, boolean subagent, String matchedIn, String snippet) {
        Map<String, Object> item = toToolCallListItem(call, subagent);
        item.put("matched_in", matchedIn);
        item.put("snippet", snippet);
        return item;
    }

    static Map<String, Object> toMessageItem(ConversationMessageEntity msg, String snippet) {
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

    static String resolveToolName(RunToolCallEntity call) {
        return call.getFunctionName() != null && !call.getFunctionName().isBlank()
                ? call.getFunctionName()
                : (call.getToolId() != null ? call.getToolId() : "");
    }

    static boolean containsIgnoreCase(String text, String lowerQuery) {
        return text != null && text.toLowerCase(Locale.ROOT).contains(lowerQuery);
    }

    static int indexOfIgnoreCase(String text, String lowerQuery) {
        return (text == null || text.isEmpty() || lowerQuery.isEmpty())
                ? -1
                : text.toLowerCase(Locale.ROOT).indexOf(lowerQuery);
    }

    static String extractSnippetAround(String text, int matchIndex, int matchLength, int maxChars) {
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

    static String truncate(String text, int maxChars) {
        return text == null ? "" : (text.length() <= maxChars ? text : text.substring(0, maxChars) + "...");
    }

    record ToolCallMatch(String matchedIn, String snippet) {
    }
}
