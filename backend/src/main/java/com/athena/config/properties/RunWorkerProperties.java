package com.athena.config.properties;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "athena.workers.run")
public record RunWorkerProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("4") int workerConcurrency,
        @DefaultValue("30") int leaseSeconds,
        @DefaultValue("5") int heartbeatSeconds,
        @DefaultValue("300") int executionSeconds,
        @DefaultValue("1.0") double cancelPollSeconds,
        @DefaultValue("1.0") double queuePollSeconds,
        @DefaultValue("5.0") double reclaimSeconds,
        @DefaultValue("30.0") double toolTimeoutSeconds,
        @DefaultValue("4") int toolConcurrency,
        @DefaultValue("30.0") double shutdownDrainSeconds,
        @DefaultValue("true") boolean contextCacheEnabled,
        @DefaultValue("86400") int contextCacheTtlSeconds,
        @DefaultValue("2097152") int contextCacheMaxBytes,
        @DefaultValue("30") int subagentDefaultMaxLlmRequests,
        @DefaultValue("200") int subagentDefaultTimeoutSeconds,
        @DefaultValue("15") int cancelGraceSeconds) {

    public RunWorkerProperties {
        contextCacheTtlSeconds = Math.max(60, contextCacheTtlSeconds);
        contextCacheMaxBytes = Math.max(1024, contextCacheMaxBytes);
        subagentDefaultMaxLlmRequests = Math.max(1, subagentDefaultMaxLlmRequests);
        subagentDefaultTimeoutSeconds = Math.max(1, subagentDefaultTimeoutSeconds);
        cancelGraceSeconds = Math.max(1, cancelGraceSeconds);
    }

    // 保底 50ms 避免高频率空转查询数据库
    public Duration resolveCancelPollInterval() {
        if (!Double.isFinite(cancelPollSeconds) || cancelPollSeconds <= 0.0) {
            return Duration.ofSeconds(1);
        }
        long pollMs = Math.max(50L, Math.round(cancelPollSeconds * 1000.0));
        return Duration.ofMillis(pollMs);
    }

    public static Duration resolveCancelPollInterval(
            RunWorkerProperties runWorkerProperties, LlmProperties llmProperties) {
        if (runWorkerProperties != null) {
            return runWorkerProperties.resolveCancelPollInterval();
        }
        return (llmProperties != null ? llmProperties : LlmProperties.defaults())
                .resolveCancelPollInterval();
    }

    public static RunWorkerProperties defaults() {
        return new RunWorkerProperties(
                true,
                4,
                30,
                5,
                300,
                1.0,
                1.0,
                5.0,
                30.0,
                4,
                30.0,
                true,
                86400,
                2 * 1024 * 1024,
                8,
                120,
                15);
    }
}
