package com.athena.llm.client;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.Call;
import org.springframework.stereotype.Component;

@Component
public class LlmStreamWatchdog {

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
