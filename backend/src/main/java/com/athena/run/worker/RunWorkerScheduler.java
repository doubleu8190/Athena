package com.athena.run.worker;

import com.athena.common.Ids;
import com.athena.config.AthenaProperties;
import com.athena.config.AthenaProperties.RunWorkerProperties;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import com.athena.run.entity.RunEntity;
import com.athena.run.mapper.RunMapper;
import com.athena.run.model.RunModels;
import com.athena.run.service.RunEventPublisher;
import com.athena.run.service.RunSnapshotService;
import com.athena.run.service.RunStreamEpochRegistry;
import org.springframework.beans.factory.ObjectProvider;

/**
 * 异步 Run 调度器：使用 Java 21 虚拟线程与信号量控制并发度，定时执行 SKIP LOCKED 抢占、租约续期与超时回收。
 */
@Component
@ConditionalOnProperty(
        prefix = "athena.workers.run",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
public class RunWorkerScheduler {

    private static final Logger log = LoggerFactory.getLogger(RunWorkerScheduler.class);

    private final RunMapper runMapper;
    private final RunExecutor runExecutor;
    private final RunWorkerProperties props;
    private final SubagentRunCoordinator subagentRunCoordinator;
    private final RunStreamEpochRegistry streamEpochRegistry;
    private final RunEventPublisher eventPublisher;
    private final RunSnapshotService runSnapshotService;
    private final String workerId;
    private final Semaphore concurrencyLimiter;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private ScheduledExecutorService scheduler;

    @Autowired
    public RunWorkerScheduler(
            RunMapper runMapper,
            RunExecutor runExecutor,
            AthenaProperties properties,
            SubagentRunCoordinator subagentRunCoordinator,
            RunStreamEpochRegistry streamEpochRegistry,
            ObjectProvider<RunEventPublisher> eventPublisherProvider,
            ObjectProvider<RunSnapshotService> runSnapshotServiceProvider) {
        this(
                runMapper,
                runExecutor,
                properties,
                subagentRunCoordinator,
                streamEpochRegistry,
                eventPublisherProvider != null ? eventPublisherProvider.getIfAvailable() : null,
                runSnapshotServiceProvider != null
                        ? runSnapshotServiceProvider.getIfAvailable()
                        : null);
    }

    RunWorkerScheduler(
            RunMapper runMapper,
            RunExecutor runExecutor,
            AthenaProperties properties,
            SubagentRunCoordinator subagentRunCoordinator,
            RunStreamEpochRegistry streamEpochRegistry) {
        this(runMapper, runExecutor, properties, subagentRunCoordinator, streamEpochRegistry, (RunEventPublisher) null, null);
    }

    RunWorkerScheduler(
            RunMapper runMapper,
            RunExecutor runExecutor,
            AthenaProperties properties,
            SubagentRunCoordinator subagentRunCoordinator,
            RunStreamEpochRegistry streamEpochRegistry,
            RunEventPublisher eventPublisher) {
        this(runMapper, runExecutor, properties, subagentRunCoordinator, streamEpochRegistry, eventPublisher, null);
    }

    RunWorkerScheduler(
            RunMapper runMapper,
            RunExecutor runExecutor,
            AthenaProperties properties,
            SubagentRunCoordinator subagentRunCoordinator,
            RunStreamEpochRegistry streamEpochRegistry,
            RunEventPublisher eventPublisher,
            RunSnapshotService runSnapshotService) {
        this.runMapper = runMapper;
        this.runExecutor = runExecutor;
        this.props =
                properties != null && properties.getWorkers() != null
                        ? properties.getWorkers().getRun()
                        : new RunWorkerProperties();
        this.subagentRunCoordinator = subagentRunCoordinator;
        this.streamEpochRegistry = streamEpochRegistry;
        this.eventPublisher = eventPublisher;
        this.runSnapshotService = runSnapshotService;
        this.workerId = Ids.newId("wrk");
        int concurrency = Math.max(1, this.props.getWorkerConcurrency());
        this.concurrencyLimiter = new Semaphore(concurrency);
    }

    @PostConstruct
    public void start() {
        if (!props.isEnabled() || !running.compareAndSet(false, true)) {
            return;
        }
        scheduler = Executors.newScheduledThreadPool(2);
        long pollMs = Math.max(100L, (long) (props.getQueuePollSeconds() * 1000L));
        long reclaimMs = Math.max(500L, (long) (props.getReclaimSeconds() * 1000L));

        scheduler.scheduleWithFixedDelay(this::pollAndDispatch, pollMs, pollMs, TimeUnit.MILLISECONDS);
        scheduler.scheduleWithFixedDelay(
                this::reclaimExpiredLeases, reclaimMs, reclaimMs, TimeUnit.MILLISECONDS);
        log.info(
                "run_worker_started worker_id={} concurrency={}",
                workerId,
                props.getWorkerConcurrency());
    }

    @PreDestroy
    public void stop() {
        running.set(false);
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    /**
     * 轮询抢占队列中的 Run，并在虚拟线程中执行（受并发信号量保护）。
     */
    void pollAndDispatch() {
        if (!running.get()) {
            return;
        }
        while (running.get() && concurrencyLimiter.tryAcquire()) {
            RunEntity claimed = null;
            try {
                Instant now = Instant.now();
                Instant leaseExpiresAt = now.plusSeconds(Math.max(5, props.getLeaseSeconds()));
                Instant deadlineAt = now.plusSeconds(Math.max(10, props.getExecutionSeconds()));
                claimed = runMapper.claimNextQueuedRun(workerId, now, leaseExpiresAt, deadlineAt);
            } catch (Exception e) {
                log.warn("run_worker_claim_failed err={}", e.getMessage());
            }

            if (claimed == null) {
                concurrencyLimiter.release();
                return;
            }
            if (runSnapshotService != null) {
                runSnapshotService.hydrate(claimed);
            }

            final RunEntity targetRun = claimed;
            Thread.ofVirtual()
                    .name("athena-run-exec-", 0)
                    .start(() -> executeWithLeaseHeartbeat(targetRun));
        }
    }

    /**
     * 定时回收过期租约的 Run（区分 cancelling、超执行截止时间、可重新入队，以及子 Run 终态回填与父 Run 兜底唤醒）。
     */
    void reclaimExpiredLeases() {
        if (!running.get()) {
            return;
        }
        try {
            Instant now = Instant.now();
            notifyReclaimedSubRuns(
                    runMapper.reclaimExpiredCancellingRuns(now),
                    RunModels.STATUS_CANCELLED,
                    "run_cancelled",
                    "subagent_reclaim_cancel_notify_failed");
            notifyReclaimedSubRuns(
                    runMapper.failDeadlineExceededRuns(now),
                    RunModels.STATUS_FAILED,
                    "run_execution_timeout",
                    "subagent_reclaim_timeout_notify_failed");

            runMapper.requeueExpiredRunningRuns(now);

            List<String> readyParents = runMapper.listReadyWaitingParentRunIds();
            if (readyParents != null) {
                for (String parentId : readyParents) {
                    try {
                        subagentRunCoordinator.reconcileWaitingParent(parentId);
                    } catch (Exception e) {
                        log.warn(
                                "subagent_reconcile_parent_failed parent_run_id={} err={}",
                                parentId,
                                e.getMessage());
                    }
                }
            }
        } catch (Exception e) {
            log.warn("run_worker_reclaim_failed err={}", e.getMessage());
        }
    }

    private void notifyReclaimedSubRuns(
            List<RunEntity> reclaimedRuns, String status, String errorCode, String logEvent) {
        if (reclaimedRuns == null || reclaimedRuns.isEmpty()) {
            return;
        }
        for (RunEntity reclaimed : reclaimedRuns) {
            if (reclaimed.getParentRunId() == null || reclaimed.getParentRunId().isBlank()) {
                if (eventPublisher != null) {
                    eventPublisher.applyTerminalRetention(reclaimed.getId());
                }
                continue;
            }
            try {
                subagentRunCoordinator.onSubRunTerminal(reclaimed, status, null, errorCode);
            } catch (Exception e) {
                log.warn("{} sub_run_id={} err={}", logEvent, reclaimed.getId(), e.getMessage());
            }
        }
    }

    void executeWithLeaseHeartbeat(RunEntity run) {
        final Thread execThread = Thread.currentThread();
        AtomicBoolean active = new AtomicBoolean(true);
        long epoch = run.getExecutionEpoch() != null ? run.getExecutionEpoch() : 1L;
        long heartbeatMs = Math.max(1000L, props.getHeartbeatSeconds() * 1000L);

        Thread heartbeatThread =
                Thread.ofVirtual()
                        .name("athena-run-hb-", 0)
                        .start(
                                () -> {
                                    while (active.get() && running.get()) {
                                        try {
                                            Thread.sleep(heartbeatMs);
                                            if (!active.get()) {
                                                break;
                                            }
                                            Instant now = Instant.now();
                                            Instant nextLease =
                                                    now.plusSeconds(
                                                            Math.max(5, props.getLeaseSeconds()));
                                            int renewed =
                                                    runMapper.renewLease(
                                                            run.getId(),
                                                            workerId,
                                                            epoch,
                                                            now,
                                                            nextLease);
                                            if (renewed == 0 && active.get()) {
                                                // 租约续期失败（已被回收或代次变更）：立即中断工作虚拟线程，中止在途流阻塞
                                                log.warn(
                                                        "run_lease_lost_interrupting_worker run_id={} worker_id={} epoch={}",
                                                        run.getId(),
                                                        workerId,
                                                        epoch);
                                                execThread.interrupt();
                                                break;
                                            }
                                        } catch (InterruptedException e) {
                                            Thread.currentThread().interrupt();
                                            break;
                                        } catch (Exception e) {
                                            log.debug(
                                                    "run_heartbeat_error run_id={} err={}",
                                                    run.getId(),
                                                    e.getMessage());
                                        }
                                    }
                                });

        try {
            // 在执行虚拟线程内注册当前代次的流式推流资格，避免阻塞主抢占循环，并跳过无需直推的子 Run
            boolean subagentRun = run.getParentRunId() != null && !run.getParentRunId().isBlank();
            boolean streamAllowed = false;
            if (!subagentRun) {
                try {
                    streamAllowed = streamEpochRegistry.register(run.getId(), workerId, epoch);
                    if (!streamAllowed) {
                        log.warn(
                                "run_stream_epoch_registration_rejected run_id={} worker_id={} epoch={}",
                                run.getId(),
                                workerId,
                                epoch);
                    }
                } catch (Exception e) {
                    log.warn(
                            "run_stream_epoch_registration_failed run_id={} worker_id={} epoch={} err={}",
                            run.getId(),
                            workerId,
                            epoch,
                            e.getMessage());
                }
            }
            runExecutor.execute(run, streamAllowed);
        } finally {
            active.set(false);
            heartbeatThread.interrupt();
            // 清理虚拟线程可能残留的中断标志后再释放并发信号量
            Thread.interrupted();
            concurrencyLimiter.release();
        }
    }
}
