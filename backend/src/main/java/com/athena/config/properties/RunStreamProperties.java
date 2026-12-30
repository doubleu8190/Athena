package com.athena.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "athena.run-stream")
public record RunStreamProperties(
        @DefaultValue("1000") long readBlockMs,
        @DefaultValue("100") int readCount,
        @DefaultValue("15000") long heartbeatIntervalMs,
        @DefaultValue("0") long maxConnectionDurationMs) {

    public static RunStreamProperties defaults() {
        return new RunStreamProperties(1_000L, 100, 15_000L, 0L);
    }
}
