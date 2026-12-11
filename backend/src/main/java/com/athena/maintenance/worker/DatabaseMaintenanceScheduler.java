package com.athena.maintenance.worker;

import com.athena.config.AthenaProperties;
import com.athena.config.AthenaProperties.MaintenanceWorkerProperties;
import com.athena.maintenance.mapper.DatabaseMaintenanceMapper;
import com.athena.maintenance.service.SessionPurgeService;
import com.athena.memory.service.MemoryIndexService;
import com.athena.memory.service.MemoryIndexService.ReconcileResult;
import com.athena.preference.mapper.UserMemoryMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 周期性数据库清理与跨存储对账调度器（MG-1 & MG-2）：
 * 清理过期认证会话、幂等请求记录、超期软删除会话、孤儿评测会话，并执行 Qdrant 记忆孤儿向量对账。
 */
@Component
@ConditionalOnProperty(
        prefix = "athena.workers.maintenance",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
@ConditionalOnMissingBean(name = "opsCliRunner")
public class DatabaseMaintenanceScheduler {

    private static final Logger log = LoggerFactory.getLogger(DatabaseMaintenanceScheduler.class);
    private static final int MAX_BATCHES_PER_CYCLE = 10;

    private final DatabaseMaintenanceMapper maintenanceMapper;
    private final SessionPurgeService sessionPurgeService;
    private final MemoryIndexService memoryIndexService;
    private final UserMemoryMapper userMemoryMapper;
    private final MaintenanceWorkerProperties config;
    private final Clock clock;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private ScheduledExecutorService scheduler;

    @Autowired
    public DatabaseMaintenanceScheduler(
            DatabaseMaintenanceMapper maintenanceMapper,
            SessionPurgeService sessionPurgeService,
            Optional<MemoryIndexService> memoryIndexService,
            Optional<UserMemoryMapper> userMemoryMapper,
            AthenaProperties properties,
            Optional<Clock> clock) {
        this(
                maintenanceMapper,
                sessionPurgeService,
                memoryIndexService != null ? memoryIndexService.orElse(null) : null,
                userMemoryMapper != null ? userMemoryMapper.orElse(null) : null,
                properties != null && properties.getWorkers() != null
                        ? properties.getWorkers().getMaintenance()
                        : new MaintenanceWorkerProperties(),
                clock != null ? clock.orElse(Clock.systemUTC()) : Clock.systemUTC());
    }

    DatabaseMaintenanceScheduler(
            DatabaseMaintenanceMapper maintenanceMapper,
            SessionPurgeService sessionPurgeService,
            MemoryIndexService memoryIndexService,
            UserMemoryMapper userMemoryMapper,
            MaintenanceWorkerProperties config,
            Clock clock) {
        this.maintenanceMapper = maintenanceMapper;
        this.sessionPurgeService = sessionPurgeService;
        this.memoryIndexService = memoryIndexService;
        this.userMemoryMapper = userMemoryMapper;
        this.config = config != null ? config : new MaintenanceWorkerProperties();
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    @PostConstruct
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        long intervalSeconds = Math.max(30L, config.getIntervalSeconds());
        scheduler =
                Executors.newSingleThreadScheduledExecutor(
                        r -> {
                            Thread t = new Thread(r, "athena-db-maintenance");
                            t.setDaemon(true);
                            return t;
                        });
        scheduler.scheduleWithFixedDelay(
                this::runMaintenanceCycle, 60L, intervalSeconds, TimeUnit.SECONDS);
        log.info("database_maintenance_scheduler_started interval_seconds={}", intervalSeconds);
    }

    @PreDestroy
    public void stop() {
        running.set(false);
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    /**
     * 执行一轮完整的周期性清理与对账；各阶段独立容错，避免单阶段异常阻断后续阶段。
     */
    public void runMaintenanceCycle() {
        Instant now = clock.instant();
        int batchSize = Math.max(1, config.getBatchSize());

        int purgedAuth = purgeAuthSessions(now, batchSize);
        int purgedIdempotency = purgeIdempotencyRequests(now, batchSize);
        int purgedSoftDeletedSessions = purgeSoftDeletedSessions(now, batchSize);
        int purgedOrphanEvalSessions = purgeOrphanedEvalSessions(now, batchSize);
        int reconciledMemoryOrphans = reconcileMemoryVectors();

        if (purgedAuth > 0
                || purgedIdempotency > 0
                || purgedSoftDeletedSessions > 0
                || purgedOrphanEvalSessions > 0
                || reconciledMemoryOrphans > 0) {
            log.info(
                    "db_maintenance_cycle_completed auth_sessions={} idempotency_requests={} "
                            + "soft_deleted_sessions={} orphan_eval_sessions={} memory_orphans={}",
                    purgedAuth,
                    purgedIdempotency,
                    purgedSoftDeletedSessions,
                    purgedOrphanEvalSessions,
                    reconciledMemoryOrphans);
        }
    }

    private int purgeAuthSessions(Instant now, int batchSize) {
        Instant cutoff = now.minus(Duration.ofDays(Math.max(1, config.getAuthSessionRetentionDays())));
        return runBatchLoop(
                "auth_sessions",
                batchSize,
                () -> maintenanceMapper.deleteExpiredAuthSessions(cutoff, batchSize));
    }

    private int purgeIdempotencyRequests(Instant now, int batchSize) {
        Instant cutoff = now.minus(Duration.ofDays(Math.max(1, config.getIdempotencyRetentionDays())));
        int runReqs =
                runBatchLoop(
                        "run_requests",
                        batchSize,
                        () -> maintenanceMapper.deleteExpiredRunRequests(cutoff, batchSize));
        int knowledgeReqs =
                runBatchLoop(
                        "knowledge_requests",
                        batchSize,
                        () -> maintenanceMapper.deleteExpiredKnowledgeRequests(cutoff, batchSize));
        return runReqs + knowledgeReqs;
    }

    private int purgeSoftDeletedSessions(Instant now, int batchSize) {
        Instant cutoff =
                now.minus(Duration.ofDays(Math.max(1, config.getSoftDeletedSessionRetentionDays())));
        return runBatchLoop(
                "soft_deleted_sessions",
                batchSize,
                () -> {
                    List<String> ids =
                            maintenanceMapper.selectExpiredSoftDeletedSessionIds(cutoff, batchSize);
                    if (ids == null || ids.isEmpty()) {
                        return 0;
                    }
                    return sessionPurgeService.purgeSessionsByIds(ids);
                });
    }

    private int purgeOrphanedEvalSessions(Instant now, int batchSize) {
        Instant cutoff =
                now.minus(Duration.ofHours(Math.max(1, config.getOrphanEvalSessionRetentionHours())));
        return runBatchLoop(
                "orphan_eval_sessions",
                batchSize,
                () -> {
                    List<String> ids =
                            maintenanceMapper.selectOrphanedEvalSessionIds(cutoff, batchSize);
                    if (ids == null || ids.isEmpty()) {
                        return 0;
                    }
                    return sessionPurgeService.purgeSessionsByIds(ids);
                });
    }

    private int reconcileMemoryVectors() {
        if (!config.isMemoryReconcileEnabled()
                || memoryIndexService == null
                || !memoryIndexService.isAvailable()
                || userMemoryMapper == null) {
            return 0;
        }
        try {
            ReconcileResult result =
                    memoryIndexService.reconcileOrphanVectors(
                            userMemoryMapper,
                            config.getMemoryReconcilePageSize(),
                            config.getMemoryReconcileMaxPages());
            return result.deletedOrphans();
        } catch (Exception e) {
            log.warn("memory_qdrant_reconcile_failed err={}", e.getMessage());
            return 0;
        }
    }

    private int runBatchLoop(String stage, int batchSize, IntSupplier batchAction) {
        int total = 0;
        try {
            for (int batch = 0; batch < MAX_BATCHES_PER_CYCLE; batch++) {
                int affected = batchAction.getAsInt();
                total += affected;
                if (affected < batchSize) {
                    break;
                }
            }
        } catch (Exception e) {
            log.warn("db_maintenance_stage_failed stage={} err={}", stage, e.getMessage());
        }
        return total;
    }
}
