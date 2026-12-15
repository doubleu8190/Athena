package com.athena.common;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;

public final class PollingSchedulerSupport {

    private PollingSchedulerSupport() {
    }

    public static ScheduledExecutorService startSingleThreadScheduler(
            String threadName, long initialDelayMs, long delayMs, Runnable task) {
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, threadName);
            t.setDaemon(true);
            return t;
        });
        executor.scheduleWithFixedDelay(task, initialDelayMs, delayMs, TimeUnit.MILLISECONDS);
        return executor;
    }

    public static <T> void dispatchLoop(
            BooleanSupplier active,
            Semaphore limiter,
            Supplier<T> claimer,
            Function<T, String> threadNameFn,
            Consumer<T> handler,
            Logger log,
            String errorEvent) {
        try {
            while (active.getAsBoolean() && limiter.tryAcquire()) {
                boolean dispatched = false;
                try {
                    T claimed = claimer.get();
                    if (claimed == null) {
                        break;
                    }
                    Thread.ofVirtual().name(threadNameFn.apply(claimed)).start(() -> {
                        try {
                            handler.accept(claimed);
                        } finally {
                            limiter.release();
                        }
                    });
                    dispatched = true;
                } finally {
                    if (!dispatched) {
                        limiter.release();
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("{} err={}", errorEvent, ex.getMessage());
        }
    }

    public static void stopScheduler(AtomicBoolean running, ScheduledExecutorService scheduler) {
        running.set(false);
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }
}
