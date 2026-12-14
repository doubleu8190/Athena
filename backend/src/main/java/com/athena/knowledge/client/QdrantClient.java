package com.athena.knowledge.client;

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
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Qdrant 1.20 REST adapter. Only identifiers, index text and vectors leave the
 * database.
 */
@Component
public class QdrantClient {
    private static final ObjectMapper JSON = JacksonConfig.sharedJsonMapper();
    private static final MediaType APPLICATION_JSON = MediaType.get("application/json");
    private final QdrantProperties config;
    private final OkHttpClient http;
    private final int dimensions;
    private volatile boolean initialized;

    @Autowired
    public QdrantClient(
            QdrantProperties config, EmbeddingProperties embeddingConfig, OkHttpClient http) {
        this.config = Objects.requireNonNull(config, "config");
        this.dimensions = Objects.requireNonNull(embeddingConfig, "embeddingConfig").getDimensions();
        if (config.getUrl() == null
                || config.getUrl().isBlank()
                || !config.getCollection().matches("[A-Za-z0-9_-]+")
                || config.getTimeoutSeconds() < 1) {
            throw new IllegalArgumentException("qdrant_configuration_invalid");
        }
        this.http = http.newBuilder().followRedirects(false).followSslRedirects(false)
                .callTimeout(config.getTimeoutSeconds(), TimeUnit.SECONDS).build();
    }

    public QdrantClient(AthenaProperties properties, OkHttpClient http) {
        this(properties.getQdrant(), properties.getEmbedding(), http);
    }

    public boolean isInitialized() {
        return initialized;
    }

    public String getCollection() {
        return config.getCollection();
    }

    public record IndexPoint(String chunkId, String baseId, String documentId, String versionId,
            String profileId, String text, float[] vector) {
    }

    public record RankedPoint(String chunkId, double score) {
    }

    public static class QdrantException extends RuntimeException {
        public QdrantException(String code) {
            super(code);
        }

        public QdrantException(String code, Throwable cause) {
            super(code, cause);
        }
    }

    public static String pointId(String chunkId) {
        return UUID.nameUUIDFromBytes(("athena:knowledge:" + chunkId).getBytes(StandardCharsets.UTF_8)).toString();
    }

