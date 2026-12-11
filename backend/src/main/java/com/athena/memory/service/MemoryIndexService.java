package com.athena.memory.service;

import com.athena.knowledge.client.RemoteEmbeddingClient;
import com.athena.knowledge.pipeline.ChineseTokenizer;
import com.athena.memory.client.MemoryQdrantClient;
import com.athena.memory.client.MemoryQdrantClient.MemoryPoint;
import com.athena.memory.client.MemoryQdrantClient.RankedMemoryPoint;
import com.athena.memory.client.MemoryQdrantClient.ScrollPage;
import com.athena.memory.client.MemoryQdrantClient.ScrolledMemoryPoint;
import com.athena.preference.entity.UserMemoryEntity;
import com.athena.preference.mapper.UserMemoryMapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import jakarta.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 记忆向量与关键词索引服务：异步同步 Postgres 主存变更到 Qdrant，并提供带严格超时的混合检索与降级标记。
 */
@Service
public class MemoryIndexService {

    private static final Logger log = LoggerFactory.getLogger(MemoryIndexService.class);

    public record SearchCandidatesResult(List<String> memoryIds, boolean degraded) {}

    public record ReconcileResult(int scanned, int deletedOrphans) {}

    private final MemoryQdrantClient qdrantClient;
    private final RemoteEmbeddingClient embeddingClient;
    private final ChineseTokenizer tokenizer;
    private final ExecutorService searchExecutor;
    private final ExecutorService writeExecutor;
    private final ConcurrentHashMap<String, AtomicLong> memoryEpochs = new ConcurrentHashMap<>();
    private final AtomicLong projectEpoch = new AtomicLong();

    @Autowired
    public MemoryIndexService(
            Optional<MemoryQdrantClient> qdrantClient,
            Optional<RemoteEmbeddingClient> embeddingClient,
            Optional<ChineseTokenizer> tokenizer) {
        this(
                qdrantClient != null ? qdrantClient.orElse(null) : null,
                embeddingClient != null ? embeddingClient.orElse(null) : null,
                tokenizer != null ? tokenizer.orElse(new ChineseTokenizer()) : new ChineseTokenizer());
    }

    MemoryIndexService(
            MemoryQdrantClient qdrantClient,
            RemoteEmbeddingClient embeddingClient,
            ChineseTokenizer tokenizer) {
        this.qdrantClient = qdrantClient;
        this.embeddingClient = embeddingClient;
        this.tokenizer = tokenizer != null ? tokenizer : new ChineseTokenizer();
        ThreadFactory searchFactory =
                runnable -> {
                    Thread t = new Thread(runnable, "memory-search-worker");
                    t.setDaemon(true);
                    return t;
                };
        ThreadFactory writeFactory =
                runnable -> {
                    Thread t = new Thread(runnable, "memory-index-writer");
                    t.setDaemon(true);
                    return t;
                };
        this.searchExecutor = Executors.newFixedThreadPool(2, searchFactory);
        // 单线程串行写队列，确保同一记忆的更新与删除严格按提交顺序执行
        this.writeExecutor = Executors.newSingleThreadExecutor(writeFactory);
    }

    @PreDestroy
    public void shutdown() {
        searchExecutor.shutdownNow();
        writeExecutor.shutdownNow();
    }

    public boolean isAvailable() {
        return qdrantClient != null;
    }

    public void indexMemoryAsync(UserMemoryEntity entity) {
        if (qdrantClient == null || entity == null || entity.getId() == null) {
            return;
        }
        UserMemoryEntity snapshot = copySnapshot(entity);
        long expectedEpoch =
                memoryEpochs.computeIfAbsent(snapshot.getId(), ignored -> new AtomicLong()).incrementAndGet();
        long expectedProjectEpoch = projectEpoch.get();
        writeExecutor.execute(() -> indexMemorySync(snapshot, expectedEpoch, expectedProjectEpoch));
    }

    public void deleteMemoryAsync(String memoryId) {
        if (qdrantClient == null || memoryId == null || memoryId.isBlank()) {
            return;
        }
        memoryEpochs.computeIfAbsent(memoryId, ignored -> new AtomicLong()).incrementAndGet();
        writeExecutor.execute(
                () ->
                        runDeleteWithRetry(
                                "memoryId=" + memoryId,
                                () -> qdrantClient.deleteByMemoryId(memoryId)));
    }

