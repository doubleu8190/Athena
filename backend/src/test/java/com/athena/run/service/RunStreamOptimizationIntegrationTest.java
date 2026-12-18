package com.athena.run.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.config.properties.RunStreamProperties;
import com.athena.run.RunIntegrationTestSupport;
import com.athena.run.enums.RunStatus;
import com.athena.security.enums.UserRole;
import com.athena.web.DomainException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Run SSE 流式订阅与 Redis 连接复用优化专项集成测试。
 */
class RunStreamOptimizationIntegrationTest {

    @Test
    void pubSubWakesSubscriberLowLatencyWhenReadBlockMsIsLong() throws Exception {
        Clock clock = Clock.fixed(RunIntegrationTestSupport.DEFAULT_NOW, ZoneOffset.UTC);
        RunIntegrationTestSupport.withIsolatedPgAndRedis(
                "run_sse_opt_wakeup",
                clock,
                props -> props.runStream
                        .readBlockMs(5_000L)
                        .reconcileIntervalMs(60_000L)
                        .heartbeatIntervalMs(60_000L),
                ctx -> {
                    Instant now = ctx.clock().instant();
                    String runId = "run_wake_" + UUID.randomUUID();
                    ctx.trackRunRedisKeys(runId);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            runId,
                            "ses_1",
                            "usr_1",
                            RunStatus.RUNNING,
                            0,
                            null,
                            "worker_1",
                            1L,
                            now.plusSeconds(60),
                            now);
                    assertThat(ctx.epochRegistry().register(runId, "worker_1", 1L)).isTrue();

                    List<String> frames = new CopyOnWriteArrayList<>();
                    RunStreamService service = capturingService(ctx, ctx.notificationHub(), frames);
                    try {
                        SseEmitter emitter = service.streamRun("ses_1", "usr_1", runId, null);
                        assertThat(emitter).isNotNull();
                        awaitCondition(
                                () -> frames.stream().anyMatch(f -> f.contains("event:bootstrap_complete")),
                                2_000L);

                        long startNs = System.nanoTime();
                        boolean published = ctx.eventPublisher().publishEphemeral(
                                runId, 1L, 1, 1L, RunStreamProtocol.KIND_TEXT_DELTA, "hello");
                        assertThat(published).isTrue();
                        awaitCondition(
                                () -> frames.stream().anyMatch(
                                        f -> f.contains("event:text_delta")
                                                && f.contains("\"text\":\"hello\"")),
                                1_000L);
                        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
                        assertThat(elapsedMs).isLessThan(500L);
                    } finally {
                        service.destroy();
                        awaitCondition(() -> service.activeConnectionCount() == 0, 2_000L);
                    }
                });
    }

    @Test
    void multiShardPubSubRoutesDistinctRunIdsToConfiguredContainers() throws Exception {
        Clock clock = Clock.fixed(RunIntegrationTestSupport.DEFAULT_NOW, ZoneOffset.UTC);
        RunIntegrationTestSupport.withIsolatedPgAndRedis(
                "run_sse_opt_shards",
                clock,
                props -> props.runStream
                        .notifyPubSubConnections(2)
                        .readBlockMs(5_000L)
                        .reconcileIntervalMs(60_000L)
                        .heartbeatIntervalMs(60_000L),
                ctx -> {
                    Instant now = ctx.clock().instant();
                    String shard0Run = findRunIdForShard(0, 2);
                    String shard1Run = findRunIdForShard(1, 2);
                    ctx.trackRunRedisKeys(shard0Run);
                    ctx.trackRunRedisKeys(shard1Run);

                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    for (String runId : new String[] {shard0Run, shard1Run}) {
                        RunIntegrationTestSupport.seedRun(
                                ctx.transactionTemplate(),
                                ctx.jdbc(),
                                runId,
                                "ses_1",
                                "usr_1",
                                RunStatus.RUNNING,
                                0,
                                null,
                                "worker_1",
                                1L,
                                now.plusSeconds(60),
                                now);
                        assertThat(ctx.epochRegistry().register(runId, "worker_1", 1L)).isTrue();
                    }

                    List<String> frames = new CopyOnWriteArrayList<>();
                    RunStreamService service = capturingService(ctx, ctx.notificationHub(), frames);
                    try {
                        service.streamRun("ses_1", "usr_1", shard0Run, null);
                        service.streamRun("ses_1", "usr_1", shard1Run, null);
                        awaitCondition(
                                () -> frames.stream().anyMatch(
                                        f -> f.contains("event:bootstrap_complete")
                                                && f.contains(shard0Run))
                                        && frames.stream().anyMatch(
                                                f -> f.contains("event:bootstrap_complete")
                                                        && f.contains(shard1Run)),
                                2_000L);

                        assertThat(ctx.eventPublisher().publishEphemeral(
                                shard0Run, 1L, 1, 1L, RunStreamProtocol.KIND_TEXT_DELTA, "s0"))
                                .isTrue();
                        assertThat(ctx.eventPublisher().publishEphemeral(
                                shard1Run, 1L, 1, 1L, RunStreamProtocol.KIND_TEXT_DELTA, "s1"))
                                .isTrue();

                        awaitCondition(
                                () -> frames.stream().anyMatch(
                                        f -> f.contains("event:text_delta")
                                                && f.contains(shard0Run)
                                                && f.contains("\"text\":\"s0\""))
                                        && frames.stream().anyMatch(
                                                f -> f.contains("event:text_delta")
                                                        && f.contains(shard1Run)
                                                        && f.contains("\"text\":\"s1\"")),
                                1_000L);
                    } finally {
                        service.destroy();
                        awaitCondition(() -> service.activeConnectionCount() == 0, 2_000L);
                    }
                });
    }

    @Test
    void fallbackNonBlockingXRangeWorksWithoutNotificationHub() throws Exception {
        Clock clock = Clock.fixed(RunIntegrationTestSupport.DEFAULT_NOW, ZoneOffset.UTC);
        RunIntegrationTestSupport.withIsolatedPgAndRedis(
                "run_sse_opt_fallback",
                clock,
                props -> props.runStream
                        .readBlockMs(150L)
                        .reconcileIntervalMs(100L)
                        .heartbeatIntervalMs(60_000L),
                ctx -> {
                    List<String> frames = new CopyOnWriteArrayList<>();
                    RunStreamService fallbackService = capturingService(ctx, null, frames);

                    Instant now = ctx.clock().instant();
                    String runId = "run_fb_" + UUID.randomUUID();
                    ctx.trackRunRedisKeys(runId);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            runId,
                            "ses_1",
                            "usr_1",
                            RunStatus.RUNNING,
                            0,
                            null,
                            "worker_1",
                            1L,
                            now.plusSeconds(60),
                            now);
                    assertThat(ctx.epochRegistry().register(runId, "worker_1", 1L)).isTrue();

                    try {
                        SseEmitter emitter = fallbackService.streamRun("ses_1", "usr_1", runId, null);
                        assertThat(emitter).isNotNull();
                        assertThat(fallbackService.activeConnectionCount()).isEqualTo(1);
                        awaitCondition(
                                () -> frames.stream().anyMatch(f -> f.contains("event:bootstrap_complete")),
                                2_000L);

                        ctx.eventPublisher().publishEphemeral(
                                runId, 1L, 1, 1L, RunStreamProtocol.KIND_TEXT_DELTA, "fb");
                        awaitCondition(
                                () -> frames.stream().anyMatch(
                                        f -> f.contains("event:text_delta")
                                                && f.contains("\"text\":\"fb\"")),
                                2_000L);

                        ctx.jdbc().update("UPDATE runs SET status = 'completed' WHERE id = ?", runId);
                        awaitCondition(() -> fallbackService.activeConnectionCount() == 0, 2_000L);
                        assertThat(fallbackService.activeConnectionCountForOwner("usr_1")).isZero();
                    } finally {
                        fallbackService.destroy();
                        awaitCondition(() -> fallbackService.activeConnectionCount() == 0, 2_000L);
                    }
                });
    }

    @Test
    void connectionExpiresAtMaxDurationAndReleasesPermits() throws Exception {
        Clock clock = Clock.fixed(RunIntegrationTestSupport.DEFAULT_NOW, ZoneOffset.UTC);
        RunIntegrationTestSupport.withIsolatedPgAndRedis(
                "run_sse_opt_timeout",
                clock,
                props -> props.runStream
                        .maxConnectionDurationMs(1_000L)
                        .readBlockMs(500L)
                        .reconcileIntervalMs(60_000L)
                        .heartbeatIntervalMs(60_000L),
                ctx -> {
                    Instant now = ctx.clock().instant();
                    String runId = "run_to_" + UUID.randomUUID();
                    ctx.trackRunRedisKeys(runId);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            runId,
                            "ses_1",
                            "usr_1",
                            RunStatus.RUNNING,
                            0,
                            null,
                            "worker_1",
                            1L,
                            now.plusSeconds(60),
                            now);

                    SseEmitter emitter =
                            ctx.runStreamService().streamRun("ses_1", "usr_1", runId, null);
                    assertThat(emitter).isNotNull();
                    assertThat(ctx.runStreamService().activeConnectionCount()).isEqualTo(1);
                    assertThat(ctx.runStreamService().activeConnectionCountForOwner("usr_1"))
                            .isEqualTo(1);

                    awaitCondition(() -> ctx.runStreamService().activeConnectionCount() == 0, 2_500L);
                    assertThat(ctx.runStreamService().activeConnectionCountForOwner("usr_1")).isZero();
                });
    }

    @Test
    void enforcesPerUserAndGlobalConnectionLimitsAndRecoversAfterRelease() throws Exception {
        Clock clock = Clock.fixed(RunIntegrationTestSupport.DEFAULT_NOW, ZoneOffset.UTC);

        // 1. 单用户上限及单条连接释放后恢复
        RunIntegrationTestSupport.withIsolatedPg(
                "run_sse_opt_userlim",
                clock,
                props -> props.runStream
                        .maxConnectionsPerUser(2)
                        .maxConnections(5)
                        .readBlockMs(150L)
                        .reconcileIntervalMs(100L)
                        .heartbeatIntervalMs(60_000L),
                ctx -> {
                    Instant now = ctx.clock().instant();
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(), ctx.jdbc(), "run_1", "ses_1", "usr_1",
                            RunStatus.RUNNING, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(), ctx.jdbc(), "run_2", "ses_1", "usr_1",
                            RunStatus.RUNNING, now);

                    SseEmitter e1 = ctx.runStreamService().streamRun("ses_1", "usr_1", "run_1", null);
                    SseEmitter e2 = ctx.runStreamService().streamRun("ses_1", "usr_1", "run_2", null);
                    assertThat(e1).isNotNull();
                    assertThat(e2).isNotNull();

                    assertThatThrownBy(
                                    () -> ctx.runStreamService().streamRun("ses_1", "usr_1", "run_2", null))
                            .isInstanceOf(DomainException.class)
                            .satisfies(ex -> {
                                DomainException de = (DomainException) ex;
                                assertThat(de.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                                assertThat(de.getMessage())
                                        .isEqualTo("sse_user_connection_limit_exceeded");
                            });

                    // 仅将 run_1 置为终态释放单条连接，验证计数递减并可重新建连
                    ctx.jdbc().update("UPDATE runs SET status = 'completed' WHERE id = 'run_1'");
                    awaitCondition(() -> ctx.runStreamService().activeConnectionCount() == 1, 2_000L);
                    assertThat(ctx.runStreamService().activeConnectionCountForOwner("usr_1"))
                            .isEqualTo(1);

                    SseEmitter e3 = ctx.runStreamService().streamRun("ses_1", "usr_1", "run_2", null);
                    assertThat(e3).isNotNull();
                    assertThat(ctx.runStreamService().activeConnectionCount()).isEqualTo(2);
                    assertThat(ctx.runStreamService().activeConnectionCountForOwner("usr_1"))
                            .isEqualTo(2);

                    ctx.runStreamService().destroy();
                    awaitCondition(() -> ctx.runStreamService().activeConnectionCount() == 0, 2_000L);
                });

        // 2. 全局上限及单条连接释放后恢复
        RunIntegrationTestSupport.withIsolatedPg(
                "run_sse_opt_globlim",
                clock,
                props -> props.runStream
                        .maxConnections(2)
                        .maxConnectionsPerUser(5)
                        .readBlockMs(150L)
                        .reconcileIntervalMs(100L)
                        .heartbeatIntervalMs(60_000L),
                ctx -> {
                    Instant now = ctx.clock().instant();
                    for (int i = 1; i <= 3; i++) {
                        String uid = "usr_" + i;
                        String sid = "ses_" + i;
                        String rid = "run_" + i;
                        RunIntegrationTestSupport.seedUser(ctx.jdbc(), uid, UserRole.MEMBER, now);
                        RunIntegrationTestSupport.seedSession(ctx.jdbc(), sid, uid, null, now);
                        RunIntegrationTestSupport.seedRun(
                                ctx.transactionTemplate(), ctx.jdbc(), rid, sid, uid,
                                RunStatus.RUNNING, now);
                    }

                    ctx.runStreamService().streamRun("ses_1", "usr_1", "run_1", null);
                    ctx.runStreamService().streamRun("ses_2", "usr_2", "run_2", null);

                    assertThatThrownBy(
                                    () -> ctx.runStreamService().streamRun("ses_3", "usr_3", "run_3", null))
                            .isInstanceOf(DomainException.class)
                            .satisfies(ex -> {
                                DomainException de = (DomainException) ex;
                                assertThat(de.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                                assertThat(de.getMessage())
                                        .isEqualTo("sse_connection_limit_exceeded");
                            });
                    assertThat(ctx.runStreamService().activeConnectionCount()).isEqualTo(2);
                    assertThat(ctx.runStreamService().activeConnectionCountForOwner("usr_3")).isZero();

                    // 仅释放 usr_1 的连接，验证全局配额恢复并允许 usr_3 建连
                    ctx.jdbc().update("UPDATE runs SET status = 'completed' WHERE id = 'run_1'");
                    awaitCondition(() -> ctx.runStreamService().activeConnectionCount() == 1, 2_000L);
                    assertThat(ctx.runStreamService().activeConnectionCountForOwner("usr_1")).isZero();

                    SseEmitter e3 = ctx.runStreamService().streamRun("ses_3", "usr_3", "run_3", null);
                    assertThat(e3).isNotNull();
                    assertThat(ctx.runStreamService().activeConnectionCount()).isEqualTo(2);
                    assertThat(ctx.runStreamService().activeConnectionCountForOwner("usr_3"))
                            .isEqualTo(1);

                    ctx.runStreamService().destroy();
                    awaitCondition(() -> ctx.runStreamService().activeConnectionCount() == 0, 2_000L);
                });
    }

    @Test
    void concurrentPermitAcquireAndReleaseStaysConsistent() throws Exception {
        Clock clock = Clock.fixed(RunIntegrationTestSupport.DEFAULT_NOW, ZoneOffset.UTC);
        RunIntegrationTestSupport.withIsolatedPg(
                "run_sse_opt_conc_lim",
                clock,
                props -> props.runStream
                        .maxConnectionsPerUser(3)
                        .maxConnections(10)
                        .readBlockMs(200L)
                        .reconcileIntervalMs(60_000L)
                        .heartbeatIntervalMs(60_000L),
                ctx -> {
                    Instant now = ctx.clock().instant();
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(), ctx.jdbc(), "run_1", "ses_1", "usr_1",
                            RunStatus.RUNNING, now);

                    List<String> frames = new CopyOnWriteArrayList<>();
                    List<ManualCloseEmitter> createdEmitters = new CopyOnWriteArrayList<>();
                    RunStreamService service = new RunStreamService(
                            ctx.runMapper(),
                            ctx.runEventMapper(),
                            ctx.runReasoningMapper(),
                            ctx.conversationMessageMapper(),
                            ctx.redis(),
                            ctx.notificationHub(),
                            ctx.eventPublisher(),
                            ctx.objectMapper(),
                            ctx.clock(),
                            ctx.subagentProjectionService(),
                            ctx.appCtx().getBean(RunStreamProperties.class),
                            ctx.snapshotService()) {
                        @Override
                        SseEmitter createEmitter(long timeoutMs) {
                            ManualCloseEmitter emitter = new ManualCloseEmitter(timeoutMs, frames);
                            createdEmitters.add(emitter);
                            return emitter;
                        }
                    };

                    int threads = 8;
                    int iterationsPerThread = 20;
                    AtomicInteger maxObservedUser = new AtomicInteger(0);
                    AtomicInteger maxObservedGlobal = new AtomicInteger(0);
                    AtomicReference<Throwable> failure = new AtomicReference<>();

                    try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
                        CountDownLatch start = new CountDownLatch(1);
                        CountDownLatch done = new CountDownLatch(threads);
                        for (int t = 0; t < threads; t++) {
                            pool.submit(() -> {
                                try {
                                    start.await();
                                    for (int i = 0; i < iterationsPerThread; i++) {
                                        SseEmitter emitter = null;
                                        try {
                                            emitter = service.streamRun("ses_1", "usr_1", "run_1", null);
                                            int userNow = service.activeConnectionCountForOwner("usr_1");
                                            int globalNow = service.activeConnectionCount();
                                            maxObservedUser.accumulateAndGet(userNow, Math::max);
                                            maxObservedGlobal.accumulateAndGet(globalNow, Math::max);
                                            Thread.yield();
                                        } catch (DomainException expected) {
                                            assertThat(expected.getStatus())
                                                    .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                                        } finally {
                                            if (emitter instanceof ManualCloseEmitter mce) {
                                                mce.triggerCompletion();
                                            }
                                        }
                                    }
                                } catch (Throwable ex) {
                                    failure.compareAndSet(null, ex);
                                } finally {
                                    done.countDown();
                                }
                            });
                        }
                        start.countDown();
                        assertThat(done.await(15L, TimeUnit.SECONDS)).isTrue();
                    } finally {
                        for (ManualCloseEmitter emitter : createdEmitters) {
                            emitter.triggerCompletion();
                        }
                        service.destroy();
                    }

                    assertThat(failure.get()).isNull();
                    assertThat(maxObservedUser.get()).isLessThanOrEqualTo(3);
                    assertThat(maxObservedGlobal.get()).isLessThanOrEqualTo(10);
                    awaitCondition(() -> service.activeConnectionCount() == 0, 2_000L);
                    assertThat(service.activeConnectionCountForOwner("usr_1")).isZero();
                });
    }

    @Test
    void notificationHubConcurrentRegisterUnregisterAndNotifyNeverLosesSignals() throws Exception {
        RunStreamNotificationHub hub = new RunStreamNotificationHub();
        String runId = "run_hub_race";
        int threads = 8;
        int rounds = 50;
        AtomicInteger lostSignals = new AtomicInteger(0);
        AtomicReference<Throwable> failure = new AtomicReference<>();

        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            CountDownLatch done = new CountDownLatch(threads);
            for (int t = 0; t < threads; t++) {
                pool.submit(() -> {
                    try {
                        for (int r = 0; r < rounds; r++) {
                            try (RunStreamNotificationHub.Subscription sub = hub.register(runId)) {
                                hub.notifyRun(runId);
                                if (!sub.await(500L)) {
                                    lostSignals.incrementAndGet();
                                }
                            }
                        }
                    } catch (Throwable ex) {
                        failure.compareAndSet(null, ex);
                    } finally {
                        done.countDown();
                    }
                });
            }
            assertThat(done.await(15L, TimeUnit.SECONDS)).isTrue();
        }

        assertThat(failure.get()).isNull();
        assertThat(lostSignals.get()).isZero();
        assertThat(hub.activeSubscriberCount()).isZero();
    }

    @Test
    void gracefulShutdownClosesActiveConnectionsAndRejectsNewOnes() throws Exception {
        Clock clock = Clock.fixed(RunIntegrationTestSupport.DEFAULT_NOW, ZoneOffset.UTC);
        RunIntegrationTestSupport.withIsolatedPgAndRedis(
                "run_sse_opt_shutdown",
                clock,
                props -> props.runStream
                        .readBlockMs(5_000L)
                        .reconcileIntervalMs(60_000L)
                        .heartbeatIntervalMs(60_000L),
                ctx -> {
                    Instant now = ctx.clock().instant();
                    String runId = "run_sd_" + UUID.randomUUID();
                    ctx.trackRunRedisKeys(runId);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            runId,
                            "ses_1",
                            "usr_1",
                            RunStatus.RUNNING,
                            now);

                    ctx.runStreamService().streamRun("ses_1", "usr_1", runId, null);
                    assertThat(ctx.runStreamService().activeConnectionCount()).isEqualTo(1);

                    long startNs = System.nanoTime();
                    ctx.runStreamService().destroy();
                    awaitCondition(() -> ctx.runStreamService().activeConnectionCount() == 0, 1_500L);
                    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
                    assertThat(elapsedMs).isLessThan(1_500L);

                    assertThatThrownBy(
                                    () -> ctx.runStreamService().streamRun("ses_1", "usr_1", runId, null))
                            .isInstanceOf(DomainException.class)
                            .satisfies(ex -> {
                                DomainException de = (DomainException) ex;
                                assertThat(de.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                                assertThat(de.getMessage())
                                        .isEqualTo("sse_connection_limit_exceeded");
                            });
                });
    }

    private static RunStreamService capturingService(
            RunIntegrationTestSupport.RunContext ctx,
            @Nullable RunStreamNotificationHub notificationHub,
            List<String> frames) {
        RunStreamProperties props = ctx.appCtx().getBean(RunStreamProperties.class);
        return new RunStreamService(
                ctx.runMapper(),
                ctx.runEventMapper(),
                ctx.runReasoningMapper(),
                ctx.conversationMessageMapper(),
                ctx.redis(),
                notificationHub,
                ctx.eventPublisher(),
                ctx.objectMapper(),
                ctx.clock(),
                ctx.subagentProjectionService(),
                props,
                ctx.snapshotService()) {
            @Override
            SseEmitter createEmitter(long timeoutMs) {
                return new ManualCloseEmitter(timeoutMs, frames);
            }
        };
    }

    private static final class ManualCloseEmitter extends SseEmitter {
        private final List<String> frames;
        private final List<Runnable> completionCallbacks = new CopyOnWriteArrayList<>();

        ManualCloseEmitter(long timeoutMs, List<String> frames) {
            super(timeoutMs);
            this.frames = frames;
        }

        @Override
        public void send(SseEventBuilder builder) {
            StringBuilder sb = new StringBuilder();
            for (var part : builder.build()) {
                sb.append(part.getData());
            }
            frames.add(sb.toString());
        }

        @Override
        public void onCompletion(Runnable callback) {
            completionCallbacks.add(callback);
            super.onCompletion(callback);
        }

        void triggerCompletion() {
            for (Runnable callback : completionCallbacks) {
                callback.run();
            }
        }
    }

    private static String findRunIdForShard(int targetShard, int shardCount) {
        AtomicInteger i = new AtomicInteger(0);
        while (true) {
            String candidate = "run_shard_" + i.incrementAndGet() + "_" + UUID.randomUUID();
            if (Math.floorMod(candidate.hashCode(), shardCount) == targetShard) {
                return candidate;
            }
        }
    }

    private static void awaitCondition(Check check, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (check.ok()) {
                return;
            }
            Thread.sleep(25L);
        }
        assertThat(check.ok()).isTrue();
    }

    @FunctionalInterface
    private interface Check {
        boolean ok();
    }
}
