package com.athena.knowledge.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.config.AthenaProperties.RerankProperties;
import com.athena.config.JacksonConfig;
import com.athena.knowledge.client.RemoteRerankClient.RerankException;
import com.athena.knowledge.client.RemoteRerankClient.RerankItem;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.concurrent.TimeUnit;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * RemoteRerankClient 单元测试：验证标准 /rerank 请求契约、多格式解析、有限重试、总超时预算与安全限制。
 */
class RemoteRerankClientTest {

    private MockWebServer server;
    private OkHttpClient okHttpClient;

    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        okHttpClient = new OkHttpClient.Builder().build();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (okHttpClient != null) {
            okHttpClient.dispatcher().executorService().shutdown();
            okHttpClient.connectionPool().evictAll();
        }
        if (server != null) {
            server.shutdown();
        }
    }

    @Test
    void rerankParsesStandardResultsSortsByScoreAndSendsExpectedPayload() throws Exception {
        RerankProperties props = new RerankProperties();
        props.setBaseUrl(server.url("/v1").toString());
        props.setApiKey("sk-rerank-secret");
        props.setModel("BAAI/bge-reranker-v2-m3");

        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/json")
                        .setBody(
                                """
                                {
                                  "results": [
                                    {"index": 0, "relevance_score": 0.42},
                                    {"index": 1, "relevance_score": 0.91}
                                  ]
                                }
                                """));

        RemoteRerankClient client = new RemoteRerankClient(props, okHttpClient);
        List<RerankItem> items =
                client.rerank("差旅住宿标准", List.of("片段A", "片段B"), 5);

        assertEquals(2, items.size());
        assertEquals(new RerankItem(1, 0.91), items.get(0));
        assertEquals(new RerankItem(0, 0.42), items.get(1));

        RecordedRequest req = server.takeRequest();
        assertEquals("/v1/rerank", req.getPath());
        assertEquals("Bearer sk-rerank-secret", req.getHeader("Authorization"));

        JsonNode reqBody = JacksonConfig.sharedJsonMapper().readTree(req.getBody().readUtf8());
        assertEquals("BAAI/bge-reranker-v2-m3", reqBody.get("model").asText());
        assertEquals("差旅住宿标准", reqBody.get("query").asText());
        assertEquals(2, reqBody.get("top_n").asInt());
        assertFalse(reqBody.get("return_documents").asBoolean());
        assertEquals(2, reqBody.get("documents").size());
    }

    @Test
    void doesNotDuplicateRerankSuffixWhenAlreadyPresentInBaseUrl() throws Exception {
        RerankProperties props = new RerankProperties();
        props.setBaseUrl(server.url("/api/v1/rerank/").toString());

        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/json")
                        .setBody("""
                                {"results":[{"index":0,"relevance_score":0.8}]}
                                """));

        RemoteRerankClient client = new RemoteRerankClient(props, okHttpClient);
        List<RerankItem> items = client.rerank("q", List.of("doc"), 1);

        assertEquals(1, items.size());
        RecordedRequest req = server.takeRequest();
        assertEquals("/api/v1/rerank", req.getPath());
    }

    @Test
    void supportsScoreAliasAndTopLevelArrayResponse() {
        RerankProperties props = new RerankProperties();
        props.setBaseUrl(server.url("/v1").toString());
        RemoteRerankClient client = new RemoteRerankClient(props, okHttpClient);

        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody("""
                                {"results":[{"index":0,"score":0.65}]}
                                """));
        List<RerankItem> aliased = client.rerank("q", List.of("doc0"), 1);
        assertEquals(List.of(new RerankItem(0, 0.65)), aliased);

        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody("""
                                [{"index":0,"score":0.23},{"index":1,"score":0.88}]
                                """));
        List<RerankItem> tei = client.rerank("q", List.of("doc0", "doc1"), 2);
        assertEquals(List.of(new RerankItem(1, 0.88), new RerankItem(0, 0.23)), tei);
    }

    @Test
    void retriesOnceOn429And500ThenSucceeds() {
        RerankProperties props = new RerankProperties();
        props.setBaseUrl(server.url("/v1").toString());
        props.setMaxRetries(1);
        props.setTimeoutSeconds(5.0);
        RemoteRerankClient client = new RemoteRerankClient(props, okHttpClient);

        server.enqueue(new MockResponse().setResponseCode(429).setBody("{\"error\":\"rate limit\"}"));
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody("""
                                {"results":[{"index":0,"relevance_score":0.75}]}
                                """));

        List<RerankItem> after429 = client.rerank("q", List.of("doc"), 1);
        assertEquals(List.of(new RerankItem(0, 0.75)), after429);
        assertEquals(2, server.getRequestCount());

        server.enqueue(new MockResponse().setResponseCode(500).setBody("{\"error\":\"internal\"}"));
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody("""
                                {"results":[{"index":0,"relevance_score":0.81}]}
                                """));

        List<RerankItem> after500 = client.rerank("q", List.of("doc"), 1);
        assertEquals(List.of(new RerankItem(0, 0.81)), after500);
        assertEquals(4, server.getRequestCount());
    }

    @Test
    void doesNotRetryOn400OrFollow302Redirect() {
        RerankProperties props = new RerankProperties();
        props.setBaseUrl(server.url("/v1").toString());
        props.setApiKey("sk-secret");
        props.setMaxRetries(1);
        RemoteRerankClient client = new RemoteRerankClient(props, okHttpClient);

        server.enqueue(new MockResponse().setResponseCode(400).setBody("{\"error\":\"bad request\"}"));
        RerankException badReq =
                assertThrows(RerankException.class, () -> client.rerank("q", List.of("doc"), 1));
        assertEquals("rerank_upstream_rejected", badReq.getCode());
        assertFalse(badReq.isRetryable());
        assertEquals(1, server.getRequestCount());

        server.enqueue(
                new MockResponse()
                        .setResponseCode(302)
                        .addHeader("Location", server.url("/redirected").toString()));
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody("""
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
        RerankProperties props = new RerankProperties();
        props.setBaseUrl(server.url("/v1").toString());
        props.setApiKey("sk-secret");
        props.setTimeoutSeconds(0.25);
        props.setMaxRetries(1);
        RemoteRerankClient client = new RemoteRerankClient(props, okHttpClient);

        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setHeadersDelay(400, TimeUnit.MILLISECONDS)
                        .setBody("""
                                {"results":[{"index":0,"relevance_score":0.9}]}
                                """));
        // 若错误发起第二次重试将命中该响应；断言总预算耗尽时只发起 1 次请求
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody("""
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
    }

    @Test
    void rejectsInvalidPayloadsAndNeverLeaksSecret() {
        RerankProperties props = new RerankProperties();
        props.setBaseUrl(server.url("/v1").toString());
        props.setApiKey("sk-secret-key");
        RemoteRerankClient client = new RemoteRerankClient(props, okHttpClient);

        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody("""
                                {"results":[{"index":3,"relevance_score":0.9}]}
                                """));
        RerankException outOfBounds =
                assertThrows(
                        RerankException.class,
                        () -> client.rerank("q", List.of("doc0", "doc1"), 2));
        assertEquals("rerank_index_invalid", outOfBounds.getCode());
        assertFalse(outOfBounds.isRetryable());

        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody("""
                                {"results":[{"index":0,"relevance_score":0.9},{"index":0,"relevance_score":0.8}]}
                                """));
        RerankException dupIndex =
                assertThrows(
                        RerankException.class,
                        () -> client.rerank("q", List.of("doc0", "doc1"), 2));
        assertEquals("rerank_index_invalid", dupIndex.getCode());

        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody("""
                                {"results":[{"index":0,"relevance_score":"invalid"}]}
                                """));
        RerankException badScore =
                assertThrows(RerankException.class, () -> client.rerank("q", List.of("doc0"), 1));
        assertEquals("rerank_score_invalid", badScore.getCode());

        server.enqueue(new MockResponse().setResponseCode(200).setBody("{not-json"));
        RerankException badJson =
                assertThrows(RerankException.class, () -> client.rerank("q", List.of("doc0"), 1));
        assertEquals("rerank_response_invalid_json", badJson.getCode());
        assertFalse(badJson.getMessage().contains("sk-secret-key"));
    }
}