    /**
     * Explicitly creates indexes and validates an existing collection before
     * accepting writes.
     */
    public synchronized void initialize() {
        if (initialized) {
            return;
        }
        JsonNode exists = request("GET", "", null, true);
        if (exists == null) {
            request(
                    "PUT",
                    "",
                    Map.of("vectors", Map.of("dense", Map.of("size", dimensions, "distance", "Cosine"))),
                    false);
        } else {
            JsonNode dense = exists.path("result").path("config").path("params").path("vectors").path("dense");
            if (dense.path("size").asInt() != dimensions || !"Cosine".equals(dense.path("distance").asText())) {
                throw new QdrantException("qdrant_vector_configuration_mismatch");
            }
        }
        for (String field : List.of("chunk_id", "base_id", "document_id", "version_id", "profile_id")) {
            request("PUT", "/index?wait=true", Map.of("field_name", field, "field_schema", "keyword"), false);
        }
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
                                4096,
                                "lowercase",
                                true,
                                "scoring",
                                Map.of("type", "bm25"))),
                false);
        initialized = true;
    }

    public void upsert(List<IndexPoint> points) {
        if (points.isEmpty()) {
            return;
        }
        initialize();
        for (int start = 0; start < points.size(); start += 64) {
            List<IndexPoint> slice = points.subList(start, Math.min(start + 64, points.size()));
            List<Map<String, Object>> batch = new ArrayList<>(slice.size());
            for (IndexPoint point : slice) {
                batch.add(toPointPayload(point));
            }
            completed(request("PUT", "/points?wait=true", Map.of("points", batch), false));
        }
    }

    private Map<String, Object> toPointPayload(IndexPoint point) {
        Map<String, Object> vector = new LinkedHashMap<>();
        if (point.vector() != null) {
            validateVector(point.vector());
            vector.put("dense", point.vector());
        }
        return Map.of(
                "id",
                pointId(point.chunkId()),
                "vector",
                vector,
                "payload",
                Map.of(
                        "chunk_id",
                        point.chunkId(),
                        "base_id",
                        point.baseId(),
                        "document_id",
                        point.documentId(),
                        "version_id",
                        point.versionId(),
                        "profile_id",
                        point.profileId(),
                        "index_text",
                        point.text()));
    }

    private void validateVector(float[] values) {
        if (values.length != dimensions) {
            throw new QdrantException("qdrant_vector_dimensions_invalid");
        }
        for (float value : values) {
            if (!Float.isFinite(value)) {
                throw new QdrantException("qdrant_vector_invalid");
            }
        }
    }

    public List<RankedPoint> query(
            List<String> versionIds,
            String keywords,
            float[] vector,
            String profileId,
            double minScore,
            int branchLimit) {
        return query("version_id", versionIds, keywords, vector, profileId, minScore, branchLimit);
    }

    public List<RankedPoint> query(
            String scopeField,
            List<String> scopeValues,
            String keywords,
            float[] vector,
            String profileId,
            double minScore,
            int branchLimit) {
        if (!List.of("version_id", "base_id").contains(scopeField)) {
            throw new IllegalArgumentException("qdrant_scope_field_invalid");
        }
        if (scopeValues == null || scopeValues.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> branches = new ArrayList<>();
        Map<String, Object> scope = Map.of("key", scopeField, "match", Map.of("any", scopeValues));
        if (keywords != null && !keywords.isBlank()) {
            branches.add(Map.of("query", Map.of("text", keywords), "using", "index_text",
                    "filter", Map.of("must", List.of(scope)), "limit", branchLimit));
        }
        if (vector != null) {
            Map<String, Object> semantic = new LinkedHashMap<>();
            semantic.put("query", vector);
            semantic.put("using", "dense");
            semantic.put("filter", Map.of("must", List.of(scope,
                    Map.of("key", "profile_id", "match", Map.of("value", profileId)))));
            semantic.put("limit", branchLimit);
            if (minScore > 0)
                semantic.put("score_threshold", minScore);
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
        body.put("limit", branchLimit * branches.size());
        body.put("with_payload", List.of("chunk_id"));
        body.put("with_vector", false);
        JsonNode rows = request("POST", "/points/query", body, false).path("result").path("points");
        if (!rows.isArray()) {
            throw new QdrantException("qdrant_response_invalid");
        }
        List<RankedPoint> results = new ArrayList<>();
        for (JsonNode row : rows) {
            String id = row.path("payload").path("chunk_id").asText();
            double score = row.path("score").asDouble(Double.NaN);
            if (id.isBlank() || !Double.isFinite(score)) {
                throw new QdrantException("qdrant_response_invalid");
            }
            results.add(new RankedPoint(id, score));
        }
        return results;
    }

    public void delete(String field, String value) {
        if (!List.of("version_id", "document_id", "base_id").contains(field)) {
            throw new IllegalArgumentException("qdrant_delete_field_invalid");
        }
        JsonNode result = request(
                "POST",
                "/points/delete?wait=true",
                Map.of("filter", Map.of("must", List.of(Map.of("key", field, "match", Map.of("value", value))))),
                true);
        if (result != null) {
            completed(result);
        }
    }

    /**
     * Updates only lexical text, retaining the dense vector and all other payload
     * fields.
     */
    public void updateIndexText(String chunkId, String text) {
        completed(request(
                "POST",
                "/points/payload?wait=true",
                Map.of("points", List.of(pointId(chunkId)), "payload", Map.of("index_text", text)),
                false));
    }

    /**
     * Batch-updates lexical text for existing points via Qdrant batch set_payload
     * operations.
     */
    public void updateIndexTexts(Map<String, String> chunkTexts) {
        if (chunkTexts == null || chunkTexts.isEmpty()) {
            return;
        }
        List<Map.Entry<String, String>> entries = List.copyOf(chunkTexts.entrySet());
        for (int start = 0; start < entries.size(); start += 64) {
            List<Map.Entry<String, String>> slice = entries.subList(start, Math.min(start + 64, entries.size()));
            List<Map<String, Object>> operations = new ArrayList<>(slice.size());
            for (var entry : slice) {
                operations.add(Map.of(
                        "set_payload",
                        Map.of(
                                "points", List.of(pointId(entry.getKey())),
                                "payload", Map.of("index_text", entry.getValue()))));
            }
            JsonNode results = request(
                    "POST",
                    "/points/batch?wait=true",
                    Map.of("operations", operations),
                    false)
                    .path("result");
            if (!results.isArray() || results.size() != slice.size()) {
                throw new QdrantException("qdrant_write_incomplete");
            }
            for (JsonNode item : results) {
                if (!"completed".equals(item.path("status").asText())) {
                    throw new QdrantException("qdrant_write_incomplete");
                }
            }
        }
    }

    public void verifyChunkIds(List<String> chunkIds) {
        for (int start = 0; start < chunkIds.size(); start += 128) {
            List<String> batch = chunkIds.subList(start, Math.min(start + 128, chunkIds.size()));
            JsonNode rows = request(
                    "POST",
                    "/points",
                    Map.of(
                            "ids",
                            batch.stream().map(QdrantClient::pointId).toList(),
                            "with_payload",
                            List.of("chunk_id"),
                            "with_vector",
                            false),
                    false)
                    .path("result");
            if (!rows.isArray()) {
                throw new QdrantException("qdrant_response_invalid");
            }
            java.util.Set<String> found = new java.util.HashSet<>();
            rows.forEach(row -> found.add(row.path("payload").path("chunk_id").asText()));
            if (!found.equals(java.util.Set.copyOf(batch))) {
                throw new QdrantException("qdrant_backfill_incomplete");
            }
        }
    }

    public long count() {
        return request("POST", "/points/count", Map.of("exact", true), false)
                .path("result")
                .path("count")
                .asLong();
    }

    private static void completed(JsonNode response) {
        if (!"completed".equals(response.path("result").path("status").asText())) {
            throw new QdrantException("qdrant_write_incomplete");
        }
    }

    private JsonNode request(String method, String suffix, Object body, boolean allowMissing) {
        try {
            Request.Builder request = new Request.Builder()
                    .url(config.getUrl().replaceAll("/+$", "") + "/collections/" + config.getCollection() + suffix);
            if (config.getApiKey() != null && !config.getApiKey().isBlank()) {
                request.header("api-key", config.getApiKey());
            }
            request.method(
                    method,
                    body == null ? null : RequestBody.create(JSON.writeValueAsBytes(body), APPLICATION_JSON));
            try (var response = http.newCall(request.build()).execute()) {
                if (allowMissing && response.code() == 404) {
                    return null;
                }
                if (!response.isSuccessful()) {
                    throw new QdrantException("qdrant_http_" + response.code());
                }
                if (response.body() == null) {
                    throw new QdrantException("qdrant_response_invalid");
                }
                JsonNode result = JSON.readTree(response.body().byteStream());
                if (result == null || !"ok".equals(result.path("status").asText())) {
                    throw new QdrantException("qdrant_response_invalid");
                }
                return result;
            }
        } catch (QdrantException e) {
            throw e;
        } catch (Exception e) {
            throw new QdrantException("qdrant_request_failed", e);
        }
    }
}
