package com.athena.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;

public final class QdrantRestSupport {

    private static final ObjectMapper JSON = JacksonConfig.sharedJsonMapper();
    private static final MediaType APPLICATION_JSON = MediaType.get("application/json");

    public record ScoredPoint(String id, double score) {}

    public static class QdrantRestException extends RuntimeException {
        public QdrantRestException(String code) {
            super(code);
        }

        public QdrantRestException(String code, Throwable cause) {
            super(code, cause);
        }
    }

    private final String baseUrl;
    private final String collection;
    private final String apiKey;
    private final int dimensions;
    private final OkHttpClient http;
    private final String errorPrefix;
    private final BiFunction<String, Throwable, RuntimeException> errorFactory;

    public QdrantRestSupport(
            String url,
            String collection,
            String apiKey,
            int dimensions,
            int timeoutSeconds,
            OkHttpClient http,
            String errorPrefix,
            BiFunction<String, Throwable, RuntimeException> errorFactory) {
        if (url == null
                || url.isBlank()
                || collection == null
                || !collection.matches("[A-Za-z0-9_-]+")
                || timeoutSeconds < 1) {
            throw new IllegalArgumentException(errorPrefix + "_configuration_invalid");
        }
        this.baseUrl = url.replaceAll("/+$", "");
        this.collection = collection;
        this.apiKey = apiKey;
        this.dimensions = dimensions;
        this.http = http.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .callTimeout(timeoutSeconds, TimeUnit.SECONDS)
                .build();
        this.errorPrefix = errorPrefix;
        this.errorFactory = errorFactory;
    }

    public static String pointId(String namespace, String rawId) {
        return UUID.nameUUIDFromBytes((namespace + rawId).getBytes(StandardCharsets.UTF_8))
                .toString();
    }

    public void ensureCollectionExists(long timeoutMs) {
        JsonNode exists = request("GET", "", null, true, timeoutMs);
        if (exists == null) {
            request("PUT", "", Map.of("vectors", Map.of("dense", Map.of("size", dimensions, "distance", "Cosine"))),
                    false, timeoutMs);
            return;
        }
        JsonNode dense = exists.path("result").path("config").path("params").path("vectors").path("dense");
        if (dense.path("size").asInt() != dimensions || !"Cosine".equals(dense.path("distance").asText())) {
            throw errorFactory.apply(errorPrefix + "_vector_configuration_mismatch", null);
        }
    }

    public void createPayloadIndex(String field, Object schema, long timeoutMs) {
        request("PUT", "/index?wait=true", Map.of("field_name", field, "field_schema", schema), false, timeoutMs);
    }

    public void createBm25TextIndex(int maxTokenLen, long timeoutMs) {
        createPayloadIndex(
                "index_text",
                Map.of(
                        "type", "text",
                        "tokenizer", "whitespace",
                        "min_token_len", 1,
                        "max_token_len", maxTokenLen,
                        "lowercase", true,
                        "scoring", Map.of("type", "bm25")),
                timeoutMs);
    }

    public void validateVector(float[] values) {
        if (values.length != dimensions) {
            throw errorFactory.apply(errorPrefix + "_vector_dimensions_invalid", null);
        }
        for (float value : values) {
            if (!Float.isFinite(value)) {
                throw errorFactory.apply(errorPrefix + "_vector_invalid", null);
            }
        }
    }

    public List<ScoredPoint> queryPoints(
            List<Map<String, Object>> branches, int limit, String idPayloadKey, long timeoutMs) {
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
        body.put("with_payload", List.of(idPayloadKey));
        body.put("with_vector", false);

        JsonNode rows = request("POST", "/points/query", body, false, timeoutMs).path("result").path("points");
        if (!rows.isArray()) {
            throw errorFactory.apply(errorPrefix + "_response_invalid", null);
        }
        List<ScoredPoint> results = new ArrayList<>();
        for (JsonNode row : rows) {
            String id = row.path("payload").path(idPayloadKey).asText();
            double score = row.path("score").asDouble(Double.NaN);
            if (id.isBlank() || !Double.isFinite(score)) {
                throw errorFactory.apply(errorPrefix + "_response_invalid", null);
            }
            results.add(new ScoredPoint(id, score));
        }
        return results;
    }

    public void completed(JsonNode response) {
        if (!"completed".equals(response.path("result").path("status").asText())) {
            throw errorFactory.apply(errorPrefix + "_write_incomplete", null);
        }
    }

    public JsonNode request(String method, String suffix, Object body, boolean allowMissing, long timeoutMs) {
        try {
            OkHttpClient client = timeoutMs > 0
                    ? http.newBuilder().callTimeout(Math.max(100L, timeoutMs), TimeUnit.MILLISECONDS).build()
                    : http;
            Request.Builder req = new Request.Builder().url(baseUrl + "/collections/" + collection + suffix);
            if (apiKey != null && !apiKey.isBlank()) {
                req.header("api-key", apiKey);
            }
            req.method(method, body == null ? null : RequestBody.create(JSON.writeValueAsBytes(body), APPLICATION_JSON));
            try (var response = client.newCall(req.build()).execute()) {
                if (allowMissing && response.code() == 404) {
                    return null;
                }
                if (!response.isSuccessful()) {
                    throw errorFactory.apply(errorPrefix + "_http_" + response.code(), null);
                }
                if (response.body() == null) {
                    throw errorFactory.apply(errorPrefix + "_response_invalid", null);
                }
                JsonNode result = JSON.readTree(response.body().byteStream());
                if (result == null || !"ok".equals(result.path("status").asText())) {
                    throw errorFactory.apply(errorPrefix + "_response_invalid", null);
                }
                return result;
            }
        } catch (QdrantRestException e) {
            throw e;
        } catch (Exception e) {
            throw errorFactory.apply(errorPrefix + "_request_failed", e);
        }
    }
}
