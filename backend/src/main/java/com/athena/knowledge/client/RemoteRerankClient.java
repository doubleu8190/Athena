package com.athena.knowledge.client;

import com.athena.config.AthenaProperties;
import com.athena.config.AthenaProperties.RerankProperties;
import com.athena.config.HttpClientConfig;
import com.athena.config.JacksonConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 基于 OkHttp 的标准远程 /rerank HTTP 客户端（支持总超时预算控制、有限短退避重试与禁止重定向）。
 */
@Component
public class RemoteRerankClient {

    public static final int DEFAULT_CANDIDATE_LIMIT = 32;
    public static final int MAX_CANDIDATE_LIMIT = 80;
    public static final int MAX_RETRIES_CAP = 3;

    private static final long RETRY_BACKOFF_MS = 200L;
    private static final long MIN_RETRY_REMAINING_MS = 100L;
    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();

    private final RerankProperties config;
    private final OkHttpClient httpClient;

    @Autowired
    public RemoteRerankClient(AthenaProperties properties, OkHttpClient okHttpClient) {
        this(
                properties != null && properties.getRerank() != null
                        ? properties.getRerank()
                        : new RerankProperties(),
                okHttpClient);
    }

    RemoteRerankClient(RerankProperties config, OkHttpClient okHttpClient) {
        this.config = config != null ? config : new RerankProperties();
        // 禁止自动跟随重定向，避免外部 Rerank 端点返回 3xx 导致凭据转发或 SSRF 风险
        this.httpClient =
                (okHttpClient != null ? okHttpClient : new OkHttpClient())
                        .newBuilder()
                        .followRedirects(false)
                        .followSslRedirects(false)
                        .build();
    }

    /**
     * Rerank 单条命中结果（对应请求 documents 列表下标及相关性得分）。
     */
    public record RerankItem(int index, double relevanceScore) {}

    /**
     * 远程 Rerank 服务异常（不含敏感凭据或原始响应）。
     */
    public static class RerankException extends RuntimeException {
        private final String code;
        private final boolean retryable;

