package com.athena.eval.worker;

import com.athena.common.PollingSchedulerSupport;
import com.athena.config.properties.EvalProperties;
import com.athena.eval.mapper.EvalTrialMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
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
    private final long reclaimIntervalMs;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private ScheduledExecutorService scheduler;
    private ScheduledExecutorService reclaimScheduler;

    @Autowired
    public EvalWorkerScheduler(
            EvalTrialMapper evalTrialMapper,
            EvalTrialRunner evalTrialRunner,
            EvalProperties evalProperties,
            Clock clock) {
        this.evalTrialMapper = evalTrialMapper;
        this.evalTrialRunner = evalTrialRunner;
        this.evalProperties = evalProperties != null ? evalProperties : EvalProperties.defaults();
        this.clock = clock;
        this.maxConcurrency = Math.max(1, this.evalProperties.maxConcurrency());
        this.gradingMaxConcurrency = Math.max(1, this.evalProperties.gradingMaxConcurrency());
        this.pollIntervalMs = Math.max(300L, this.evalProperties.pollIntervalMs());
        this.reclaimIntervalMs = Math.max(1000L, this.evalProperties.reclaimIntervalMs());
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

    @PostConstruct
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        scheduler = PollingSchedulerSupport.startSingleThreadScheduler(
                "athena-eval-scheduler", 1000L, pollIntervalMs, this::pollAndDispatch);
        reclaimScheduler = PollingSchedulerSupport.startSingleThreadScheduler(
                "athena-eval-reclaim", reclaimIntervalMs, reclaimIntervalMs,
                this::reclaimOrphanedEvalArtifacts);
        log.info(
                "eval_worker_scheduler_started poll_interval_ms={} reclaim_interval_ms={}",
                pollIntervalMs,
                reclaimIntervalMs);
    }

    @PreDestroy
    public void stop() {
        PollingSchedulerSupport.stopScheduler(running, scheduler);
        if (reclaimScheduler != null) {
            reclaimScheduler.shutdownNow();
        }
    }

    void pollAndDispatch() {
        if (!running.get()) {
            return;
        }
        PollingSchedulerSupport.dispatchLoop(
                running::get, executionConcurrencyLimiter,
                evalTrialMapper::claimNextPendingTrial,
                c -> "eval-trial-exec-" + c.getId(),
                evalTrialRunner::executeTrialPhase,
                log, "eval_poll_exec_dispatch_failed");
        PollingSchedulerSupport.dispatchLoop(
                running::get, gradingConcurrencyLimiter,
                evalTrialMapper::claimNextAwaitingGradingTrial,
                c -> "eval-trial-grade-" + c.getId(),
                evalTrialRunner::gradeTrialPhase,
                log, "eval_poll_grade_dispatch_failed");
    }

    void reclaimOrphanedEvalArtifacts() {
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
