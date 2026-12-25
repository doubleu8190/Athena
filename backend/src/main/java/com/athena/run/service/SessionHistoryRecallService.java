package com.athena.run.service;

import com.athena.config.JacksonConfig;
import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.graph.projection.ConversationMessageViewEntity;
import com.athena.graph.projection.ConversationMessageViewMapper;
import com.athena.graph.projection.ToolCallAuditEntity;
import com.athena.graph.projection.ToolCallAuditMapper;
import com.athena.tool.runtime.SessionHistoryRecallPort;
import com.fasterxml.jackson.core.JsonProcessingException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

@Component
public class SessionHistoryRecallService implements SessionHistoryRecallPort {

    private final ConversationMessageViewMapper messageViewMapper;
    private final ToolCallAuditMapper toolCallAuditMapper;
    private final GraphArtifactStore artifactStore;

    @Autowired
    public SessionHistoryRecallService(
            ConversationMessageViewMapper messageViewMapper,
            ToolCallAuditMapper toolCallAuditMapper,
            @Nullable GraphArtifactStore artifactStore) {
        this.messageViewMapper = messageViewMapper;
        this.toolCallAuditMapper = toolCallAuditMapper;
        this.artifactStore = artifactStore;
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
        String normalizedScope = scope == null || scope.isBlank() ? "all" : scope.trim().toLowerCase(Locale.ROOT);
        String normalizedQuery = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        int safeLimit = Math.max(1, Math.min(50, limit));

        List<Map<String, Object>> toolMatches =
                ("all".equals(normalizedScope) || "tool_calls".equals(normalizedScope))
                        ? searchToolAudits(sessionId, normalizedQuery, safeLimit)
                        : List.of();
        List<Map<String, Object>> messageMatches =
                ("all".equals(normalizedScope) || "messages".equals(normalizedScope))
                        ? searchMessages(sessionId, normalizedQuery, safeLimit, startSeq, endSeq)
                        : List.of();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tool_calls", toolMatches);
        out.put("messages", messageMatches);
        return out;
    }

    private List<Map<String, Object>> searchToolAudits(
            String sessionId, String normalizedQuery, int safeLimit) {
        List<Map<String, Object>> matches = new ArrayList<>();
        for (ToolCallAuditEntity audit : toolCallAuditMapper.listBySessionOrdered(sessionId)) {
            if (matches.size() >= safeLimit) {
                break;
            }
            if (!matchesToolAudit(audit, normalizedQuery)) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("protocol_tool_call_id",
                    audit.getProtocolToolCallId() != null ? audit.getProtocolToolCallId() : audit.getId());
            item.put("tool_name", audit.getFunctionName() != null ? audit.getFunctionName() : audit.getToolId());
            item.put("status", audit.getStatus());
            item.put("summary", audit.getSummaryText() == null ? "" : audit.getSummaryText());
            item.put("ordinal", audit.getOrdinal());
            matches.add(item);
        }
        return matches;
    }

    private List<Map<String, Object>> searchMessages(
            String sessionId, String normalizedQuery, int safeLimit, Long startSeq, Long endSeq) {
        List<Map<String, Object>> matches = new ArrayList<>();
        List<ConversationMessageViewEntity> messages = messageViewMapper.listBySessionBranchRange(
                sessionId, null, startSeq, endSeq, Math.max(safeLimit * 3, 50));
        for (ConversationMessageViewEntity msg : messages) {
            if (matches.size() >= safeLimit) {
                break;
            }
            String text = extractText(msg.getParts());
            if (!normalizedQuery.isEmpty() && !text.toLowerCase(Locale.ROOT).contains(normalizedQuery)) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("message_id", msg.getId());
            item.put("sequence", msg.getSequence());
            item.put("role", msg.getRole());
            item.put("text", text.length() > 500 ? text.substring(0, 500) : text);
            matches.add(item);
        }
        return matches;
    }

    @Override
    public Map<String, Object> getToolCallResult(
            String sessionId,
            String ownerId,
            String toolCallId,
            String part,
            boolean includeArguments,
            int offset,
            int length) {
        return getToolCallResult(sessionId, ownerId, toolCallId, part, includeArguments, offset, length, null);
    }

