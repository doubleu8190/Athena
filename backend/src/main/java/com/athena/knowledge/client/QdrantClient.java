package com.athena.knowledge.client;

import com.athena.config.QdrantRestSupport;
import com.athena.config.QdrantRestSupport.ScoredPoint;
import com.athena.config.properties.EmbeddingProperties;
import com.athena.config.properties.QdrantProperties;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import okhttp3.OkHttpClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Qdrant 1.20 REST adapter. Only identifiers, index text and vectors leave the
 * database.
 */
@Component
public class QdrantClient {
    private final String collection;
    private final QdrantRestSupport rest;
    private volatile boolean initialized;

    @Autowired
    public QdrantClient(
            QdrantProperties config, EmbeddingProperties embeddingConfig, OkHttpClient http) {
        Objects.requireNonNull(config, "config");
        int dimensions = Objects.requireNonNull(embeddingConfig, "embeddingConfig").dimensions();
        this.collection = config.collection();
        this.rest = new QdrantRestSupport(
                config.url(),
                config.collection(),
                config.apiKey(),
                dimensions,
                config.timeoutSeconds(),
                http,
                "qdrant");
    }

    public boolean isInitialized() {
        return initialized;
    }

    public String getCollection() {
        return collection;
    }

    public record IndexPoint(String chunkId, String baseId, String documentId, String versionId,
            String profileId, String text, float[] vector) {
    }

    public record RankedPoint(String chunkId, double score) {
    }

    public static class QdrantException extends QdrantRestSupport.QdrantRestException {
        public QdrantException(String code) {
            super(code);
        }

        public QdrantException(String code, Throwable cause) {
            super(code, cause);
        }
    }

    public static String pointId(String chunkId) {
        return QdrantRestSupport.pointId("athena:knowledge:", chunkId);
    }

    /**
     * Explicitly creates indexes and validates an existing collection before
     * accepting writes.
     */
    public synchronized void initialize() {
        if (initialized) {
            return;
        }
        runRest(() -> {
            rest.ensureCollectionExists(0);
            for (String field : List.of("chunk_id", "base_id", "document_id", "version_id", "profile_id")) {
                rest.createPayloadIndex(field, "keyword", 0);
            }
            rest.createBm25TextIndex(4096, 0);
        });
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
            runRest(() -> rest.completed(rest.request("PUT", "/points?wait=true", Map.of("points", batch), false, 0)));
        }
    }

    private Map<String, Object> toPointPayload(IndexPoint point) {
        Map<String, Object> vector = new LinkedHashMap<>();
        if (point.vector() != null) {
            runRest(() -> rest.validateVector(point.vector()));
            vector.put("dense", point.vector());
        }
        return Map.of(
                "id", pointId(point.chunkId()),
                "vector", vector,
                "payload", Map.of(
                        "chunk_id", point.chunkId(),
                        "base_id", point.baseId(),
                        "document_id", point.documentId(),
                        "version_id", point.versionId(),
                        "profile_id", point.profileId(),
                        "index_text", point.text()));
    }

    public List<RankedPoint> query(
            List<String> versionIds, String keywords, float[] vector,
            String profileId, double minScore, int branchLimit) {
        return query("version_id", versionIds, keywords, vector, profileId, minScore, branchLimit);
    }

    public List<RankedPoint> query(
            String scopeField, List<String> scopeValues, String keywords, float[] vector,
            String profileId, double minScore, int branchLimit) {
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
            if (minScore > 0) {
                semantic.put("score_threshold", minScore);
            }
            branches.add(semantic);
        }
        List<ScoredPoint> rows = callRest(() -> rest.queryPoints(
                branches, branchLimit * Math.max(1, branches.size()), "chunk_id", 0));
        return rows.stream().map(r -> new RankedPoint(r.id(), r.score())).toList();
    }

    public void delete(String field, String value) {
        if (!List.of("version_id", "document_id", "base_id").contains(field)) {
            throw new IllegalArgumentException("qdrant_delete_field_invalid");
        }
        runRest(() -> {
            JsonNode result = rest.request(
                    "POST", "/points/delete?wait=true",
                    Map.of("filter", Map.of("must", List.of(Map.of("key", field, "match", Map.of("value", value))))),
                    true, 0);
            if (result != null) {
                rest.completed(result);
            }
        });
    }

    /**
     * Updates only lexical text, retaining the dense vector and all other payload
     * fields.
     */
    public void updateIndexText(String chunkId, String text) {
        runRest(() -> rest.completed(rest.request(
                "POST", "/points/payload?wait=true",
                Map.of("points", List.of(pointId(chunkId)), "payload", Map.of("index_text", text)),
                false, 0)));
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
                operations.add(Map.of("set_payload", Map.of(
                        "points", List.of(pointId(entry.getKey())),
                        "payload", Map.of("index_text", entry.getValue()))));
            }
            JsonNode results = callRest(() -> rest.request("POST", "/points/batch?wait=true",
                    Map.of("operations", operations), false, 0)).path("result");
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
            JsonNode rows = callRest(() -> rest.request("POST", "/points", Map.of(
                    "ids", batch.stream().map(QdrantClient::pointId).toList(),
                    "with_payload", List.of("chunk_id"),
                    "with_vector", false), false, 0)).path("result");
            if (!rows.isArray()) {
                throw new QdrantException("qdrant_response_invalid");
            }
            Set<String> found = new HashSet<>();
            rows.forEach(row -> found.add(row.path("payload").path("chunk_id").asText()));
            if (!found.equals(Set.copyOf(batch))) {
                throw new QdrantException("qdrant_backfill_incomplete");
            }
        }
    }

    public long count() {
        return callRest(() -> rest.request("POST", "/points/count", Map.of("exact", true), false, 0))
                .path("result").path("count").asLong();
    }

    private <T> T callRest(Supplier<T> action) {
        try {
            return action.get();
        } catch (QdrantRestSupport.QdrantRestException e) {
            if (e instanceof QdrantException qe) {
                throw qe;
            }
            throw e.getCause() == null
                    ? new QdrantException(e.getMessage())
                    : new QdrantException(e.getMessage(), e.getCause());
        }
    }

    private void runRest(Runnable action) {
        callRest(() -> {
            action.run();
            return null;
        });
    }
}
