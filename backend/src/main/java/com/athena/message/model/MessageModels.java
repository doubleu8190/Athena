package com.athena.message.model;

import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.enums.ConversationMessageRole;
import com.athena.message.enums.ConversationMessageStatus;
import com.athena.message.model.MessagePart.ArtifactRef;
import com.athena.message.model.MessagePart.FileRefPart;
import com.athena.message.model.MessagePart.OpenAiToolCall;
import com.athena.message.model.MessagePart.TextPart;
import com.athena.message.model.MessagePart.ToolCallPart;
import com.athena.message.model.MessagePart.ToolCallsPart;
import com.athena.message.model.MessagePart.ToolResultPart;
import com.athena.message.model.MessagePart.UnknownPart;
import com.athena.web.DomainException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;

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
            ConversationMessageRole role,
            ConversationMessageStatus status,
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
     * 按白名单投影多模态消息内容块，过滤未定义内部字段，拒绝非法或内部专用类型（返回 422）。
     */
    public static List<Map<String, Object>> projectParts(List<MessagePart> rawParts) {
        if (rawParts == null || rawParts.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> projected = new ArrayList<>(rawParts.size());
        for (MessagePart item : rawParts) {
            Map<String, Object> part = new LinkedHashMap<>();
            switch (item) {
                case null ->
                        throw new DomainException(
                                HttpStatus.UNPROCESSABLE_ENTITY, "stored_message_invalid");
                case TextPart p -> {
                    part.put("type", "text");
                    part.put("text", requireNonNull(p.text()));
                }
                case FileRefPart p -> {
                    part.put("type", "file_ref");
                    part.put("file_id", requireNonNull(p.fileId()));
                    part.put("filename", requireNonNull(p.filename()));
                    part.put("mime_type", p.mimeType());
                    part.put("size_bytes", p.sizeBytes());
                }
                case ToolCallPart p -> {
                    part.put("type", "tool_call");
                    part.put("tool_call_id", requireNonNull(p.toolCallId()));
                    part.put("name", requireNonNull(p.name()));
                    part.put("arguments", p.arguments() != null ? p.arguments() : Map.of());
                }
                case ToolResultPart p -> {
                    part.put("type", "tool_result");
                    part.put("tool_call_id", requireNonNull(p.toolCallId()));
                    part.put("status", requireNonNull(p.status().value()));
                    part.put("output", p.output());
                    part.put("artifacts", projectArtifacts(p.artifacts()));
                }
                case ToolCallsPart ignored ->
                        throw new DomainException(
                                HttpStatus.UNPROCESSABLE_ENTITY, "stored_message_invalid");
                case UnknownPart ignored ->
                        throw new DomainException(
                                HttpStatus.UNPROCESSABLE_ENTITY, "stored_message_invalid");
            }
            projected.add(part);
        }
        return projected;
    }

    private static List<ArtifactFileRefResponse> projectArtifacts(List<ArtifactRef> rawArtifacts) {
        if (rawArtifacts == null) {
            return List.of();
        }
        List<ArtifactFileRefResponse> artifacts = new ArrayList<>(rawArtifacts.size());
        for (ArtifactRef ref : rawArtifacts) {
            if (ref == null || ref.sizeBytes() == null || ref.sizeBytes() < 0) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "stored_message_invalid");
            }
            artifacts.add(
                    new ArtifactFileRefResponse(
                            requireNonNull(ref.fileId()),
                            requireNonNull(ref.filename()),
                            ref.label(),
                            requireNonNull(ref.mimeType()),
                            ref.sizeBytes()));
        }
        return artifacts;
    }

    private static String requireNonNull(String val) {
        if (val == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "stored_message_invalid");
        }
        return val;
    }

    /**
     * 顺序提取消息 parts 中所有文本块内容并以换行拼接。
     */
    public static String extractText(List<MessagePart> parts) {
        if (parts == null || parts.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (MessagePart part : parts) {
            if (part instanceof TextPart tp && tp.text() != null) {
                if (!sb.isEmpty()) {
                    sb.append('\n');
                }
                sb.append(tp.text());
            }
        }
        return sb.toString();
    }

    /**
     * 顺序提取消息 parts 中所有 tool_calls 块携带的工具调用对象（OpenAI 兼容 Map 结构）。
     */
    public static List<Map<String, Object>> extractToolCalls(List<MessagePart> parts) {
        if (parts == null || parts.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (MessagePart part : parts) {
            if (part instanceof ToolCallsPart tcp && tcp.toolCalls() != null) {
                for (OpenAiToolCall tc : tcp.toolCalls()) {
                    if (tc != null) {
                        result.add(tc.toMap());
                    }
                }
            }
        }
        return result;
    }

    /**
     * 在消息 parts 中按 toolCallId 查找对应的 arguments JSON 字符串。
     */
    public static String findToolCallArgumentsJson(List<MessagePart> parts, String toolCallId) {
        if (parts == null || toolCallId == null) {
            return null;
        }
        for (MessagePart part : parts) {
            if (part instanceof ToolCallsPart tcp && tcp.toolCalls() != null) {
                for (OpenAiToolCall tc : tcp.toolCalls()) {
                    if (tc != null
                            && toolCallId.equals(tc.id())
                            && tc.function() != null
                            && tc.function().arguments() != null) {
                        return tc.function().arguments();
                    }
                }
            }
        }
        return null;
    }
}
