package com.athena.message.model;

import com.athena.graph.projection.ConversationMessageViewEntity;
import com.athena.message.enums.ConversationMessageRole;
import com.athena.message.enums.ConversationMessageStatus;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class MessageModels {

    private MessageModels() {}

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
                            : view.getParts().stream()
                                    .map(com.athena.graph.projection.MessagePart::toMap)
                                    .toList(),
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
            List<ConversationMessageResponse> items, Long nextBeforeSequence) {}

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
}
