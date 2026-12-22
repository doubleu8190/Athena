package com.athena.llm.client;

/**
 * 跨协议统一的 Token 用量记录。
 */
public record LlmUsage(
        Integer inputTokens,
        Integer outputTokens,
        Integer totalTokens,
        Integer cachedInputTokens) {

    public LlmUsage(Integer inputTokens, Integer outputTokens, Integer totalTokens) {
        this(inputTokens, outputTokens, totalTokens, null);
    }

    public boolean isComplete() {
        return inputTokens != null && outputTokens != null && totalTokens != null;
    }
}
