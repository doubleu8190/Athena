package com.athena.memory.client;

import com.athena.config.AthenaProperties;
import com.athena.config.JacksonConfig;
import com.athena.config.properties.EmbeddingProperties;
import com.athena.config.properties.QdrantProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 面向长期记忆独立 Collection（athena_memories_*）的 Qdrant REST 适配器。
 * 权限过滤（user_id + scope/project_id）在 Qdrant 查询过滤层强制执行。
 */
@Component
public class MemoryQdrantClient {

    private static final ObjectMapper JSON = JacksonConfig.sharedJsonMapper();
    private static final MediaType APPLICATION_JSON = MediaType.get("application/json");
    private static final List<String> KEYWORD_INDEX_FIELDS = List.of("memory_id", "user_id", "scope", "project_id",
            "category");

    private final QdrantProperties config;
    private final OkHttpClient http;
    private final int dimensions;
    private final ReentrantLock initLock = new ReentrantLock();
    private volatile boolean initialized;

    @Autowired
    public MemoryQdrantClient(
            QdrantProperties config, EmbeddingProperties embeddingProperties, OkHttpClient http) {
        this.config = config;
        this.dimensions = embeddingProperties.getDimensions();
        String collection = config.getMemoryCollection();
        if (config.getUrl() == null
                || config.getUrl().isBlank()
                || collection == null
                || !collection.matches("[A-Za-z0-9_-]+")
                || config.getTimeoutSeconds() < 1) {
            throw new IllegalArgumentException("qdrant_memory_configuration_invalid");
        }
        this.http = http.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .callTimeout(config.getTimeoutSeconds(), TimeUnit.SECONDS)
                .build();
    }

    public MemoryQdrantClient(AthenaProperties properties, OkHttpClient http) {
        this(properties.getQdrant(), properties.getEmbedding(), http);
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

    public static class MemoryQdrantException extends RuntimeException {
        public MemoryQdrantException(String code) {
            super(code);
        }

        public MemoryQdrantException(String code, Throwable cause) {
            super(code, cause);
        }
    }

    public static String pointId(String memoryId) {
        return UUID.nameUUIDFromBytes(("athena:memory:" + memoryId).getBytes(StandardCharsets.UTF_8))
                .toString();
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
            ensureCollectionExists(deadlineNanos);
            ensurePayloadIndexes(deadlineNanos);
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

    private void ensureCollectionExists(long deadlineNanos) {
        JsonNode exists = request("GET", "", null, true, stepTimeoutMs(deadlineNanos));
        if (exists == null) {
            request(
                    "PUT",
                    "",
                    Map.of("vectors", Map.of("dense", Map.of("size", dimensions, "distance", "Cosine"))),
                    false,
                    stepTimeoutMs(deadlineNanos));
            return;
        }
        JsonNode dense = exists.path("result").path("config").path("params").path("vectors").path("dense");
        if (dense.path("size").asInt() != dimensions
                || !"Cosine".equals(dense.path("distance").asText())) {
            throw new MemoryQdrantException("qdrant_memory_vector_configuration_mismatch");
        }
    }

    private void ensurePayloadIndexes(long deadlineNanos) {
        for (String field : KEYWORD_INDEX_FIELDS) {
            request(
                    "PUT",
                    "/index?wait=true",
                    Map.of("field_name", field, "field_schema", "keyword"),
                    false,
                    stepTimeoutMs(deadlineNanos));
        }
        request(
                "PUT",
                "/index?wait=true",
                Map.of("field_name", "pinned", "field_schema", "bool"),
                false,
                stepTimeoutMs(deadlineNanos));
        request(
                "PUT",
                "/index?wait=true",
                Map.of(
                        "field_name",
                        "index_text",
                        "field_schema",
                        Map.of(
                                "type",
                                "text",
                                "tokenizer",
                                "whitespace",
                                "min_token_len",
                                1,
                                "max_token_len",
                                2048,
                                "lowercase",
                                true,
                                "scoring",
                                Map.of("type", "bm25"))),
                false,
                stepTimeoutMs(deadlineNanos));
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
            if (point.vector().length != dimensions) {
                throw new MemoryQdrantException("qdrant_memory_vector_dimensions_invalid");
            }
            for (float value : point.vector()) {
                if (!Float.isFinite(value)) {
                    throw new MemoryQdrantException("qdrant_memory_vector_invalid");
                }
            }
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

        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", pointId(point.memoryId()));
        row.put("vector", vector);
        row.put("payload", payload);

        JsonNode result = request("PUT", "/points?wait=true", Map.of("points", List.of(row)), false, 0);
        completed(result);
    }

    public void deleteByMemoryId(String memoryId) {
        if (memoryId == null || memoryId.isBlank()) {
            return;
        }
        JsonNode result = request(
                "POST",
                "/points/delete?wait=true",
                Map.of("points", List.of(pointId(memoryId))),
                true,
                0);
        if (result != null) {
            completed(result);
        }
    }

    public void deleteByProject(String userId, String projectId) {
        if (userId == null || userId.isBlank() || projectId == null || projectId.isBlank()) {
            return;
        }
        Map<String, Object> filter = Map.of(
                "must",
                List.of(
                        Map.of("key", "user_id", "match", Map.of("value", userId)),
                        Map.of("key", "scope", "match", Map.of("value", "project")),
                        Map.of("key", "project_id", "match", Map.of("value", projectId))));
        JsonNode result = request("POST", "/points/delete?wait=true", Map.of("filter", filter), true, 0);
        if (result != null) {
            completed(result);
        }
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
        JsonNode result = request("POST", "/points/scroll", body, true, 0);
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
                String memoryId = item.path("payload").path("memory_id").asText(null);
                items.add(new ScrolledMemoryPoint(pointId, memoryId));
            }
        }
        JsonNode nextNode = data.path("next_page_offset");
        String nextOffset = nextNode.isMissingNode() || nextNode.isNull() ? null : nextNode.asText(null);
        if (nextOffset != null && nextOffset.isBlank()) {
            nextOffset = null;
        }
        return new ScrollPage(List.copyOf(items), nextOffset);
    }

