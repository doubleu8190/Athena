package com.athena.llm.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class OpenAiStreamingClientWatchdogTest {

    private final LlmStreamWatchdog watchdog = new LlmStreamWatchdog();

    @Test
    void blockingCancellationChecksDoNotStarveWatchdogTimersOrOverlapPerStream() throws Exception {
        CountDownLatch blockGate = new CountDownLatch(1);
        CountDownLatch entered1 = new CountDownLatch(1);
        CountDownLatch entered2 = new CountDownLatch(1);
        AtomicInteger stream1Checks = new AtomicInteger(0);
        AtomicInteger stream2Checks = new AtomicInteger(0);

        AtomicBoolean cancelled1 = new AtomicBoolean(false);
        AtomicBoolean cancelled2 = new AtomicBoolean(false);
        AtomicBoolean timedOut = new AtomicBoolean(false);

        ScheduledFuture<?> watch1 = watchdog.scheduleCancellationWatch(
                () -> {
                    stream1Checks.incrementAndGet();
                    entered1.countDown();
                    try {
                        blockGate.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    return false;
                },
                Duration.ofMillis(20),
                Duration.ofMillis(20),
                cancelled1,
                new AtomicReference<>(),
                new AtomicReference<>());

        ScheduledFuture<?> watch2 = watchdog.scheduleCancellationWatch(
                () -> {
                    stream2Checks.incrementAndGet();
                    entered2.countDown();
                    try {
                        blockGate.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    return false;
                },
                Duration.ofMillis(20),
                Duration.ofMillis(20),
                cancelled2,
                new AtomicReference<>(),
                new AtomicReference<>());

        ScheduledFuture<?> timeoutFuture = null;
        try {
            assertTrue(entered1.await(2, TimeUnit.SECONDS));
            assertTrue(entered2.await(2, TimeUnit.SECONDS));

            // 即使两个阻塞取消检查同时挂起，第三个流的总超时定时器仍能准时触发
            long startMs = System.currentTimeMillis();
            timeoutFuture = watchdog.scheduleTotalTimeoutMillis(
                    60,
                    timedOut,
                    new AtomicReference<>(),
                    new AtomicReference<>());
            while (!timedOut.get() && System.currentTimeMillis() - startMs < 1_000) {
                Thread.sleep(10);
            }
            assertTrue(timedOut.get(), "total timeout should fire even while cancellation checks block");

            // 同一流在上一次取消检查未完成时不会重入堆积
            assertEquals(1, stream1Checks.get());
            assertEquals(1, stream2Checks.get());
        } finally {
            blockGate.countDown();
            if (watch1 != null) {
                watch1.cancel(false);
            }
            if (watch2 != null) {
                watch2.cancel(false);
            }
            if (timeoutFuture != null) {
                timeoutFuture.cancel(false);
            }
        }
    }

    @Test
    void retriesCancellationCheckAfterTransientFailure() throws Exception {
        AtomicInteger checks = new AtomicInteger(0);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        ScheduledFuture<?> watch =
                watchdog.scheduleCancellationWatch(
                        () -> {
                            if (checks.incrementAndGet() == 1) {
                                throw new IllegalStateException("transient status query failure");
                            }
                            return true;
                        },
                        Duration.ofMillis(20),
                        Duration.ofMillis(20),
                        cancelled,
                        new AtomicReference<>(),
                        new AtomicReference<>());
        try {
            long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (!cancelled.get() && System.nanoTime() < deadlineNanos) {
                Thread.sleep(10);
            }
            assertTrue(cancelled.get(), "watchdog should retry after a failed check");
            assertTrue(checks.get() >= 2);
        } finally {
            watch.cancel(false);
        }
    }
}
