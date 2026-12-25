package com.athena.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "athena.workers.graph")
public record GraphWorkerProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("4") int workerConcurrency,
        @DefaultValue("30") int leaseSeconds,
        @DefaultValue("5") int heartbeatSeconds,
        @DefaultValue("300") int executionSeconds,
        @DefaultValue("500") long queuePollMillis,
        @DefaultValue("5") int reclaimSeconds,
        @DefaultValue("30") int shutdownDrainSeconds,
        @DefaultValue("3000") long interruptGraceMillis) {

    public GraphWorkerProperties {
        workerConcurrency = Math.max(1, workerConcurrency);
        leaseSeconds = Math.max(5, leaseSeconds);
        heartbeatSeconds = Math.max(1, heartbeatSeconds);
        executionSeconds = Math.max(10, executionSeconds);
        queuePollMillis = Math.max(50L, queuePollMillis);
        reclaimSeconds = Math.max(1, reclaimSeconds);
        shutdownDrainSeconds = Math.max(0, shutdownDrainSeconds);
        interruptGraceMillis = Math.max(100L, interruptGraceMillis);
    }

    public static GraphWorkerProperties defaults() {
        return new GraphWorkerProperties(false, 4, 30, 5, 300, 500L, 5, 30, 3000L);
    }
}
