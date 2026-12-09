package com.athena.memory.service;

import com.athena.knowledge.client.RemoteEmbeddingClient;
import com.athena.knowledge.pipeline.ChineseTokenizer;
import com.athena.memory.client.MemoryQdrantClient;
import com.athena.memory.client.MemoryQdrantClient.MemoryPoint;
import com.athena.memory.client.MemoryQdrantClient.RankedMemoryPoint;
import com.athena.preference.entity.UserMemoryEntity;
import jakarta.annotation.PreDestroy;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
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

    private final MemoryQdrantClient qdrantClient;
    private final RemoteEmbeddingClient embeddingClient;
    private final ChineseTokenizer tokenizer;
    private final ExecutorService asyncExecutor;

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
        ThreadFactory factory =
                runnable -> {
                    Thread t = new Thread(runnable, "memory-index-worker");
                    t.setDaemon(true);
                    return t;
                };
        this.asyncExecutor = Executors.newFixedThreadPool(2, factory);
    }

    @PreDestroy
    public void shutdown() {
        asyncExecutor.shutdownNow();
    }

    public boolean isAvailable() {
        return qdrantClient != null;
    }

    public void indexMemoryAsync(UserMemoryEntity entity) {
        if (qdrantClient == null || entity == null || entity.getId() == null) {
            return;
        }
        UserMemoryEntity snapshot = copySnapshot(entity);
        asyncExecutor.execute(() -> indexMemorySync(snapshot));
    }

    public void deleteMemoryAsync(String memoryId) {
        if (qdrantClient == null || memoryId == null || memoryId.isBlank()) {
            return;
        }
        asyncExecutor.execute(
                () -> {
                    try {
                        qdrantClient.deleteByMemoryId(memoryId);
                    } catch (Exception e) {
                        log.warn("异步删除 Qdrant 记忆点失败: memoryId={}, err={}", memoryId, e.getMessage());
                    }
                });
    }

    public void deleteProjectMemoriesAsync(String userId, String projectId) {
        if (qdrantClient == null
                || userId == null
                || userId.isBlank()
                || projectId == null
                || projectId.isBlank()) {
            return;
        }
        asyncExecutor.execute(
                () -> {
                    try {
                        qdrantClient.deleteByProject(userId, projectId);
                    } catch (Exception e) {
                        log.warn(
                                "异步清理项目 Qdrant 记忆点失败: userId={}, projectId={}, err={}",
                                userId,
                                projectId,
                                e.getMessage());
                    }
                });
    }

    void indexMemorySync(UserMemoryEntity entity) {
        if (qdrantClient == null || entity == null) {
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
                                            asyncExecutor)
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
