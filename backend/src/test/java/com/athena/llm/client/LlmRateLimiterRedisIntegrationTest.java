package com.athena.llm.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.athena.llm.client.OpenAiStreamingClient.LlmClientException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 真实 Redis 分布式 LLM 限流器集成测试（0 Mock / 0 Proxy）。
 */
class LlmRateLimiterRedisIntegrationTest {

    private static final String REQUIRE_REDIS_PROPERTY = "athena.it.require-redis";
    private static final String REQUIRE_REDIS_ENV = "ATHENA_IT_REQUIRE_REDIS";

    private LettuceConnectionFactory redisFactory;
    private StringRedisTemplate redisTemplate;
    private String keyPrefix;
    private final List<LlmRateLimiter> createdLimiters = new ArrayList<>();

    @BeforeEach
    void setUp() {
        keyPrefix = "athena:test:llm:rl:" + UUID.randomUUID() + ":";
    }

    @AfterEach
    void tearDown() {
        for (LlmRateLimiter limiter : createdLimiters) {
            try {
                limiter.destroy();
            } catch (Exception ignored) {
            }
        }
        createdLimiters.clear();
        if (redisTemplate != null) {
            try {
                Set<String> keys = redisTemplate.keys(keyPrefix + "*");
                if (keys != null && !keys.isEmpty()) {
                    redisTemplate.delete(keys);
                }
            } catch (Exception ignored) {
            }
        }
        if (redisFactory != null) {
            try {
                redisFactory.destroy();
            } catch (Exception ignored) {
            }
            redisFactory = null;
            redisTemplate = null;
        }
    }

    private StringRedisTemplate requireRedis() {
        if (redisTemplate != null) {
            return redisTemplate;
        }
        String redisUrl = resolveRedisUrl();
        try {
            URI uri = URI.create(redisUrl);
            String host = uri.getHost() != null ? uri.getHost() : "127.0.0.1";
            int port = uri.getPort() > 0 ? uri.getPort() : 6379;
            RedisStandaloneConfiguration cfg = new RedisStandaloneConfiguration(host, port);
            if (uri.getPath() != null && uri.getPath().length() > 1) {
                cfg.setDatabase(Integer.parseInt(uri.getPath().substring(1)));
            }
            LettuceClientConfiguration clientCfg =
                    LettuceClientConfiguration.builder()
                            .commandTimeout(Duration.ofSeconds(2))
                            .build();
            LettuceConnectionFactory factory = new LettuceConnectionFactory(cfg, clientCfg);
            factory.afterPropertiesSet();
            factory.start();
            try (var conn = factory.getConnection()) {
                conn.ping();
            }
            this.redisFactory = factory;
            this.redisTemplate = new StringRedisTemplate(factory);
            return this.redisTemplate;
        } catch (Exception e) {
            if (isRedisRequired()) {
                fail("Redis is required for integration tests (" + redisUrl + "): " + e.getMessage(), e);
            }
            Assumptions.assumeTrue(false, "Redis unavailable: " + e.getMessage());
            return null;
        }
    }

    private LlmRateLimiter newRedisLimiter(
            StringRedisTemplate template,
            int defaultMaxConc,
            int maxBgConc,
            long acquireTimeoutMillis,
            int defaultMaxRpm,
            long leaseMillis,
            long renewIntervalMillis) {
        return newRedisLimiter(
                template,
                defaultMaxConc,
                maxBgConc,
                acquireTimeoutMillis,
                defaultMaxRpm,
                leaseMillis,
                renewIntervalMillis,
                true);
    }

    private LlmRateLimiter newRedisLimiter(
            StringRedisTemplate template,
            int defaultMaxConc,
            int maxBgConc,
            long acquireTimeoutMillis,
            int defaultMaxRpm,
            long leaseMillis,
            long renewIntervalMillis,
            boolean autoStartRedisRenew) {
        LlmRateLimiter limiter =
                new LlmRateLimiter(
                        template,
                        keyPrefix,
                        defaultMaxConc,
                        maxBgConc,
                        acquireTimeoutMillis,
                        defaultMaxRpm,
                        leaseMillis,
                        renewIntervalMillis,
                        64,
                        autoStartRedisRenew);
        createdLimiters.add(limiter);
        return limiter;
    }

