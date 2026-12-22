package com.athena.llm.client;

import java.util.List;

/**
 * 协议无关的统一对话消息记录。
 */
public record LlmMessage(
        LlmRole role,
        List<LlmContentPart> parts,
        String toolCallId,
        List<LlmToolCall> toolCalls) {

    public LlmMessage {
        role = role != null ? role : LlmRole.USER;
        parts = parts != null ? List.copyOf(parts) : List.of();
        toolCalls = toolCalls != null ? List.copyOf(toolCalls) : List.of();
    }

    public static LlmMessage ofText(LlmRole role, String text) {
        String safe = text != null ? text : "";
        return new LlmMessage(role, List.of(new LlmContentPart.TextPart(safe)), null, List.of());
    }

    public static LlmMessage ofParts(LlmRole role, List<LlmContentPart> parts) {
        return new LlmMessage(role, parts != null ? parts : List.of(), null, List.of());
    }

    public static LlmMessage ofAssistantToolCalls(String text, List<LlmToolCall> toolCalls) {
        List<LlmContentPart> contentParts = (text != null && !text.isEmpty())
                ? List.of(new LlmContentPart.TextPart(text))
                : List.of();
        return new LlmMessage(
                LlmRole.ASSISTANT, contentParts, null, toolCalls != null ? toolCalls : List.of());
    }

    public static LlmMessage ofToolResult(String toolCallId, String content) {
        String safe = content != null ? content : "";
        return new LlmMessage(
                LlmRole.TOOL,
                List.of(new LlmContentPart.TextPart(safe)),
                toolCallId != null ? toolCallId : "",
                List.of());
    }

    public String plainText() {
        if (parts.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (LlmContentPart part : parts) {
            if (part instanceof LlmContentPart.TextPart textPart) {
                sb.append(textPart.text());
            }
        }
        return sb.toString();
    }
}
