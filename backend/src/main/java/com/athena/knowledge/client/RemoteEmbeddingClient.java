package com.athena.knowledge.client;

import com.athena.config.AthenaProperties;
import com.athena.config.AthenaProperties.EmbeddingProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 基于 JDK HttpClient 的 OpenAI 兼容远程 Embedding 客户端（支持分批、维度校验与 send_dimensions 开关）。
 */
@Component
public class RemoteEmbeddingClient {

    public static final int MAX_PROFILE_ID_LENGTH = 128;
    public static final int MAX_BATCH_SIZE = 256;

    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();

    private final EmbeddingProperties config;
    private final HttpClient httpClient;

    @Autowired
    public RemoteEmbeddingClient(AthenaProperties properties) {
        this(
                properties != null && properties.getEmbedding() != null
                        ? properties.getEmbedding()
                        : new EmbeddingProperties(),
                null);
    }

    RemoteEmbeddingClient(EmbeddingProperties config, HttpClient httpClient) {
        this.config = config != null ? config : new EmbeddingProperties();
        double timeoutSec = Math.max(0.1, Math.min(300.0, this.config.getTimeoutSeconds()));
        this.httpClient =
                httpClient != null
                        ? httpClient
                        : HttpClient.newBuilder()
                                .connectTimeout(
                                        Duration.ofMillis((long) (Math.min(10.0, timeoutSec) * 1000)))
                                .followRedirects(HttpClient.Redirect.NEVER)
                                .build();
    }

    /**
     * 远程 Embedding 服务异常（不含敏感凭据或原始响应）。
     */
    public static class EmbeddingException extends RuntimeException {
        private final String code;
        private final boolean retryable;

        public EmbeddingException(String code, boolean retryable) {
            super(code);
            this.code = code;
            this.retryable = retryable;
        }

        public String getCode() {
            return code;
        }

        public boolean isRetryable() {
            return retryable;
        }
    }

    /**
     * 判断远程 Embedding 基础 URL 是否已配置。
     */
    public boolean isConfigured() {
        return config.getBaseUrl() != null && !config.getBaseUrl().isBlank();
    }

