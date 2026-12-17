package com.athena.memory.service;

import com.athena.common.SearchTextTokenizer;
import com.athena.common.TextEmbeddingPort;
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
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 记忆向量与关键词索引服务：异步同步 Postgres 主存变更到 Qdrant，并提供带严格超时的混合检索与降级标记。
 */
@Service
public class MemoryIndexService {

    private static final Logger log = LoggerFactory.getLogger(MemoryIndexService.class);

    public record SearchCandidatesResult(List<String> memoryIds, boolean degraded) {
    }

    public record ReconcileResult(int scanned, int deletedOrphans) {
    }

    private record EmbeddingAttempt(float[] vector, boolean degraded) {
    }

    private final MemoryQdrantClient qdrantClient;
    private final TextEmbeddingPort embeddingClient;
    private final SearchTextTokenizer tokenizer;
    private final ExecutorService searchExecutor;
    private final ExecutorService writeExecutor;
    private final ConcurrentHashMap<String, Long> memoryEpochs = new ConcurrentHashMap<>();
    private final AtomicLong memoryEpochSequence = new AtomicLong();
    private final AtomicLong projectEpoch = new AtomicLong();

    public MemoryIndexService(
            MemoryQdrantClient qdrantClient,
            TextEmbeddingPort embeddingClient,
            SearchTextTokenizer tokenizer) {
        this.qdrantClient = qdrantClient;
        this.embeddingClient = embeddingClient;
        this.tokenizer = tokenizer;
        ThreadFactory searchFactory = runnable -> {
            Thread t = new Thread(runnable, "memory-search-worker");
            t.setDaemon(true);
            return t;
        };
        ThreadFactory writeFactory = runnable -> {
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

    public int getTrackedMemoryEpochCount() {
        return memoryEpochs.size();
    }

    public long getMemoryEpoch(String memoryId) {
        if (memoryId == null) {
            return 0L;
        }
        Long current = memoryEpochs.get(memoryId);
        return current != null ? current : 0L;
    }

    public void indexMemoryAsync(UserMemoryEntity entity) {
        if (entity == null || entity.getId() == null) {
            return;
        }
        UserMemoryEntity snapshot = copySnapshot(entity);
        long expectedEpoch = bumpMemoryEpoch(snapshot.getId());
        long expectedProjectEpoch = projectEpoch.get();
        try {
            writeExecutor.execute(() -> indexMemorySync(snapshot, expectedEpoch, expectedProjectEpoch));
        } catch (RejectedExecutionException e) {
            releaseMemoryEpoch(snapshot.getId(), expectedEpoch);
            throw e;
        }
    }

    public void deleteMemoryAsync(String memoryId) {
        if (memoryId == null || memoryId.isBlank()) {
            return;
        }
        long expectedEpoch = bumpMemoryEpoch(memoryId);
        try {
            writeExecutor.execute(() -> {
                try {
                    runDeleteWithRetry(
                            "memoryId=" + memoryId,
                            () -> qdrantClient.deleteByMemoryId(memoryId));
                } finally {
                    releaseMemoryEpoch(memoryId, expectedEpoch);
                }
            });
        } catch (RejectedExecutionException e) {
            releaseMemoryEpoch(memoryId, expectedEpoch);
            throw e;
        }
    }

    public void deleteProjectMemoriesAsync(String userId, String projectId) {
        if (userId == null
                || userId.isBlank()
                || projectId == null
                || projectId.isBlank()) {
            return;
        }
        projectEpoch.incrementAndGet();
        writeExecutor.execute(
                () -> runDeleteWithRetry(
                        "userId=" + userId + ", projectId=" + projectId,
                        () -> qdrantClient.deleteByProject(userId, projectId)));
    }

    /**
     * 分页扫描 Qdrant 记忆点并与 PostgreSQL 主存对账，清理孤儿向量点。
     */
    public ReconcileResult reconcileOrphanVectors(
            UserMemoryMapper memoryMapper, int pageSize, int maxPages) {
        if (memoryMapper == null || pageSize <= 0 || maxPages <= 0) {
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
            deletedOrphans += deletePageOrphans(memoryMapper, points);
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

    /**
     * 在给定超时预算内执行混合检索；任一环节故障或超时返回 degraded=true，供上层回退到 Postgres 检索。
     */
    @SuppressWarnings("null")
    public SearchCandidatesResult searchCandidates(
            String userId,
            String projectId,
            String scopeFilter,
            String category,
            Boolean pinnedFilter,
            String query,
            int limit,
            long timeoutMs) {
        if (query == null || query.isBlank() || limit <= 0) {
            return new SearchCandidatesResult(List.of(), false);
        }
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(200L, timeoutMs));
        String queryKeywords = tokenizer.buildQueryText(tokenizer.tokenize(query));
        EmbeddingAttempt embedding = embedQueryWithDeadline(query, deadlineNanos);
        if ((queryKeywords == null || queryKeywords.isBlank()) && embedding.vector() == null) {
            return new SearchCandidatesResult(List.of(), true);
        }
        long remainingMs = remainingMillis(deadlineNanos);
        if (remainingMs <= 50L) {
            return new SearchCandidatesResult(List.of(), true);
        }
        try {
            List<RankedMemoryPoint> ranked = qdrantClient.hybridSearch(
                    userId,
                    projectId,
                    scopeFilter,
                    category,
                    pinnedFilter,
                    queryKeywords,
                    embedding.vector(),
                    limit,
                    remainingMs);
            List<String> ids = ranked.stream().map(RankedMemoryPoint::memoryId).toList();
            return new SearchCandidatesResult(ids, embedding.degraded());
        } catch (Exception e) {
            log.warn("记忆 Qdrant 检索失败，回退到 Postgres: err={}", e.getMessage());
            return new SearchCandidatesResult(List.of(), true);
        }
    }

    void awaitPendingWritesForTest() throws Exception {
        writeExecutor.submit(() -> null).get(5, TimeUnit.SECONDS);
    }

    void indexMemorySync(UserMemoryEntity entity, long expectedEpoch, long expectedProjectEpoch) {
        if (entity == null) {
            return;
        }
        try {
            if (!isWriteStillCurrent(entity.getId(), expectedEpoch, expectedProjectEpoch)) {
                return;
            }
            String indexText = tokenizer.buildSearchDocumentText(entity.getContent());
            float[] vector = embedSingleIfConfigured(entity.getContent());
            if (!isWriteStillCurrent(entity.getId(), expectedEpoch, expectedProjectEpoch)) {
                return;
            }
            if (vector == null && (indexText == null || indexText.isBlank())) {
                return;
            }
            qdrantClient.upsert(toMemoryPoint(entity, indexText, vector));
        } catch (Exception e) {
            log.warn("索引记忆到 Qdrant 失败: memoryId={}, err={}", entity.getId(), e.getMessage());
        } finally {
            releaseMemoryEpoch(entity.getId(), expectedEpoch);
        }
    }

    private int deletePageOrphans(
            UserMemoryMapper memoryMapper, List<ScrolledMemoryPoint> points) {
        Set<String> existingIds = loadExistingMemoryIds(memoryMapper, points);
        List<String> orphanPointIds = collectOrphanPointIds(points, existingIds);
        if (orphanPointIds.isEmpty()) {
            return 0;
        }
        qdrantClient.deleteByPointIds(orphanPointIds);
        return orphanPointIds.size();
    }

    @SuppressWarnings("null")
    private static Set<String> loadExistingMemoryIds(
            UserMemoryMapper memoryMapper, List<ScrolledMemoryPoint> points) {
        List<String> memoryIds = points.stream()
                .map(ScrolledMemoryPoint::memoryId)
                .filter(id -> id != null && !id.isBlank())
                .distinct()
                .toList();
        if (memoryIds.isEmpty()) {
            return Set.of();
        }
        List<UserMemoryEntity> existing = memoryMapper.selectList(
                new QueryWrapper<UserMemoryEntity>()
                        .select("id")
                        .in("id", memoryIds)
                        .isNull("eval_trial_id"));
        Set<String> existingIds = new HashSet<>();
        if (existing != null) {
            for (UserMemoryEntity row : existing) {
                if (row != null && row.getId() != null) {
                    existingIds.add(row.getId());
                }
            }
        }
        return existingIds;
    }

    private static List<String> collectOrphanPointIds(
            List<ScrolledMemoryPoint> points, Set<String> existingIds) {
        List<String> orphanPointIds = new ArrayList<>();
        for (ScrolledMemoryPoint point : points) {
            if (point.memoryId() == null
                    || point.memoryId().isBlank()
                    || !existingIds.contains(point.memoryId())) {
                orphanPointIds.add(point.pointId());
            }
        }
        return orphanPointIds;
    }

    private EmbeddingAttempt embedQueryWithDeadline(String query, long deadlineNanos) {
        if (!embeddingClient.isConfigured()) {
            return new EmbeddingAttempt(null, false);
        }
        long remainingMs = remainingMillis(deadlineNanos);
        if (remainingMs <= 100L) {
            return new EmbeddingAttempt(null, true);
        }
        try {
            float[] vector = CompletableFuture.supplyAsync(
                    () -> embedSingleIfConfigured(query), searchExecutor)
                    .get(remainingMs, TimeUnit.MILLISECONDS);
            return new EmbeddingAttempt(vector, false);
        } catch (Exception e) {
            log.debug("记忆检索 Embedding 降级: err={}", e.getMessage());
            return new EmbeddingAttempt(null, true);
        }
    }

    private float[] embedSingleIfConfigured(String text) {
        if (!embeddingClient.isConfigured()) {
            return null;
        }
        List<float[]> vectors = embeddingClient.embed(List.of(text));
        return vectors.isEmpty() ? null : vectors.get(0);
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
                if (!sleepRetryBackoff(attempt)) {
                    return;
                }
            }
        }
    }

    private static boolean sleepRetryBackoff(int attempt) {
        try {
            Thread.sleep(attempt == 1 ? 200L : 500L);
            return true;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private long bumpMemoryEpoch(String memoryId) {
        // 使用全局单调递增序列避免键回收后 epoch 重置为 1 引发的 ABA 竞态
        return memoryEpochs.compute(
                memoryId, (key, current) -> memoryEpochSequence.incrementAndGet());
    }

    private void releaseMemoryEpoch(String memoryId, long expectedEpoch) {
        if (memoryId == null) {
            return;
        }
        // 与 bumpMemoryEpoch 共享同一键桶锁，仅在无更新的后续任务排队时原子移除条目
        memoryEpochs.compute(
                memoryId,
                (key, current) -> (current != null && current == expectedEpoch) ? null : current);
    }

    private boolean isWriteStillCurrent(
            String memoryId, long expectedEpoch, long expectedProjectEpoch) {
        Long current = memoryEpochs.get(memoryId);
        return current != null
                && current == expectedEpoch
                && projectEpoch.get() == expectedProjectEpoch;
    }

    private static MemoryPoint toMemoryPoint(
            UserMemoryEntity entity, String indexText, float[] vector) {
        return new MemoryPoint(
                entity.getId(),
                entity.getUserId(),
                entity.getScope() != null ? entity.getScope().value() : "personal",
                entity.getProjectId(),
                entity.getCategory() != null ? entity.getCategory().value() : "fact",
                Boolean.TRUE.equals(entity.getPinned()),
                indexText,
                vector);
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
