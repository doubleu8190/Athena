package com.athena.memory.client;

import com.athena.config.QdrantRestSupport;
import com.athena.config.QdrantRestSupport.ScoredPoint;
import com.athena.config.properties.EmbeddingProperties;
import com.athena.config.properties.QdrantProperties;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import okhttp3.OkHttpClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 面向长期记忆独立 Collection（athena_memories_*）的 Qdrant REST 适配器。
 * 权限过滤（user_id + scope/project_id）在 Qdrant 查询过滤层强制执行。
 */
@Component
public class MemoryQdrantClient {

    private static final List<String> KEYWORD_INDEX_FIELDS = List.of("memory_id", "user_id", "scope", "project_id",
            "category");

    private final QdrantRestSupport rest;
    private final ReentrantLock initLock = new ReentrantLock();
    private volatile boolean initialized;

    @Autowired
    public MemoryQdrantClient(
            QdrantProperties config, EmbeddingProperties embeddingProperties, OkHttpClient http) {
        this.rest = new QdrantRestSupport(
                config.url(),
                config.memoryCollection(),
                config.apiKey(),
                embeddingProperties.dimensions(),
                config.timeoutSeconds(),
                http,
                "qdrant_memory");
    }

    public record MemoryPoint(
            String memoryId,
            String userId,
            String scope,
            String projectId,
            String category,
            boolean pinned,
            String indexText,
            float[] vector) {
    }

    public record RankedMemoryPoint(String memoryId, double score) {
    }

    public static class MemoryQdrantException extends QdrantRestSupport.QdrantRestException {
        public MemoryQdrantException(String code) {
            super(code);
        }

        public MemoryQdrantException(String code, Throwable cause) {
            super(code, cause);
        }
    }

    public static String pointId(String memoryId) {
        return QdrantRestSupport.pointId("athena:memory:", memoryId);
    }

    /**
     * 懒初始化记忆 Collection 及载荷索引（使用默认超时）。
     */
    public void initialize() {
        initialize(0L);
    }

    /**
     * 懒初始化记忆 Collection 及载荷索引；当 deadlineNanos > 0 时严格共享同一截止时间预算。
     */
    public void initialize(long deadlineNanos) {
        if (initialized) {
            return;
        }
        acquireInitLock(deadlineNanos);
        try {
            if (initialized) {
                return;
            }
            runRest(() -> {
                rest.ensureCollectionExists(stepTimeoutMs(deadlineNanos));
                ensurePayloadIndexes(deadlineNanos);
            });
            initialized = true;
        } finally {
            initLock.unlock();
        }
    }

    private void acquireInitLock(long deadlineNanos) {
        if (deadlineNanos <= 0L) {
            initLock.lock();
            return;
        }
        long waitMs = remainingMillis(deadlineNanos);
        if (waitMs <= 0L) {
            throw new MemoryQdrantException("qdrant_memory_timeout");
        }
        boolean locked;
        try {
            locked = initLock.tryLock(waitMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MemoryQdrantException("qdrant_memory_interrupted", e);
        }
        if (!locked) {
            throw new MemoryQdrantException("qdrant_memory_timeout");
        }
    }

    private void ensurePayloadIndexes(long deadlineNanos) {
        for (String field : KEYWORD_INDEX_FIELDS) {
            rest.createPayloadIndex(field, "keyword", stepTimeoutMs(deadlineNanos));
        }
        rest.createPayloadIndex("pinned", "bool", stepTimeoutMs(deadlineNanos));
        rest.createBm25TextIndex(2048, stepTimeoutMs(deadlineNanos));
    }

    private static long remainingMillis(long deadlineNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
    }

    private static long stepTimeoutMs(long deadlineNanos) {
        if (deadlineNanos <= 0L) {
            return 0L;
        }
        long remaining = remainingMillis(deadlineNanos);
        if (remaining <= 0L) {
            throw new MemoryQdrantException("qdrant_memory_timeout");
        }
        return remaining;
    }

    public void upsert(MemoryPoint point) {
        if (point == null || point.memoryId() == null || point.memoryId().isBlank()) {
            return;
        }
        initialize();
        Map<String, Object> vector = new LinkedHashMap<>();
        if (point.vector() != null) {
            runRest(() -> rest.validateVector(point.vector()));
            vector.put("dense", point.vector());
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("memory_id", point.memoryId());
        payload.put("user_id", point.userId());
        payload.put("scope", point.scope());
        if (point.projectId() != null && !point.projectId().isBlank()) {
            payload.put("project_id", point.projectId());
        }
        payload.put("category", point.category());
        payload.put("pinned", point.pinned());
        payload.put("index_text", point.indexText() != null ? point.indexText() : "");

        Map<String, Object> row = Map.of("id", pointId(point.memoryId()), "vector", vector, "payload", payload);
        runRest(() -> rest.completed(
                rest.request("PUT", "/points?wait=true", Map.of("points", List.of(row)), false, 0)));
    }

    public void deleteByMemoryId(String memoryId) {
        if (memoryId != null && !memoryId.isBlank()) {
            deletePoints(Map.of("points", List.of(pointId(memoryId))));
        }
    }

    public void deleteByProject(String userId, String projectId) {
        if (userId == null || userId.isBlank() || projectId == null || projectId.isBlank()) {
            return;
        }
        Map<String, Object> filter = Map.of("must", List.of(
                match("user_id", userId), match("scope", "project"), match("project_id", projectId)));
        deletePoints(Map.of("filter", filter));
    }

    public record ScrolledMemoryPoint(String pointId, String memoryId) {
    }

    public record ScrollPage(List<ScrolledMemoryPoint> points, String nextOffset) {
    }

    /**
     * 分页遍历记忆 Collection 中的点 ID 与 memory_id（用于离线/周期性孤儿向量对账）。
     */
    public ScrollPage scrollPoints(String offset, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 1000));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("limit", safeLimit);
        body.put("with_payload", List.of("memory_id"));
        body.put("with_vector", false);
        if (offset != null && !offset.isBlank()) {
            body.put("offset", offset);
        }
        JsonNode result = callRest(() -> rest.request("POST", "/points/scroll", body, true, 0));
        if (result == null) {
            return new ScrollPage(List.of(), null);
        }
        JsonNode data = result.path("result");
        List<ScrolledMemoryPoint> items = new ArrayList<>();
        JsonNode pointsNode = data.path("points");
        if (pointsNode.isArray()) {
            for (JsonNode item : pointsNode) {
                JsonNode idNode = item.path("id");
                String pointId = idNode.isMissingNode() || idNode.isNull() ? null : idNode.asText();
                if (pointId == null || pointId.isBlank()) {
                    continue;
                }
                items.add(new ScrolledMemoryPoint(pointId, item.path("payload").path("memory_id").asText(null)));
            }
        }
        JsonNode nextNode = data.path("next_page_offset");
        String nextOffset = nextNode.isMissingNode() || nextNode.isNull() ? null : nextNode.asText(null);
        return new ScrollPage(List.copyOf(items), nextOffset != null && !nextOffset.isBlank() ? nextOffset : null);
    }

