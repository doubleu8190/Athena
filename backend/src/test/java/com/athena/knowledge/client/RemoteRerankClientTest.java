package com.athena.knowledge.client;


import com.athena.config.TestProperties;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.config.JacksonConfig;
import com.athena.config.properties.RerankProperties;
import com.athena.knowledge.client.LocalHttpTestServer.CapturedRequest;
import com.athena.knowledge.client.LocalHttpTestServer.StubResponse;
import com.athena.knowledge.client.RemoteRerankClient.RerankException;
import com.athena.knowledge.client.RemoteRerankClient.RerankItem;
import com.fasterxml.jackson.databind.JsonNode;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.concurrent.TimeUnit;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/**
 * RemoteRerankClient 单元测试：验证标准 /rerank 请求契约、多格式解析、有限重试、总超时预算与安全限制。
 */
class RemoteRerankClientTest {

    private LocalHttpTestServer server;
    private OkHttpClient okHttpClient;
    private SimpleMeterRegistry meterRegistry;
    private ObjectProvider<MeterRegistry> meterRegistryProvider;

    @BeforeEach
    void setUp() throws Exception {
        server = new LocalHttpTestServer();
        okHttpClient = new OkHttpClient.Builder().build();
        meterRegistry = new SimpleMeterRegistry();
        StaticListableBeanFactory beanFactory = new StaticListableBeanFactory();
        beanFactory.addBean("meterRegistry", meterRegistry);
        meterRegistryProvider = beanFactory.getBeanProvider(MeterRegistry.class);
    }

    @AfterEach
    void tearDown() {
        if (okHttpClient != null) {
            okHttpClient.dispatcher().executorService().shutdown();
            okHttpClient.connectionPool().evictAll();
        }
        if (server != null) {
            server.close();
        }
    }

    @Test
    void rerankParsesStandardResultsSortsByScoreAndSendsExpectedPayload() throws Exception {
        RerankProperties props =
                TestProperties.rerank()
                        .baseUrl(server.url("/v1"))
                        .apiKey("sk-rerank-secret")
                        .model("BAAI/bge-reranker-v2-m3")
                        .scoreNormalization(RerankProperties.ScoreNormalization.NONE)
                        .build();

        server.enqueue(
                StubResponse.okJson(
                        """
                        {
                          "results": [
                            {"index": 0, "relevance_score": 0.42},
                            {"index": 1, "relevance_score": 0.91}
                          ]
                        }
                        """));

        RemoteRerankClient client = new RemoteRerankClient(props, okHttpClient, meterRegistryProvider);
        List<RerankItem> items = client.rerank("差旅住宿标准", List.of("片段A", "片段B"), 5);

        assertEquals(2, items.size());
        assertEquals(new RerankItem(1, 0.91), items.get(0));
        assertEquals(new RerankItem(0, 0.42), items.get(1));

        CapturedRequest req = server.takeRequest();
        assertEquals("/v1/rerank", req.path());
        assertEquals("Bearer sk-rerank-secret", req.header("Authorization"));

        JsonNode reqBody = JacksonConfig.sharedJsonMapper().readTree(req.body());
        assertEquals("BAAI/bge-reranker-v2-m3", reqBody.get("model").asText());
        assertEquals("差旅住宿标准", reqBody.get("query").asText());
        assertEquals(2, reqBody.get("top_n").asInt());
        assertFalse(reqBody.get("return_documents").asBoolean());
        assertEquals(2, reqBody.get("documents").size());
    }

    @Test
    void doesNotDuplicateRerankSuffixWhenAlreadyPresentInBaseUrl() throws Exception {
        RerankProperties props =
                TestProperties.rerank()
                        .baseUrl(server.url("/api/v1/rerank/"))
                        .build();

        server.enqueue(
                StubResponse.okJson(
                        """
                        {"results":[{"index":0,"relevance_score":0.8}]}
                        """));

        RemoteRerankClient client = new RemoteRerankClient(props, okHttpClient, meterRegistryProvider);
        List<RerankItem> items = client.rerank("q", List.of("doc"), 1);

        assertEquals(1, items.size());
        CapturedRequest req = server.takeRequest();
        assertEquals("/api/v1/rerank", req.path());
    }

    @Test
    void supportsScoreAliasAndTopLevelArrayResponse() {
        RerankProperties props =
                TestProperties.rerank()
                        .baseUrl(server.url("/v1"))
                        .scoreNormalization(RerankProperties.ScoreNormalization.NONE)
                        .build();
        RemoteRerankClient client = new RemoteRerankClient(props, okHttpClient, meterRegistryProvider);

        server.enqueue(
                StubResponse.okJson(
                        """
                        {"results":[{"index":0,"score":0.65}]}
                        """));
        List<RerankItem> aliased = client.rerank("q", List.of("doc0"), 1);
        assertEquals(List.of(new RerankItem(0, 0.65)), aliased);

        server.enqueue(
                StubResponse.okJson(
                        """
                        [{"index":0,"score":0.23},{"index":1,"score":0.88}]
                        """));
        List<RerankItem> tei = client.rerank("q", List.of("doc0", "doc1"), 2);
        assertEquals(List.of(new RerankItem(1, 0.88), new RerankItem(0, 0.23)), tei);
    }

