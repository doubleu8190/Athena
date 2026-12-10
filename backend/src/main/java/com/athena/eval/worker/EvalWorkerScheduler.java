package com.athena.eval.worker;

import com.athena.config.AthenaProperties;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.run.mapper.RunMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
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
 * 评测独立并发调度器：使用虚拟线程与独立信号量抢占执行 PENDING Trial，不挤占线上 RunWorkerScheduler。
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

    private final EvalTrialMapper evalTrialMapper;
    private final EvalTrialRunner evalTrialRunner;
    private final RunMapper runMapper;
    private final Clock clock;
    private final Semaphore concurrencyLimiter;
    private final long pollIntervalMs;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private ScheduledExecutorService scheduler;

    public EvalWorkerScheduler(
            EvalTrialMapper evalTrialMapper,
            EvalTrialRunner evalTrialRunner,
            AthenaProperties properties) {
        this(evalTrialMapper, evalTrialRunner, properties, Optional.empty(), Optional.empty());
    }

    @Autowired
    public EvalWorkerScheduler(
            EvalTrialMapper evalTrialMapper,
            EvalTrialRunner evalTrialRunner,
            AthenaProperties properties,
            Optional<RunMapper> runMapper,
            Optional<Clock> clock) {
        this.evalTrialMapper = evalTrialMapper;
        this.evalTrialRunner = evalTrialRunner;
        this.runMapper = runMapper != null ? runMapper.orElse(null) : null;
        this.clock = clock != null ? clock.orElse(Clock.systemUTC()) : Clock.systemUTC();
        int maxConcurrency =
                properties != null && properties.getEval() != null
                        ? Math.max(1, properties.getEval().getMaxConcurrency())
                        : 4;
        this.pollIntervalMs =
                properties != null && properties.getEval() != null
                        ? Math.max(300L, properties.getEval().getPollIntervalMs())
                        : 1500L;
        this.concurrencyLimiter = new Semaphore(maxConcurrency);
    }

    @PostConstruct
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        scheduler =
                Executors.newSingleThreadScheduledExecutor(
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
        try {
            while (running.get() && concurrencyLimiter.tryAcquire()) {
                boolean dispatched = false;
                try {
                    EvalTrialEntity claimed = evalTrialMapper.claimNextPendingTrial();
                    if (claimed == null) {
                        break;
                    }
                    Thread.ofVirtual()
                            .name("eval-trial-" + claimed.getId())
                            .start(
                                    () -> {
                                        try {
                                            evalTrialRunner.executeTrial(claimed);
                                        } finally {
                                            concurrencyLimiter.release();
                                        }
                                    });
                    dispatched = true;
                } finally {
                    if (!dispatched) {
                        concurrencyLimiter.release();
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("eval_poll_dispatch_failed err={}", ex.getMessage());
        }
    }

    private void reclaimOrphanedEvalArtifacts() {
        if (runMapper == null) {
            return;
        }
        try {
            Instant now = clock.instant();
            runMapper.reclaimOrphanedEvalRuns("eval_trial_terminated", now);
            runMapper.reclaimOrphanedEvalToolCalls("eval_trial_terminated", now);
            runMapper.reclaimOrphanedEvalInputRequests(now);
        } catch (Exception ex) {
            log.warn("reclaim_orphaned_eval_artifacts_failed err={}", ex.getMessage());
        }
    }
}
