package com.athena.message.model;

import com.athena.web.DomainException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import com.athena.message.entity.ConversationMessageEntity;

/**
 * 会话消息历史 HTTP DTO 与 parts 投影工具。
 */
public final class MessageModels {

    private MessageModels() {}

    public record ArtifactFileRefResponse(
            String fileId, String filename, String label, String mimeType, long sizeBytes) {}

    public record ConversationMessageResponse(
            String id,
            String sessionId,
            String role,
            String status,
            long sequence,
            List<Map<String, Object>> parts,
            String replyToMessageId,
            String runId,
            Instant createdAt,
            Instant completedAt,
            boolean hasReasoning) {

        public static ConversationMessageResponse fromEntity(ConversationMessageEntity entity) {
            return new ConversationMessageResponse(
                    entity.getId(),
                    entity.getSessionId(),
                    entity.getRole(),
                    entity.getStatus(),
                    entity.getSequence() != null ? entity.getSequence() : 0L,
                    projectParts(entity.getParts()),
                    entity.getReplyToMessageId(),
                    entity.getRunId(),
                    entity.getCreatedAt(),
                    entity.getCompletedAt(),
                    entity.getHasReasoning());
        }
    }

    public record ConversationMessageListResponse(
            List<ConversationMessageResponse> items, Long nextBeforeSequence) {}

    /**
     * 按白名单投影多模态消息内容块，过滤未定义内部字段。
     */
    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> projectParts(List<Object> rawParts) {
        if (rawParts == null || rawParts.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> projected = new ArrayList<>(rawParts.size());
        for (Object item : rawParts) {
            if (!(item instanceof Map<?, ?> rawMap)) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "stored_message_invalid");
            }
            Object typeObj = rawMap.get("type");
            if (!(typeObj instanceof String partType)) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "stored_message_invalid");
            }
            Map<String, Object> part = new LinkedHashMap<>();
            switch (partType) {
                case "text" -> {
                    part.put("type", "text");
                    part.put("text", requireString(rawMap, "text"));
                }
                case "file_ref" -> {
                    part.put("type", "file_ref");
                    part.put("file_id", requireString(rawMap, "file_id"));
                    part.put("filename", requireString(rawMap, "filename"));
                    part.put("mime_type", optionalString(rawMap, "mime_type"));
                    Object sizeObj = rawMap.get("size_bytes");
                    part.put(
                            "size_bytes",
                            sizeObj instanceof Number n ? n.longValue() : null);
                }
                case "tool_call" -> {
                    part.put("type", "tool_call");
                    part.put("tool_call_id", requireString(rawMap, "tool_call_id"));
                    part.put("name", requireString(rawMap, "name"));
                    Object argsObj = rawMap.get("arguments");
                    part.put(
                            "arguments",
                            argsObj instanceof Map<?, ?> m
                                    ? (Map<String, Object>) m
                                    : Map.of());
                }
                case "tool_result" -> {
                    part.put("type", "tool_result");
                    part.put("tool_call_id", requireString(rawMap, "tool_call_id"));
                    part.put("status", requireString(rawMap, "status"));
                    part.put("output", optionalString(rawMap, "output"));
                    part.put("artifacts", projectArtifacts(rawMap.get("artifacts")));
                }
                default ->
                        throw new DomainException(
                                HttpStatus.UNPROCESSABLE_ENTITY, "stored_message_invalid");
            }
            projected.add(part);
        }
        return projected;
    }

    private static List<ArtifactFileRefResponse> projectArtifacts(Object rawArtifacts) {
        if (rawArtifacts == null) {
            return List.of();
        }
        if (!(rawArtifacts instanceof List<?> list)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "stored_message_invalid");
        }
        List<ArtifactFileRefResponse> artifacts = new ArrayList<>(list.size());
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map)) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "stored_message_invalid");
            }
            Object sizeObj = map.get("size_bytes");
            if (!(sizeObj instanceof Number n) || n.longValue() < 0) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "stored_message_invalid");
            }
            artifacts.add(
                    new ArtifactFileRefResponse(
                            requireString(map, "file_id"),
                            requireString(map, "filename"),
                            optionalString(map, "label"),
                            requireString(map, "mime_type"),
                            n.longValue()));
        }
        return artifacts;
    }

    private static String requireString(Map<?, ?> map, String key) {
        Object val = map.get(key);
        if (!(val instanceof String s)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "stored_message_invalid");
        }
        return s;
    }

    private static String optionalString(Map<?, ?> map, String key) {
        Object val = map.get(key);
        return val instanceof String s ? s : null;
    }

    /**
     * 顺序提取消息 parts 中所有文本块内容并以换行拼接。
     */
    public static String extractText(List<Object> parts) {
        if (parts == null || parts.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Object rawPart : parts) {
            if (rawPart instanceof Map<?, ?> part && part.get("text") instanceof String text) {
                if (!sb.isEmpty()) {
                    sb.append('\n');
                }
                sb.append(text);
            }
        }
        return sb.toString();
    }

    /**
     * 顺序提取消息 parts 中所有 tool_calls 块携带的工具调用对象。
     */
    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> extractToolCalls(List<Object> parts) {
        if (parts == null || parts.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> result = new java.util.ArrayList<>();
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

    /**
     * 在消息 parts 中按 toolCallId 查找对应的 arguments JSON 字符串。
     */
    public static String findToolCallArgumentsJson(List<Object> parts, String toolCallId) {
        if (parts == null || toolCallId == null) {
            return null;
        }
        for (Map<String, Object> tcMap : extractToolCalls(parts)) {
            if (toolCallId.equals(tcMap.get("id"))
                    && tcMap.get("function") instanceof Map<?, ?> fn
                    && fn.get("arguments") instanceof String argsJson) {
                return argsJson;
            }
        }
        return null;
    }
}
