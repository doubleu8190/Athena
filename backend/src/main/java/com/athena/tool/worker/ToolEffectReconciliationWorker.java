package com.athena.tool.worker;

import com.athena.common.PollingSchedulerSupport;
import com.athena.config.properties.ToolEffectReconciliationProperties;
import com.athena.tool.service.ToolEffectReconciliationService;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** 周期性扫描终态 run 遗留工具副作用账本记录的后台任务。 */
@Component
@ConditionalOnProperty(
        prefix = "athena.workers.tool-effect-reconciliation",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
public class ToolEffectReconciliationWorker {

    private static final Logger log = LoggerFactory.getLogger(ToolEffectReconciliationWorker.class);

    private final ToolEffectReconciliationService reconciliationService;
    private final ToolEffectReconciliationProperties config;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong markedUnknownTotal = new AtomicLong();
    private final AtomicLong cycleFailuresTotal = new AtomicLong();
    private final AtomicLong lastCycleDurationMs = new AtomicLong();
    @Nullable private ScheduledExecutorService scheduler;

    @Autowired
    public ToolEffectReconciliationWorker(
            ToolEffectReconciliationService reconciliationService,
            ToolEffectReconciliationProperties config) {
        this.reconciliationService = reconciliationService;
        this.config = Objects.requireNonNull(config, "config must not be null");
    }

    /** 启动周期对账调度线程。 */
    @PostConstruct
    public void start() {
        if (!config.enabled() || !running.compareAndSet(false, true)) {
            return;
        }
        long initialDelayMs = Math.max(0L, config.initialDelaySeconds()) * 1000L;
        long intervalMs = Math.max(1L, config.intervalSeconds()) * 1000L;
        scheduler =
                PollingSchedulerSupport.startSingleThreadScheduler(
                        "athena-tool-effect-reconciliation",
                        initialDelayMs,
                        intervalMs,
                        this::runReconcileCycle);
        log.info(
                "tool_effect_reconciliation_worker_started initial_delay_seconds={}"
                        + " interval_seconds={}",
                config.initialDelaySeconds(),
                config.intervalSeconds());
    }

    /** 停止周期对账调度线程。 */
    @PreDestroy
    public void stop() {
        PollingSchedulerSupport.stopScheduler(running, scheduler);
    }

    /** 返回后台对账任务当前运行状态。 */
    public boolean isRunning() {
        return running.get();
    }

    /** 返回当前生效的后台对账任务配置快照。 */
    public ToolEffectReconciliationProperties getConfig() {
        return config;
    }

    /** 返回累计标记为待人工对账的账本记录数。 */
    public long getMarkedUnknownTotal() {
        return markedUnknownTotal.get();
    }

    /** 返回后台对账周期累计失败次数。 */
    public long getCycleFailuresTotal() {
        return cycleFailuresTotal.get();
    }

    /** 返回最近一次对账周期执行耗时（毫秒）。 */
    public long getLastCycleDurationMs() {
        return lastCycleDurationMs.get();
    }

    void runReconcileCycle() {
        long startNanos = System.nanoTime();
        try {
            int marked = reconciliationService.reconcileTerminalRuns();
            if (marked > 0) {
                markedUnknownTotal.addAndGet(marked);
                log.info("tool_effect_reconciliation_marked_unknown count={}", marked);
            }
        } catch (Exception e) {
            cycleFailuresTotal.incrementAndGet();
            log.error("tool_effect_reconciliation_failed", e);
        } finally {
            lastCycleDurationMs.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
        }
    }
}