    @Test
    void sharesConcurrencyAndRpmAcrossMultipleInstances() {
        StringRedisTemplate redis = requireRedis();
        LlmRateLimiter instanceA = newRedisLimiter(redis, 2, 4, 120, 0, 5_000, 1_000);
        LlmRateLimiter instanceB = newRedisLimiter(redis, 2, 4, 120, 0, 5_000, 1_000);

        String concBucket = "llmprof_shared_conc";
        LlmRateLimiter.Permit pA =
                instanceA.acquire(new LlmRateLimiter.AcquireRequest(concBucket, 2, 0, false, null));
        LlmRateLimiter.Permit pB =
                instanceB.acquire(new LlmRateLimiter.AcquireRequest(concBucket, 2, 0, false, null));
        try {
            LlmClientException blocked =
                    assertThrows(
                            LlmClientException.class,
                            () ->
                                    instanceA.acquire(
                                            new LlmRateLimiter.AcquireRequest(
                                                    concBucket, 2, 0, false, null)));
            assertEquals("llm_rate_limited", blocked.getErrorCode());
            assertEquals(429, blocked.getStatusCode());

            // 释放 B 实例许可后，A 实例可立即获取
            pB.close();
            try (LlmRateLimiter.Permit pA2 =
                    instanceA.acquire(
                            new LlmRateLimiter.AcquireRequest(concBucket, 2, 0, false, null))) {
                assertNotNull(pA2);
            }
        } finally {
            pA.close();
            pB.close();
        }

        // 跨实例共享 RPM 配额
        String rpmBucket = "llmprof_shared_rpm";
        try (LlmRateLimiter.Permit ignored =
                instanceA.acquire(new LlmRateLimiter.AcquireRequest(rpmBucket, 4, 2, false, null))) {
            // 1st
        }
        try (LlmRateLimiter.Permit ignored =
                instanceB.acquire(new LlmRateLimiter.AcquireRequest(rpmBucket, 4, 2, false, null))) {
            // 2nd
        }
        LlmClientException rpmBlocked =
                assertThrows(
                        LlmClientException.class,
                        () ->
                                instanceA.acquire(
                                        new LlmRateLimiter.AcquireRequest(
                                                rpmBucket, 4, 2, false, null)));
        assertEquals("llm_rate_limited", rpmBlocked.getErrorCode());
        assertEquals(429, rpmBlocked.getStatusCode());
    }

    @Test
    void reclaimsLeaseAfterCrashWithoutClose() throws Exception {
        StringRedisTemplate redis = requireRedis();
        LlmRateLimiter crashedInstance = newRedisLimiter(redis, 1, 4, 120, 0, 400, 100, false);
        LlmRateLimiter peerInstance = newRedisLimiter(redis, 1, 4, 120, 0, 400, 100);
        String bucket = "llmprof_crash_recovery";

        // 模拟拿到许可后进程崩溃（不启动心跳且不调用 close）
        LlmRateLimiter.Permit leaked =
                crashedInstance.acquire(
                        new LlmRateLimiter.AcquireRequest(bucket, 1, 0, false, null));
        assertNotNull(leaked);

        LlmClientException stillOccupied =
                assertThrows(
                        LlmClientException.class,
                        () ->
                                peerInstance.acquire(
                                        new LlmRateLimiter.AcquireRequest(
                                                bucket, 1, 0, false, null)));
        assertEquals("llm_rate_limited", stillOccupied.getErrorCode());

        // 超过 leaseMillis 后租约自动过期，同行实例可重新抢占槽位
        Thread.sleep(550);
        try (LlmRateLimiter.Permit recovered =
                peerInstance.acquire(
                        new LlmRateLimiter.AcquireRequest(bucket, 1, 0, false, null))) {
            assertNotNull(recovered);
        }
    }

