package com.athena.eval.worker;

import com.athena.config.properties.EvalProperties;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.mapper.EvalTrialMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 评测独立并发调度器：使用虚拟线程与双独立信号量分别抢占执行 PENDING（阶段一）与 AWAITING_GRADING（阶段二）Trial，
 * 互不阻塞且不挤占线上 RunWorkerScheduler。
 */
@Component
@ConditionalOnProperty(prefix = "athena.eval", name = "enabled", havingValue = "true", matchIfMissing = true)
@ConditionalOnMissingBean(name = "opsCliRunner")
public class EvalWorkerScheduler {

    private static final Logger log = LoggerFactory.getLogger(EvalWorkerScheduler.class);

    private final EvalTrialMapper evalTrialMapper;
    private final EvalTrialRunner evalTrialRunner;
    private final EvalProperties evalProperties;
    private final Clock clock;
    private final int maxConcurrency;
    private final int gradingMaxConcurrency;
    private final Semaphore executionConcurrencyLimiter;
    private final Semaphore gradingConcurrencyLimiter;
    private final long pollIntervalMs;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private ScheduledExecutorService scheduler;

    @Autowired
    public EvalWorkerScheduler(
            EvalTrialMapper evalTrialMapper,
            EvalTrialRunner evalTrialRunner,
            EvalProperties evalProperties,
            Clock clock) {
        this.evalTrialMapper = evalTrialMapper;
        this.evalTrialRunner = evalTrialRunner;
        this.evalProperties = evalProperties != null ? evalProperties : new EvalProperties();
        this.clock = clock;
        this.maxConcurrency = Math.max(1, this.evalProperties.getMaxConcurrency());
        this.gradingMaxConcurrency = Math.max(1, this.evalProperties.getGradingMaxConcurrency());
        this.pollIntervalMs = Math.max(300L, this.evalProperties.getPollIntervalMs());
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

    public int getMaxConcurrency() {
        return maxConcurrency;
    }

    public int getGradingMaxConcurrency() {
        return gradingMaxConcurrency;
    }

    @PostConstruct
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(
                r -> {
                    Thread t = new Thread(r, "athena-eval-scheduler");
                    t.setDaemon(true);
                    return t;
                });
        scheduler.scheduleWithFixedDelay(
                this::pollAndDispatch, 1000L, pollIntervalMs, TimeUnit.MILLISECONDS);
        log.info("eval_worker_scheduler_started poll_interval_ms={}", pollIntervalMs);
    }

    @PreDestroy
    public void stop() {
        running.set(false);
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    void pollAndDispatch() {
        if (!running.get()) {
            return;
        }
        reclaimOrphanedEvalArtifacts();
        dispatchPendingExecutions();
        dispatchAwaitingGradings();
    }

    private void dispatchPendingExecutions() {
        try {
            while (running.get() && executionConcurrencyLimiter.tryAcquire()) {
                boolean dispatched = false;
                try {
                    EvalTrialEntity claimed = evalTrialMapper.claimNextPendingTrial();
                    if (claimed == null) {
                        break;
                    }
                    Thread.ofVirtual()
                            .name("eval-trial-exec-" + claimed.getId())
                            .start(
                                    () -> {
                                        try {
                                            evalTrialRunner.executeTrialPhase(claimed);
                                        } finally {
                                            executionConcurrencyLimiter.release();
                                        }
                                    });
                    dispatched = true;
                } finally {
                    if (!dispatched) {
                        executionConcurrencyLimiter.release();
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("eval_poll_exec_dispatch_failed err={}", ex.getMessage());
        }
    }

    private void dispatchAwaitingGradings() {
        try {
            while (running.get() && gradingConcurrencyLimiter.tryAcquire()) {
                boolean dispatched = false;
                try {
                    EvalTrialEntity claimed = evalTrialMapper.claimNextAwaitingGradingTrial();
                    if (claimed == null) {
                        break;
                    }
                    Thread.ofVirtual()
                            .name("eval-trial-grade-" + claimed.getId())
                            .start(
                                    () -> {
                                        try {
                                            evalTrialRunner.gradeTrialPhase(claimed);
                                        } finally {
                                            gradingConcurrencyLimiter.release();
                                        }
                                    });
                    dispatched = true;
                } finally {
                    if (!dispatched) {
                        gradingConcurrencyLimiter.release();
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("eval_poll_grade_dispatch_failed err={}", ex.getMessage());
        }
    }

    private void reclaimOrphanedEvalArtifacts() {
        try {
            Instant now = clock.instant();
            evalTrialMapper.reclaimOrphanedEvalRuns("eval_trial_terminated", now);
            evalTrialMapper.reclaimOrphanedEvalToolCalls("eval_trial_terminated", now);
            evalTrialMapper.reclaimOrphanedEvalInputRequests(now);
        } catch (Exception ex) {
            log.warn("reclaim_orphaned_eval_artifacts_failed err={}", ex.getMessage());
        }
    }
}
