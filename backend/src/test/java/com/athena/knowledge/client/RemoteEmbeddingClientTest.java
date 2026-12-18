package com.athena.knowledge.client;


import com.athena.config.TestProperties;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.config.properties.EmbeddingProperties;
import com.athena.knowledge.client.LocalHttpTestServer.CapturedRequest;
import com.athena.knowledge.client.LocalHttpTestServer.StubResponse;
import com.athena.knowledge.client.RemoteEmbeddingClient.EmbeddingException;
import java.util.List;
import java.util.concurrent.TimeUnit;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * RemoteEmbeddingClient 单元测试：验证分批调用、send_dimensions 开关、向量维度校验与禁止重定向。
 */
class RemoteEmbeddingClientTest {

    private LocalHttpTestServer server;
    private OkHttpClient okHttpClient;

    @BeforeEach
    void setUp() throws Exception {
        server = new LocalHttpTestServer();
        okHttpClient = new OkHttpClient.Builder().build();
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
    void embedBatchesRequestsAndReordersByIndex() throws Exception {
        EmbeddingProperties props =
                TestProperties.embedding()
                        .baseUrl(server.url("/v1"))
                        .apiKey("sk-test")
                        .model("BAAI/bge-m3")
                        .dimensions(3)
                        .batchSize(2)
                        .sendDimensions(true)
                        .build();

        server.enqueue(
                StubResponse.okJson(
                        """
                        {"data":[
                          {"index":1,"embedding":[0.2,0.3,0.4]},
                          {"index":0,"embedding":[0.1,0.2,0.3]}
                        ]}
                        """));
        server.enqueue(
                StubResponse.okJson(
                        """
                        {"data":[
                          {"index":0,"embedding":[0.5,0.6,0.7]}
                        ]}
                        """));

        RemoteEmbeddingClient client = new RemoteEmbeddingClient(props, okHttpClient);
        List<float[]> vectors = client.embed(List.of("first", "second", "third"));

        assertEquals(3, vectors.size());
        assertEquals(0.1f, vectors.get(0)[0], 1e-6f);
        assertEquals(0.2f, vectors.get(1)[0], 1e-6f);
        assertEquals(0.5f, vectors.get(2)[0], 1e-6f);
        assertEquals("openai_compatible:BAAI/bge-m3:3", client.profileId());
        assertEquals(2, server.getRequestCount());

        CapturedRequest req1 = server.takeRequest();
        CapturedRequest req2 = server.takeRequest();
        assertEquals("/v1/embeddings", req1.path());
        assertEquals("Bearer sk-test", req1.header("Authorization"));
        assertEquals("Bearer sk-test", req2.header("Authorization"));
    }

    @Test
    void dimensionMismatchThrowsEmbeddingException() {
        EmbeddingProperties props =
                TestProperties.embedding()
                        .baseUrl(server.url("/v1"))
                        .dimensions(4)
                        .sendDimensions(false)
                        .build();

        server.enqueue(
                StubResponse.okJson(
                        """
                        {"data":[{"index":0,"embedding":[0.1,0.2]}]}
                        """));

        RemoteEmbeddingClient client = new RemoteEmbeddingClient(props, okHttpClient);
        EmbeddingException ex =
                assertThrows(EmbeddingException.class, () -> client.embed(List.of("hello")));
        assertEquals("embedding_dimensions_mismatch", ex.getCode());
        assertFalse(ex.isRetryable());
    }

    @Test
    void doesNotFollow302RedirectAndThrowsEmbeddingUpstreamRejected() {
        EmbeddingProperties props =
                TestProperties.embedding()
                        .baseUrl(server.url("/v1"))
                        .apiKey("sk-secret")
                        .dimensions(3)
                        .build();

        server.enqueue(StubResponse.redirect(302, server.url("/redirected")));
        // 若错误跟随重定向将命中此 200 响应；断言仅发起 1 次请求并立即拒绝
        server.enqueue(
                StubResponse.okJson("{\"data\":[{\"index\":0,\"embedding\":[0.1,0.2,0.3]}]}"));

        RemoteEmbeddingClient client = new RemoteEmbeddingClient(props, okHttpClient);
        EmbeddingException ex =
                assertThrows(EmbeddingException.class, () -> client.embed(List.of("hello")));
        assertEquals("embedding_upstream_rejected", ex.getCode());
        assertFalse(ex.isRetryable());
        assertEquals(1, server.getRequestCount());
    }

    @Test
    void maps429_500AndTimeoutToRetryableEmbeddingExceptions() {
        EmbeddingProperties props =
                TestProperties.embedding()
                        .baseUrl(server.url("/v1"))
                        .dimensions(3)
                        .timeoutSeconds(0.2)
                        .build();

        RemoteEmbeddingClient client = new RemoteEmbeddingClient(props, okHttpClient);

        // 1. 429 限流 -> embedding_upstream_error (retryable = true)
        server.enqueue(StubResponse.status(429, "{\"error\":\"rate limit\"}"));
        EmbeddingException rateEx =
                assertThrows(EmbeddingException.class, () -> client.embed(List.of("a")));
        assertEquals("embedding_upstream_error", rateEx.getCode());
        assertTrue(rateEx.isRetryable());

        // 2. 500 服务端错误 -> embedding_upstream_error (retryable = true)
        server.enqueue(StubResponse.status(500, "{\"error\":\"internal\"}"));
        EmbeddingException err500Ex =
                assertThrows(EmbeddingException.class, () -> client.embed(List.of("b")));
        assertEquals("embedding_upstream_error", err500Ex.getCode());
        assertTrue(err500Ex.isRetryable());

        // 3. 超时（延迟 800ms > timeoutSeconds=0.2s）-> embedding_upstream_unavailable (retryable = true)
        server.enqueue(
                StubResponse.delayedOkJson(
                        "{\"data\":[{\"index\":0,\"embedding\":[0.1,0.2,0.3]}]}", 800));
        EmbeddingException timeoutEx =
                assertThrows(EmbeddingException.class, () -> client.embed(List.of("c")));
        assertEquals("embedding_upstream_unavailable", timeoutEx.getCode());
        assertTrue(timeoutEx.isRetryable());
    }

    @Test
    void embedHonorsCallerTimeoutBudgetBelowConfiguredTimeout() {
        EmbeddingProperties props =
                TestProperties.embedding()
                        .baseUrl(server.url("/v1"))
                        .dimensions(3)
                        .timeoutSeconds(5.0)
                        .build();
        RemoteEmbeddingClient client = new RemoteEmbeddingClient(props, okHttpClient);
        server.enqueue(
                StubResponse.delayedOkJson(
                        "{\"data\":[{\"index\":0,\"embedding\":[0.1,0.2,0.3]}]}", 1_000));

        long startedAt = System.nanoTime();
        EmbeddingException ex = assertThrows(
                EmbeddingException.class, () -> client.embed(List.of("slow"), 150L));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);

        assertEquals("embedding_upstream_unavailable", ex.getCode());
        assertTrue(ex.isRetryable());
        assertTrue(elapsedMs < 900L, "elapsed=" + elapsedMs);
    }
}
