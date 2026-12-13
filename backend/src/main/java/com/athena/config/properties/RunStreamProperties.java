package com.athena.config.properties;

public class RunStreamProperties {
    private int terminalRetentionHours = 24;
    private long reconcileIntervalMs = 10_000L;
    private long heartbeatIntervalMs = 10_000L;
    private long readBlockMs = 1_000L;
    private int readCount = 100;
    private long maxPayloadBytesPerRun = 16L * 1024L * 1024L;
    private long maxBatchBytes = 1024L * 1024L;
    private int epochRetentionDays = 7;

    public int getTerminalRetentionHours() {
        return terminalRetentionHours;
    }

    public void setTerminalRetentionHours(int terminalRetentionHours) {
        this.terminalRetentionHours = terminalRetentionHours;
    }

    public long getReconcileIntervalMs() {
        return reconcileIntervalMs;
    }

    public void setReconcileIntervalMs(long reconcileIntervalMs) {
        this.reconcileIntervalMs = reconcileIntervalMs;
    }

    public long getHeartbeatIntervalMs() {
        return heartbeatIntervalMs;
    }

    public void setHeartbeatIntervalMs(long heartbeatIntervalMs) {
        this.heartbeatIntervalMs = heartbeatIntervalMs;
    }

    public long getReadBlockMs() {
        return readBlockMs;
    }

    public void setReadBlockMs(long readBlockMs) {
        this.readBlockMs = readBlockMs;
    }

    public int getReadCount() {
        return readCount;
    }

    public void setReadCount(int readCount) {
        this.readCount = readCount;
    }

    public long getMaxPayloadBytesPerRun() {
        return maxPayloadBytesPerRun;
    }

    public void setMaxPayloadBytesPerRun(long maxPayloadBytesPerRun) {
        this.maxPayloadBytesPerRun = maxPayloadBytesPerRun;
    }

    public long getMaxBatchBytes() {
        return maxBatchBytes;
    }

    public void setMaxBatchBytes(long maxBatchBytes) {
        this.maxBatchBytes = maxBatchBytes;
    }

    public int getEpochRetentionDays() {
        return epochRetentionDays;
    }

    public void setEpochRetentionDays(int epochRetentionDays) {
        this.epochRetentionDays = epochRetentionDays;
    }
}
