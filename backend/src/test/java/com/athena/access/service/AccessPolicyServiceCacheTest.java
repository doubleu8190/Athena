package com.athena.access.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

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
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class AccessPolicyServiceCacheTest {

    @Test
    void cachesWithinTtlExpiresAfterDeadlineAndSupportsEviction() {
        MutableClock clock = new MutableClock(1_000_000L);
        AccessPolicyService.SnapshotCache cache = new AccessPolicyService.SnapshotCache(clock, 30_000L, 0L, 10);
        UserAccessSnapshot u1 = snapshot("u1");
        UserAccessSnapshot u2 = snapshot("u2");

        cache.put("u1", u1);
        cache.put("u2", u2);
        assertSame(u1, cache.get("u1"));
        assertEquals(2, cache.size());

        // 主动失效单用户
        cache.evict("u1");
        assertNull(cache.get("u1"));
        assertSame(u2, cache.get("u2"));

        // TTL 到期后失效并清理条目
        clock.advanceMillis(30_000L);
        assertNull(cache.get("u2"));
        assertEquals(0, cache.size());

        SnapshotCacheStats stats = cache.stats();
        assertEquals(2L, stats.hits());
        assertEquals(2L, stats.misses());
        assertEquals(1L, stats.evictions());
        assertEquals(0, stats.size());
        assertEquals(0.5, stats.hitRate(), 1e-9);

        // 全量清空
        cache.put("u1", u1);
        cache.put("u2", u2);
        cache.clear();
        assertEquals(0, cache.size());
        assertEquals(3L, cache.stats().evictions());
    }

    @Test
    void evictsExpiredOrOldestEntriesWhenMaxCapacityReached() {
        MutableClock clock = new MutableClock(1_000_000L);
        AccessPolicyService.SnapshotCache cache = new AccessPolicyService.SnapshotCache(clock, 10_000L, 0L, 2);

        cache.put("u1", snapshot("u1"));
        clock.advanceMillis(1_000L);
        cache.put("u2", snapshot("u2"));
        assertEquals(2, cache.size());

        // 超出上限时淘汰最早过期的 u1
        clock.advanceMillis(1_000L);
        cache.put("u3", snapshot("u3"));
        assertEquals(2, cache.size());
        assertNull(cache.get("u1"));
        assertEquals("u2", cache.get("u2").userId());
        assertEquals("u3", cache.get("u3").userId());
    }

    @Test
    void evictUserSnapshotAndAllBroadcastToRedisWithoutLoopingOnLocalEvict() {
        MutableClock clock = new MutableClock(1_000_000L);
        AccessPolicyService.SnapshotCache cache = new AccessPolicyService.SnapshotCache(clock, 30_000L, 0L, 10);
        List<String> published = new ArrayList<>();
        AccessPolicyService service = new AccessPolicyService(
                null, null, null, null, null, clock, cache,
                (channel, payload) -> published.add(channel + ":" + payload));

        cache.put("u1", snapshot("u1"));
        cache.put("u2", snapshot("u2"));

        service.evictUserSnapshot("u1");
        assertNull(cache.get("u1"));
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
        cache.put("u3", snapshot("u3"));
        service.evictLocalUserSnapshot("u3");
        assertNull(cache.get("u3"));
        cache.put("u4", snapshot("u4"));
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
        AccessPolicyService.SnapshotCache cache = new AccessPolicyService.SnapshotCache(clock, 30_000L, 0L, 10);
        List<String> published = new ArrayList<>();
        AccessPolicyService service = new AccessPolicyService(
                null, null, null, null, null, clock, cache,
                (channel, payload) -> published.add(channel + ":" + payload));

        // 事务回滚时不失效缓存且不广播
        cache.put("u1", snapshot("u1"));
        TransactionSynchronizationManager.initSynchronization();
        try {
            service.evictUserSnapshotAfterCommit("u1");
            assertEquals("u1", cache.get("u1").userId());
            for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
                sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
            }
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
        assertEquals("u1", cache.get("u1").userId());
        assertEquals(0, published.size());

        // 事务提交后失效缓存并广播
        TransactionSynchronizationManager.initSynchronization();
        try {
            service.evictUserSnapshotAfterCommit("u1");
            assertEquals("u1", cache.get("u1").userId());
            for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
                sync.afterCommit();
            }
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
        assertNull(cache.get("u1"));
        assertEquals(
                List.of(AccessPolicyService.SNAPSHOT_EVICT_CHANNEL + ":u1"),
                published);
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
