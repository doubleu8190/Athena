package com.athena.config.properties;

import java.time.Duration;

public class RunWorkerProperties {
    private boolean enabled = true;
    private int workerConcurrency = 4;
    private int leaseSeconds = 30;
    private int heartbeatSeconds = 5;
    private int executionSeconds = 300;
    private double cancelPollSeconds = 1.0;
    private double queuePollSeconds = 1.0;
    private double reclaimSeconds = 5.0;
    private double toolTimeoutSeconds = 30.0;
    private int toolConcurrency = 4;
    private double shutdownDrainSeconds = 30.0;
    private boolean contextCacheEnabled = true;
    private int contextCacheTtlSeconds = 86400;
    private int contextCacheMaxBytes = 2 * 1024 * 1024;
    private int subagentDefaultMaxLlmRequests = 8;
    private int subagentDefaultTimeoutSeconds = 120;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getWorkerConcurrency() {
        return workerConcurrency;
    }

    public void setWorkerConcurrency(int workerConcurrency) {
        this.workerConcurrency = workerConcurrency;
    }

    public int getLeaseSeconds() {
        return leaseSeconds;
    }

    public void setLeaseSeconds(int leaseSeconds) {
        this.leaseSeconds = leaseSeconds;
    }

    public int getHeartbeatSeconds() {
        return heartbeatSeconds;
    }

    public void setHeartbeatSeconds(int heartbeatSeconds) {
        this.heartbeatSeconds = heartbeatSeconds;
    }

    public int getExecutionSeconds() {
        return executionSeconds;
    }

    public void setExecutionSeconds(int executionSeconds) {
        this.executionSeconds = executionSeconds;
    }

    public double getCancelPollSeconds() {
        return cancelPollSeconds;
    }

    public void setCancelPollSeconds(double cancelPollSeconds) {
        this.cancelPollSeconds = cancelPollSeconds;
    }

    public double getQueuePollSeconds() {
        return queuePollSeconds;
    }

    public void setQueuePollSeconds(double queuePollSeconds) {
        this.queuePollSeconds = queuePollSeconds;
    }

    public double getReclaimSeconds() {
        return reclaimSeconds;
    }

    public void setReclaimSeconds(double reclaimSeconds) {
        this.reclaimSeconds = reclaimSeconds;
    }

    public double getToolTimeoutSeconds() {
        return toolTimeoutSeconds;
    }

    public void setToolTimeoutSeconds(double toolTimeoutSeconds) {
        this.toolTimeoutSeconds = toolTimeoutSeconds;
    }

    public int getToolConcurrency() {
        return toolConcurrency;
    }

    public void setToolConcurrency(int toolConcurrency) {
        this.toolConcurrency = toolConcurrency;
    }

    public double getShutdownDrainSeconds() {
        return shutdownDrainSeconds;
    }

    public void setShutdownDrainSeconds(double shutdownDrainSeconds) {
        this.shutdownDrainSeconds = shutdownDrainSeconds;
    }

    public boolean isContextCacheEnabled() {
        return contextCacheEnabled;
    }

    public void setContextCacheEnabled(boolean contextCacheEnabled) {
        this.contextCacheEnabled = contextCacheEnabled;
    }

    public int getContextCacheTtlSeconds() {
        return contextCacheTtlSeconds;
    }

    public void setContextCacheTtlSeconds(int contextCacheTtlSeconds) {
        this.contextCacheTtlSeconds = Math.max(60, contextCacheTtlSeconds);
    }

    public int getContextCacheMaxBytes() {
        return contextCacheMaxBytes;
    }

    public void setContextCacheMaxBytes(int contextCacheMaxBytes) {
        this.contextCacheMaxBytes = Math.max(1024, contextCacheMaxBytes);
    }

    public int getSubagentDefaultMaxLlmRequests() {
        return subagentDefaultMaxLlmRequests;
    }

    public void setSubagentDefaultMaxLlmRequests(int subagentDefaultMaxLlmRequests) {
        this.subagentDefaultMaxLlmRequests = Math.max(1, subagentDefaultMaxLlmRequests);
    }

    public int getSubagentDefaultTimeoutSeconds() {
        return subagentDefaultTimeoutSeconds;
    }

    public void setSubagentDefaultTimeoutSeconds(int subagentDefaultTimeoutSeconds) {
        this.subagentDefaultTimeoutSeconds = Math.max(1, subagentDefaultTimeoutSeconds);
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
        return (llmProperties != null ? llmProperties : new LlmProperties()).resolveCancelPollInterval();
    }
}
