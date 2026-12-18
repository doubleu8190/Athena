package com.athena.access.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.access.model.AccessModels.UserAccessSnapshot;
import com.athena.access.service.AccessPolicyService.SnapshotCacheStats;
import com.athena.config.RedisStreamConfig.AccessSnapshotPubSubRegistrar;
import com.athena.security.enums.UserRole;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class AccessPolicyServiceCacheTest {

    private static final long MISS_TTL_MILLIS = 5_000L;

    @Test
    void cachesSnapshotWithinTtlAndExpiresWithShortTombstoneTtl() {
        MutableClock clock = new MutableClock(1_000_000L);
        AccessPolicyService.SnapshotCache cache =
                new AccessPolicyService.SnapshotCache(clock, 30_000L, 0L, 10, MISS_TTL_MILLIS);
        AtomicInteger snapshotLoads = new AtomicInteger();
        AtomicInteger missingLoads = new AtomicInteger();
        Function<String, UserAccessSnapshot> loader = userId -> {
            if ("u_missing".equals(userId)) {
                missingLoads.incrementAndGet();
                return null;
            }
            snapshotLoads.incrementAndGet();
            return snapshot(userId);
        };

        UserAccessSnapshot first = cache.get("u1", loader);
        assertSame(first, cache.get("u1", loader));
        assertEquals(1, snapshotLoads.get());
        assertEquals(1, cache.size());

        assertNull(cache.get("u_missing", loader));
        assertNull(cache.get("u_missing", loader));
        assertEquals(1, missingLoads.get());
        assertEquals(2, cache.size());

        clock.advanceMillis(MISS_TTL_MILLIS);
        assertNull(cache.get("u_missing", loader));
        assertEquals(2, missingLoads.get());
        clock.advanceMillis(24_000L);
        assertSame(first, cache.get("u1", loader));
        assertEquals(1, snapshotLoads.get());

        clock.advanceMillis(1_000L);
        UserAccessSnapshot reloaded = cache.get("u1", loader);
        assertNotSame(first, reloaded);
        assertEquals(2, snapshotLoads.get());

        cache.evict("u1");
        UserAccessSnapshot afterEvict = cache.get("u1", loader);
        assertNotSame(reloaded, afterEvict);
        assertEquals(3, snapshotLoads.get());
        cache.clear();
        assertEquals(0, cache.size());

        SnapshotCacheStats stats = cache.stats();
        assertEquals(3L, stats.hits());
        assertEquals(5L, stats.misses());
        assertEquals(0.375, stats.hitRate(), 1e-9);
        assertEquals(0, stats.size());
        assertTrue(stats.evictions() >= 1L);
    }

    @Test
    void coalescesConcurrentLoadsForSameKeyIntoSingleDatabaseRead() throws Exception {
        MutableClock clock = new MutableClock(1_000_000L);
        AccessPolicyService.SnapshotCache cache =
                new AccessPolicyService.SnapshotCache(clock, 30_000L, 0L, 10, MISS_TTL_MILLIS);
        int threadCount = 8;
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch allStarted = new CountDownLatch(threadCount);
        CountDownLatch loaderEntered = new CountDownLatch(1);
        CountDownLatch releaseLoader = new CountDownLatch(1);
        AtomicInteger loads = new AtomicInteger();
        Function<String, UserAccessSnapshot> loader = userId -> {
            loads.incrementAndGet();
            loaderEntered.countDown();
            await(releaseLoader);
            return snapshot(userId);
        };

        try {
            List<Future<UserAccessSnapshot>> futures = new ArrayList<>();
            for (int i = 0; i < threadCount; i++) {
                futures.add(executor.submit(() -> {
                    allStarted.countDown();
                    return cache.get("u1", loader);
                }));
            }
            assertTrue(allStarted.await(5, TimeUnit.SECONDS));
            assertTrue(loaderEntered.await(5, TimeUnit.SECONDS));
            Thread.sleep(100L);
            releaseLoader.countDown();

            UserAccessSnapshot expected = futures.get(0).get(5, TimeUnit.SECONDS);
            for (Future<UserAccessSnapshot> future : futures) {
                assertSame(expected, future.get(5, TimeUnit.SECONDS));
            }
            assertEquals(1, loads.get());
            assertEquals(1, cache.size());
        } finally {
            releaseLoader.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void evictsByCapacityWithoutScanningAllEntries() {
        MutableClock clock = new MutableClock(1_000_000L);
        AccessPolicyService.SnapshotCache cache =
                new AccessPolicyService.SnapshotCache(clock, 30_000L, 0L, 4, MISS_TTL_MILLIS);

        for (int i = 0; i < 100; i++) {
            cache.get("u" + i, AccessPolicyServiceCacheTest::snapshot);
        }

        assertEquals(4, cache.size());
        SnapshotCacheStats stats = cache.stats();
        assertEquals(100L, stats.hits() + stats.misses());
        assertEquals(96L, stats.evictions());
    }

    @Test
    void evictUserSnapshotAndAllBroadcastToRedisWithoutLoopingOnLocalEvict() {
        MutableClock clock = new MutableClock(1_000_000L);
        AccessPolicyService.SnapshotCache cache =
                new AccessPolicyService.SnapshotCache(clock, 30_000L, 0L, 10);
        List<String> published = new ArrayList<>();
        AccessPolicyService service = new AccessPolicyService(
                null, null, null, null, null, clock, cache,
                (channel, payload) -> published.add(channel + ":" + payload));

        cache.get("u1", AccessPolicyServiceCacheTest::snapshot);
        cache.get("u2", AccessPolicyServiceCacheTest::snapshot);

        service.evictUserSnapshot("u1");
        assertEquals(1, cache.size());
        assertEquals(
                List.of(AccessPolicyService.SNAPSHOT_EVICT_CHANNEL + ":u1"),
                published);

        service.evictAllUserSnapshots();
        assertEquals(0, cache.size());
        assertEquals(
                List.of(
                        AccessPolicyService.SNAPSHOT_EVICT_CHANNEL + ":u1",
                        AccessPolicyService.SNAPSHOT_EVICT_CHANNEL + ":" + AccessPolicyService.EVICT_ALL_TOKEN),
                published);

        // 本地失效回调不得再次广播至 Redis
        published.clear();
        cache.get("u3", AccessPolicyServiceCacheTest::snapshot);
        service.evictLocalUserSnapshot("u3");
        assertEquals(0, cache.size());
        cache.get("u4", AccessPolicyServiceCacheTest::snapshot);
        service.evictLocalAllUserSnapshots();
        assertEquals(0, cache.size());
        assertEquals(0, published.size());
    }

    @Test
    void pubSubRegistrarHandlesSingleAndAllEvictionMessages() {
        MutableClock clock = new MutableClock(1_000_000L);
        RecordingAccessPolicyService service = new RecordingAccessPolicyService(clock);
        AccessSnapshotPubSubRegistrar registrar = new AccessSnapshotPubSubRegistrar(null, service);

        registrar.handleMessage("u42".getBytes(StandardCharsets.UTF_8));
        registrar.handleMessage(AccessPolicyService.EVICT_ALL_TOKEN.getBytes(StandardCharsets.UTF_8));
        registrar.handleMessage(new byte[0]);
        registrar.handleMessage(null);

        assertEquals(List.of("u42"), service.localEvictedUsers);
        assertEquals(1, service.localEvictAllCount);
    }

    @Test
    void evictAfterCommitRespectsTransactionCommitAndRollback() {
        MutableClock clock = new MutableClock(1_000_000L);
        AccessPolicyService.SnapshotCache cache =
                new AccessPolicyService.SnapshotCache(clock, 30_000L, 0L, 10);
        List<String> published = new ArrayList<>();
        AccessPolicyService service = new AccessPolicyService(
                null, null, null, null, null, clock, cache,
                (channel, payload) -> published.add(channel + ":" + payload));

        // 事务回滚时不失效缓存且不广播
        cache.get("u1", AccessPolicyServiceCacheTest::snapshot);
        TransactionSynchronizationManager.initSynchronization();
        try {
            service.evictUserSnapshotAfterCommit("u1");
            assertEquals(1, cache.size());
            for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
                sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
            }
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
        assertEquals(1, cache.size());
        assertEquals(0, published.size());

        // 事务提交后失效缓存并广播
        TransactionSynchronizationManager.initSynchronization();
        try {
            service.evictUserSnapshotAfterCommit("u1");
            assertEquals(1, cache.size());
            for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
                sync.afterCommit();
            }
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
        assertEquals(0, cache.size());
        assertEquals(
                List.of(AccessPolicyService.SNAPSHOT_EVICT_CHANNEL + ":u1"),
                published);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static UserAccessSnapshot snapshot(String userId) {
        return new UserAccessSnapshot(userId, UserRole.MEMBER, true, Set.of(), Set.of(), Set.of(), Set.of());
    }

    private static final class RecordingAccessPolicyService extends AccessPolicyService {
        final List<String> localEvictedUsers = new ArrayList<>();
        int localEvictAllCount;

        RecordingAccessPolicyService(Clock clock) {
            super(null, null, null, null, null, clock);
        }

        @Override
        public void evictLocalUserSnapshot(String userId) {
            localEvictedUsers.add(userId);
        }

        @Override
        public void evictLocalAllUserSnapshots() {
            localEvictAllCount++;
        }
    }

    private static final class MutableClock extends Clock {
        private final AtomicLong millis;

        MutableClock(long initialMillis) {
            this.millis = new AtomicLong(initialMillis);
        }

        void advanceMillis(long delta) {
            millis.addAndGet(delta);
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis.get());
        }
    }
}