    @Test
    void watchdogRenewsLeaseDuringLongRunningStream() throws Exception {
        StringRedisTemplate redis = requireRedis();
        LlmRateLimiter holderInstance = newRedisLimiter(redis, 1, 4, 120, 0, 400, 100);
        LlmRateLimiter peerInstance = newRedisLimiter(redis, 1, 4, 120, 0, 400, 100);
        String bucket = "llmprof_watchdog_renew";

        LlmRateLimiter.Permit held =
                holderInstance.acquire(
                        new LlmRateLimiter.AcquireRequest(bucket, 1, 0, false, null));
        try {
            // 持续占用 750ms（超过单次租约 400ms），期间 Watchdog 自动续期
            Thread.sleep(750);
            LlmClientException stillBlocked =
                    assertThrows(
                            LlmClientException.class,
                            () ->
                                    peerInstance.acquire(
                                            new LlmRateLimiter.AcquireRequest(
                                                    bucket, 1, 0, false, null)));
            assertEquals("llm_rate_limited", stillBlocked.getErrorCode());
        } finally {
            held.close();
        }

        // 释放后立即可用
        try (LlmRateLimiter.Permit next =
                peerInstance.acquire(new LlmRateLimiter.AcquireRequest(bucket, 1, 0, false, null))) {
            assertNotNull(next);
        }
    }

    @Test
    void watchdogBatchRenewsMultipleLeasesAcrossModelsAndBackground() throws Exception {
        StringRedisTemplate redis = requireRedis();
        LlmRateLimiter holderInstance = newRedisLimiter(redis, 1, 1, 120, 0, 400, 100);
        LlmRateLimiter peerInstance = newRedisLimiter(redis, 1, 1, 120, 0, 400, 100);
        String bucketA = "llmprof_batch_a";
        String bucketB = "llmprof_batch_b";
        String bucketC = "llmprof_batch_c";

        LlmRateLimiter.Permit heldA =
                holderInstance.acquire(new LlmRateLimiter.AcquireRequest(bucketA, 1, 0, true, null));
        LlmRateLimiter.Permit heldB =
                holderInstance.acquire(new LlmRateLimiter.AcquireRequest(bucketB, 1, 0, false, null));
        LlmRateLimiter.Permit heldC =
                holderInstance.acquire(new LlmRateLimiter.AcquireRequest(bucketC, 1, 0, false, null));
        try {
            // 持续占用 750ms（超过单次租约 400ms），验证批量续期同时覆盖后台桶与多个模型桶
            Thread.sleep(750);
            for (String bucket : List.of(bucketA, bucketB, bucketC)) {
                LlmClientException blocked =
                        assertThrows(
                                LlmClientException.class,
                                () ->
                                        peerInstance.acquire(
                                                new LlmRateLimiter.AcquireRequest(
                                                        bucket, 1, 0, false, null)));
                assertEquals("llm_rate_limited", blocked.getErrorCode());
            }
            LlmClientException bgBlocked =
                    assertThrows(
                            LlmClientException.class,
                            () ->
                                    peerInstance.acquire(
                                            new LlmRateLimiter.AcquireRequest(
                                                    "llmprof_batch_other", 1, 0, true, null)));
            assertEquals("llm_rate_limited", bgBlocked.getErrorCode());
        } finally {
            heldA.close();
            heldB.close();
            heldC.close();
        }

        for (String bucket : List.of(bucketA, bucketB, bucketC)) {
            try (LlmRateLimiter.Permit next =
                    peerInstance.acquire(new LlmRateLimiter.AcquireRequest(bucket, 1, 0, false, null))) {
                assertNotNull(next);
            }
        }
        try (LlmRateLimiter.Permit nextBg =
                peerInstance.acquire(
                        new LlmRateLimiter.AcquireRequest("llmprof_batch_other", 1, 0, true, null))) {
            assertNotNull(nextBg);
        }
    }

