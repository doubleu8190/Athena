package com.athena.graph.store;

import com.athena.common.SearchTextTokenizer;
import com.athena.common.TextEmbeddingPort;
import com.athena.config.QdrantRestSupport;
import com.athena.config.QdrantRestSupport.ScoredPoint;
import com.athena.config.properties.EmbeddingProperties;
import com.athena.config.properties.QdrantProperties;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import okhttp3.OkHttpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

@Component
public class QdrantGraphStoreVectorIndex implements GraphStoreVectorIndex {

    private static final Logger log = LoggerFactory.getLogger(QdrantGraphStoreVectorIndex.class);
    private static final String POINT_ID_NAMESPACE = "athena:graph_store:";
    private static final String KEY_SEPARATOR = "|";
    private static final long SEARCH_TIMEOUT_MS = 2000L;

    private final QdrantRestSupport rest;
    private final TextEmbeddingPort embeddingPort;
    private final SearchTextTokenizer tokenizer;
    private final ReentrantLock initLock = new ReentrantLock();
    private volatile boolean initialized;

    @Autowired
    public QdrantGraphStoreVectorIndex(
            QdrantProperties qdrantProperties,
            EmbeddingProperties embeddingProperties,
            OkHttpClient http,
            @Nullable TextEmbeddingPort embeddingPort,
            SearchTextTokenizer tokenizer) {
        this.rest = new QdrantRestSupport(
                qdrantProperties.url(),
                qdrantProperties.graphStoreCollection(),
                qdrantProperties.apiKey(),
                embeddingProperties.dimensions(),
                qdrantProperties.timeoutSeconds(),
                http,
                "qdrant_graph_store",
                (code, cause) -> cause == null
                        ? new QdrantRestSupport.QdrantRestException(code)
                        : new QdrantRestSupport.QdrantRestException(code, cause));
        this.embeddingPort = embeddingPort;
        this.tokenizer = tokenizer;
    }

