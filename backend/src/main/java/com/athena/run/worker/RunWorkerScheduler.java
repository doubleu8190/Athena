package com.athena.run.worker;

import com.athena.common.Ids;
import com.athena.common.execution.ExecutionStopReason;
import com.athena.config.properties.RunWorkerProperties;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
import org.springframework.transaction.support.TransactionTemplate;
import com.athena.run.entity.RunEntity;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunStatus;
import com.athena.run.mapper.RunInputRequestMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.service.RunContextSnapshotStore;
import com.athena.run.service.RunEventPublisher;
import com.athena.run.service.RunSnapshotService;
import com.athena.run.service.RunStreamEpochRegistry;
import org.springframework.lang.Nullable;

/**
 * 异步 Run 调度器：使用 Java 21 虚拟线程与信号量控制并发度，定时执行 SKIP LOCKED 抢占、租约续期与超时回收。
 */
@Component
@ConditionalOnProperty(prefix = "athena.workers.run", name = "enabled", havingValue = "true", matchIfMissing = true)
public class RunWorkerScheduler {

    private static final Logger log = LoggerFactory.getLogger(RunWorkerScheduler.class);

    private final RunMapper runMapper;
    private final RunToolCallMapper runToolCallMapper;
    private final RunInputRequestMapper runInputRequestMapper;
    private final RunExecutor runExecutor;
    private final RunWorkerProperties props;
    private final SubagentRunCoordinator subagentRunCoordinator;
    private final RunStreamEpochRegistry streamEpochRegistry;
    private final RunEventPublisher eventPublisher;
    private final RunSnapshotService runSnapshotService;
    private final TransactionTemplate transactionTemplate;
    private final RunContextSnapshotStore snapshotStore;
    private final RunExecutionControlRegistry controlRegistry;
    private final String workerId;
    private final Semaphore concurrencyLimiter;
    private final AtomicBoolean accepting = new AtomicBoolean(false);
    private final AtomicBoolean heartbeatRunning = new AtomicBoolean(false);
    private final Set<Thread> activeExecThreads = new HashSet<>();
    private final Set<Thread> activeHeartbeatThreads = new HashSet<>();
    private final Object drainMonitor = new Object();
    private int inFlightCount = 0;
    private ScheduledExecutorService scheduler;

    public RunWorkerScheduler(
            RunMapper runMapper,
            RunExecutor runExecutor,
            RunWorkerProperties runWorkerProperties,
            SubagentRunCoordinator subagentRunCoordinator,
            RunStreamEpochRegistry streamEpochRegistry,
            RunEventPublisher eventPublisher,
            RunSnapshotService runSnapshotService,
            TransactionTemplate transactionTemplate,
            RunToolCallMapper runToolCallMapper,
            RunInputRequestMapper runInputRequestMapper,
            @Nullable RunContextSnapshotStore snapshotStore) {
        this(
                runMapper,
                runExecutor,
                runWorkerProperties,
                subagentRunCoordinator,
                streamEpochRegistry,
                eventPublisher,
                runSnapshotService,
                transactionTemplate,
                runToolCallMapper,
                runInputRequestMapper,
                snapshotStore,
                new RunExecutionControlRegistry());
    }

    @Autowired
    public RunWorkerScheduler(
            RunMapper runMapper,
            RunExecutor runExecutor,
            RunWorkerProperties runWorkerProperties,
            SubagentRunCoordinator subagentRunCoordinator,
            RunStreamEpochRegistry streamEpochRegistry,
            RunEventPublisher eventPublisher,
            RunSnapshotService runSnapshotService,
            TransactionTemplate transactionTemplate,
            RunToolCallMapper runToolCallMapper,
            RunInputRequestMapper runInputRequestMapper,
            @Nullable RunContextSnapshotStore snapshotStore,
            @Nullable RunExecutionControlRegistry controlRegistry) {
        this.runMapper = runMapper;
        this.runToolCallMapper = runToolCallMapper;
        this.runInputRequestMapper = runInputRequestMapper;
        this.runExecutor = runExecutor;
        this.props = runWorkerProperties != null ? runWorkerProperties : RunWorkerProperties.defaults();
        this.subagentRunCoordinator = subagentRunCoordinator;
        this.streamEpochRegistry = streamEpochRegistry;
        this.eventPublisher = eventPublisher;
        this.runSnapshotService = runSnapshotService;
        this.transactionTemplate = transactionTemplate;
        this.snapshotStore = snapshotStore;
        this.controlRegistry = controlRegistry != null ? controlRegistry : new RunExecutionControlRegistry();
        this.workerId = Ids.newId("wrk");
        int concurrency = Math.max(1, this.props.workerConcurrency());
        this.concurrencyLimiter = new Semaphore(concurrency);
    }

    public RunWorkerProperties getConfig() {
        return props;
    }

