package com.athena.knowledge.client;

import com.athena.config.properties.RerankProperties;
import com.fasterxml.jackson.databind.JsonNode;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

/**
 * 基于 OkHttp 的标准远程 /rerank HTTP 客户端（支持总超时预算控制、有限短退避重试与禁止重定向）。
 */
@Component
public class RemoteRerankClient {

    public static final int MAX_CANDIDATE_LIMIT = 80;
    public static final int MAX_RETRIES_CAP = 3;

    private static final Logger log = LoggerFactory.getLogger(RemoteRerankClient.class);
    private static final String METRIC_DURATION = "athena.knowledge.rerank.client.duration";
    private static final String METRIC_RETRIES = "athena.knowledge.rerank.client.retries";
    private static final String TAG_OUTCOME = "outcome";
    private static final String TAG_CODE = "code";
    private static final String OUTCOME_SUCCESS = "success";
    private static final String OUTCOME_ERROR = "error";
    private static final long RETRY_BACKOFF_MS = 200L;
    private static final long MIN_RETRY_REMAINING_MS = 100L;
    private static final double LEGACY_SIGMOID_THRESHOLD_WARN_MAX = 0.5;

    private final RerankProperties config;
    private final OkHttpClient httpClient;
    @Nullable private final MeterRegistry meterRegistry;

    @Autowired
    public RemoteRerankClient(
            RerankProperties config,
            OkHttpClient okHttpClient,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.config = config;
        // 禁止自动跟随重定向，避免外部 Rerank 端点返回 3xx 导致凭据转发或 SSRF 风险
        this.httpClient = KnowledgeHttpSupport.noRedirectClient(okHttpClient);
        this.meterRegistry = meterRegistryProvider.getIfAvailable();
        if (isConfigured()
                && config.scoreNormalization() == RerankProperties.ScoreNormalization.SIGMOID
                && config.minScore() != null
                && config.minScore() <= LEGACY_SIGMOID_THRESHOLD_WARN_MAX) {
            log.warn(
                    "rerank_config_legacy_threshold_detected min_score={} score_normalization={}",
                    config.minScore(),
                    config.scoreNormalization());
        }
    }

    /**
     * Rerank 单条命中结果（对应请求 documents 列表下标及相关性得分）。
     */
    public record RerankItem(int index, double relevanceScore) {
    }

    /**
     * 远程 Rerank 服务异常（不含敏感凭据或原始响应）。
     */
    public static class RerankException extends KnowledgeHttpSupport.RemoteClientException {
        public RerankException(String code, boolean retryable) {
            super(code, retryable);
        }
    }

    /**
     * 判断远程 Rerank 基础 URL 是否已配置。
     */
    public boolean isConfigured() {
        return config.baseUrl() != null && !config.baseUrl().isBlank();
    }

    public int getCandidateLimit() {
        int limit = config.candidateLimit();
        int fallback = RerankProperties.defaults().candidateLimit();
        return limit < 1 ? fallback : Math.min(limit, MAX_CANDIDATE_LIMIT);
    }

    public Double getMinScore() {
        return config.minScore();
    }

    /**
     * 返回当前生效的重排分数归一化策略。
     */
    public RerankProperties.ScoreNormalization getScoreNormalization() {
        return config.scoreNormalization();
    }

    public int getMaxRetries() {
        return Math.max(0, Math.min(MAX_RETRIES_CAP, config.maxRetries()));
    }

    public double getTimeoutSeconds() {
        return Math.max(0.1, Math.min(300.0, config.timeoutSeconds()));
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

        try {
            HttpUrl parsedUrl = KnowledgeHttpSupport.parseEndpoint(
                    resolveEndpoint(config.baseUrl()), "rerank_base_url_invalid");

            Map<String, Object> body = new LinkedHashMap<>();
            if (config.model() != null && !config.model().isBlank()) {
                body.put("model", config.model().trim());
            }
            body.put("query", query != null ? query : "");
            body.put("documents", documents);
            body.put("top_n", Math.max(1, Math.min(topN, documents.size())));
            body.put("return_documents", false);

            RequestBody reqBody = KnowledgeHttpSupport.jsonBody(
                    body, "rerank_request_serialize_failed");
            return executeWithRetries(parsedUrl, reqBody, documents.size());
        } catch (KnowledgeHttpSupport.RemoteClientException e) {
            throw asRerankException(e);
        }
    }

