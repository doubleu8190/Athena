package com.athena.llm.client;

import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import okhttp3.Call;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 跨协议共享的流式看门狗：统一管理总超时定时任务、取消信号轮询与活跃连接/流中断。
 */
@Component
public class LlmStreamWatchdog {

    private static final Logger log = LoggerFactory.getLogger(LlmStreamWatchdog.class);

    private static final ScheduledExecutorService WATCHDOG_EXECUTOR = Executors.newScheduledThreadPool(
            2,
            r -> {
                Thread t = new Thread(r, "athena-llm-watchdog");
                t.setDaemon(true);
                return t;
            });

    private static final ExecutorService WATCH_TASK_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    public ScheduledFuture<?> scheduleTotalTimeout(
            int totalTimeoutSec,
            AtomicBoolean totalTimedOut,
            AtomicReference<Call> activeCallRef,
            AtomicReference<AutoCloseable> activeStreamRef) {
        return scheduleTotalTimeoutMillis(
                TimeUnit.SECONDS.toMillis(Math.max(1, totalTimeoutSec)),
                totalTimedOut,
                activeCallRef,
                activeStreamRef);
    }

    public ScheduledFuture<?> scheduleTotalTimeoutMillis(
            long totalTimeoutMillis,
            AtomicBoolean totalTimedOut,
            AtomicReference<Call> activeCallRef,
            AtomicReference<AutoCloseable> activeStreamRef) {
        return WATCHDOG_EXECUTOR.schedule(
                () -> {
                    totalTimedOut.set(true);
                    WATCH_TASK_EXECUTOR.execute(() -> abortActiveStream(activeCallRef, activeStreamRef));
                },
                Math.max(1L, totalTimeoutMillis),
                TimeUnit.MILLISECONDS);
    }

    public ScheduledFuture<?> scheduleCancellationWatch(
            BooleanSupplier cancellationCheck,
            Duration requestedCancelPollInterval,
            Duration defaultCancelPollInterval,
            AtomicBoolean cancelled,
            AtomicReference<Call> activeCallRef,
            AtomicReference<AutoCloseable> activeStreamRef) {
        if (cancellationCheck == null) {
            return null;
        }
        Duration effectivePoll = requestedCancelPollInterval != null
                ? requestedCancelPollInterval
                : defaultCancelPollInterval;
        long pollMs = Math.max(20L, effectivePoll != null ? effectivePoll.toMillis() : 1_000L);
        AtomicBoolean checkInFlight = new AtomicBoolean(false);
        return WATCHDOG_EXECUTOR.scheduleAtFixedRate(
                () -> {
                    if (cancelled.get() || !checkInFlight.compareAndSet(false, true)) {
                        return;
                    }
                    WATCH_TASK_EXECUTOR.execute(() -> {
                        try {
                            if (!cancelled.get() && cancellationCheck.getAsBoolean()) {
                                cancelled.set(true);
                                abortActiveStream(activeCallRef, activeStreamRef);
                            }
                        } catch (Exception e) {
                            log.warn("LLM stream cancellation check failed: err={}", e.getMessage());
                        } finally {
                            checkInFlight.set(false);
                        }
                    });
                },
                pollMs,
                pollMs,
                TimeUnit.MILLISECONDS);
    }

    public void abortActiveStream(
            AtomicReference<Call> activeCallRef,
            AtomicReference<AutoCloseable> activeStreamRef) {
        Call call = activeCallRef != null ? activeCallRef.get() : null;
        if (call != null) {
            call.cancel();
        }
        AutoCloseable stream = activeStreamRef != null ? activeStreamRef.get() : null;
        if (stream != null) {
            try {
                stream.close();
            } catch (Exception ignored) {
            }
        }
    }

    public void cancelFutureSafely(ScheduledFuture<?> future) {
        if (future != null) {
            future.cancel(false);
        }
    }
}