    /**
     * 返回稳定的 Embedding Profile 标识（openai_compatible:{model}:{dimensions}）。
     */
    public String profileId() {
        String model =
                config.getModel() != null && !config.getModel().isBlank()
                        ? config.getModel().trim()
                        : "BAAI/bge-m3";
        int dimensions = config.getDimensions() > 0 ? config.getDimensions() : 1024;
        String candidate = "openai_compatible:" + model + ":" + dimensions;
        if (candidate.length() <= MAX_PROFILE_ID_LENGTH) {
            return candidate;
        }
        try {
            byte[] digest =
                    MessageDigest.getInstance("SHA-256")
                            .digest(candidate.getBytes(StandardCharsets.UTF_8));
            String hex = HexFormat.of().formatHex(digest).substring(0, 32);
            return "openai_compatible:sha256:" + hex + ":" + dimensions;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public int getDimensions() {
        return config.getDimensions() > 0 ? config.getDimensions() : 1024;
    }

    public int getBatchSize() {
        int bs = config.getBatchSize();
        return bs < 1 ? 32 : Math.min(bs, MAX_BATCH_SIZE);
    }

    /**
     * 按配置的 batchSize 分批请求远程 /embeddings 接口，保序返回并校验每条向量的维度与有限浮点约束。
     */
    public List<float[]> embed(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        if (!isConfigured()) {
            throw new EmbeddingException("embedding_base_url_missing", false);
        }
        int batchSize = getBatchSize();
        List<float[]> allVectors = new ArrayList<>(texts.size());
        for (int start = 0; start < texts.size(); start += batchSize) {
            int end = Math.min(texts.size(), start + batchSize);
            List<String> batch = texts.subList(start, end);
            allVectors.addAll(embedBatch(batch));
        }
        return allVectors;
    }

    private List<float[]> embedBatch(List<String> batch) {
        String endpoint = config.getBaseUrl().trim().replaceAll("/+$", "") + "/embeddings";
        URI uri;
        try {
            uri = URI.create(endpoint);
        } catch (IllegalArgumentException e) {
            throw new EmbeddingException("embedding_base_url_invalid", false);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", config.getModel());
        body.put("input", batch);
        body.put("encoding_format", "float");
        if (config.isSendDimensions()) {
            body.put("dimensions", getDimensions());
        }

        String jsonBody;
        try {
            jsonBody = JSON_MAPPER.writeValueAsString(body);
        } catch (IOException e) {
            throw new EmbeddingException("embedding_request_serialize_failed", false);
        }

        double timeoutSec = Math.max(0.1, Math.min(300.0, config.getTimeoutSeconds()));
        HttpRequest.Builder reqBuilder =
                HttpRequest.newBuilder(uri)
                        .timeout(Duration.ofMillis((long) (timeoutSec * 1000)))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
        if (config.getApiKey() != null && !config.getApiKey().isBlank()) {
            reqBuilder.header("Authorization", "Bearer " + config.getApiKey().trim());
        }

        HttpResponse<String> response;
        try {
            response = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EmbeddingException("embedding_request_interrupted", true);
        } catch (IOException e) {
            throw new EmbeddingException("embedding_upstream_unavailable", true);
        }

        int status = response.statusCode();
        if (status == 429 || status >= 500) {
            throw new EmbeddingException("embedding_upstream_error", true);
        }
        if (status < 200 || status >= 300) {
            throw new EmbeddingException("embedding_upstream_rejected", false);
        }

        return parseResponse(response.body(), batch.size());
    }

    private List<float[]> parseResponse(String rawBody, int expectedCount) {
        JsonNode root;
        try {
            root = JSON_MAPPER.readTree(rawBody);
        } catch (IOException e) {
            throw new EmbeddingException("embedding_response_invalid_json", false);
        }
        if (root == null || !root.isObject()) {
            throw new EmbeddingException("embedding_response_invalid", false);
        }
        JsonNode data = root.get("data");
        if (data == null || !data.isArray() || data.size() != expectedCount) {
            throw new EmbeddingException("embedding_count_mismatch", false);
        }

        int expectedDims = getDimensions();
        float[][] ordered = new float[expectedCount][];
        for (int pos = 0; pos < expectedCount; pos++) {
            JsonNode item = data.get(pos);
            if (item == null || !item.isObject()) {
                throw new EmbeddingException("embedding_item_invalid", false);
            }
            int idx = item.has("index") && item.get("index").isInt() ? item.get("index").asInt() : pos;
            if (idx < 0 || idx >= expectedCount || ordered[idx] != null) {
                throw new EmbeddingException("embedding_index_invalid", false);
            }
            JsonNode vecNode = item.get("embedding");
            if (vecNode == null || !vecNode.isArray() || vecNode.size() != expectedDims) {
                throw new EmbeddingException("embedding_dimensions_mismatch", false);
            }
            float[] vector = new float[expectedDims];
            boolean hasNonZero = false;
            for (int d = 0; d < expectedDims; d++) {
                JsonNode num = vecNode.get(d);
                if (num == null || !num.isNumber()) {
                    throw new EmbeddingException("embedding_vector_invalid", false);
                }
                float val = (float) num.asDouble();
                if (!Float.isFinite(val)) {
                    throw new EmbeddingException("embedding_vector_non_finite", false);
                }
                if (val != 0.0f) {
                    hasNonZero = true;
                }
                vector[d] = val;
            }
            if (!hasNonZero) {
                throw new EmbeddingException("embedding_vector_zero", false);
            }
            ordered[idx] = vector;
        }
        List<float[]> result = new ArrayList<>(expectedCount);
        for (float[] v : ordered) {
            if (v == null) {
                throw new EmbeddingException("embedding_count_mismatch", false);
            }
            result.add(v);
        }
        return result;
    }

    /**
     * 将 float[] 格式化为 PostgreSQL pgvector 字面量 '[0.1,0.2,...]'。
     */
    public static String toPgVectorLiteral(float[] vector) {
        StringBuilder sb = new StringBuilder(vector.length * 8 + 2);
        sb.append('[');
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(vector[i]);
        }
        sb.append(']');
        return sb.toString();
    }
}
