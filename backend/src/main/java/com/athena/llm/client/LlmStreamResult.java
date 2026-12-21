package com.athena.llm.client;

import java.util.List;

/**
 * 协议无关的统一流式调用返回值。
 */
public record LlmStreamResult(
        String content,
        String reasoningContent,
        List<LlmToolCall> toolCalls,
        LlmFinishReason finishReason,
        LlmUsage usage) {

    public LlmStreamResult {
        content = content != null ? content : "";
        reasoningContent = reasoningContent != null ? reasoningContent : "";
        toolCalls = toolCalls != null ? List.copyOf(toolCalls) : List.of();
        finishReason = finishReason != null ? finishReason : LlmFinishReason.UNKNOWN;
    }
}