    @PostConstruct
    public void start() {
        if (!props.enabled() || !accepting.compareAndSet(false, true)) {
            return;
        }
        heartbeatRunning.set(true);
        scheduler = Executors.newScheduledThreadPool(2);
        long pollMs = Math.max(100L, (long) (props.queuePollSeconds() * 1000L));
        long reclaimMs = Math.max(1000L, (long) (props.reclaimSeconds() * 1000L));

        scheduler.scheduleWithFixedDelay(this::pollAndDispatch, pollMs, pollMs, TimeUnit.MILLISECONDS);
        scheduler.scheduleWithFixedDelay(
                this::reclaimExpiredLeases, reclaimMs, reclaimMs, TimeUnit.MILLISECONDS);
        log.info(
                "run_worker_started worker_id={} concurrency={}",
                workerId,
                props.workerConcurrency());
    }

    @SuppressWarnings("null")
    @PreDestroy
    public void stop() {
        synchronized (drainMonitor) {
            if (!accepting.compareAndSet(true, false)) {
                return;
            }
            scheduler.shutdown();
            long drainMs = Math.max(0L, (long) (props.shutdownDrainSeconds() * 1000.0));
            long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(drainMs);
            while (inFlightCount > 0) {
                long remainingNs = deadlineNs - System.nanoTime();
                if (remainingNs <= 0L) {
                    break;
                }
                try {
                    TimeUnit.NANOSECONDS.timedWait(drainMonitor, remainingNs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            heartbeatRunning.set(false);
            if (inFlightCount > 0) {
                log.warn("run_worker_shutdown_drain_timeout worker_id={} remaining_runs={}",
                        workerId, inFlightCount);
                controlRegistry.signalAll(ExecutionStopReason.SHUTDOWN);
                activeHeartbeatThreads.forEach(Thread::interrupt);
                activeExecThreads.forEach(Thread::interrupt);
            }
        }
        scheduler.shutdownNow();
    }

    /**
     * 轮询抢占队列中的 Run，并在虚拟线程中执行（受并发信号量保护）。
     */
    void pollAndDispatch() {
        while (reserveDispatch()) {
            boolean started = false;
            try {
                int leaseSeconds = Math.max(5, props.leaseSeconds());
                int executionSeconds = Math.max(10, props.executionSeconds());
                RunEntity claimed = runMapper.claimNextQueuedRun(workerId, leaseSeconds, executionSeconds);
                if (claimed == null) {
                    return;
                }
                runSnapshotService.hydrate(claimed);
                synchronized (drainMonitor) {
                    if (!heartbeatRunning.get()) {
                        return;
                    }
                    Thread.ofVirtual().name("athena-run-exec-", 0).start(() -> {
                        try {
                            executeWithLeaseHeartbeat(claimed);
                        } finally {
                            finishDispatch();
                        }
                    });
                    started = true;
                }
            } catch (Exception e) {
                log.warn("run_worker_claim_failed err={}", e.getMessage());
                return;
            } finally {
                if (!started) {
                    concurrencyLimiter.release();
                    finishDispatch();
                }
            }
        }
    }

    private boolean reserveDispatch() {
        synchronized (drainMonitor) {
            if (!accepting.get() || !concurrencyLimiter.tryAcquire()) {
                return false;
            }
            inFlightCount++;
            return true;
        }
    }

    private void finishDispatch() {
        synchronized (drainMonitor) {
            inFlightCount--;
            if (inFlightCount == 0) {
                drainMonitor.notifyAll();
            }
        }
    }

    /**
     * 定时回收超时及租约过期的 Run（区分 cancelling、超执行截止时间、节点失联，以及子 Run 终态回填与父 Run 兜底唤醒）。
     */
    void reclaimExpiredLeases() {
        if (!accepting.get()) {
            return;
        }
        try {
            notifyReclaimedSubRuns(
                    reclaimCancellingRuns(),
                    RunStatus.CANCELLED,
                    "run_cancelled",
                    "subagent_reclaim_cancel_notify_failed");
            notifyReclaimedSubRuns(
                    failTimedOutRuns(),
                    RunStatus.FAILED,
                    "run_execution_timeout",
                    "subagent_reclaim_timeout_notify_failed");
            notifyReclaimedSubRuns(
                    failLeaseExpiredRuns(),
                    RunStatus.FAILED,
                    "run_worker_lost",
                    "subagent_reclaim_worker_lost_notify_failed");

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

    List<RunEntity> reclaimCancellingRuns() {
        return reclaimRunsInTx(
                runMapper::reclaimExpiredCancellingRuns,
                RunStatus.CANCELLED,
                "run_cancelled",
                "Cancelled by user");
    }

    List<RunEntity> failTimedOutRuns() {
        return reclaimRunsInTx(
                runMapper::failDeadlineExceededRuns,
                RunStatus.FAILED,
                "run_execution_timeout",
                "Run execution timed out");
    }

    List<RunEntity> failLeaseExpiredRuns() {
        return reclaimRunsInTx(
                runMapper::failLeaseExpiredRuns,
                RunStatus.FAILED,
                "run_worker_lost",
                "Run worker lost");
    }

    private List<RunEntity> reclaimRunsInTx(
            java.util.function.Supplier<List<RunEntity>> reclaimAction,
            RunStatus terminalStatus,
            String errorCode,
            String summary) {
        return transactionTemplate.execute(status -> {
            List<RunEntity> reclaimed = reclaimAction.get();
            if (reclaimed == null || reclaimed.isEmpty()) {
                return List.of();
            }
            for (RunEntity run : reclaimed) {
                Instant stopAt = run.getFinishedAt() != null ? run.getFinishedAt() : Instant.now();
                finalizeReclaimedRunInTx(run, terminalStatus, errorCode, summary, stopAt);
            }
            return reclaimed;
        });
    }

    private void finalizeReclaimedRunInTx(
            RunEntity run, RunStatus terminalStatus, String errorCode, String summary, Instant now) {
        runToolCallMapper.markExecutingRegularCallsUnknown(run.getId(), now);
        runInputRequestMapper.closePendingByRunId(run.getId(), now);
        runToolCallMapper.cancelToolCalls(
                runToolCallMapper.selectExecutingUserInputCalls(run.getId()), now, errorCode, summary);
        runToolCallMapper.cancelToolCalls(
                runToolCallMapper.selectPendingApprovals(run.getId()), now, errorCode, summary);
        runToolCallMapper.cancelToolCalls(
                runToolCallMapper.selectApprovedCalls(run.getId()), now, errorCode, summary);
        if (!run.isSubagent()) {
            if (terminalStatus == RunStatus.CANCELLED) {
                subagentRunCoordinator.cascadeCancelChildren(run, now);
            } else {
                subagentRunCoordinator.stopChildrenAfterParentFailure(run, now);
            }
        }
        if (terminalStatus == RunStatus.CANCELLED) {
            eventPublisher.publish(
                    run.getId(),
                    run.getSessionId(),
                    RunEventType.RUN_CANCELLED,
                    Map.of("run_id", run.getId(), "status", RunStatus.CANCELLED.value()));
            return;
        }
        eventPublisher.publish(
                run.getId(),
                run.getSessionId(),
                RunEventType.RUN_FAILED,
                Map.of(
                        "run_id", run.getId(),
                        "status", RunStatus.FAILED.value(),
                        "error_code", errorCode));
    }

    private void notifyReclaimedSubRuns(
            List<RunEntity> reclaimedRuns, RunStatus status, String errorCode, String logEvent) {
        if (reclaimedRuns == null || reclaimedRuns.isEmpty()) {
            return;
        }
        for (RunEntity reclaimed : reclaimedRuns) {
            if (snapshotStore != null) {
                snapshotStore.delete(reclaimed.getId());
            }
            if (reclaimed.getParentRunId() == null || reclaimed.getParentRunId().isBlank()) {
                eventPublisher.applyTerminalRetention(reclaimed.getId(), reclaimed.getExecutionEpoch());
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
        long epoch = run.effectiveEpoch(1L);
        long heartbeatMs = Math.max(1000L, props.heartbeatSeconds() * 1000L);
        controlRegistry.register(run, execThread);

        Thread heartbeatThread = Thread.ofVirtual()
                .name("athena-run-hb-", 0)
                .unstarted(
                        () -> {
                            while (active.get() && heartbeatRunning.get()) {
                                try {
                                    Thread.sleep(heartbeatMs);
                                    if (!active.get() || !heartbeatRunning.get()) {
                                        break;
                                    }
                                    RunStatus status = runMapper.renewLeaseAndGetStatus(
                                            run.getId(),
                                            workerId,
                                            epoch,
                                            Math.max(5, props.leaseSeconds()),
                                            Math.max(1, props.cancelGraceSeconds()));
                                    if (status == RunStatus.CANCELLING) {
                                        controlRegistry.signalCancel(
                                                run.getId(), ExecutionStopReason.USER_CANCELLED);
                                    } else if (status == null && active.get()) {
                                        // 租约续期失败（已被回收、取消宽限期已过或代次变更）：触发控制信号中止在途阻塞
                                        log.warn(
                                                "run_lease_lost_interrupting_worker run_id={} worker_id={} epoch={}",
                                                run.getId(),
                                                workerId,
                                                epoch);
                                        controlRegistry.signalCancel(
                                                run.getId(), ExecutionStopReason.LEASE_LOST);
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

        synchronized (drainMonitor) {
            if (!heartbeatRunning.get()) {
                controlRegistry.unregister(run.getId(), epoch);
                concurrencyLimiter.release();
                return;
            }
            activeExecThreads.add(execThread);
            activeHeartbeatThreads.add(heartbeatThread);
            heartbeatThread.start();
        }

        try {
            // 在执行虚拟线程内注册当前代次的流式推流资格，避免阻塞主抢占循环，并跳过无需直推的子 Run
            boolean subagentRun = run.isSubagent();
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
            controlRegistry.unregister(run.getId(), epoch);
            synchronized (drainMonitor) {
                activeExecThreads.remove(execThread);
                activeHeartbeatThreads.remove(heartbeatThread);
            }
            // 清理虚拟线程可能残留的中断标志后再释放并发信号量
            Thread.interrupted();
            concurrencyLimiter.release();
        }
    }
}
