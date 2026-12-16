package com.athena.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "athena.tool.retry")
public record RetryProperties(
        @DefaultValue("2") int maxRetries,
        @DefaultValue("300") long initialBackoffMs,
        @DefaultValue("2000") long maxBackoffMs,
        @DefaultValue("30000") long totalTimeoutMs,
        @DefaultValue("2") int sameArgsCircuitLimit,
        @DefaultValue("3") int sameToolCircuitLimit) {

    public static RetryProperties defaults() {
        return new RetryProperties(2, 300L, 2000L, 30000L, 2, 3);
    }
}
