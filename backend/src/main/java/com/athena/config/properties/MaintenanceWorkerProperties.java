package com.athena.config.properties;

public class MaintenanceWorkerProperties {
    private boolean enabled = true;
    private long initialDelaySeconds = 60;
    private long intervalSeconds = 3600;
    private int batchSize = 50;
    private int authSessionRetentionDays = 30;
    private int idempotencyRetentionDays = 7;
    private int softDeletedSessionRetentionDays = 30;
    private int orphanEvalSessionRetentionHours = 24;
    private boolean memoryReconcileEnabled = true;
    private int memoryReconcilePageSize = 200;
    private int memoryReconcileMaxPages = 50;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public long getInitialDelaySeconds() {
        return initialDelaySeconds;
    }

    public void setInitialDelaySeconds(long initialDelaySeconds) {
        this.initialDelaySeconds = Math.max(0L, initialDelaySeconds);
    }

    public long getIntervalSeconds() {
        return intervalSeconds;
    }

    public void setIntervalSeconds(long intervalSeconds) {
        this.intervalSeconds = Math.max(30L, intervalSeconds);
    }

    public int getBatchSize() {
        return batchSize;
    }

    public void setBatchSize(int batchSize) {
        this.batchSize = Math.max(1, batchSize);
    }

    public int getAuthSessionRetentionDays() {
        return authSessionRetentionDays;
    }

    public void setAuthSessionRetentionDays(int authSessionRetentionDays) {
        this.authSessionRetentionDays = Math.max(1, authSessionRetentionDays);
    }

    public int getIdempotencyRetentionDays() {
        return idempotencyRetentionDays;
    }

    public void setIdempotencyRetentionDays(int idempotencyRetentionDays) {
        this.idempotencyRetentionDays = Math.max(1, idempotencyRetentionDays);
    }

    public int getSoftDeletedSessionRetentionDays() {
        return softDeletedSessionRetentionDays;
    }

    public void setSoftDeletedSessionRetentionDays(int softDeletedSessionRetentionDays) {
        this.softDeletedSessionRetentionDays = Math.max(1, softDeletedSessionRetentionDays);
    }

    public int getOrphanEvalSessionRetentionHours() {
        return orphanEvalSessionRetentionHours;
    }

    public void setOrphanEvalSessionRetentionHours(int orphanEvalSessionRetentionHours) {
        this.orphanEvalSessionRetentionHours = Math.max(1, orphanEvalSessionRetentionHours);
    }

    public boolean isMemoryReconcileEnabled() {
        return memoryReconcileEnabled;
    }

    public void setMemoryReconcileEnabled(boolean memoryReconcileEnabled) {
        this.memoryReconcileEnabled = memoryReconcileEnabled;
    }

    public int getMemoryReconcilePageSize() {
        return memoryReconcilePageSize;
    }

    public void setMemoryReconcilePageSize(int memoryReconcilePageSize) {
        this.memoryReconcilePageSize = Math.max(10, memoryReconcilePageSize);
    }

    public int getMemoryReconcileMaxPages() {
        return memoryReconcileMaxPages;
    }

    public void setMemoryReconcileMaxPages(int memoryReconcileMaxPages) {
        this.memoryReconcileMaxPages = Math.max(1, memoryReconcileMaxPages);
    }
}