    @Override
    public Map<String, Object> getToolCallResult(
            String sessionId,
            String ownerId,
            String toolCallId,
            String part,
            boolean includeArguments,
            int offset,
            int length,
            String query) {
        ToolCallAuditEntity audit = toolCallAuditMapper.selectBySessionAndCallId(sessionId, toolCallId);
        if (audit == null) {
            return Map.of("found", false, "error_code", "tool_call_not_found");
        }
        String rawResult = resolveFullResult(audit);
        String rawArgs = toJson(audit.getApprovedArguments() != null
                ? audit.getApprovedArguments()
                : audit.getProposedArguments());
        String target = "arguments".equalsIgnoreCase(part) ? rawArgs : rawResult;
        int safeOffset = Math.max(0, Math.min(offset, target.length()));
        int safeLength = Math.max(1, Math.min(length, 32_000));
        int end = Math.min(target.length(), safeOffset + safeLength);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("found", true);
        out.put("protocol_tool_call_id",
                audit.getProtocolToolCallId() != null ? audit.getProtocolToolCallId() : audit.getId());
        out.put("tool_name", audit.getFunctionName() != null ? audit.getFunctionName() : audit.getToolId());
        out.put("status", audit.getStatus());
        out.put("total_length", target.length());
        out.put("offset", safeOffset);
        out.put("content", target.substring(safeOffset, end));
        out.put("has_more", end < target.length());
        if (includeArguments && !"arguments".equalsIgnoreCase(part)) {
            out.put("arguments", rawArgs);
        }
        if (query != null && !query.isBlank()) {
            out.put("matches", findMatches(target, query.trim()));
        }
        return out;
    }

    private String resolveFullResult(ToolCallAuditEntity audit) {
        if (audit.getResultArtifactId() != null && artifactStore != null && audit.getThreadId() != null) {
            return artifactStore.readText(audit.getThreadId(), audit.getResultArtifactId())
                    .orElse(audit.getOutputText() == null ? "" : audit.getOutputText());
        }
        return audit.getOutputText() == null ? "" : audit.getOutputText();
    }

    private static boolean matchesToolAudit(ToolCallAuditEntity audit, String query) {
        if (query.isEmpty()) {
            return true;
        }
        String fn = audit.getFunctionName() == null ? "" : audit.getFunctionName().toLowerCase(Locale.ROOT);
        String summary = audit.getSummaryText() == null ? "" : audit.getSummaryText().toLowerCase(Locale.ROOT);
        String out = audit.getOutputText() == null ? "" : audit.getOutputText().toLowerCase(Locale.ROOT);
        return fn.contains(query) || summary.contains(query) || out.contains(query);
    }

    private static String extractText(List<Map<String, Object>> parts) {
        if (parts == null || parts.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> part : parts) {
            if (part != null && "text".equals(part.get("type")) && part.get("text") instanceof String s) {
                if (!sb.isEmpty()) {
                    sb.append('\n');
                }
                sb.append(s);
            }
        }
        return sb.toString();
    }

    private static List<String> findMatches(String text, String query) {
        String[] terms = query.toLowerCase(Locale.ROOT).split("\\s+");
        String[] lines = text.split("\n");
        List<String> hits = new ArrayList<>();
        for (int i = 0; i < lines.length && hits.size() < 20; i++) {
            String lower = lines[i].toLowerCase(Locale.ROOT);
            for (String term : terms) {
                if (!term.isEmpty() && lower.contains(term)) {
                    int from = Math.max(0, i - 1);
                    int to = Math.min(lines.length, i + 2);
                    hits.add(String.join("\n", java.util.Arrays.copyOfRange(lines, from, to)));
                    break;
                }
            }
        }
        return hits;
    }

    private static String toJson(Map<String, Object> map) {
        try {
            return JacksonConfig.sharedJsonMapper().writeValueAsString(map == null ? Map.of() : map);
        } catch (JsonProcessingException e) {
            return "{}";
        }
    }
}
