package com.athena.memory.store;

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
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import okhttp3.OkHttpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class QdrantGraphStoreVectorIndex implements GraphStoreVectorIndex {

    private static final Logger LOGGER = LoggerFactory.getLogger(QdrantGraphStoreVectorIndex.class);

    private static final String POINT_ID_NAMESPACE = "athena:graph_store:";
    private static final String KEY_SEPARATOR = "|";
    private static final String REST_LOG_PREFIX = "qdrant_graph_store";
    private static final String UPSERT_POINTS_PATH = "/points?wait=true";
    private static final String DELETE_POINTS_PATH = "/points/delete?wait=true";

    private static final String VECTOR_DENSE = "dense";
    private static final String FIELD_ITEM_REF = "item_ref";
    private static final String FIELD_NAMESPACE_PATH = "namespace_path";
    private static final String FIELD_NAMESPACE_PREFIXES = "namespace_prefixes";
    private static final String FIELD_ITEM_KEY = "item_key";
    private static final String FIELD_INDEX_TEXT = "index_text";
    private static final String INDEX_TYPE_KEYWORD = "keyword";

    private static final long SEARCH_TIMEOUT_MS = 2000L;
    private static final int BRANCH_LIMIT_MULTIPLIER = 2;
    private static final int MIN_BRANCH_LIMIT = 12;
    private static final int BM25_MAX_TOKENS = 2048;

    private final QdrantRestSupport restClient;
    private final TextEmbeddingPort embeddingPort;
    private final SearchTextTokenizer tokenizer;
    private final ReentrantLock initLock = new ReentrantLock();
    private volatile boolean initialized;

    @Autowired
    public QdrantGraphStoreVectorIndex(
            QdrantProperties qdrantProperties,
            EmbeddingProperties embeddingProperties,
            OkHttpClient http,
            TextEmbeddingPort embeddingPort,
            SearchTextTokenizer tokenizer) {
        this.restClient = new QdrantRestSupport(
                qdrantProperties.url(),
                qdrantProperties.graphStoreCollection(),
                qdrantProperties.apiKey(),
                embeddingProperties.dimensions(),
                qdrantProperties.timeoutSeconds(),
                http,
                REST_LOG_PREFIX,
                (code, cause) -> cause == null
                        ? new QdrantRestSupport.QdrantRestException(code)
                        : new QdrantRestSupport.QdrantRestException(code, cause));
        this.embeddingPort = embeddingPort;
        this.tokenizer = tokenizer;
    }

    @Override
    public String upsert(String namespacePath, String itemKey, String searchText) {
        if (hasInvalidItemKey(namespacePath, itemKey)) {
            return null;
        }
        try {
            initialize();
            String itemRef = namespacePath + KEY_SEPARATOR + itemKey;
            String pointId = QdrantRestSupport.pointId(POINT_ID_NAMESPACE, itemRef);

            Map<String, Object> vectors = new LinkedHashMap<>();
            embedSingleVector(searchText).ifPresent(vector -> vectors.put(VECTOR_DENSE, vector));

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put(FIELD_ITEM_REF, itemRef);
            payload.put(FIELD_NAMESPACE_PATH, namespacePath);
            payload.put(FIELD_NAMESPACE_PREFIXES, expandNamespacePrefixes(namespacePath));
            payload.put(FIELD_ITEM_KEY, itemKey);
            payload.put(FIELD_INDEX_TEXT, tokenizeForDocument(searchText));

            Map<String, Object> point = Map.of("id", pointId, "vector", vectors, "payload", payload);
            restClient.completed(
                    restClient.request("PUT", UPSERT_POINTS_PATH, Map.of("points", List.of(point)), false, 0));
            return pointId;
        } catch (Exception exception) {
            LOGGER.warn("graph_store_vector_upsert_degraded ns={} key={}", namespacePath, itemKey, exception);
            return null;
        }
    }

    @Override
    public void delete(String namespacePath, String itemKey) {
        if (hasInvalidItemKey(namespacePath, itemKey)) {
            return;
        }
        try {
            String pointId = QdrantRestSupport.pointId(POINT_ID_NAMESPACE, namespacePath + KEY_SEPARATOR + itemKey);
            JsonNode result = restClient.request(
                    "POST", DELETE_POINTS_PATH, Map.of("points", List.of(pointId)), true, 0);
            if (result != null) {
                restClient.completed(result);
            }
        } catch (Exception exception) {
            LOGGER.warn("graph_store_vector_delete_degraded ns={} key={}", namespacePath, itemKey, exception);
        }
    }

    @Override
    public List<ScoredRef> search(String namespacePrefix, String query, int topK) {
        if (namespacePrefix == null || isBlank(query) || topK <= 0) {
            return List.of();
        }
        try {
            initialize();
            int branchLimit = Math.max(topK * BRANCH_LIMIT_MULTIPLIER, MIN_BRANCH_LIMIT);
            List<Map<String, Object>> branches = buildSearchBranches(namespacePrefix, query, branchLimit);
            List<ScoredPoint> points = restClient.queryPoints(branches, topK, FIELD_ITEM_REF, SEARCH_TIMEOUT_MS);
            return points.stream()
                    .flatMap(point -> toScoredRef(namespacePrefix, point).stream())
                    .toList();
        } catch (Exception exception) {
            LOGGER.warn("graph_store_vector_search_degraded prefix={}", namespacePrefix, exception);
            return List.of();
        }
    }

    public static List<String> expandNamespacePrefixes(String namespacePath) {
        if (isBlank(namespacePath)) {
            return List.of();
        }
        String[] segments = namespacePath.split("/");
        List<String> prefixes = new ArrayList<>(segments.length);
        StringBuilder currentPrefix = new StringBuilder();
        for (String segment : segments) {
            if (segment.isBlank()) {
                continue;
            }
            if (!currentPrefix.isEmpty()) {
                currentPrefix.append('/');
            }
            currentPrefix.append(segment);
            prefixes.add(currentPrefix.toString());
        }
        return prefixes;
    }

    private List<Map<String, Object>> buildSearchBranches(
            String namespacePrefix, String query, int branchLimit) {
        Map<String, Object> filter = buildNamespaceFilter(namespacePrefix);
        List<Map<String, Object>> branches = new ArrayList<>();

        String indexQuery = tokenizeForQuery(query);
        if (!indexQuery.isBlank()) {
            branches.add(Map.of(
                    "query", Map.of("text", indexQuery),
                    "using", FIELD_INDEX_TEXT,
                    "filter", filter,
                    "limit", branchLimit));
        }
        embedSingleVector(query).ifPresent(vector -> branches.add(Map.of(
                "query", vector,
                "using", VECTOR_DENSE,
                "filter", filter,
                "limit", branchLimit)));
        return branches;
    }

    private static Map<String, Object> buildNamespaceFilter(String namespacePrefix) {
        return Map.of(
                "must",
                List.of(Map.of(
                        "key", FIELD_NAMESPACE_PREFIXES,
                        "match", Map.of("value", namespacePrefix))));
    }

    private Optional<float[]> embedSingleVector(String text) {
        if (isBlank(text)) {
            return Optional.empty();
        }
        List<float[]> vectors = embeddingPort.embed(List.of(text), SEARCH_TIMEOUT_MS);
        if (vectors == null || vectors.isEmpty() || vectors.getFirst() == null) {
            return Optional.empty();
        }
        float[] vector = vectors.getFirst();
        restClient.validateVector(vector);
        return Optional.of(vector);
    }

    private Optional<ScoredRef> toScoredRef(String namespacePrefix, ScoredPoint point) {
        if (point == null || point.id() == null) {
            return Optional.empty();
        }
        int separatorIndex = point.id().lastIndexOf(KEY_SEPARATOR);
        if (separatorIndex <= 0 || separatorIndex >= point.id().length() - 1) {
            return Optional.empty();
        }
        String namespacePath = point.id().substring(0, separatorIndex);
        if (!namespacePath.equals(namespacePrefix) && !namespacePath.startsWith(namespacePrefix + "/")) {
            return Optional.empty();
        }
        String itemKey = point.id().substring(separatorIndex + 1);
        return Optional.of(new ScoredRef(namespacePath, itemKey, point.score()));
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
            restClient.ensureCollectionExists(SEARCH_TIMEOUT_MS);
            restClient.createPayloadIndex(FIELD_NAMESPACE_PATH, INDEX_TYPE_KEYWORD, SEARCH_TIMEOUT_MS);
            restClient.createPayloadIndex(FIELD_NAMESPACE_PREFIXES, INDEX_TYPE_KEYWORD, SEARCH_TIMEOUT_MS);
            restClient.createPayloadIndex(FIELD_ITEM_KEY, INDEX_TYPE_KEYWORD, SEARCH_TIMEOUT_MS);
            restClient.createPayloadIndex(FIELD_ITEM_REF, INDEX_TYPE_KEYWORD, SEARCH_TIMEOUT_MS);
            restClient.createBm25TextIndex(BM25_MAX_TOKENS, SEARCH_TIMEOUT_MS);
            initialized = true;
        } finally {
            initLock.unlock();
        }
    }

    private String tokenizeForDocument(String text) {
        return isBlank(text) ? "" : tokenizer.buildSearchDocumentText(text);
    }

    private String tokenizeForQuery(String text) {
        return isBlank(text) ? "" : tokenizer.buildQueryText(tokenizer.tokenize(text));
    }

    private static boolean hasInvalidItemKey(String namespacePath, String itemKey) {
        return isBlank(namespacePath) || isBlank(itemKey);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