    @Test
    void luaScriptAtomicityLeavesNoGhostConcurrencyOnRpmRejection() {
        StringRedisTemplate redis = requireRedis();
        LlmRateLimiter limiter = newRedisLimiter(redis, 2, 2, 100, 0, 5_000, 1_000);
        String bucket = "llmprof_atomic_rpm";

        // 消耗唯一的 1 次 RPM 配额并释放并发
        try (LlmRateLimiter.Permit ignored =
                limiter.acquire(new LlmRateLimiter.AcquireRequest(bucket, 2, 1, true, null))) {
            // ok
        }

        // 第 2 次被 RPM 拒绝
        LlmClientException rejected =
                assertThrows(
                        LlmClientException.class,
                        () ->
                                limiter.acquire(
                                        new LlmRateLimiter.AcquireRequest(
                                                bucket, 2, 1, true, null)));
        assertEquals("llm_rate_limited", rejected.getErrorCode());

        // 校验并发 ZSET（后台与模型级）均无残留幽灵成员
        Long bgCard = redis.opsForZSet().zCard(keyPrefix + "conc:bg");
        Long modelCard = redis.opsForZSet().zCard(keyPrefix + "conc:profile:" + bucket);
        assertTrue(bgCard == null || bgCard == 0L, "Expected no ghost background lease, actual=" + bgCard);
        assertTrue(modelCard == null || modelCard == 0L, "Expected no ghost model lease, actual=" + modelCard);
    }

