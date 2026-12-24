package com.athena.llm.client;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class OpenAiStreamingClientWatchdogTest {

    private final LlmStreamWatchdog watchdog = new LlmStreamWatchdog();

    @Test
    void totalTimeoutFiresAndClosesActiveStream() throws Exception {
        AtomicBoolean timedOut = new AtomicBoolean(false);
        CountDownLatch closed = new CountDownLatch(1);
        AtomicReference<AutoCloseable> activeStreamRef = new AtomicReference<>(closed::countDown);

        ScheduledFuture<?> timeoutFuture = watchdog.scheduleTotalTimeoutMillis(
                50,
                timedOut,
                new AtomicReference<>(),
                activeStreamRef);
        try {
            assertTrue(closed.await(2, TimeUnit.SECONDS));
            assertTrue(timedOut.get());
        } finally {
            watchdog.cancelFutureSafely(timeoutFuture);
        }
    }

    @Test
    void abortActiveStreamIgnoresCloseFailure() {
        AtomicReference<AutoCloseable> activeStreamRef = new AtomicReference<>(() -> {
            throw new IllegalStateException("close failed");
        });
        watchdog.abortActiveStream(new AtomicReference<>(), activeStreamRef);
        assertTrue(true);
    }
}