        public RerankException(String code, boolean retryable) {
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
     * 判断远程 Rerank 基础 URL 是否已配置。
     */
    public boolean isConfigured() {
        return config.getBaseUrl() != null && !config.getBaseUrl().isBlank();
    }

    public int getCandidateLimit() {
        int limit = config.getCandidateLimit();
        return limit < 1 ? DEFAULT_CANDIDATE_LIMIT : Math.min(limit, MAX_CANDIDATE_LIMIT);
    }

    public Double getMinScore() {
        return config.getMinScore();
    }

    public int getMaxRetries() {
        return Math.max(0, Math.min(MAX_RETRIES_CAP, config.getMaxRetries()));
    }

    public double getTimeoutSeconds() {
        return Math.max(0.1, Math.min(300.0, config.getTimeoutSeconds()));
    }

    /**
     * 调用远程 /rerank 接口对候选文本列表重排，返回按相关性得分降序排列的结果。
     */
    public List<RerankItem> rerank(String query, List<String> documents, int topN) {
        if (documents == null || documents.isEmpty()) {
            return List.of();
        }
        if (!isConfigured()) {
            throw new RerankException("rerank_base_url_missing", false);
        }

        String endpoint = resolveEndpoint(config.getBaseUrl());
        HttpUrl parsedUrl = HttpUrl.parse(endpoint);
        if (parsedUrl == null) {
            throw new RerankException("rerank_base_url_invalid", false);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        if (config.getModel() != null && !config.getModel().isBlank()) {
            body.put("model", config.getModel().trim());
        }
        body.put("query", query != null ? query : "");
        body.put("documents", documents);
        body.put("top_n", Math.max(1, Math.min(topN, documents.size())));
        body.put("return_documents", false);

        byte[] jsonBytes;
        try {
            jsonBytes = JSON_MAPPER.writeValueAsBytes(body);
        } catch (IOException e) {
            throw new RerankException("rerank_request_serialize_failed", false);
        }

        long totalTimeoutMs = Math.max(100L, Math.round(getTimeoutSeconds() * 1000.0));
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(totalTimeoutMs);
        int maxAttempts = 1 + getMaxRetries();
        RerankException lastRetryable = null;

        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (remainingMs < 50L) {
                throw lastRetryable != null
                        ? lastRetryable
                        : new RerankException("rerank_upstream_unavailable", true);
            }
            try {
                String rawBody = executeOnce(parsedUrl, jsonBytes, remainingMs);
                return parseResponse(rawBody, documents.size());
            } catch (RerankException e) {
                if (!e.isRetryable() || attempt + 1 >= maxAttempts) {
                    throw e;
                }
                lastRetryable = e;
                long afterFailRemainingMs =
                        TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
                if (afterFailRemainingMs <= MIN_RETRY_REMAINING_MS) {
                    throw e;
                }
                long backoffMs =
                        Math.min(RETRY_BACKOFF_MS, afterFailRemainingMs - MIN_RETRY_REMAINING_MS);
                if (backoffMs > 0) {
                    try {
                        Thread.sleep(backoffMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new RerankException("rerank_request_interrupted", false);
                    }
                }
            }
        }

        throw lastRetryable != null
                ? lastRetryable
                : new RerankException("rerank_upstream_unavailable", true);
    }

    private String executeOnce(HttpUrl parsedUrl, byte[] jsonBytes, long remainingMs) {
        long connectTimeoutMs = Math.min(5_000L, remainingMs);
        Request.Builder reqBuilder =
                new Request.Builder()
                        .url(parsedUrl)
                        .header("Content-Type", "application/json")
                        .post(RequestBody.create(jsonBytes, HttpClientConfig.JSON_MEDIA_TYPE));
        if (config.getApiKey() != null && !config.getApiKey().isBlank()) {
            reqBuilder.header("Authorization", "Bearer " + config.getApiKey().trim());
        }

        // 按剩余总预算派生单次调用超时，复用底层连接池与调度器
        OkHttpClient callClient =
                httpClient
                        .newBuilder()
                        .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                        .readTimeout(Duration.ofMillis(remainingMs))
                        .callTimeout(Duration.ofMillis(remainingMs))
                        .build();

        try (Response response = callClient.newCall(reqBuilder.build()).execute()) {
            int status = response.code();
            if (status == 429 || status >= 500) {
                throw new RerankException("rerank_upstream_error", true);
            }
            if (status < 200 || status >= 300) {
                throw new RerankException("rerank_upstream_rejected", false);
            }
            ResponseBody responseBody = response.body();
            return responseBody != null ? responseBody.string() : "";
        } catch (RerankException e) {
            throw e;
        } catch (IOException e) {
            if (Thread.currentThread().isInterrupted()) {
                throw new RerankException("rerank_request_interrupted", false);
            }
            throw new RerankException("rerank_upstream_unavailable", true);
        }
    }

    private static List<RerankItem> parseResponse(String rawBody, int docCount) {
        JsonNode root;
        try {
            root = JSON_MAPPER.readTree(rawBody);
        } catch (IOException e) {
            throw new RerankException("rerank_response_invalid_json", false);
        }

        JsonNode itemsNode;
        if (root != null
                && root.isObject()
                && root.has("results")
                && root.get("results").isArray()) {
            itemsNode = root.get("results");
        } else if (root != null && root.isArray()) {
            itemsNode = root;
        } else {
            throw new RerankException("rerank_response_invalid", false);
        }

        boolean[] seen = new boolean[docCount];
        List<RerankItem> items = new ArrayList<>(itemsNode.size());
        for (int pos = 0; pos < itemsNode.size(); pos++) {
            JsonNode item = itemsNode.get(pos);
            if (item == null || !item.isObject()) {
                throw new RerankException("rerank_item_invalid", false);
            }
            JsonNode idxNode = item.get("index");
            if (idxNode == null || !idxNode.isInt()) {
                throw new RerankException("rerank_index_invalid", false);
            }
            int idx = idxNode.asInt();
            if (idx < 0 || idx >= docCount || seen[idx]) {
                throw new RerankException("rerank_index_invalid", false);
            }
            seen[idx] = true;

            JsonNode scoreNode = item.get("relevance_score");
            if (scoreNode == null || scoreNode.isNull()) {
                scoreNode = item.get("score");
            }
            if (scoreNode == null || !scoreNode.isNumber()) {
                throw new RerankException("rerank_score_invalid", false);
            }
            double score = scoreNode.asDouble();
            if (!Double.isFinite(score)) {
                throw new RerankException("rerank_score_invalid", false);
            }
            items.add(new RerankItem(idx, score));
        }

        items.sort(
                Comparator.comparingDouble(RerankItem::relevanceScore)
                        .reversed()
                        .thenComparingInt(RerankItem::index));
        return List.copyOf(items);
    }

    private static String resolveEndpoint(String baseUrl) {
        String normalized = baseUrl.trim().replaceAll("/+$", "");
        if (normalized.isEmpty()) {
            return "";
        }
        if (normalized.toLowerCase(Locale.ROOT).endsWith("/rerank")) {
            return normalized;
        }
        return normalized + "/rerank";
    }
}
