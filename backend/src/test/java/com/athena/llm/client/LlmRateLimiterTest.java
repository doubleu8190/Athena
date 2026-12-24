package com.athena.llm.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.athena.config.TestProperties;
import com.athena.config.properties.LlmProperties;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class LlmRateLimiterTest {

    @Test
    void enforcesPerModelConcurrencyAndReleasesIdempotently() {
        LlmRateLimiter limiter = new LlmRateLimiter(null, LlmRateLimiter.DEFAULT_KEY_PREFIX, 2, 2, 120, 0, 30_000L, 10_000L, 1_024, true, 5_000L, System::nanoTime);
        String key = LlmRateLimiter.modelKey("https://api.example.com/v1", "gpt-4o");

        LlmRateLimiter.Permit p1 = limiter.acquire(new LlmRateLimiter.AcquireRequest(key, 0, 0, false, null));
        LlmRateLimiter.Permit p2 = limiter.acquire(new LlmRateLimiter.AcquireRequest(key, 0, 0, false, null));

        LlmClientException ex = assertThrows(
                LlmClientException.class,
                () -> limiter.acquire(new LlmRateLimiter.AcquireRequest(key, 0, 0, false, null)));
        assertEquals("llm_rate_limited", ex.getErrorCode());
        assertEquals(429, ex.getStatusCode());

        // 幂等关闭不会多释放许可
        p1.close();
        p1.close();

        try (LlmRateLimiter.Permit p3 = limiter.acquire(new LlmRateLimiter.AcquireRequest(key, 0, 0, false, null))) {
            LlmClientException stillFull = assertThrows(
                    LlmClientException.class,
                    () -> limiter.acquire(new LlmRateLimiter.AcquireRequest(key, 0, 0, false, null)));
            assertEquals("llm_rate_limited", stillFull.getErrorCode());
        } finally {
            p2.close();
        }
    }

    @Test
    void isolatesBackgroundQuotaFromForegroundStreams() {
        LlmRateLimiter limiter = new LlmRateLimiter(null, LlmRateLimiter.DEFAULT_KEY_PREFIX, 4, 1, 100, 0, 30_000L, 10_000L, 1_024, true, 5_000L, System::nanoTime);
        String key = LlmRateLimiter.modelKey("https://api.example.com/v1", "gpt-4o");

        try (LlmRateLimiter.Permit bg = limiter.acquire(new LlmRateLimiter.AcquireRequest(key, 0, 0, true, null))) {
            LlmClientException bgBlocked = assertThrows(
                    LlmClientException.class,
                    () -> limiter.acquire(new LlmRateLimiter.AcquireRequest(key, 0, 0, true, null)));
            assertEquals("llm_rate_limited", bgBlocked.getErrorCode());

            // 前台流式请求仍可正常获取许可，不受后台配额打满影响
            try (LlmRateLimiter.Permit fg = limiter.acquire(new LlmRateLimiter.AcquireRequest(key, 0, 0, false, null))) {
                assertTrue(fg != null);
            }
        }
    }

    @Test
    void abortsWaitWhenCancellationCheckTurnsTrue() {
        LlmRateLimiter limiter = new LlmRateLimiter(null, LlmRateLimiter.DEFAULT_KEY_PREFIX, 1, 1, 5_000, 0, 30_000L, 10_000L, 1_024, true, 5_000L, System::nanoTime);
        String key = LlmRateLimiter.modelKey("https://api.example.com/v1", "gpt-4o");
        AtomicBoolean cancelled = new AtomicBoolean(false);

        try (LlmRateLimiter.Permit held = limiter.acquire(new LlmRateLimiter.AcquireRequest(key, 0, 0, false, null))) {
            Thread trigger = new Thread(() -> {
                try {
                    Thread.sleep(60);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                cancelled.set(true);
            });
            trigger.start();

            long startMs = System.currentTimeMillis();
            LlmClientException ex = assertThrows(
                    LlmClientException.class,
                    () -> limiter.acquire(new LlmRateLimiter.AcquireRequest(key, 0, 0, false, cancelled::get)));
            long elapsedMs = System.currentTimeMillis() - startMs;

            assertEquals("llm_cancelled", ex.getErrorCode());
            assertTrue(elapsedMs < 2_000, "cancellation should abort wait promptly, elapsed=" + elapsedMs);
        }
    }

    @Test
    void evaluatesCancellationCheckOutsideBackgroundAndBucketLocks() throws Exception {
        LlmRateLimiter limiter = new LlmRateLimiter(null, LlmRateLimiter.DEFAULT_KEY_PREFIX, 4, 1, 2_000, 0, 30_000L, 10_000L, 1_024, true, 5_000L, System::nanoTime);
        String key = "llmprof_cancel_lock_scope";
        LlmRateLimiter.Permit held = limiter.acquire(new LlmRateLimiter.AcquireRequest(key, 0, 0, true, null));
        CountDownLatch checkEntered = new CountDownLatch(1);
        CountDownLatch allowCheckToReturn = new CountDownLatch(1);
        CountDownLatch waiterAcquired = new CountDownLatch(1);
        AtomicBoolean firstCheck = new AtomicBoolean(true);

        Thread waiter = new Thread(() -> {
            try (LlmRateLimiter.Permit ignored = limiter.acquire(new LlmRateLimiter.AcquireRequest(key, 0, 0, true, () -> {
                        if (firstCheck.getAndSet(false)) {
                            checkEntered.countDown();
                            try {
                                allowCheckToReturn.await(2, TimeUnit.SECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        return false;
                    }))) {
                waiterAcquired.countDown();
            }
        });
        waiter.start();
        try {
            assertTrue(checkEntered.await(1, TimeUnit.SECONDS));
            Thread releaseThread = new Thread(held::close);
            releaseThread.start();
            releaseThread.join(500);
            assertTrue(
                    !releaseThread.isAlive(),
                    "releasing a background permit must not wait for the cancellation callback");
            allowCheckToReturn.countDown();
            assertTrue(waiterAcquired.await(2, TimeUnit.SECONDS));
            waiter.join(1_000);
        } finally {
            allowCheckToReturn.countDown();
            held.close();
            waiter.interrupt();
            waiter.join(1_000);
        }
    }

    @Test
    void enforcesRpmLimitWhenConfigured() {
        LlmRateLimiter limiter = new LlmRateLimiter(null, LlmRateLimiter.DEFAULT_KEY_PREFIX, 4, 4, 100, 2, 30_000L, 10_000L, 1_024, true, 5_000L, System::nanoTime);
        String key = LlmRateLimiter.modelKey("https://api.example.com/v1", "gpt-4o-mini");

        try (LlmRateLimiter.Permit ignored = limiter.acquire(new LlmRateLimiter.AcquireRequest(key, 0, 2, false, null))) {
            // first request ok
        }
        try (LlmRateLimiter.Permit ignored = limiter.acquire(new LlmRateLimiter.AcquireRequest(key, 0, 2, false, null))) {
            // second request ok
        }

        LlmClientException ex = assertThrows(
                LlmClientException.class,
                () -> limiter.acquire(new LlmRateLimiter.AcquireRequest(key, 0, 2, false, null)));
        assertEquals("llm_rate_limited", ex.getErrorCode());
        assertEquals(429, ex.getStatusCode());
    }

    @Test
    void evictsIdleBucketsWhenMaxBucketsReached() {
        LlmRateLimiter limiter = new LlmRateLimiter(null, LlmRateLimiter.DEFAULT_KEY_PREFIX, 2, 2, 100, 0, 30_000L, 10_000L, 2, true, 5_000L, System::nanoTime);

        try (LlmRateLimiter.Permit ignored = limiter.acquire(new LlmRateLimiter.AcquireRequest("m1", 0, 0, false, null))) {
            // release immediately
        }
        try (LlmRateLimiter.Permit ignored = limiter.acquire(new LlmRateLimiter.AcquireRequest("m2", 0, 0, false, null))) {
            // release immediately
        }
        assertEquals(2, limiter.bucketCount());

        try (LlmRateLimiter.Permit ignored = limiter.acquire(new LlmRateLimiter.AcquireRequest("m3", 0, 0, false, null))) {
            assertEquals(1, limiter.bucketCount());
        }
    }

    @Test
    void supportsDynamicConcurrencyAdjustmentsOnSameBucket() {
        LlmRateLimiter limiter = new LlmRateLimiter(null, LlmRateLimiter.DEFAULT_KEY_PREFIX, 4, 4, 80, 0, 30_000L, 10_000L, 1_024, true, 5_000L, System::nanoTime);
        String bucket = "llmprof_dynamic";

        // 初始并发上限 = 1
        LlmRateLimiter.Permit p1 = limiter.acquire(
                new LlmRateLimiter.AcquireRequest(bucket, 1, 0, false, null));
        try {
            LlmClientException blocked = assertThrows(
                    LlmClientException.class,
                    () -> limiter.acquire(new LlmRateLimiter.AcquireRequest(bucket, 1, 0, false, null)));
            assertEquals("llm_rate_limited", blocked.getErrorCode());

            // 动态调大并发上限至 2，无需重建桶即可获得第 2 个槽位
            try (LlmRateLimiter.Permit p2 = limiter.acquire(
                    new LlmRateLimiter.AcquireRequest(bucket, 2, 0, false, null))) {
                LlmClientException thirdBlocked = assertThrows(
                        LlmClientException.class,
                        () -> limiter.acquire(new LlmRateLimiter.AcquireRequest(bucket, 2, 0, false, null)));
                assertEquals("llm_rate_limited", thirdBlocked.getErrorCode());

                // 动态调小并发上限至 1，由于当前在途=2 >= 1，新请求被阻断
                LlmClientException shrunkBlocked = assertThrows(
                        LlmClientException.class,
                        () -> limiter.acquire(new LlmRateLimiter.AcquireRequest(bucket, 1, 0, false, null)));
                assertEquals("llm_rate_limited", shrunkBlocked.getErrorCode());
            }
        } finally {
            p1.close();
        }

        // 全部释放后，上限=1 可再次获取
        try (LlmRateLimiter.Permit afterRelease = limiter.acquire(
                new LlmRateLimiter.AcquireRequest(bucket, 1, 0, false, null))) {
            assertTrue(afterRelease != null);
        }
    }

    @Test
    void enforcesPerRequestRpmOverride() {
        LlmRateLimiter limiter = new LlmRateLimiter(null, LlmRateLimiter.DEFAULT_KEY_PREFIX, 4, 4, 80, 0, 30_000L, 10_000L, 1_024, true, 5_000L, System::nanoTime);
        String bucket = "llmprof_rpm_override";

        try (LlmRateLimiter.Permit ignored = limiter.acquire(
                new LlmRateLimiter.AcquireRequest(bucket, 4, 2, false, null))) {
            // 1st
        }
        try (LlmRateLimiter.Permit ignored = limiter.acquire(
                new LlmRateLimiter.AcquireRequest(bucket, 4, 2, false, null))) {
            // 2nd
        }

        LlmClientException ex = assertThrows(
                LlmClientException.class,
                () -> limiter.acquire(new LlmRateLimiter.AcquireRequest(bucket, 4, 2, false, null)));
        assertEquals("llm_rate_limited", ex.getErrorCode());
        assertEquals(429, ex.getStatusCode());
    }

    @Test
    void profileBucketKeyPrefersProfileIdAndHashesFallback() {
        assertEquals(
                "llmprof_abc",
                LlmRateLimiter.profileBucketKey(" llmprof_abc ", "https://api.example.com/v1", "gpt-4o"));

        String hash1 = LlmRateLimiter.profileBucketKey(null, "https://api.example.com/v1", "gpt-4o");
        String hash2 = LlmRateLimiter.profileBucketKey("   ", "https://api.example.com/v1", "gpt-4o");
        String hashOther = LlmRateLimiter.profileBucketKey(null, "https://api.example.com/v1", "gpt-4o-mini");

        assertEquals(32, hash1.length());
        assertTrue(hash1.matches("[0-9a-f]{32}"));
        assertEquals(hash1, hash2);
        assertTrue(!hash1.equals(hashOther));
    }

    @Test
    void clampsMinimumLeaseMillisTo300AndKeepsRenewIntervalBelowHalf() {
        for (long tinyLease : new long[] {1L, 100L, 299L}) {
            LlmProperties props = TestProperties.llm()
                    .rateLimitLeaseMillis(tinyLease)
                    .rateLimitRenewIntervalMillis(500L)
                    .build();
            assertEquals(LlmProperties.MIN_RATE_LIMIT_LEASE_MILLIS, props.rateLimitLeaseMillis());
            assertTrue(
                    props.rateLimitRenewIntervalMillis() < props.rateLimitLeaseMillis() / 2,
                    "renewInterval=" + props.rateLimitRenewIntervalMillis()
                            + ", lease=" + props.rateLimitLeaseMillis());
        }

        LlmProperties nonPositive = TestProperties.llm()
                .rateLimitLeaseMillis(0L)
                .rateLimitRenewIntervalMillis(0L)
                .build();
        assertEquals(30_000L, nonPositive.rateLimitLeaseMillis());
        assertEquals(10_000L, nonPositive.rateLimitRenewIntervalMillis());
    }

    @Test
    void rejectsPreInterruptedThreadEvenWhenSlotsAreAvailable() {
        LlmRateLimiter limiter = new LlmRateLimiter(null, LlmRateLimiter.DEFAULT_KEY_PREFIX, 2, 2, 120, 0, 30_000L, 10_000L, 1_024, true, 5_000L, System::nanoTime);
        String key = LlmRateLimiter.modelKey("https://api.example.com/v1", "gpt-4o");

        Thread.currentThread().interrupt();
        try {
            LlmClientException fgEx = assertThrows(
                    LlmClientException.class,
                    () -> limiter.acquire(new LlmRateLimiter.AcquireRequest(key, 0, 0, false, null)));
            assertEquals("llm_interrupted", fgEx.getErrorCode());

            LlmClientException bgEx = assertThrows(
                    LlmClientException.class,
                    () -> limiter.acquire(new LlmRateLimiter.AcquireRequest(key, 0, 0, true, null)));
            assertEquals("llm_interrupted", bgEx.getErrorCode());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void recoversRpmQuotaAfterSlidingWindowElapses() {
        AtomicLong clockOffsetNanos = new AtomicLong(0L);
        LlmRateLimiter limiter = new LlmRateLimiter(
                null,
                LlmRateLimiter.DEFAULT_KEY_PREFIX,
                4,
                4,
                40,
                2,
                30_000L,
                10_000L,
                64,
                false,
                5_000L,
                () -> System.nanoTime() + clockOffsetNanos.get());
        String bucket = "llmprof_sliding_rpm";

        // t = 0s: 第 1 次请求消耗 1 个 RPM 配额
        try (LlmRateLimiter.Permit ignored = limiter.acquire(new LlmRateLimiter.AcquireRequest(bucket, 0, 2, false, null))) {
            // ok
        }

        // t = 30s: 第 2 次请求消耗第 2 个 RPM 配额，窗口已满
        clockOffsetNanos.addAndGet(TimeUnit.SECONDS.toNanos(30));
        try (LlmRateLimiter.Permit ignored = limiter.acquire(new LlmRateLimiter.AcquireRequest(bucket, 0, 2, false, null))) {
            // ok
        }
        LlmClientException exhausted = assertThrows(
                LlmClientException.class,
                () -> limiter.acquire(new LlmRateLimiter.AcquireRequest(bucket, 0, 2, false, null)));
        assertEquals("llm_rate_limited", exhausted.getErrorCode());
        assertEquals(429, exhausted.getStatusCode());

        // t = 61s: 仅第 1 次请求滑出 60s 窗口，恢复 1 个配额；第 2 次仍在窗口内
        clockOffsetNanos.addAndGet(TimeUnit.SECONDS.toNanos(31));
        try (LlmRateLimiter.Permit ignored = limiter.acquire(new LlmRateLimiter.AcquireRequest(bucket, 0, 2, false, null))) {
            // 3rd ok
        }
        LlmClientException stillLimited = assertThrows(
                LlmClientException.class,
                () -> limiter.acquire(new LlmRateLimiter.AcquireRequest(bucket, 0, 2, false, null)));
        assertEquals("llm_rate_limited", stillLimited.getErrorCode());

        // t = 92s: 第 2 次请求滑出窗口，再次恢复 1 个配额
        clockOffsetNanos.addAndGet(TimeUnit.SECONDS.toNanos(31));
        try (LlmRateLimiter.Permit recovered = limiter.acquire(new LlmRateLimiter.AcquireRequest(bucket, 0, 2, false, null))) {
            assertTrue(recovered != null);
        }
    }

    @Test
    void waitsAndAcquiresReleasedConcurrencySlotBeforeTimeout() throws Exception {
        LlmRateLimiter limiter = new LlmRateLimiter(null, LlmRateLimiter.DEFAULT_KEY_PREFIX, 1, 1, 1_000, 0, 30_000L, 10_000L, 1_024, true, 5_000L, System::nanoTime);
        String key = LlmRateLimiter.modelKey("https://api.example.com/v1", "gpt-4o");
        CountDownLatch waiterStarted = new CountDownLatch(1);
        AtomicReference<Throwable> waiterError = new AtomicReference<>();
        AtomicBoolean acquired = new AtomicBoolean(false);

        LlmRateLimiter.Permit first = limiter.acquire(new LlmRateLimiter.AcquireRequest(key, 0, 0, false, null));
        Thread waiter = new Thread(() -> {
            waiterStarted.countDown();
            try (LlmRateLimiter.Permit second = limiter.acquire(new LlmRateLimiter.AcquireRequest(key, 0, 0, false, null))) {
                acquired.set(second != null);
            } catch (Throwable t) {
                waiterError.set(t);
            }
        });
        try {
            waiter.start();
            assertTrue(waiterStarted.await(1, TimeUnit.SECONDS));
            Thread.sleep(80);
            first.close();
            waiter.join(2_000);
        } finally {
            first.close();
        }

        assertTrue(!waiter.isAlive(), "waiter thread should finish after slot release");
        assertEquals(null, waiterError.get());
        assertTrue(acquired.get(), "waiter should acquire released concurrency slot before timeout");
    }

    @Test
    void recordsDistinctRejectionReasonsInLogsAndMetricsOnLocalPath() {
        Logger logger = (Logger) LoggerFactory.getLogger(LlmRateLimiter.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            LlmRateLimiter limiter = new LlmRateLimiter(null, LlmRateLimiter.DEFAULT_KEY_PREFIX, 1, 1, 50, 0, 30_000L, 10_000L, 1_024, true, 5_000L, System::nanoTime);

            // 1. background_concurrency
            try (LlmRateLimiter.Permit bgHeld = limiter.acquire(new LlmRateLimiter.AcquireRequest("bucket_bg", 0, 0, true, null))) {
                LlmClientException bgEx = assertThrows(
                        LlmClientException.class,
                        () -> limiter.acquire(new LlmRateLimiter.AcquireRequest("bucket_bg", 0, 0, true, null)));
                assertEquals("llm_rate_limited", bgEx.getErrorCode());
            }

            // 2. model_concurrency
            try (LlmRateLimiter.Permit concHeld = limiter.acquire(
                    new LlmRateLimiter.AcquireRequest("bucket_conc", 1, 0, false, null))) {
                LlmClientException concEx = assertThrows(
                        LlmClientException.class,
                        () -> limiter.acquire(
                                new LlmRateLimiter.AcquireRequest("bucket_conc", 1, 0, false, null)));
                assertEquals("llm_rate_limited", concEx.getErrorCode());
            }

            // 3. model_rpm
            try (LlmRateLimiter.Permit ignored = limiter.acquire(
                    new LlmRateLimiter.AcquireRequest("bucket_rpm", 2, 1, false, null))) {
                // ok
            }
            LlmClientException rpmEx = assertThrows(
                    LlmClientException.class,
                    () -> limiter.acquire(
                            new LlmRateLimiter.AcquireRequest("bucket_rpm", 2, 1, false, null)));
            assertEquals("llm_rate_limited", rpmEx.getErrorCode());

            // 校验日志与 Redis 路径维度一致
            List<String> rejectLogs = appender.list.stream()
                    .map(ILoggingEvent::getFormattedMessage)
                    .filter(msg -> msg.startsWith("llm_rate_limit_rejected "))
                    .toList();
            assertEquals(3, rejectLogs.size());
            assertTrue(rejectLogs.get(0).contains("backend=local")
                    && rejectLogs.get(0).contains("reason=background_concurrency"));
            assertTrue(rejectLogs.get(1).contains("backend=local")
                    && rejectLogs.get(1).contains("reason=model_concurrency"));
            assertTrue(rejectLogs.get(2).contains("backend=local")
                    && rejectLogs.get(2).contains("reason=model_rpm"));

            // 校验运行期指标快照
            LlmRateLimiter.MetricsSnapshot metrics = limiter.metricsSnapshot();
            assertEquals(3L, metrics.acquiredCount());
            assertEquals(3L, metrics.rejectedCount());
            assertEquals(1L, metrics.rejectedByReason().get("background_concurrency"));
            assertEquals(1L, metrics.rejectedByReason().get("model_concurrency"));
            assertEquals(1L, metrics.rejectedByReason().get("model_rpm"));
            assertEquals(1L, metrics.rejectedByBucket().get("bucket_bg"));
            assertEquals(1L, metrics.rejectedByBucket().get("bucket_conc"));
            assertEquals(1L, metrics.rejectedByBucket().get("bucket_rpm"));
            assertEquals(0, metrics.activeRedisLeases());
            assertTrue(metrics.totalWaitMillis() >= 100L);
            assertTrue(metrics.maxWaitMillis() >= 40L);
        } finally {
            logger.detachAppender(appender);
        }
    }
}