    /**
     * 按 Qdrant Point ID 批量删除孤儿记忆点。
     */
    public void deleteByPointIds(List<String> pointIds) {
        if (pointIds != null && !pointIds.isEmpty()) {
            deletePoints(Map.of("points", pointIds));
        }
    }

    private void deletePoints(Map<String, Object> body) {
        runRest(() -> {
            JsonNode result = rest.request("POST", "/points/delete?wait=true", body, true, 0);
            if (result != null) {
                rest.completed(result);
            }
        });
    }

    /**
     * 在强制 user_id + scope/project_id 隔离条件下执行向量 + BM25 RRF 混合检索。
     */
    public List<RankedMemoryPoint> hybridSearch(
            String userId, String projectId, String scopeFilter, String category,
            Boolean pinnedFilter, String keywords, float[] vector, int limit, long timeoutMs) {
        if (userId == null || userId.isBlank() || limit <= 0) {
            return List.of();
        }
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(100L, timeoutMs));
        initialize(deadlineNanos);

        Map<String, Object> filter = buildScopeFilter(userId, projectId, scopeFilter, category, pinnedFilter);
        int branchLimit = Math.max(limit * 2, 12);
        List<Map<String, Object>> branches = new ArrayList<>();

        if (keywords != null && !keywords.isBlank()) {
            branches.add(Map.of("query", Map.of("text", keywords), "using", "index_text",
                    "filter", filter, "limit", branchLimit));
        }
        if (vector != null) {
            branches.add(Map.of("query", vector, "using", "dense", "filter", filter, "limit", branchLimit));
        }
        List<ScoredPoint> rows = callRest(
                () -> rest.queryPoints(branches, limit, "memory_id", stepTimeoutMs(deadlineNanos)));
        return rows.stream().map(r -> new RankedMemoryPoint(r.id(), r.score())).toList();
    }

    private <T> T callRest(Supplier<T> action) {
        try {
            return action.get();
        } catch (QdrantRestSupport.QdrantRestException e) {
            if (e instanceof MemoryQdrantException mqe) {
                throw mqe;
            }
            throw e.getCause() == null
                    ? new MemoryQdrantException(e.getMessage())
                    : new MemoryQdrantException(e.getMessage(), e.getCause());
        }
    }

    private void runRest(Runnable action) {
        callRest(() -> {
            action.run();
            return null;
        });
    }

    static Map<String, Object> buildScopeFilter(
            String userId, String projectId, String scopeFilter, String category, Boolean pinnedFilter) {
        List<Map<String, Object>> must = new ArrayList<>();
        must.add(match("user_id", userId));

        String normalizedScope = scopeFilter != null ? scopeFilter.trim().toLowerCase() : "all";
        boolean hasProject = projectId != null && !projectId.isBlank();
        if ("personal".equals(normalizedScope) || (!hasProject && !"project".equals(normalizedScope))) {
            must.add(match("scope", "personal"));
        } else if ("project".equals(normalizedScope)) {
            must.add(match("scope", "project"));
            must.add(match("project_id", projectId));
        } else {
            // scopeFilter == all 且存在当前项目：允许 personal 或当前 project
            must.add(Map.of("should", List.of(
                    match("scope", "personal"),
                    Map.of("must", List.of(match("scope", "project"), match("project_id", projectId))))));
        }
        if (category != null && !category.isBlank()) {
            must.add(match("category", category.trim().toLowerCase()));
        }
        if (pinnedFilter != null) {
            must.add(match("pinned", pinnedFilter));
        }
        return Map.of("must", must);
    }

    private static Map<String, Object> match(String key, Object value) {
        return Map.of("key", key, "match", Map.of("value", value));
    }
}