    @Test
    void retriesOnceOn429And500ThenSucceeds() {
        RerankProperties props =
                TestProperties.rerank()
                        .baseUrl(server.url("/v1"))
                        .maxRetries(1)
                        .timeoutSeconds(5.0)
                        .scoreNormalization(RerankProperties.ScoreNormalization.NONE)
                        .build();
        RemoteRerankClient client = new RemoteRerankClient(props, okHttpClient, meterRegistryProvider);

        server.enqueue(StubResponse.status(429, "{\"error\":\"rate limit\"}"));
        server.enqueue(
                StubResponse.okJson(
                        """
                        {"results":[{"index":0,"relevance_score":0.75}]}
                        """));

        List<RerankItem> after429 = client.rerank("q", List.of("doc"), 1);
        assertEquals(List.of(new RerankItem(0, 0.75)), after429);
        assertEquals(2, server.getRequestCount());

        server.enqueue(StubResponse.status(500, "{\"error\":\"internal\"}"));
        server.enqueue(
                StubResponse.okJson(
                        """
                        {"results":[{"index":0,"relevance_score":0.81}]}
                        """));

        List<RerankItem> after500 = client.rerank("q", List.of("doc"), 1);
        assertEquals(List.of(new RerankItem(0, 0.81)), after500);
        assertEquals(4, server.getRequestCount());

        Timer successTimer =
                meterRegistry
                        .find("athena.knowledge.rerank.client.duration")
                        .tag("outcome", "success")
                        .timer();
        assertTrue(successTimer != null && successTimer.count() == 2L);
        Counter upstreamRetries =
                meterRegistry
                        .find("athena.knowledge.rerank.client.retries")
                        .tag("code", "rerank_upstream_error")
                        .counter();
        assertTrue(upstreamRetries != null && upstreamRetries.count() == 2.0);
    }

    @Test
    void doesNotRetryOn400OrFollow302Redirect() {
        RerankProperties props =
                TestProperties.rerank()
                        .baseUrl(server.url("/v1"))
                        .apiKey("sk-secret")
                        .maxRetries(1)
                        .build();
        RemoteRerankClient client = new RemoteRerankClient(props, okHttpClient, meterRegistryProvider);

        server.enqueue(StubResponse.status(400, "{\"error\":\"bad request\"}"));
        RerankException badReq =
                assertThrows(RerankException.class, () -> client.rerank("q", List.of("doc"), 1));
        assertEquals("rerank_upstream_rejected", badReq.getCode());
        assertFalse(badReq.isRetryable());
        assertEquals(1, server.getRequestCount());

        server.enqueue(StubResponse.redirect(302, server.url("/redirected")));
        server.enqueue(
                StubResponse.okJson(
                        """
                        {"results":[{"index":0,"relevance_score":0.9}]}
                        """));
        RerankException redirectEx =
                assertThrows(RerankException.class, () -> client.rerank("q", List.of("doc"), 1));
        assertEquals("rerank_upstream_rejected", redirectEx.getCode());
        assertFalse(redirectEx.isRetryable());
        assertEquals(2, server.getRequestCount());
    }

    @Test
    void enforcesTotalTimeoutBudgetAndSkipsRetryWhenBudgetExhausted() {
        RerankProperties props =
                TestProperties.rerank()
                        .baseUrl(server.url("/v1"))
                        .apiKey("sk-secret")
                        .timeoutSeconds(0.25)
                        .maxRetries(1)
                        .build();
        RemoteRerankClient client = new RemoteRerankClient(props, okHttpClient, meterRegistryProvider);

        server.enqueue(
                StubResponse.delayedOkJson(
                        """
                        {"results":[{"index":0,"relevance_score":0.9}]}
                        """,
                        400));
        // 若错误发起第二次重试将命中该响应；断言总预算耗尽时只发起 1 次请求
        server.enqueue(
                StubResponse.okJson(
                        """
                        {"results":[{"index":0,"relevance_score":0.9}]}
                        """));

        long startNanos = System.nanoTime();
        RerankException ex =
                assertThrows(RerankException.class, () -> client.rerank("q", List.of("doc"), 1));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        assertEquals("rerank_upstream_unavailable", ex.getCode());
        assertTrue(ex.isRetryable());
        assertEquals(1, server.getRequestCount());
        assertTrue(elapsedMs < 600, "Total rerank duration exceeded budget: " + elapsedMs + "ms");
        assertFalse(ex.getMessage().contains("sk-secret"));
        Timer errorTimer =
                meterRegistry
                        .find("athena.knowledge.rerank.client.duration")
                        .tag("outcome", "error")
                        .timer();
        assertTrue(errorTimer != null && errorTimer.count() == 1L);
    }

