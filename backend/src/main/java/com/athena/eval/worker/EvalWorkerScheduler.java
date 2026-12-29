package com.athena.eval.worker;

import com.athena.common.Ids;
import com.athena.common.PollingSchedulerSupport;
import com.athena.config.properties.EvalProperties;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.service.EvalRunService;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 评测独立并发调度器：使用虚拟线程与双独立信号量分别抢占执行 PENDING（阶段一）与 AWAITING_GRADING（阶段二）Trial， 互不阻塞且不挤占线上
 * RunWorkerScheduler。领取时写入租约并由心跳续租，过期租约在回收任务中置为失败。
 */
@Component
@ConditionalOnProperty(
        prefix = "athena.eval",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
@ConditionalOnMissingBean(name = "opsCliRunner")
public class EvalWorkerScheduler {

    private static final Logger log = LoggerFactory.getLogger(EvalWorkerScheduler.class);
    private static final String LEASE_EXPIRED_ERROR = "eval_trial_lease_expired";
    private static final int MAX_LOGGED_RUN_IDS = 10;
    private static final int MAX_HEARTBEAT_THREADS = 4;

    private final EvalTrialMapper evalTrialMapper;
    private final EvalTrialRunner evalTrialRunner;
    private final EvalRunService evalRunService;
    private final EvalProperties evalProperties;
    private final Clock clock;
    private final int maxConcurrency;
    private final int gradingMaxConcurrency;
    private final int trialLeaseSeconds;
    private final long leaseRenewIntervalMs;
    private final String workerId;
    private final Semaphore executionConcurrencyLimiter;
    private final Semaphore gradingConcurrencyLimiter;
    private final long pollIntervalMs;
    private final long reclaimIntervalMs;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong leaseRenewFailureTotal = new AtomicLong();
    private final AtomicLong leaseLostTotal = new AtomicLong();
    private final AtomicLong leaseExpiredTotal = new AtomicLong();
    private ScheduledExecutorService scheduler;
    private ScheduledExecutorService reclaimScheduler;
    private ScheduledExecutorService leaseHeartbeatScheduler;

    @Autowired
    public EvalWorkerScheduler(
            EvalTrialMapper evalTrialMapper,
            EvalTrialRunner evalTrialRunner,
            EvalRunService evalRunService,
            EvalProperties evalProperties,
            Clock clock) {
        this.evalTrialMapper = evalTrialMapper;
        this.evalTrialRunner = evalTrialRunner;
        this.evalRunService = evalRunService;
        this.evalProperties = evalProperties != null ? evalProperties : EvalProperties.defaults();
        this.clock = clock;
        this.maxConcurrency = Math.max(1, this.evalProperties.maxConcurrency());
        this.gradingMaxConcurrency = Math.max(1, this.evalProperties.gradingMaxConcurrency());
        this.pollIntervalMs = Math.max(300L, this.evalProperties.pollIntervalMs());
        this.reclaimIntervalMs = Math.max(1000L, this.evalProperties.reclaimIntervalMs());
        this.trialLeaseSeconds = Math.max(1, this.evalProperties.trialLeaseSeconds());
        long configuredRenew = Math.max(100L, this.evalProperties.leaseRenewIntervalMs());
        this.leaseRenewIntervalMs =
                Math.min(configuredRenew, Math.max(1L, trialLeaseSeconds * 1000L / 3L));
        this.workerId = Ids.newId("evalworker");
        this.executionConcurrencyLimiter = new Semaphore(this.maxConcurrency);
        this.gradingConcurrencyLimiter = new Semaphore(this.gradingMaxConcurrency);
    }

    public boolean isRunning() {
        return running.get();
    }

    public EvalProperties getConfig() {
        return evalProperties;
    }

    public long getPollIntervalMs() {
        return pollIntervalMs;
    }

    public long getReclaimIntervalMs() {
        return reclaimIntervalMs;
    }

    public int getMaxConcurrency() {
        return maxConcurrency;
    }

    public int getGradingMaxConcurrency() {
        return gradingMaxConcurrency;
    }

    public String getWorkerId() {
        return workerId;
    }

    public long getLeaseRenewFailureTotal() {
        return leaseRenewFailureTotal.get();
    }

    public long getLeaseLostTotal() {
        return leaseLostTotal.get();
    }

    public long getLeaseExpiredTotal() {
        return leaseExpiredTotal.get();
    }

    @PostConstruct
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        scheduler =
                PollingSchedulerSupport.startSingleThreadScheduler(
                        "athena-eval-scheduler", 1000L, pollIntervalMs, this::pollAndDispatch);
        reclaimScheduler =
                PollingSchedulerSupport.startSingleThreadScheduler(
                        "athena-eval-reclaim",
                        reclaimIntervalMs,
                        reclaimIntervalMs,
                        this::reclaimOrphanedEvalArtifacts);
        int heartbeatThreads =
                Math.min(
                        MAX_HEARTBEAT_THREADS, Math.max(2, maxConcurrency + gradingMaxConcurrency));
        AtomicInteger threadSeq = new AtomicInteger(1);
        leaseHeartbeatScheduler =
                Executors.newScheduledThreadPool(
                        heartbeatThreads,
                        r -> {
                            Thread thread =
                                    new Thread(
                                            r,
                                            "athena-eval-lease-heartbeat-"
                                                    + threadSeq.getAndIncrement());
                            thread.setDaemon(true);
                            return thread;
                        });
        log.info(
                "eval_worker_scheduler_started worker_id={} poll_interval_ms={}"
                        + " reclaim_interval_ms={} lease_seconds={} heartbeat_threads={}",
                workerId,
                pollIntervalMs,
                reclaimIntervalMs,
                trialLeaseSeconds,
                heartbeatThreads);
    }

    @PreDestroy
    public void stop() {
        PollingSchedulerSupport.stopScheduler(running, scheduler);
        if (reclaimScheduler != null) {
            reclaimScheduler.shutdownNow();
        }
        if (leaseHeartbeatScheduler != null) {
            leaseHeartbeatScheduler.shutdownNow();
        }
    }

    void pollAndDispatch() {
        if (!running.get()) {
            return;
        }
        PollingSchedulerSupport.dispatchLoop(
                running::get,
                executionConcurrencyLimiter,
                this::claimPendingTrial,
                c -> "eval-trial-exec-" + c.getId(),
                this::executeWithLeaseHeartbeat,
                log,
                "eval_poll_exec_dispatch_failed");
        PollingSchedulerSupport.dispatchLoop(
                running::get,
                gradingConcurrencyLimiter,
                this::claimAwaitingGradingTrial,
                c -> "eval-trial-grade-" + c.getId(),
                this::gradeWithLeaseHeartbeat,
                log,
                "eval_poll_grade_dispatch_failed");
    }

    private EvalTrialEntity claimPendingTrial() {
        Instant now = clock.instant();
        return evalTrialMapper.claimNextPendingTrial(
                workerId, now, now.plusSeconds(trialLeaseSeconds));
    }

    private EvalTrialEntity claimAwaitingGradingTrial() {
        Instant now = clock.instant();
        return evalTrialMapper.claimNextAwaitingGradingTrial(
                workerId, now, now.plusSeconds(trialLeaseSeconds));
    }

    private void executeWithLeaseHeartbeat(EvalTrialEntity trial) {
        runWithLeaseHeartbeat(trial.getId(), () -> evalTrialRunner.executeTrialPhase(trial));
    }

    private void gradeWithLeaseHeartbeat(EvalTrialEntity trial) {
        runWithLeaseHeartbeat(trial.getId(), () -> evalTrialRunner.gradeTrialPhase(trial));
    }

    private void runWithLeaseHeartbeat(String trialId, Runnable work) {
        AtomicReference<ScheduledFuture<?>> heartbeatRef = new AtomicReference<>();
        ScheduledFuture<?> heartbeat =
                leaseHeartbeatScheduler.scheduleAtFixedRate(
                        () -> renewLease(trialId, heartbeatRef),
                        leaseRenewIntervalMs,
                        leaseRenewIntervalMs,
                        TimeUnit.MILLISECONDS);
        heartbeatRef.set(heartbeat);
        try {
            work.run();
        } finally {
            heartbeat.cancel(false);
        }
    }

    private void renewLease(String trialId, AtomicReference<ScheduledFuture<?>> heartbeatRef) {
        try {
            String renewedId =
                    evalTrialMapper.renewLease(
                            trialId, workerId, clock.instant().plusSeconds(trialLeaseSeconds));
            if (renewedId == null) {
                leaseLostTotal.incrementAndGet();
                log.warn("eval_trial_lease_lost trial_id={} worker_id={}", trialId, workerId);
                ScheduledFuture<?> heartbeat = heartbeatRef.get();
                if (heartbeat != null) {
                    heartbeat.cancel(false);
                }
            }
        } catch (Exception ex) {
            leaseRenewFailureTotal.incrementAndGet();
            log.warn(
                    "eval_trial_lease_renew_failed trial_id={} worker_id={} err={}",
                    trialId,
                    workerId,
                    ex.getMessage());
        }
    }

    void reclaimOrphanedEvalArtifacts() {
        Instant now = clock.instant();
        failExpiredLeaseTrials(now);
        try {
            evalTrialMapper.reclaimOrphanedEvalRuns("eval_trial_terminated", now);
            evalTrialMapper.reclaimOrphanedEvalToolCalls("eval_trial_terminated", now);
            evalTrialMapper.reclaimOrphanedEvalInputRequests(now);
        } catch (Exception ex) {
            log.warn(
                    "reclaim_orphaned_eval_artifacts_failed worker_id={} err={}",
                    workerId,
                    ex.getMessage());
        }
    }

    private void failExpiredLeaseTrials(Instant now) {
        try {
            List<String> expiredRunIds =
                    evalTrialMapper.failExpiredLeaseTrials(LEASE_EXPIRED_ERROR, now);
            LinkedHashSet<String> uniqueRunIds = new LinkedHashSet<>(expiredRunIds);
            for (String runId : uniqueRunIds) {
                evalRunService.refreshRunSummary(runId);
            }
            if (!expiredRunIds.isEmpty()) {
                leaseExpiredTotal.addAndGet(expiredRunIds.size());
                List<String> loggedRunIds =
                        uniqueRunIds.stream().limit(MAX_LOGGED_RUN_IDS).toList();
                log.warn(
                        "eval_trial_leases_expired worker_id={} count={} eval_run_ids={}",
                        workerId,
                        expiredRunIds.size(),
                        loggedRunIds);
            }
        } catch (Exception ex) {
            log.warn(
                    "fail_expired_eval_trial_leases_failed worker_id={} err={}",
                    workerId,
                    ex.getMessage());
        }
    }
}
