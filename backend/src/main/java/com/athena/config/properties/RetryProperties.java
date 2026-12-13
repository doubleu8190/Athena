package com.athena.config.properties;

public class RetryProperties {
    private int maxRetries = 2;
    private long initialBackoffMs = 300;
    private long maxBackoffMs = 2000;
    private long totalTimeoutMs = 30000;
    private int sameArgsCircuitLimit = 2;
    private int sameToolCircuitLimit = 3;

    public int getMaxRetries() {
        return maxRetries;
    }

    public void setMaxRetries(int maxRetries) {
        this.maxRetries = maxRetries;
    }

    public long getInitialBackoffMs() {
        return initialBackoffMs;
    }

    public void setInitialBackoffMs(long initialBackoffMs) {
        this.initialBackoffMs = initialBackoffMs;
    }

    public long getMaxBackoffMs() {
        return maxBackoffMs;
    }

    public void setMaxBackoffMs(long maxBackoffMs) {
        this.maxBackoffMs = maxBackoffMs;
    }

    public long getTotalTimeoutMs() {
        return totalTimeoutMs;
    }

    public void setTotalTimeoutMs(long totalTimeoutMs) {
        this.totalTimeoutMs = totalTimeoutMs;
    }

    public int getSameArgsCircuitLimit() {
        return sameArgsCircuitLimit;
    }

    public void setSameArgsCircuitLimit(int sameArgsCircuitLimit) {
        this.sameArgsCircuitLimit = sameArgsCircuitLimit;
    }

    public int getSameToolCircuitLimit() {
        return sameToolCircuitLimit;
    }

    public void setSameToolCircuitLimit(int sameToolCircuitLimit) {
        this.sameToolCircuitLimit = sameToolCircuitLimit;
    }
}
