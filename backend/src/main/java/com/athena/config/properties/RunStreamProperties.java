package com.athena.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "athena.run-stream")
public record RunStreamProperties(
        @DefaultValue("24") int terminalRetentionHours,
        @DefaultValue("10000") long reconcileIntervalMs,
        @DefaultValue("10000") long heartbeatIntervalMs,
        @DefaultValue("1000") long readBlockMs,
        @DefaultValue("100") int readCount,
        @DefaultValue("16777216") long maxPayloadBytesPerRun,
        @DefaultValue("1048576") long maxBatchBytes,
        @DefaultValue("7") int epochRetentionDays,
        @DefaultValue("1800000") long maxConnectionDurationMs,
        @DefaultValue("500") int maxConnections,
        @DefaultValue("10") int maxConnectionsPerUser,
        @DefaultValue("1") int notifyPubSubConnections) {

    public static RunStreamProperties defaults() {
        return new RunStreamProperties(
                24,
                10_000L,
                10_000L,
                1_000L,
                100,
                16L * 1024L * 1024L,
                1024L * 1024L,
                7,
                1_800_000L,
                500,
                10,
                1);
    }
}
