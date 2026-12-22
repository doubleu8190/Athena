package com.athena.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "athena.tool")
public record ToolProperties(
        RetryProperties retry,
        @DefaultValue("10") int historySearchDefaultLimit,
        @DefaultValue("20") int historySearchMaxLimit,
        @DefaultValue("8000") int toolCallResultDefaultLength,
        @DefaultValue("16000") int toolCallResultMaxLength) {

    public ToolProperties {
        if (retry == null) {
            retry = RetryProperties.defaults();
        }
    }

    public int effectiveHistorySearchMaxLimit() {
        return Math.max(1, historySearchMaxLimit);
    }

    public int effectiveHistorySearchDefaultLimit() {
        int max = effectiveHistorySearchMaxLimit();
        return Math.min(Math.max(1, historySearchDefaultLimit), max);
    }

    public int effectiveToolCallResultMaxLength() {
        return Math.max(1, toolCallResultMaxLength);
    }

    public int effectiveToolCallResultDefaultLength() {
        int max = effectiveToolCallResultMaxLength();
        return Math.min(Math.max(1, toolCallResultDefaultLength), max);
    }

    public static ToolProperties defaults() {
        return new ToolProperties(RetryProperties.defaults(), 10, 20, 8000, 16000);
    }
}