    private List<RerankItem> executeWithRetries(
            HttpUrl parsedUrl, RequestBody reqBody, int docCount) {
        long startNanos = System.nanoTime();
        long totalTimeoutMs = Math.max(100L, Math.round(getTimeoutSeconds() * 1000.0));
        long deadlineNanos = startNanos + TimeUnit.MILLISECONDS.toNanos(totalTimeoutMs);
        int maxAttempts = 1 + getMaxRetries();
        RerankException lastRetryable = null;
        String outcome = OUTCOME_ERROR;

        try {
            for (int attempt = 0; attempt < maxAttempts; attempt++) {
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
                if (remainingMs < 50L) {
                    throw lastRetryable != null
                            ? lastRetryable
                            : new RerankException("rerank_upstream_unavailable", true);
                }
                try {
                    String rawBody = executeOnce(parsedUrl, reqBody, remainingMs);
                    List<RerankItem> parsed =
                            parseResponse(rawBody, docCount, config.scoreNormalization());
                    outcome = OUTCOME_SUCCESS;
                    return parsed;
                } catch (RerankException e) {
                    if (!e.isRetryable() || attempt + 1 >= maxAttempts) {
                        throw e;
                    }
                    lastRetryable = e;
                    recordRetryMetric(e.getCode());
                    log.warn(
                            "rerank_client_retry attempt={} max_attempts={} code={} remaining_ms={}",
                            attempt + 1,
                            maxAttempts,
                            e.getCode(),
                            remainingMs);
                    sleepForRetry(deadlineNanos, e);
                }
            }
            throw lastRetryable != null
                    ? lastRetryable
                    : new RerankException("rerank_upstream_unavailable", true);
        } finally {
            recordDurationMetric(outcome, Math.max(0L, System.nanoTime() - startNanos));
        }
    }

    private void recordDurationMetric(String outcome, long elapsedNanos) {
        if (meterRegistry == null) {
            return;
        }
        Timer.builder(METRIC_DURATION)
                .tag(TAG_OUTCOME, outcome)
                .register(meterRegistry)
                .record(elapsedNanos, TimeUnit.NANOSECONDS);
    }

    private void recordRetryMetric(String code) {
        if (meterRegistry == null) {
            return;
        }
        Counter.builder(METRIC_RETRIES)
                .tag(TAG_CODE, code)
                .register(meterRegistry)
                .increment();
    }

    private static void sleepForRetry(long deadlineNanos, RerankException cause) {
        long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
        if (remainingMs <= MIN_RETRY_REMAINING_MS) {
            throw cause;
        }
        long backoffMs = Math.min(RETRY_BACKOFF_MS, remainingMs - MIN_RETRY_REMAINING_MS);
        if (backoffMs <= 0) {
            return;
        }
        try {
            Thread.sleep(backoffMs);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new RerankException("rerank_request_interrupted", false);
        }
    }

    private String executeOnce(HttpUrl parsedUrl, RequestBody reqBody, long remainingMs) {
        Request.Builder reqBuilder = new Request.Builder()
                .url(parsedUrl)
                .header("Content-Type", "application/json")
                .post(reqBody);
        KnowledgeHttpSupport.addBearerAuth(reqBuilder, config.apiKey());
        // 按剩余总预算派生单次调用超时，复用底层连接池与调度器
        try {
            return KnowledgeHttpSupport.executeRequest(
                    httpClient, reqBuilder.build(), Math.min(5_000L, remainingMs), remainingMs,
                    "rerank", false);
        } catch (KnowledgeHttpSupport.RemoteClientException e) {
            throw asRerankException(e);
        }
    }

    @SuppressWarnings("null")
    private static List<RerankItem> parseResponse(
            String rawBody, int docCount, RerankProperties.ScoreNormalization normalization) {
        JsonNode itemsNode = extractResultsArray(rawBody);
        boolean[] seen = new boolean[docCount];
        List<RerankItem> items = new ArrayList<>(itemsNode.size());
        for (int pos = 0; pos < itemsNode.size(); pos++) {
            items.add(parseRerankItem(itemsNode.get(pos), docCount, seen, normalization));
        }
        items.sort(
                Comparator.comparingDouble(RerankItem::relevanceScore)
                        .reversed()
                        .thenComparingInt(RerankItem::index));
        return List.copyOf(items);
    }

    private static JsonNode extractResultsArray(String rawBody) {
        JsonNode root;
        try {
            root = KnowledgeHttpSupport.readTree(rawBody, "rerank_response_invalid_json");
        } catch (KnowledgeHttpSupport.RemoteClientException e) {
            throw asRerankException(e);
        }
        if (root != null
                && root.isObject()
                && root.has("results")
                && root.get("results").isArray()) {
            return root.get("results");
        }
        if (root != null && root.isArray()) {
            return root;
        }
        throw new RerankException("rerank_response_invalid", false);
    }

    private static RerankException asRerankException(KnowledgeHttpSupport.RemoteClientException e) {
        if (e instanceof RerankException re) {
            return re;
        }
        return new RerankException(e.getCode(), e.isRetryable());
    }

    private static RerankItem parseRerankItem(
            JsonNode item,
            int docCount,
            boolean[] seen,
            RerankProperties.ScoreNormalization normalization) {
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
        return new RerankItem(idx, normalizeScore(extractValidScore(item), normalization));
    }

    private static double normalizeScore(
            double score, RerankProperties.ScoreNormalization normalization) {
        if (normalization != RerankProperties.ScoreNormalization.SIGMOID) {
            return score;
        }
        if (score >= 0.0) {
            return 1.0 / (1.0 + Math.exp(-score));
        }
        double exp = Math.exp(score);
        return exp / (1.0 + exp);
    }

    private static double extractValidScore(JsonNode item) {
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
        return score;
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
