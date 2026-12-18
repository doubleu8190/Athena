package com.athena.memory.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.common.TextEmbeddingPort;
import com.athena.config.TestProperties;
import com.athena.config.properties.EmbeddingProperties;
import com.athena.config.properties.QdrantProperties;
import com.athena.knowledge.client.RemoteEmbeddingClient;
import com.athena.knowledge.pipeline.ChineseTokenizer;
import com.athena.memory.MemoryIntegrationTestSupport;
import com.athena.memory.client.MemoryQdrantClient;
import com.athena.memory.client.MemoryQdrantClient.MemoryPoint;
import com.athena.memory.client.MemoryQdrantClient.RankedMemoryPoint;
import com.athena.memory.client.MemoryQdrantClient.ScrollPage;
import com.athena.memory.service.MemoryIndexService.SearchCandidatesResult;
import com.athena.preference.entity.UserMemoryEntity;
import com.athena.preference.enums.MemoryCategory;
import com.athena.preference.enums.MemoryScope;
import com.athena.preference.enums.UserMemorySource;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;

class MemoryIndexServiceBackpressureTest {

    @Test
    void boundedWriteQueueDropsOverflowWithoutThrowingOrLeakingEpochs() throws Exception {
        CountDownLatch embedEntered = new CountDownLatch(1);
        CountDownLatch releaseEmbed = new CountDownLatch(1);

        TextEmbeddingPort blockingEmbedding = new TextEmbeddingPort() {
            @Override
            public boolean isConfigured() {
                return true;
            }

            @Override
            public List<float[]> embed(List<String> texts) {
                embedEntered.countDown();
                try {
                    releaseEmbed.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return List.of();
            }
        };

        MemoryIndexService service = new MemoryIndexService(
                null,
                blockingEmbedding,
                new ChineseTokenizer(),
                1,
                1,
                1,
                1);
        try {
            service.indexMemoryAsync(memory("umem_1", "任务1"));
            assertTrue(embedEntered.await(5, TimeUnit.SECONDS));

            // 队容量为 1：第 2 个任务进入队列，第 3 个任务应触发背压丢弃而不抛出异常、也不泄漏 epoch
            service.indexMemoryAsync(memory("umem_2", "任务2"));
            service.indexMemoryAsync(memory("umem_3", "任务3"));
            // 待重放集合上限为 1：第 4 个丢弃任务应触发溢出计数，避免无界增长
            service.indexMemoryAsync(memory("umem_4", "任务4"));

            assertEquals(2, service.getTrackedMemoryEpochCount());
            assertEquals(0L, service.getMemoryEpoch("umem_3"));
            assertEquals(2L, service.getWriteDroppedTotal());
            assertEquals(1, service.getPendingReindexCount());
            assertEquals(1L, service.getPendingOverflowDroppedTotal());

            releaseEmbed.countDown();
            service.awaitPendingWritesForTest();
            assertEquals(0, service.getTrackedMemoryEpochCount());
        } finally {
            releaseEmbed.countDown();
            service.shutdown();
        }
    }

    @Test
    void reconcileReplaysPendingReindexAndProjectDeletesWithoutInvalidatingQueuedWrites() throws Exception {
        MemoryIntegrationTestSupport.withIsolatedPostgres(
                "mem_backpressure",
                pg -> {
                    Instant now = Instant.parse("2026-12-18T00:00:00Z");
                    MemoryIntegrationTestSupport.seedUser(pg, "u1", now);
                    Timestamp ts = Timestamp.from(now);
                    pg.jdbc().update(
                            "INSERT INTO user_memories (id, user_id, scope, category, pinned, content,"
                                    + " source, eval_trial_id, created_at, updated_at)"
                                    + " VALUES (?, 'u1', 'personal', 'fact', false, ?, 'manual', NULL, ?, ?)",
                            "umem_3",
                            "任务3",
                            ts,
                            ts);

                    CountDownLatch embedEntered = new CountDownLatch(1);
                    CountDownLatch releaseEmbed = new CountDownLatch(1);
                    RecordingQdrantClient qdrantClient = new RecordingQdrantClient();

                    TextEmbeddingPort blockingEmbedding = new TextEmbeddingPort() {
                        @Override
                        public boolean isConfigured() {
                            return true;
                        }

                        @Override
                        public List<float[]> embed(List<String> texts) {
                            embedEntered.countDown();
                            try {
                                releaseEmbed.await(5, TimeUnit.SECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                            return List.of(new float[] {0.1f, 0.2f});
                        }
                    };

                    MemoryIndexService service = new MemoryIndexService(
                            qdrantClient,
                            blockingEmbedding,
                            new ChineseTokenizer(),
                            1,
                            1);
                    try {
                        service.indexMemoryAsync(memory("umem_1", "任务1"));
                        assertTrue(embedEntered.await(5, TimeUnit.SECONDS));

                        // umem_2 入队，后续写入与项目删除均触发背压拒收并登记待对账集合
                        service.indexMemoryAsync(memory("umem_2", "任务2"));
                        service.indexMemoryAsync(memory("umem_3", "任务3"));
                        service.indexMemoryAsync(memory("umem_deleted", "已删除记忆"));
                        service.deleteProjectMemoriesAsync("u1", "proj_1");

                        assertEquals(3L, service.getWriteDroppedTotal());
                        assertEquals(2, service.getPendingReindexCount());
                        assertEquals(1, service.getPendingProjectDeleteCount());

                        releaseEmbed.countDown();
                        service.awaitPendingWritesForTest();

                        // 验证 projectEpoch 在拒收时已回滚，排队中的 umem_2 未被误跳过
                        assertTrue(qdrantClient.upsertedIds.contains("umem_2"));

                        // 真实 Postgres 回查：仅 umem_3 存活，umem_deleted 已不存在
                        // 写队列容量有限，单次对账被拒的任务会重新登记，由后续对账轮次重放
                        for (int pass = 0;
                                pass < 6
                                        && (service.getPendingReindexCount() > 0
                                                || service.getPendingProjectDeleteCount() > 0);
                                pass++) {
                            service.reconcileOrphanVectors(pg.memoryMapper(), 10, 1);
                            service.awaitPendingWritesForTest();
                        }

                        assertEquals(0, service.getPendingReindexCount());
                        assertEquals(0, service.getPendingProjectDeleteCount());
                        assertTrue(qdrantClient.upsertedIds.contains("umem_3"));
                        assertTrue(qdrantClient.deletedMemoryIds.contains("umem_deleted"));
                        assertTrue(qdrantClient.deletedProjects.contains("u1:proj_1"));
                    } finally {
                        releaseEmbed.countDown();
                        service.shutdown();
                    }
                });
    }

    @Test
    void searchCandidatesDegradesWhenSearchExecutorQueueIsFull() throws Exception {
        CountDownLatch workersBusy = new CountDownLatch(2);
        CountDownLatch releaseSearch = new CountDownLatch(1);
        RecordingQdrantClient qdrantClient = new RecordingQdrantClient();

        TextEmbeddingPort blockingEmbedding = new TextEmbeddingPort() {
            @Override
            public boolean isConfigured() {
                return true;
            }

            @Override
            public List<float[]> embed(List<String> texts) {
                workersBusy.countDown();
                try {
                    releaseSearch.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return List.of(new float[] {0.1f});
            }
        };

        MemoryIndexService service = new MemoryIndexService(
                qdrantClient,
                blockingEmbedding,
                new ChineseTokenizer(),
                2,
                1,
                4);
        ExecutorService callers = Executors.newFixedThreadPool(4);
        try {
            // 占满 2 个 Embedding 并发许可
            Future<SearchCandidatesResult> f1 = callers.submit(
                    () -> service.searchCandidates("u1", null, null, null, null, "q1", 5, 2_000L));
            Future<SearchCandidatesResult> f2 = callers.submit(
                    () -> service.searchCandidates("u1", null, null, null, null, "q2", 5, 2_000L));
            assertTrue(workersBusy.await(5, TimeUnit.SECONDS));

            // 占满容量为 1 的等待队列
            Future<SearchCandidatesResult> f3 = callers.submit(
                    () -> service.searchCandidates("u1", null, null, null, null, "q3", 5, 2_000L));
            long submitDeadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (service.getSearchSubmittedTotal() < 3 && System.nanoTime() < submitDeadlineNanos) {
                Thread.sleep(10L);
            }
            assertEquals(3L, service.getSearchSubmittedTotal());

            // 第 4 个检索请求超出并发与等待上限，应直接降级（degraded=true）返回
            SearchCandidatesResult overflow = service.searchCandidates(
                    "u1", null, null, null, null, "q4", 5, 2_000L);
            assertTrue(overflow.degraded());
            assertEquals(3L, service.getSearchSubmittedTotal());

            releaseSearch.countDown();
            f1.get(5, TimeUnit.SECONDS);
            f2.get(5, TimeUnit.SECONDS);
            f3.get(5, TimeUnit.SECONDS);
        } finally {
            releaseSearch.countDown();
            callers.shutdownNow();
            service.shutdown();
        }
    }

    @Test
    void searchExecutorRejectionReleasesAdmissionPermitWithoutSubmittingTask() {
        RecordingQdrantClient qdrantClient = new RecordingQdrantClient();
        TextEmbeddingPort embedding = new TextEmbeddingPort() {
            @Override
            public boolean isConfigured() {
                return true;
            }

            @Override
            public List<float[]> embed(List<String> texts) {
                return List.of(new float[] {0.1f});
            }
        };
        MemoryIndexService service = new MemoryIndexService(
                qdrantClient, embedding, new ChineseTokenizer(), 1, 1, 4);
        int initialPermits = service.getAvailableSearchAdmissionPermits();
        service.shutdown();

        SearchCandidatesResult result = service.searchCandidates(
                "u1", null, null, null, null, "q", 5, 2_000L);

        assertTrue(result.degraded());
        assertEquals(0L, service.getSearchSubmittedTotal());
        assertEquals(initialPermits, service.getAvailableSearchAdmissionPermits());
    }

    @Test
    void searchTimeoutCancelsSlowHttpEmbeddingAndReleasesPermitsForNextCall() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        CountDownLatch slowEntered = new CountDownLatch(1);
        CountDownLatch releaseSlow = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/v1/embeddings", exchange -> {
            int seq = requests.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            if (seq == 1) {
                slowEntered.countDown();
                try {
                    releaseSlow.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] body = "{\"data\":[{\"index\":0,\"embedding\":[0.1,0.2,0.3]}]}"
                    .getBytes(StandardCharsets.UTF_8);
            try {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(body);
                }
            } catch (IOException ignored) {
                // 首个请求超时取消后客户端已关闭连接
            } finally {
                exchange.close();
            }
        });
        server.start();
        OkHttpClient http = new OkHttpClient.Builder().build();
        try {
            EmbeddingProperties props = TestProperties.embedding()
                    .baseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1")
                    .dimensions(3)
                    .timeoutSeconds(30.0)
                    .build();
            RemoteEmbeddingClient remote = new RemoteEmbeddingClient(props, http);
            // 忽略调用方预算，使 HTTP callTimeout 保持 30s，验证中断触发 call.cancel() 而非等待 callTimeout
            TextEmbeddingPort embedding = new TextEmbeddingPort() {
                @Override
                public boolean isConfigured() {
                    return remote.isConfigured();
                }

                @Override
                public List<float[]> embed(List<String> texts) {
                    return remote.embed(texts);
                }
            };
            MemoryIndexService service = new MemoryIndexService(
                    new RecordingQdrantClient(), embedding, new ChineseTokenizer(), 1, 1, 4);
            try {
                long firstStartedAt = System.nanoTime();
                SearchCandidatesResult first = service.searchCandidates(
                        "u1", null, null, null, null, "slow", 5, 200L);
                long firstElapsedMs =
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - firstStartedAt);
                assertTrue(first.degraded());
                assertTrue(slowEntered.await(2, TimeUnit.SECONDS));
                assertTrue(firstElapsedMs < 1_200L, "firstElapsedMs=" + firstElapsedMs);

                long secondStartedAt = System.nanoTime();
                SearchCandidatesResult second = service.searchCandidates(
                        "u1", null, null, null, null, "fast", 5, 2_000L);
                long secondElapsedMs =
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - secondStartedAt);
                assertFalse(second.degraded());
                assertTrue(secondElapsedMs < 1_500L, "secondElapsedMs=" + secondElapsedMs);
                assertEquals(2, requests.get());

                long permitDeadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (service.getAvailableSearchAdmissionPermits() < 2
                        && System.nanoTime() < permitDeadlineNanos) {
                    Thread.sleep(10L);
                }
                assertEquals(2, service.getAvailableSearchAdmissionPermits());
            } finally {
                releaseSlow.countDown();
                service.shutdown();
            }
        } finally {
            releaseSlow.countDown();
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
            server.stop(0);
        }
    }

    @Test
    void searchTimeoutCancelsInFlightEmbeddingAndReleasesSearchCapacity() throws Exception {
        RecordingQdrantClient qdrantClient = new RecordingQdrantClient();
        CountDownLatch interrupted = new CountDownLatch(2);
        AtomicInteger calls = new AtomicInteger();

        TextEmbeddingPort blockingEmbedding = new TextEmbeddingPort() {
            @Override
            public boolean isConfigured() {
                return true;
            }

            @Override
            public List<float[]> embed(List<String> texts) {
                if (calls.incrementAndGet() <= 2) {
                    try {
                        new CountDownLatch(1).await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        interrupted.countDown();
                        Thread.currentThread().interrupt();
                        return List.of();
                    }
                }
                return List.of(new float[] {0.1f});
            }
        };

        MemoryIndexService service = new MemoryIndexService(
                qdrantClient,
                blockingEmbedding,
                new ChineseTokenizer(),
                2,
                4,
                4);
        try {
            for (int i = 0; i < 2; i++) {
                SearchCandidatesResult timedOut = service.searchCandidates(
                        "u1", null, null, null, null, "q" + i, 5, 200L);
                assertTrue(timedOut.degraded());
            }
            assertTrue(interrupted.await(5, TimeUnit.SECONDS));

            SearchCandidatesResult healthy = service.searchCandidates(
                    "u1", null, null, null, null, "q_after_timeout", 5, 2_000L);
            assertFalse(healthy.degraded());
            assertEquals(3, calls.get());
        } finally {
            service.shutdown();
        }
    }

    @Test
    void searchEmbeddingConcurrencyExceedsLegacyTwoWorkers() throws Exception {
        CountDownLatch entered = new CountDownLatch(4);
        CountDownLatch release = new CountDownLatch(1);
        RecordingQdrantClient qdrantClient = new RecordingQdrantClient();

        TextEmbeddingPort blockingEmbedding = new TextEmbeddingPort() {
            @Override
            public boolean isConfigured() {
                return true;
            }

            @Override
            public List<float[]> embed(List<String> texts) {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return List.of(new float[] {0.1f});
            }
        };

        MemoryIndexService service = new MemoryIndexService(
                qdrantClient,
                blockingEmbedding,
                new ChineseTokenizer());
        ExecutorService callers = Executors.newFixedThreadPool(4);
        try {
            List<Future<SearchCandidatesResult>> futures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                String query = "q" + i;
                futures.add(callers.submit(() -> service.searchCandidates(
                        "u1", null, null, null, null, query, 5, 2_000L)));
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            release.countDown();
            for (Future<SearchCandidatesResult> future : futures) {
                assertFalse(future.get(5, TimeUnit.SECONDS).degraded());
            }
        } finally {
            release.countDown();
            callers.shutdownNow();
            service.shutdown();
        }
    }

    private static final class RecordingQdrantClient extends MemoryQdrantClient {
        final Set<String> upsertedIds = ConcurrentHashMap.newKeySet();
        final Set<String> deletedMemoryIds = ConcurrentHashMap.newKeySet();
        final Set<String> deletedProjects = ConcurrentHashMap.newKeySet();

        RecordingQdrantClient() {
            super(QdrantProperties.defaults(), EmbeddingProperties.defaults(), new OkHttpClient());
        }

        @Override
        public void upsert(MemoryPoint point) {
            if (point != null && point.memoryId() != null) {
                upsertedIds.add(point.memoryId());
            }
        }

        @Override
        public void deleteByMemoryId(String memoryId) {
            if (memoryId != null) {
                deletedMemoryIds.add(memoryId);
            }
        }

        @Override
        public void deleteByProject(String userId, String projectId) {
            deletedProjects.add(userId + ":" + projectId);
        }

        @Override
        public ScrollPage scrollPoints(String offset, int limit) {
            return new ScrollPage(List.of(), null);
        }

        @Override
        public List<RankedMemoryPoint> hybridSearch(
                String userId,
                String projectId,
                String scopeFilter,
                String category,
                Boolean pinnedFilter,
                String keywords,
                float[] vector,
                int limit,
                long timeoutMs) {
            return List.of();
        }
    }

    private static UserMemoryEntity memory(String id, String content) {
        UserMemoryEntity entity = new UserMemoryEntity();
        entity.setId(id);
        entity.setUserId("u1");
        entity.setScope(MemoryScope.PERSONAL);
        entity.setCategory(MemoryCategory.FACT);
        entity.setPinned(false);
        entity.setContent(content);
        entity.setSource(UserMemorySource.MANUAL);
        entity.setCreatedAt(Instant.now());
        entity.setUpdatedAt(Instant.now());
        return entity;
    }
}