    @Test
    void rejectsInvalidPayloadsAndNeverLeaksSecret() {
        RerankProperties props =
                TestProperties.rerank()
                        .baseUrl(server.url("/v1"))
                        .apiKey("sk-secret-key")
                        .build();
        RemoteRerankClient client = new RemoteRerankClient(props, okHttpClient, meterRegistryProvider);

        server.enqueue(
                StubResponse.okJson(
                        """
                        {"results":[{"index":3,"relevance_score":0.9}]}
                        """));
        RerankException outOfBounds =
                assertThrows(
                        RerankException.class,
                        () -> client.rerank("q", List.of("doc0", "doc1"), 2));
        assertEquals("rerank_index_invalid", outOfBounds.getCode());
        assertFalse(outOfBounds.isRetryable());

        server.enqueue(
                StubResponse.okJson(
                        """
                        {"results":[{"index":0,"relevance_score":0.9},{"index":0,"relevance_score":0.8}]}
                        """));
        RerankException dupIndex =
                assertThrows(
                        RerankException.class,
                        () -> client.rerank("q", List.of("doc0", "doc1"), 2));
        assertEquals("rerank_index_invalid", dupIndex.getCode());

        server.enqueue(
                StubResponse.okJson(
                        """
                        {"results":[{"index":0,"relevance_score":"invalid"}]}
                        """));
        RerankException badScore =
                assertThrows(RerankException.class, () -> client.rerank("q", List.of("doc0"), 1));
        assertEquals("rerank_score_invalid", badScore.getCode());

        server.enqueue(StubResponse.okJson("{not-json"));
        RerankException badJson =
                assertThrows(RerankException.class, () -> client.rerank("q", List.of("doc0"), 1));
        assertEquals("rerank_response_invalid_json", badJson.getCode());
        assertFalse(badJson.getMessage().contains("sk-secret-key"));
    }

    @Test
    void rerankAppliesSigmoidNormalizationWhenConfigured() {
        RerankProperties props =
                TestProperties.rerank()
                        .baseUrl(server.url("/v1"))
                        .scoreNormalization(RerankProperties.ScoreNormalization.SIGMOID)
                        .build();

        server.enqueue(
                StubResponse.okJson(
                        """
                        {
                          "results": [
                            {"index": 0, "relevance_score": -7.67},
                            {"index": 1, "relevance_score": 0.0},
                            {"index": 2, "relevance_score": 1.5},
                            {"index": 3, "relevance_score": 6.75}
                          ]
                        }
                        """));

        RemoteRerankClient client = new RemoteRerankClient(props, okHttpClient, meterRegistryProvider);
        List<RerankItem> items = client.rerank("q", List.of("a", "b", "c", "d"), 4);

        assertEquals(RerankProperties.ScoreNormalization.SIGMOID, client.getScoreNormalization());
        assertEquals(4, items.size());
        assertEquals(3, items.get(0).index());
        assertEquals(1.0 / (1.0 + Math.exp(-6.75)), items.get(0).relevanceScore(), 1e-9);
        assertEquals(2, items.get(1).index());
        assertEquals(1.0 / (1.0 + Math.exp(-1.5)), items.get(1).relevanceScore(), 1e-9);
        assertEquals(1, items.get(2).index());
        assertEquals(0.5, items.get(2).relevanceScore(), 1e-9);
        assertEquals(0, items.get(3).index());
        assertEquals(1.0 / (1.0 + Math.exp(7.67)), items.get(3).relevanceScore(), 1e-9);
    }

    @Test
    void rerankPreservesRawNegativeScoresWhenNormalizationNone() {
        RerankProperties props =
                TestProperties.rerank()
                        .baseUrl(server.url("/v1"))
                        .scoreNormalization(RerankProperties.ScoreNormalization.NONE)
                        .build();

        server.enqueue(
                StubResponse.okJson(
                        """
                        {
                          "results": [
                            {"index": 0, "relevance_score": -7.67},
                            {"index": 1, "relevance_score": 4.25}
                          ]
                        }
                        """));

        RemoteRerankClient client = new RemoteRerankClient(props, okHttpClient, meterRegistryProvider);
        List<RerankItem> items = client.rerank("q", List.of("a", "b"), 2);

        assertEquals(RerankProperties.ScoreNormalization.NONE, client.getScoreNormalization());
        assertEquals(2, items.size());
        assertEquals(new RerankItem(1, 4.25), items.get(0));
        assertEquals(new RerankItem(0, -7.67), items.get(1));
    }
}
