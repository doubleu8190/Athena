package com.athena.message.model;

import com.athena.graph.projection.ConversationMessageViewEntity;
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
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;
import org.springframework.http.HttpStatus;

public final class MessageModels {

    private MessageModels() {
    }

    public record ArtifactFileRefResponse(
            String fileId, String filename, String label, String mimeType, long sizeBytes) {
    }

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

        public static ConversationMessageResponse fromView(
                ConversationMessageViewEntity view, boolean hasReasoning) {
            return new ConversationMessageResponse(
                    view.getId(),
                    view.getSessionId(),
                    mapRole(view.getRole()),
                    mapStatus(view.getStatus()),
                    view.getSequence() != null ? view.getSequence() : 0L,
                    view.getParts() == null
                        ? List.of()
                        : view.getParts().stream().map(com.athena.graph.projection.MessagePart::toMap).toList(),
                    view.getReplyToMessageId(),
                    view.getRunId(),
                    view.getCreatedAt(),
                    view.getCompletedAt(),
                    hasReasoning);
        }

        private static ConversationMessageRole mapRole(String raw) {
            if (raw != null && "USER".equals(raw.trim().toUpperCase(Locale.ROOT))) {
                return ConversationMessageRole.USER;
            }
            return ConversationMessageRole.ASSISTANT;
        }

        private static ConversationMessageStatus mapStatus(String raw) {
            if (raw == null) {
                return ConversationMessageStatus.COMPLETED;
            }
            return switch (raw.trim().toUpperCase(Locale.ROOT)) {
                case "STREAMING" -> ConversationMessageStatus.STREAMING;
                case "FAILED" -> ConversationMessageStatus.FAILED;
                case "CANCELLED" -> ConversationMessageStatus.CANCELLED;
                default -> ConversationMessageStatus.COMPLETED;
            };
        }
    }

    public record ConversationMessageListResponse(
            List<ConversationMessageResponse> items, Long nextBeforeSequence) {
    }

    public static List<Map<String, Object>> projectParts(List<MessagePart> rawParts) {
        if (rawParts == null || rawParts.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> projected = new ArrayList<>(rawParts.size());
        for (MessagePart item : rawParts) {
            Map<String, Object> part = new LinkedHashMap<>();
            switch (item) {
                case null ->
                    throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "stored_message_invalid");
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
                    throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "stored_message_invalid");
                case UnknownPart ignored ->
                    throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "stored_message_invalid");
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
            if (ref == null) {
                continue;
            }
            artifacts.add(new ArtifactFileRefResponse(
                    ref.fileId(), ref.filename(), ref.label(), ref.mimeType(), ref.sizeBytes()));
        }
        return artifacts;
    }

    public static String extractText(List<MessagePart> parts) {
        if (parts == null || parts.isEmpty()) {
            return "";
        }
        return parts.stream()
                .filter(TextPart.class::isInstance)
                .map(TextPart.class::cast)
                .map(TextPart::text)
                .filter(Objects::nonNull)
                .reduce("", (a, b) -> a.isEmpty() ? b : a + "\n" + b);
    }

    public static String extractViewText(List<com.athena.graph.projection.MessagePart> parts) {
        if (parts == null || parts.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (com.athena.graph.projection.MessagePart part : parts) {
            if (part != null && "text".equals(part.getType()) && part.getText() != null) {
                if (!sb.isEmpty()) {
                    sb.append('\n');
                }
                sb.append(part.getText());
            }
        }
        return sb.toString();
    }

    public static Stream<OpenAiToolCall> streamToolCalls(List<MessagePart> parts) {
        if (parts == null || parts.isEmpty()) {
            return Stream.empty();
        }
        return parts.stream()
                .filter(ToolCallsPart.class::isInstance)
                .map(ToolCallsPart.class::cast)
                .flatMap(p -> p.toolCalls().stream());
    }

    private static <T> T requireNonNull(T value) {
        if (value == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "stored_message_invalid");
        }
        return value;
    }
}
