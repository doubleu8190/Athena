package com.athena.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "athena.run-stream")
public record RunStreamProperties(
        @DefaultValue("1000") long readBlockMs,
        @DefaultValue("100") int readCount,
        @DefaultValue("16777216") long maxPayloadBytesPerRun,
        @DefaultValue("1800000") long maxConnectionDurationMs) {

    public static RunStreamProperties defaults() {
        return new RunStreamProperties(1_000L, 100, 16L * 1024L * 1024L, 1_800_000L);
    }
}
