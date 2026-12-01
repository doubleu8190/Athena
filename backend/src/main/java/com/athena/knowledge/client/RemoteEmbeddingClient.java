package com.athena.knowledge.client;

import com.athena.common.Hashes;
import com.athena.config.AthenaProperties;
import com.athena.config.AthenaProperties.EmbeddingProperties;
import com.athena.config.HttpClientConfig;
import com.athena.config.JacksonConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 基于 OkHttp 的 OpenAI 兼容远程 Embedding 客户端（支持分批、维度校验与 send_dimensions 开关）。
 */
@Component
public class RemoteEmbeddingClient {

    public static final int MAX_PROFILE_ID_LENGTH = 128;
    public static final int MAX_BATCH_SIZE = 256;

    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();

    private final EmbeddingProperties config;
    private final OkHttpClient httpClient;

    @Autowired
    public RemoteEmbeddingClient(AthenaProperties properties, OkHttpClient okHttpClient) {
        this(
                properties != null && properties.getEmbedding() != null
                        ? properties.getEmbedding()
                        : new EmbeddingProperties(),
                okHttpClient);
    }

    RemoteEmbeddingClient(EmbeddingProperties config, OkHttpClient okHttpClient) {
        this.config = config != null ? config : new EmbeddingProperties();
        // 禁止自动跟随重定向，避免外部 Embedding 端点返回 3xx 导致凭据转发或 SSRF 风险
        this.httpClient =
                (okHttpClient != null ? okHttpClient : new OkHttpClient())
                        .newBuilder()
                        .followRedirects(false)
                        .followSslRedirects(false)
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
        String hex = Hashes.sha256Hex(candidate).substring(0, 32);
        return "openai_compatible:sha256:" + hex + ":" + dimensions;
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
        HttpUrl parsedUrl = HttpUrl.parse(endpoint);
        if (parsedUrl == null) {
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
        long totalTimeoutMs = Math.max(100L, Math.round(timeoutSec * 1000.0));
        long connectTimeoutMs = Math.min(10_000L, totalTimeoutMs);

        Request.Builder reqBuilder =
                new Request.Builder()
                        .url(parsedUrl)
                        .header("Content-Type", "application/json")
                        .post(
                                RequestBody.create(
                                        jsonBody.getBytes(StandardCharsets.UTF_8),
                                        HttpClientConfig.JSON_MEDIA_TYPE));
        if (config.getApiKey() != null && !config.getApiKey().isBlank()) {
            reqBuilder.header("Authorization", "Bearer " + config.getApiKey().trim());
        }

        // 派生单批调用超时，复用底层连接池与调度器
        OkHttpClient callClient =
                httpClient
                        .newBuilder()
                        .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                        .readTimeout(Duration.ofMillis(totalTimeoutMs))
                        .callTimeout(Duration.ofMillis(totalTimeoutMs))
                        .build();

        String rawBody;
        try (Response response = callClient.newCall(reqBuilder.build()).execute()) {
            int status = response.code();
            if (status == 429 || status >= 500) {
                throw new EmbeddingException("embedding_upstream_error", true);
            }
            if (status < 200 || status >= 300) {
                throw new EmbeddingException("embedding_upstream_rejected", false);
            }
            ResponseBody responseBody = response.body();
            rawBody = responseBody != null ? responseBody.string() : "";
        } catch (EmbeddingException e) {
            throw e;
        } catch (IOException e) {
            if (Thread.currentThread().isInterrupted()) {
                throw new EmbeddingException("embedding_request_interrupted", true);
            }
            throw new EmbeddingException("embedding_upstream_unavailable", true);
        }

        return parseResponse(rawBody, batch.size());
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