    @Override
    public String upsert(String namespacePath, String itemKey, String searchText) {
        if (namespacePath == null || itemKey == null || namespacePath.isBlank() || itemKey.isBlank()) {
            return null;
        }
        try {
            initialize();
            String idKey = namespacePath + KEY_SEPARATOR + itemKey;
            String pointId = QdrantRestSupport.pointId(POINT_ID_NAMESPACE, idKey);
            String indexText = tokenizeForDocument(searchText);
            Map<String, Object> vector = new LinkedHashMap<>();
            if (embeddingPort != null && searchText != null && !searchText.isBlank()) {
                List<float[]> vectors = embeddingPort.embed(List.of(searchText), SEARCH_TIMEOUT_MS);
                if (vectors != null && !vectors.isEmpty() && vectors.getFirst() != null) {
                    rest.validateVector(vectors.getFirst());
                    vector.put("dense", vectors.getFirst());
                }
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("item_ref", idKey);
            payload.put("namespace_path", namespacePath);
            payload.put("namespace_prefixes", expandNamespacePrefixes(namespacePath));
            payload.put("item_key", itemKey);
            payload.put("index_text", indexText);

            Map<String, Object> point = Map.of("id", pointId, "vector", vector, "payload", payload);
            rest.completed(rest.request("PUT", "/points?wait=true", Map.of("points", List.of(point)), false, 0));
            return pointId;
        } catch (Exception e) {
            log.warn("graph_store_vector_upsert_degraded ns={} key={} err={}", namespacePath, itemKey, e.getMessage());
            return null;
        }
    }

    @Override
    public void delete(String namespacePath, String itemKey) {
        if (namespacePath == null || itemKey == null || namespacePath.isBlank() || itemKey.isBlank()) {
            return;
        }
        try {
            String pointId = QdrantRestSupport.pointId(POINT_ID_NAMESPACE, namespacePath + KEY_SEPARATOR + itemKey);
            JsonNode result = rest.request(
                    "POST", "/points/delete?wait=true", Map.of("points", List.of(pointId)), true, 0);
            if (result != null) {
                rest.completed(result);
            }
        } catch (Exception e) {
            log.warn("graph_store_vector_delete_degraded ns={} key={} err={}", namespacePath, itemKey, e.getMessage());
        }
    }

    @Override
    public List<ScoredRef> search(String namespacePrefix, String query, int topK) {
        if (namespacePrefix == null || query == null || query.isBlank() || topK <= 0) {
            return List.of();
        }
        try {
            initialize();
            String indexQuery = tokenizeForQuery(query);
            Map<String, Object> filter = Map.of(
                    "must",
                    List.of(Map.of("key", "namespace_prefixes", "match", Map.of("value", namespacePrefix))));
            int branchLimit = Math.max(topK * 2, 12);
            List<Map<String, Object>> branches = new ArrayList<>();
            if (!indexQuery.isBlank()) {
                branches.add(Map.of(
                        "query", Map.of("text", indexQuery),
                        "using", "index_text",
                        "filter", filter,
                        "limit", branchLimit));
            }
            if (embeddingPort != null) {
                List<float[]> vectors = embeddingPort.embed(List.of(query), SEARCH_TIMEOUT_MS);
                if (vectors != null && !vectors.isEmpty() && vectors.getFirst() != null) {
                    rest.validateVector(vectors.getFirst());
                    branches.add(Map.of(
                            "query", vectors.getFirst(),
                            "using", "dense",
                            "filter", filter,
                            "limit", branchLimit));
                }
            }
            List<ScoredPoint> points = rest.queryPoints(branches, topK, "item_ref", SEARCH_TIMEOUT_MS);
            return points.stream()
                    .map(p -> toScoredRef(namespacePrefix, p))
                    .filter(ref -> ref != null)
                    .toList();
        } catch (Exception e) {
            log.warn("graph_store_vector_search_degraded prefix={} err={}", namespacePrefix, e.getMessage());
            return List.of();
        }
    }

    private ScoredRef toScoredRef(String namespacePrefix, ScoredPoint point) {
        if (point == null || point.id() == null) {
            return null;
        }
        int sep = point.id().lastIndexOf(KEY_SEPARATOR);
        if (sep <= 0 || sep >= point.id().length() - 1) {
            return null;
        }
        String ns = point.id().substring(0, sep);
        if (!ns.equals(namespacePrefix) && !ns.startsWith(namespacePrefix + "/")) {
            return null;
        }
        String key = point.id().substring(sep + 1);
        return new ScoredRef(ns, key, point.score());
    }

    private void initialize() {
        if (initialized) {
            return;
        }
        initLock.lock();
        try {
            if (initialized) {
                return;
            }
            rest.ensureCollectionExists(SEARCH_TIMEOUT_MS);
            rest.createPayloadIndex("namespace_path", "keyword", SEARCH_TIMEOUT_MS);
            rest.createPayloadIndex("namespace_prefixes", "keyword", SEARCH_TIMEOUT_MS);
            rest.createPayloadIndex("item_key", "keyword", SEARCH_TIMEOUT_MS);
            rest.createPayloadIndex("item_ref", "keyword", SEARCH_TIMEOUT_MS);
            rest.createBm25TextIndex(2048, SEARCH_TIMEOUT_MS);
            initialized = true;
        } finally {
            initLock.unlock();
        }
    }

    public static List<String> expandNamespacePrefixes(String namespacePath) {
        if (namespacePath == null || namespacePath.isBlank()) {
            return List.of();
        }
        String[] segments = namespacePath.split("/");
        List<String> prefixes = new ArrayList<>(segments.length);
        StringBuilder current = new StringBuilder();
        for (String seg : segments) {
            if (seg.isBlank()) {
                continue;
            }
            if (!current.isEmpty()) {
                current.append('/');
            }
            current.append(seg);
            prefixes.add(current.toString());
        }
        return prefixes;
    }

    private String tokenizeForDocument(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        return tokenizer != null ? tokenizer.buildSearchDocumentText(raw) : raw.trim();
    }

    private String tokenizeForQuery(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        if (tokenizer == null) {
            return raw.trim();
        }
        return tokenizer.buildQueryText(tokenizer.tokenize(raw));
    }
}