    public void deleteProjectMemoriesAsync(String userId, String projectId) {
        if (qdrantClient == null
                || userId == null
                || userId.isBlank()
                || projectId == null
                || projectId.isBlank()) {
            return;
        }
        projectEpoch.incrementAndGet();
        writeExecutor.execute(
                () ->
                        runDeleteWithRetry(
                                "userId=" + userId + ", projectId=" + projectId,
                                () -> qdrantClient.deleteByProject(userId, projectId)));
    }

    /**
     * 分页扫描 Qdrant 记忆点并与 PostgreSQL 主存对账，清理孤儿向量点。
     */
    public ReconcileResult reconcileOrphanVectors(
            UserMemoryMapper memoryMapper, int pageSize, int maxPages) {
        if (qdrantClient == null || memoryMapper == null || pageSize <= 0 || maxPages <= 0) {
            return new ReconcileResult(0, 0);
        }
        int scanned = 0;
        int deletedOrphans = 0;
        String offset = null;
        for (int page = 0; page < maxPages; page++) {
            ScrollPage scrollPage = qdrantClient.scrollPoints(offset, pageSize);
            List<ScrolledMemoryPoint> points = scrollPage.points();
            if (points == null || points.isEmpty()) {
                break;
            }
            scanned += points.size();

            List<String> memoryIds =
                    points.stream()
                            .map(ScrolledMemoryPoint::memoryId)
                            .filter(id -> id != null && !id.isBlank())
                            .distinct()
                            .toList();

            Set<String> existingIds = new HashSet<>();
            if (!memoryIds.isEmpty()) {
                List<UserMemoryEntity> existing =
                        memoryMapper.selectList(
                                new QueryWrapper<UserMemoryEntity>()
                                        .select("id")
                                        .in("id", memoryIds)
                                        .isNull("eval_trial_id"));
                if (existing != null) {
                    for (UserMemoryEntity row : existing) {
                        if (row != null && row.getId() != null) {
                            existingIds.add(row.getId());
                        }
                    }
                }
            }

            List<String> orphanPointIds = new ArrayList<>();
            for (ScrolledMemoryPoint point : points) {
                if (point.memoryId() == null
                        || point.memoryId().isBlank()
                        || !existingIds.contains(point.memoryId())) {
                    orphanPointIds.add(point.pointId());
                }
            }

            if (!orphanPointIds.isEmpty()) {
                qdrantClient.deleteByPointIds(orphanPointIds);
                deletedOrphans += orphanPointIds.size();
            }

            offset = scrollPage.nextOffset();
            if (offset == null || offset.isBlank()) {
                break;
            }
        }
        if (deletedOrphans > 0) {
            log.info(
                    "memory_qdrant_reconciled scanned={} deleted_orphans={}",
                    scanned,
                    deletedOrphans);
        }
        return new ReconcileResult(scanned, deletedOrphans);
    }

