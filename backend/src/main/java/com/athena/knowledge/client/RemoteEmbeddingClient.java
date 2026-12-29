package com.athena.knowledge.client;

import com.athena.common.Hashes;
import com.athena.common.TextEmbeddingPort;
import com.athena.config.properties.EmbeddingProperties;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 基于 OkHttp 的 OpenAI 兼容远程 Embedding 客户端（支持分批、维度校验与 send_dimensions 开关）。
 */
@Component
public class RemoteEmbeddingClient implements TextEmbeddingPort {

    public static final int MAX_PROFILE_ID_LENGTH = 128;
    public static final int MAX_BATCH_SIZE = 256;

    private final EmbeddingProperties config;
    private final OkHttpClient httpClient;

    @Autowired
    public RemoteEmbeddingClient(EmbeddingProperties config, OkHttpClient okHttpClient) {
        this.config = config;
        // 禁止自动跟随重定向，避免外部 Embedding 端点返回 3xx 导致凭据转发或 SSRF 风险
        this.httpClient = KnowledgeHttpSupport.noRedirectClient(okHttpClient);
    }

    /**
     * 远程 Embedding 服务异常（不含敏感凭据或原始响应）。
     */
    public static class EmbeddingException extends KnowledgeHttpSupport.RemoteClientException {
        public EmbeddingException(String code, boolean retryable) {
            super(code, retryable);
        }
    }

    /**
     * 判断远程 Embedding 基础 URL 是否已配置。
     */
    public boolean isConfigured() {
        return config.baseUrl() != null && !config.baseUrl().isBlank();
    }

    /**
     * 返回稳定的 Embedding Profile 标识（openai_compatible:{model}:{dimensions}）。
     */
    public String profileId() {
        String model = config.model() != null && !config.model().isBlank()
                ? config.model().trim()
                : "BAAI/bge-m3";
        int dimensions = config.dimensions() > 0 ? config.dimensions() : 1024;
        String candidate = "openai_compatible:" + model + ":" + dimensions;
        if (candidate.length() <= MAX_PROFILE_ID_LENGTH) {
            return candidate;
        }
        String hex = Hashes.sha256Hex(candidate).substring(0, 32);
        return "openai_compatible:sha256:" + hex + ":" + dimensions;
    }

    public int getDimensions() {
        return config.dimensions() > 0 ? config.dimensions() : 1024;
    }

    public int getBatchSize() {
        int bs = config.batchSize();
        return bs < 1 ? 32 : Math.min(bs, MAX_BATCH_SIZE);
    }

    /**
     * 按配置的 batchSize 分批请求远程 /embeddings 接口，保序返回并校验每条向量的维度与有限浮点约束。
     */
    public List<float[]> embed(List<String> texts) {
        return embed(texts, 0L);
    }

    @Override
    public List<float[]> embed(List<String> texts, long timeoutMs) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        if (!isConfigured()) {
            throw new EmbeddingException("embedding_base_url_missing", false);
        }
        int batchSize = getBatchSize();
        List<float[]> allVectors = new ArrayList<>(texts.size());
        long deadlineNanos = timeoutMs > 0L
                ? System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
                : Long.MAX_VALUE;
        for (int start = 0; start < texts.size(); start += batchSize) {
            int end = Math.min(texts.size(), start + batchSize);
            List<String> batch = texts.subList(start, end);
            allVectors.addAll(embedBatch(batch, remainingBudgetMillis(deadlineNanos)));
        }
        return allVectors;
    }

    private static long remainingBudgetMillis(long deadlineNanos) {
        if (deadlineNanos == Long.MAX_VALUE) {
            return 0L;
        }
        long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
        if (remainingMs <= 0L) {
            throw new EmbeddingException("embedding_timeout", true);
        }
        return remainingMs;
    }

    private List<float[]> embedBatch(List<String> batch, long budgetMs) {
        try {
            String endpoint = config.baseUrl().trim().replaceAll("/+$", "") + "/embeddings";
            HttpUrl parsedUrl = KnowledgeHttpSupport.parseEndpoint(
                    endpoint, "embedding_base_url_invalid");

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", config.model());
            body.put("input", batch);
            body.put("encoding_format", "float");
            if (config.sendDimensions()) {
                body.put("dimensions", getDimensions());
            }

            double timeoutSec = Math.max(0.1, Math.min(300.0, config.timeoutSeconds()));
            long totalTimeoutMs = Math.max(100L, Math.round(timeoutSec * 1000.0));
            if (budgetMs > 0L) {
                totalTimeoutMs = Math.min(totalTimeoutMs, budgetMs);
            }
            long connectTimeoutMs = Math.min(10_000L, totalTimeoutMs);

            Request.Builder reqBuilder = new Request.Builder()
                    .url(parsedUrl)
                    .header("Content-Type", "application/json")
                    .post(KnowledgeHttpSupport.jsonBody(
                            body, "embedding_request_serialize_failed"));
            KnowledgeHttpSupport.addBearerAuth(reqBuilder, config.apiKey());

            // 派生单批调用超时，复用底层连接池与调度器
            String rawBody = KnowledgeHttpSupport.executeRequest(
                    httpClient, reqBuilder.build(), connectTimeoutMs, totalTimeoutMs,
                    "embedding", true);
            return parseResponse(rawBody, batch.size());
        } catch (KnowledgeHttpSupport.RemoteClientException e) {
            if (e instanceof EmbeddingException ee) {
                throw ee;
            }
            throw new EmbeddingException(e.getCode(), e.isRetryable());
        }
    }

    private List<float[]> parseResponse(String rawBody, int expectedCount) {
        JsonNode data = extractDataArray(rawBody, expectedCount);
        int expectedDims = getDimensions();
        float[][] ordered = new float[expectedCount][];
        for (int pos = 0; pos < expectedCount; pos++) {
            parseVectorItem(data.get(pos), pos, expectedCount, expectedDims, ordered);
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

    private static JsonNode extractDataArray(String rawBody, int expectedCount) {
        JsonNode root = KnowledgeHttpSupport.readTree(
                rawBody, "embedding_response_invalid_json");
        if (root == null || !root.isObject()) {
            throw new EmbeddingException("embedding_response_invalid", false);
        }
        JsonNode data = root.get("data");
        if (data == null || !data.isArray() || data.size() != expectedCount) {
            throw new EmbeddingException("embedding_count_mismatch", false);
        }
        return data;
    }

    private static void parseVectorItem(
            JsonNode item, int pos, int expectedCount, int expectedDims, float[][] ordered) {
        if (item == null || !item.isObject()) {
            throw new EmbeddingException("embedding_item_invalid", false);
        }
        int idx = item.has("index") && item.get("index").isInt() ? item.get("index").asInt() : pos;
        if (idx < 0 || idx >= expectedCount || ordered[idx] != null) {
            throw new EmbeddingException("embedding_index_invalid", false);
        }
        ordered[idx] = parseFloatVector(item.get("embedding"), expectedDims);
    }

    private static float[] parseFloatVector(JsonNode vecNode, int expectedDims) {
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
        return vector;
    }

}
