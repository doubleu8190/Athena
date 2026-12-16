package com.athena.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "athena.workers.maintenance")
public record MaintenanceWorkerProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("60") long initialDelaySeconds,
        @DefaultValue("3600") long intervalSeconds,
        @DefaultValue("50") int batchSize,
        @DefaultValue("30") int authSessionRetentionDays,
        @DefaultValue("7") int idempotencyRetentionDays,
        @DefaultValue("30") int softDeletedSessionRetentionDays,
        @DefaultValue("24") int orphanEvalSessionRetentionHours,
        @DefaultValue("true") boolean memoryReconcileEnabled,
        @DefaultValue("200") int memoryReconcilePageSize,
        @DefaultValue("50") int memoryReconcileMaxPages) {

    public MaintenanceWorkerProperties {
        initialDelaySeconds = Math.max(0L, initialDelaySeconds);
        intervalSeconds = Math.max(30L, intervalSeconds);
        batchSize = Math.max(1, batchSize);
        authSessionRetentionDays = Math.max(1, authSessionRetentionDays);
        idempotencyRetentionDays = Math.max(1, idempotencyRetentionDays);
        softDeletedSessionRetentionDays = Math.max(1, softDeletedSessionRetentionDays);
        orphanEvalSessionRetentionHours = Math.max(1, orphanEvalSessionRetentionHours);
        memoryReconcilePageSize = Math.max(10, memoryReconcilePageSize);
        memoryReconcileMaxPages = Math.max(1, memoryReconcileMaxPages);
    }

    public static MaintenanceWorkerProperties defaults() {
        return new MaintenanceWorkerProperties(true, 60L, 3600L, 50, 30, 7, 30, 24, true, 200, 50);
    }
}