    private void runDeleteWithRetry(String targetDesc, Runnable action) {
        int maxAttempts = 3;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                action.run();
                return;
            } catch (Exception e) {
                if (attempt == maxAttempts) {
                    log.warn(
                            "异步删除 Qdrant 记忆点失败（已达最大重试次数）: {}, err={}",
                            targetDesc,
                            e.getMessage());
                    return;
                }
                try {
                    Thread.sleep(attempt == 1 ? 200L : 500L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    void awaitPendingWritesForTest() throws Exception {
        writeExecutor.submit(() -> null).get(5, TimeUnit.SECONDS);
    }

    void indexMemorySync(UserMemoryEntity entity, long expectedEpoch, long expectedProjectEpoch) {
        if (qdrantClient == null || entity == null) {
            return;
        }
        if (!isWriteStillCurrent(entity.getId(), expectedEpoch, expectedProjectEpoch)) {
            return;
        }
        try {
            String indexText = tokenizer.buildSearchDocumentText(entity.getContent());
            float[] vector = null;
            if (embeddingClient != null && embeddingClient.isConfigured()) {
                List<float[]> vectors = embeddingClient.embed(List.of(entity.getContent()));
                if (!vectors.isEmpty()) {
                    vector = vectors.get(0);
                }
            }
            if (!isWriteStillCurrent(entity.getId(), expectedEpoch, expectedProjectEpoch)) {
                return;
            }
            if (vector == null && (indexText == null || indexText.isBlank())) {
                return;
            }
            qdrantClient.upsert(
                    new MemoryPoint(
                            entity.getId(),
                            entity.getUserId(),
                            entity.getScope() != null ? entity.getScope() : "personal",
                            entity.getProjectId(),
                            entity.getCategory() != null ? entity.getCategory() : "fact",
                            Boolean.TRUE.equals(entity.getPinned()),
                            indexText,
                            vector));
        } catch (Exception e) {
            log.warn("索引记忆到 Qdrant 失败: memoryId={}, err={}", entity.getId(), e.getMessage());
        }
    }

    private boolean isWriteStillCurrent(
            String memoryId, long expectedEpoch, long expectedProjectEpoch) {
        AtomicLong current = memoryEpochs.get(memoryId);
        return current != null
                && current.get() == expectedEpoch
                && projectEpoch.get() == expectedProjectEpoch;
    }

    /**
     * 在给定超时预算内执行混合检索；任一环节故障或超时返回 degraded=true，供上层回退到 Postgres 检索。
     */
    public SearchCandidatesResult searchCandidates(
            String userId,
            String projectId,
            String scopeFilter,
            String category,
            Boolean pinnedFilter,
            String query,
            int limit,
            long timeoutMs) {
        if (qdrantClient == null || query == null || query.isBlank() || limit <= 0) {
            return new SearchCandidatesResult(List.of(), qdrantClient == null);
        }
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(200L, timeoutMs));
        String queryKeywords = tokenizer.buildQueryText(tokenizer.tokenize(query));
        float[] queryVector = null;
        boolean embeddingDegraded = false;

        if (embeddingClient != null && embeddingClient.isConfigured()) {
            long remainingMs = remainingMillis(deadlineNanos);
            if (remainingMs <= 100L) {
                embeddingDegraded = true;
            } else {
                try {
                    queryVector =
                            CompletableFuture.supplyAsync(
                                            () -> {
                                                List<float[]> vecs = embeddingClient.embed(List.of(query));
                                                return vecs.isEmpty() ? null : vecs.get(0);
                                            },
                                            searchExecutor)
                                    .get(remainingMs, TimeUnit.MILLISECONDS);
                } catch (Exception e) {
                    embeddingDegraded = true;
                    log.debug("记忆检索 Embedding 降级: err={}", e.getMessage());
                }
            }
        }

        if ((queryKeywords == null || queryKeywords.isBlank()) && queryVector == null) {
            return new SearchCandidatesResult(List.of(), true);
        }

        long remainingMs = remainingMillis(deadlineNanos);
        if (remainingMs <= 50L) {
            return new SearchCandidatesResult(List.of(), true);
        }

        try {
            List<RankedMemoryPoint> ranked =
                    qdrantClient.hybridSearch(
                            userId,
                            projectId,
                            scopeFilter,
                            category,
                            pinnedFilter,
                            queryKeywords,
                            queryVector,
                            limit,
                            remainingMs);
            List<String> ids = ranked.stream().map(RankedMemoryPoint::memoryId).toList();
            return new SearchCandidatesResult(ids, embeddingDegraded);
        } catch (Exception e) {
            log.warn("记忆 Qdrant 检索失败，回退到 Postgres: err={}", e.getMessage());
            return new SearchCandidatesResult(List.of(), true);
        }
    }

    private static long remainingMillis(long deadlineNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
    }

    private static UserMemoryEntity copySnapshot(UserMemoryEntity source) {
        UserMemoryEntity copy = new UserMemoryEntity();
        copy.setId(source.getId());
        copy.setUserId(source.getUserId());
        copy.setScope(source.getScope());
        copy.setProjectId(source.getProjectId());
        copy.setCategory(source.getCategory());
        copy.setPinned(source.getPinned());
        copy.setContent(source.getContent());
        copy.setSource(source.getSource());
        copy.setSourceSessionId(source.getSourceSessionId());
        copy.setCreatedAt(source.getCreatedAt());
        copy.setUpdatedAt(source.getUpdatedAt());
        return copy;
    }
}