    /**
     * 按 Qdrant Point ID 批量删除孤儿记忆点。
     */
    public void deleteByPointIds(List<String> pointIds) {
        if (pointIds == null || pointIds.isEmpty()) {
            return;
        }
        JsonNode result = request(
                "POST",
                "/points/delete?wait=true",
                Map.of("points", pointIds),
                true,
                0);
        if (result != null) {
            completed(result);
        }
    }

    /**
     * 在强制 user_id + scope/project_id 隔离条件下执行向量 + BM25 RRF 混合检索。
     */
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
        if (userId == null || userId.isBlank() || limit <= 0) {
            return List.of();
        }
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(100L, timeoutMs));
        initialize(deadlineNanos);

        Map<String, Object> filter = buildScopeFilter(userId, projectId, scopeFilter, category, pinnedFilter);
        int branchLimit = Math.max(limit * 2, 12);
        List<Map<String, Object>> branches = new ArrayList<>();

        if (keywords != null && !keywords.isBlank()) {
            branches.add(
                    Map.of(
                            "query",
                            Map.of("text", keywords),
                            "using",
                            "index_text",
                            "filter",
                            filter,
                            "limit",
                            branchLimit));
        }
        if (vector != null) {
            Map<String, Object> semantic = new LinkedHashMap<>();
            semantic.put("query", vector);
            semantic.put("using", "dense");
            semantic.put("filter", filter);
            semantic.put("limit", branchLimit);
            branches.add(semantic);
        }
        if (branches.isEmpty()) {
            return List.of();
        }

        Map<String, Object> body = new LinkedHashMap<>();
        if (branches.size() == 2) {
            body.put("prefetch", branches);
            body.put("query", Map.of("fusion", "rrf"));
        } else {
            body.putAll(branches.get(0));
        }
        body.put("limit", limit);
        body.put("with_payload", List.of("memory_id"));
        body.put("with_vector", false);

        JsonNode rows = request("POST", "/points/query", body, false, stepTimeoutMs(deadlineNanos))
                .path("result")
                .path("points");
        if (!rows.isArray()) {
            throw new MemoryQdrantException("qdrant_memory_response_invalid");
        }
        List<RankedMemoryPoint> results = new ArrayList<>();
        for (JsonNode row : rows) {
            String memoryId = row.path("payload").path("memory_id").asText();
            double score = row.path("score").asDouble(Double.NaN);
            if (memoryId.isBlank() || !Double.isFinite(score)) {
                throw new MemoryQdrantException("qdrant_memory_response_invalid");
            }
            results.add(new RankedMemoryPoint(memoryId, score));
        }
        return results;
    }

    static Map<String, Object> buildScopeFilter(
            String userId,
            String projectId,
            String scopeFilter,
            String category,
            Boolean pinnedFilter) {
        List<Map<String, Object>> must = new ArrayList<>();
        must.add(Map.of("key", "user_id", "match", Map.of("value", userId)));

        String normalizedScope = scopeFilter != null ? scopeFilter.trim().toLowerCase() : "all";
        boolean hasProject = projectId != null && !projectId.isBlank();
        if ("personal".equals(normalizedScope) || (!hasProject && !"project".equals(normalizedScope))) {
            must.add(Map.of("key", "scope", "match", Map.of("value", "personal")));
        } else if ("project".equals(normalizedScope)) {
            must.add(Map.of("key", "scope", "match", Map.of("value", "project")));
            must.add(Map.of("key", "project_id", "match", Map.of("value", projectId)));
        } else {
            // scopeFilter == all 且存在当前项目：允许 personal 或当前 project
            must.add(
                    Map.of(
                            "should",
                            List.of(
                                    Map.of("key", "scope", "match", Map.of("value", "personal")),
                                    Map.of(
                                            "must",
                                            List.of(
                                                    Map.of("key", "scope", "match", Map.of("value", "project")),
                                                    Map.of("key", "project_id", "match",
                                                            Map.of("value", projectId)))))));
        }
        if (category != null && !category.isBlank()) {
            must.add(Map.of("key", "category", "match", Map.of("value", category.trim().toLowerCase())));
        }
        if (pinnedFilter != null) {
            must.add(Map.of("key", "pinned", "match", Map.of("value", pinnedFilter)));
        }
        return Map.of("must", must);
    }

    private static void completed(JsonNode response) {
        if (!"completed".equals(response.path("result").path("status").asText())) {
            throw new MemoryQdrantException("qdrant_memory_write_incomplete");
        }
    }

    private JsonNode request(
            String method, String suffix, Object body, boolean allowMissing, long timeoutMs) {
        try {
            OkHttpClient client = timeoutMs > 0
                    ? http.newBuilder()
                            .callTimeout(Math.max(100L, timeoutMs), TimeUnit.MILLISECONDS)
                            .build()
                    : http;
            Request.Builder request = new Request.Builder()
                    .url(
                            config.getUrl().replaceAll("/+$", "")
                                    + "/collections/"
                                    + config.getMemoryCollection()
                                    + suffix);
            if (config.getApiKey() != null && !config.getApiKey().isBlank()) {
                request.header("api-key", config.getApiKey());
            }
            request.method(
                    method,
                    body == null
                            ? null
                            : RequestBody.create(JSON.writeValueAsBytes(body), APPLICATION_JSON));
            try (var response = client.newCall(request.build()).execute()) {
                if (allowMissing && response.code() == 404) {
                    return null;
                }
                if (!response.isSuccessful()) {
                    throw new MemoryQdrantException("qdrant_memory_http_" + response.code());
                }
                if (response.body() == null) {
                    throw new MemoryQdrantException("qdrant_memory_response_invalid");
                }
                JsonNode result = JSON.readTree(response.body().byteStream());
                if (result == null || !"ok".equals(result.path("status").asText())) {
                    throw new MemoryQdrantException("qdrant_memory_response_invalid");
                }
                return result;
            }
        } catch (MemoryQdrantException e) {
            throw e;
        } catch (Exception e) {
            throw new MemoryQdrantException("qdrant_memory_request_failed", e);
        }
    }
}
