package com.athena.llm.client;

import com.athena.llm.enums.ReasoningEffort;
import java.util.List;

/**
 * 协议无关的统一 LLM 请求对象。
 */
public record LlmRequest(
        List<LlmMessage> messages,
        List<LlmToolDefinition> tools,
        LlmToolChoice toolChoice,
        Integer maxTokens,
        Double temperature,
        Double topP,
        ReasoningEffort reasoningEffort,
        Boolean parallelToolCalls,
        LlmJsonSchemaFormat responseFormat,
        Integer timeoutSeconds,
        Integer totalTimeoutSeconds,
        String promptCacheKey,
        String sessionId) {

    public LlmRequest {
        messages = messages != null ? List.copyOf(messages) : List.of();
        tools = tools != null ? List.copyOf(tools) : List.of();
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private List<LlmMessage> messages = List.of();
        private List<LlmToolDefinition> tools = List.of();
        private LlmToolChoice toolChoice;
        private Integer maxTokens;
        private Double temperature;
        private Double topP;
        private ReasoningEffort reasoningEffort;
        private Boolean parallelToolCalls;
        private LlmJsonSchemaFormat responseFormat;
        private Integer timeoutSeconds;
        private Integer totalTimeoutSeconds;
        private String promptCacheKey;
        private String sessionId;

        private Builder() {
        }

        public Builder messages(List<LlmMessage> messages) {
            this.messages = messages != null ? messages : List.of();
            return this;
        }

        public Builder tools(List<LlmToolDefinition> tools) {
            this.tools = tools != null ? tools : List.of();
            return this;
        }

        public Builder toolChoice(LlmToolChoice toolChoice) {
            this.toolChoice = toolChoice;
            return this;
        }

        public Builder maxTokens(Integer maxTokens) {
            this.maxTokens = maxTokens;
            return this;
        }

        public Builder temperature(Double temperature) {
            this.temperature = temperature;
            return this;
        }

        public Builder topP(Double topP) {
            this.topP = topP;
            return this;
        }

        public Builder reasoningEffort(ReasoningEffort reasoningEffort) {
            this.reasoningEffort = reasoningEffort;
            return this;
        }

        public Builder parallelToolCalls(Boolean parallelToolCalls) {
            this.parallelToolCalls = parallelToolCalls;
            return this;
        }

        public Builder responseFormat(LlmJsonSchemaFormat responseFormat) {
            this.responseFormat = responseFormat;
            return this;
        }

        public Builder timeoutSeconds(Integer timeoutSeconds) {
            this.timeoutSeconds = timeoutSeconds;
            return this;
        }

        public Builder totalTimeoutSeconds(Integer totalTimeoutSeconds) {
            this.totalTimeoutSeconds = totalTimeoutSeconds;
            return this;
        }

        public Builder promptCacheKey(String promptCacheKey) {
            this.promptCacheKey = promptCacheKey;
            return this;
        }

        public Builder sessionId(String sessionId) {
            this.sessionId = sessionId;
            return this;
        }

        public LlmRequest build() {
            return new LlmRequest(
                    messages,
                    tools,
                    toolChoice,
                    maxTokens,
                    temperature,
                    topP,
                    reasoningEffort,
                    parallelToolCalls,
                    responseFormat,
                    timeoutSeconds,
                    totalTimeoutSeconds,
                    promptCacheKey,
                    sessionId);
        }
    }
}
