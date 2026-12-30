package com.athena.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "athena.workers.graph")
public record GraphWorkerProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("4") int workerConcurrency,
        @DefaultValue("30") int leaseSeconds,
        @DefaultValue("5") int heartbeatSeconds,
        @DefaultValue("500") long queuePollMillis,
        @DefaultValue("5") int reclaimSeconds,
        @DefaultValue("30") int shutdownDrainSeconds,
        @DefaultValue("3000") long interruptGraceMillis,
        @DefaultValue("2") int nodeMaxRetries,
        @DefaultValue("200") long nodeInitialBackoffMillis) {

    @ConstructorBinding
    public GraphWorkerProperties {
        workerConcurrency = Math.max(1, workerConcurrency);
        leaseSeconds = Math.max(5, leaseSeconds);
        heartbeatSeconds = Math.max(1, heartbeatSeconds);
        queuePollMillis = Math.max(50L, queuePollMillis);
        reclaimSeconds = Math.max(1, reclaimSeconds);
        shutdownDrainSeconds = Math.max(0, shutdownDrainSeconds);
        interruptGraceMillis = Math.max(100L, interruptGraceMillis);
        nodeMaxRetries = Math.max(0, nodeMaxRetries);
        nodeInitialBackoffMillis = Math.max(0L, nodeInitialBackoffMillis);
    }

    public GraphWorkerProperties(
            boolean enabled,
            int workerConcurrency,
            int leaseSeconds,
            int heartbeatSeconds,
            long queuePollMillis,
            int reclaimSeconds,
            int shutdownDrainSeconds,
            long interruptGraceMillis) {
        this(
                enabled,
                workerConcurrency,
                leaseSeconds,
                heartbeatSeconds,
                queuePollMillis,
                reclaimSeconds,
                shutdownDrainSeconds,
                interruptGraceMillis,
                2,
                200L);
    }

    public static GraphWorkerProperties defaults() {
        return new GraphWorkerProperties(true, 4, 30, 5, 500L, 5, 30, 3000L, 2, 200L);
    }
}