    @Test
    void fallsBackToLocalLimiterWhenRedisIsUnreachable() throws Exception {
        int deadPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            deadPort = socket.getLocalPort();
        }
        RedisStandaloneConfiguration cfg = new RedisStandaloneConfiguration("127.0.0.1", deadPort);
        LettuceClientConfiguration clientCfg =
                LettuceClientConfiguration.builder()
                        .commandTimeout(Duration.ofMillis(200))
                        .build();
        LettuceConnectionFactory badFactory = new LettuceConnectionFactory(cfg, clientCfg);
        badFactory.afterPropertiesSet();
        badFactory.start();
        try {
            StringRedisTemplate badTemplate = new StringRedisTemplate(badFactory);
            LlmRateLimiter limiter =
                    newRedisLimiter(badTemplate, 1, 2, 100, 0, 5_000, 1_000);
            String bucket = "llmprof_fallback";

            // Redis 不可达时平滑降级为本地限流器，不应抛出 500
            try (LlmRateLimiter.Permit first =
                    limiter.acquire(new LlmRateLimiter.AcquireRequest(bucket, 1, 0, false, null))) {
                assertNotNull(first);
                LlmClientException secondBlocked =
                        assertThrows(
                                LlmClientException.class,
                                () ->
                                        limiter.acquire(
                                                new LlmRateLimiter.AcquireRequest(
                                                        bucket, 1, 0, false, null)));
                assertEquals("llm_rate_limited", secondBlocked.getErrorCode());
                assertEquals(429, secondBlocked.getStatusCode());
            }

            // 释放后本地降级桶可再次获取
            try (LlmRateLimiter.Permit afterRelease =
                    limiter.acquire(new LlmRateLimiter.AcquireRequest(bucket, 1, 0, false, null))) {
                assertNotNull(afterRelease);
            }
        } finally {
            badFactory.destroy();
        }
    }

    @Test
    void recoversToDistributedRedisModeAfterFallbackCooldownExpires() throws Exception {
        StringRedisTemplate directRedis = requireRedis();
        URI redisUri = URI.create(resolveRedisUrl());
        String redisHost = redisUri.getHost() != null ? redisUri.getHost() : "127.0.0.1";
        int redisPort = redisUri.getPort() > 0 ? redisUri.getPort() : 6379;
        int redisDb = (redisUri.getPath() != null && redisUri.getPath().length() > 1)
                ? Integer.parseInt(redisUri.getPath().substring(1))
                : 0;

        try (ToggleableTcpForwarder forwarder = new ToggleableTcpForwarder(redisHost, redisPort)) {
            forwarder.start();
            RedisStandaloneConfiguration proxyCfg =
                    new RedisStandaloneConfiguration("127.0.0.1", forwarder.port());
            proxyCfg.setDatabase(redisDb);
            LettuceClientConfiguration proxyClientCfg =
                    LettuceClientConfiguration.builder()
                            .commandTimeout(Duration.ofMillis(250))
                            .build();
            LettuceConnectionFactory proxyFactory =
                    new LettuceConnectionFactory(proxyCfg, proxyClientCfg);
            proxyFactory.afterPropertiesSet();
            proxyFactory.start();
            try {
                StringRedisTemplate proxiedTemplate = new StringRedisTemplate(proxyFactory);
                LlmRateLimiter proxiedLimiter = new LlmRateLimiter(
                        proxiedTemplate,
                        keyPrefix,
                        1,
                        4,
                        120,
                        0,
                        5_000,
                        1_000,
                        64,
                        true,
                        250L,
                        System::nanoTime);
                createdLimiters.add(proxiedLimiter);
                LlmRateLimiter peerLimiter = newRedisLimiter(directRedis, 1, 4, 120, 0, 5_000, 1_000);
                String bucket = "llmprof_fallback_recovery";

                // 1. 故障前：两实例经由真实 Redis 共享并发配额
                try (LlmRateLimiter.Permit held = proxiedLimiter.acquire(
                        new LlmRateLimiter.AcquireRequest(bucket, 1, 0, false, null))) {
                    assertNotNull(held);
                    LlmClientException peerBlocked = assertThrows(
                            LlmClientException.class,
                            () -> peerLimiter.acquire(
                                    new LlmRateLimiter.AcquireRequest(bucket, 1, 0, false, null)));
                    assertEquals("llm_rate_limited", peerBlocked.getErrorCode());
                }

                // 2. 断开 Redis 转发触发降级：proxiedLimiter 切入本地限流，peerLimiter 仍访问真实 Redis 互不阻断
                forwarder.pause();
                try (LlmRateLimiter.Permit localHeld = proxiedLimiter.acquire(
                        new LlmRateLimiter.AcquireRequest(bucket, 1, 0, false, null))) {
                    assertNotNull(localHeld);
                    try (LlmRateLimiter.Permit peerDuringOutage = peerLimiter.acquire(
                            new LlmRateLimiter.AcquireRequest(bucket, 1, 0, false, null))) {
                        assertNotNull(peerDuringOutage);
                    }
                }

                // 3. 恢复 Redis 转发并等待冷却期(250ms)满：自动切回分布式模式并再次跨实例共享配额
                forwarder.start();
                boolean recoveredToRedis = false;
                long deadline = System.currentTimeMillis() + 3_000L;
                while (!recoveredToRedis && System.currentTimeMillis() < deadline) {
                    Thread.sleep(320);
                    try (LlmRateLimiter.Permit held = proxiedLimiter.acquire(
                            new LlmRateLimiter.AcquireRequest(bucket, 1, 0, false, null))) {
                        assertNotNull(held);
                        try (LlmRateLimiter.Permit peerProbe = peerLimiter.acquire(
                                new LlmRateLimiter.AcquireRequest(bucket, 1, 0, false, null))) {
                            assertNotNull(peerProbe);
                        } catch (LlmClientException ex) {
                            assertEquals("llm_rate_limited", ex.getErrorCode());
                            recoveredToRedis = true;
                        }
                    }
                }
                assertTrue(
                        recoveredToRedis,
                        "Expected limiter to recover from local fallback back to distributed Redis mode");
                LlmRateLimiter.MetricsSnapshot proxiedMetrics = proxiedLimiter.metricsSnapshot();
                assertTrue(
                        proxiedMetrics.redisFallbackCount() >= 1L,
                        "Expected redisFallbackCount >= 1, actual=" + proxiedMetrics.redisFallbackCount());
                assertTrue(
                        !proxiedMetrics.inRedisFallback(),
                        "Expected inRedisFallback=false after Redis recovery");
                assertEquals(0, proxiedMetrics.activeRedisLeases());

                LlmRateLimiter.MetricsSnapshot peerMetrics = peerLimiter.metricsSnapshot();
                assertTrue(
                        peerMetrics.rejectedByReason().getOrDefault("model_concurrency", 0L) >= 2L,
                        "Expected model_concurrency rejections on peer, actual="
                                + peerMetrics.rejectedByReason());
                assertTrue(
                        peerMetrics.rejectedByBucket().getOrDefault(bucket, 0L) >= 2L,
                        "Expected bucket rejection count on peer, actual="
                                + peerMetrics.rejectedByBucket());
            } finally {
                proxyFactory.destroy();
            }
        }
    }

    @Test
    void cancelsDuringRedisBackoffWaitWhenCancellationCheckTriggered() {
        StringRedisTemplate redis = requireRedis();
        LlmRateLimiter holderInstance = newRedisLimiter(redis, 1, 4, 3_000, 0, 5_000, 1_000);
        LlmRateLimiter waiterInstance = newRedisLimiter(redis, 1, 4, 3_000, 0, 5_000, 1_000);
        String bucket = "llmprof_redis_cancel_wait";
        AtomicBoolean cancelled = new AtomicBoolean(false);

        try (LlmRateLimiter.Permit held = holderInstance.acquire(
                new LlmRateLimiter.AcquireRequest(bucket, 1, 0, false, null))) {
            assertNotNull(held);
            Thread trigger = new Thread(() -> {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                cancelled.set(true);
            });
            trigger.start();

            long startMs = System.currentTimeMillis();
            LlmClientException ex = assertThrows(
                    LlmClientException.class,
                    () -> waiterInstance.acquire(
                            new LlmRateLimiter.AcquireRequest(bucket, 1, 0, false, cancelled::get)));
            long elapsedMs = System.currentTimeMillis() - startMs;

            assertEquals("llm_cancelled", ex.getErrorCode());
            assertTrue(
                    elapsedMs < 1_500,
                    "Redis backoff wait should abort promptly on cancellation, elapsedMs=" + elapsedMs);
        }
    }

    private static final class ToggleableTcpForwarder implements AutoCloseable {
        private final String targetHost;
        private final int targetPort;
        private final int listenPort;
        private final List<Socket> activeSockets = new CopyOnWriteArrayList<>();
        private volatile ServerSocket serverSocket;
        private volatile boolean running;

        ToggleableTcpForwarder(String targetHost, int targetPort) throws IOException {
            this.targetHost = targetHost;
            this.targetPort = targetPort;
            try (ServerSocket probe = new ServerSocket(0)) {
                this.listenPort = probe.getLocalPort();
            }
        }

        int port() {
            return listenPort;
        }

        synchronized void start() throws IOException {
            if (running) {
                return;
            }
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress("127.0.0.1", listenPort));
            this.serverSocket = ss;
            this.running = true;
            Thread acceptThread = new Thread(() -> acceptLoop(ss), "redis-tcp-forwarder-accept");
            acceptThread.setDaemon(true);
            acceptThread.start();
        }

        synchronized void pause() {
            running = false;
            ServerSocket ss = this.serverSocket;
            this.serverSocket = null;
            if (ss != null) {
                try {
                    ss.close();
                } catch (IOException ignored) {
                }
            }
            for (Socket socket : activeSockets) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
            }
            activeSockets.clear();
        }

        @Override
        public void close() {
            pause();
        }

        private void acceptLoop(ServerSocket ss) {
            while (running && !ss.isClosed()) {
                try {
                    Socket client = ss.accept();
                    Socket upstream = new Socket(targetHost, targetPort);
                    activeSockets.add(client);
                    activeSockets.add(upstream);
                    pipeAsync(client, upstream);
                    pipeAsync(upstream, client);
                } catch (IOException ignored) {
                    if (!running) {
                        return;
                    }
                }
            }
        }

        private void pipeAsync(Socket inSock, Socket outSock) {
            Thread t = new Thread(() -> {
                try (InputStream in = inSock.getInputStream();
                        OutputStream out = outSock.getOutputStream()) {
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        out.write(buf, 0, n);
                        out.flush();
                    }
                } catch (IOException ignored) {
                } finally {
                    try {
                        inSock.close();
                    } catch (IOException ignored) {
                    }
                    try {
                        outSock.close();
                    } catch (IOException ignored) {
                    }
                }
            }, "redis-tcp-forwarder-pipe");
            t.setDaemon(true);
            t.start();
        }
    }

    private static String resolveRedisUrl() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Properties defaults = Objects.requireNonNull(yaml.getObject());
        StandardEnvironment env = new StandardEnvironment();
        return env.resolvePlaceholders(
                defaults.getProperty("spring.data.redis.url", "redis://127.0.0.1:6379/0"));
    }

    private static boolean isRedisRequired() {
        return Boolean.parseBoolean(System.getProperty(REQUIRE_REDIS_PROPERTY))
                || "true".equalsIgnoreCase(System.getenv(REQUIRE_REDIS_ENV))
                || "true".equalsIgnoreCase(System.getenv("CI"));
    }
}
