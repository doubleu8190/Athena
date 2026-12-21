package com.athena.llm.client;

/**
 * 协议无关的统一非流式调用返回值。
 */
public record LlmCompleteResult(
        String content, LlmFinishReason finishReason, LlmUsage usage) {

    public LlmCompleteResult {
        content = content != null ? content : "";
        finishReason = finishReason != null ? finishReason : LlmFinishReason.UNKNOWN;
    }
}
