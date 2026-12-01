package com.athena.knowledge.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.config.AthenaProperties.EmbeddingProperties;
import com.athena.knowledge.client.RemoteEmbeddingClient.EmbeddingException;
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
 * RemoteEmbeddingClient 单元测试：验证分批调用、send_dimensions 开关、向量维度校验与禁止重定向。
 */
class RemoteEmbeddingClientTest {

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
    void embedBatchesRequestsAndReordersByIndex() throws Exception {
        EmbeddingProperties props = new EmbeddingProperties();
        props.setBaseUrl(server.url("/v1").toString());
        props.setApiKey("sk-test");
        props.setModel("BAAI/bge-m3");
        props.setDimensions(3);
        props.setBatchSize(2);
        props.setSendDimensions(true);

        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/json")
                        .setBody(
                                """
                                {"data":[
                                  {"index":1,"embedding":[0.2,0.3,0.4]},
                                  {"index":0,"embedding":[0.1,0.2,0.3]}
                                ]}
                                """));
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/json")
                        .setBody(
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

        RecordedRequest req1 = server.takeRequest();
        RecordedRequest req2 = server.takeRequest();
        assertEquals("/v1/embeddings", req1.getPath());
        assertEquals("Bearer sk-test", req1.getHeader("Authorization"));
        assertEquals("Bearer sk-test", req2.getHeader("Authorization"));
    }

    @Test
    void dimensionMismatchThrowsEmbeddingException() {
        EmbeddingProperties props = new EmbeddingProperties();
        props.setBaseUrl(server.url("/v1").toString());
        props.setDimensions(4);
        props.setSendDimensions(false);

        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/json")
                        .setBody("""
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
        EmbeddingProperties props = new EmbeddingProperties();
        props.setBaseUrl(server.url("/v1").toString());
        props.setApiKey("sk-secret");
        props.setDimensions(3);

        server.enqueue(
                new MockResponse()
                        .setResponseCode(302)
                        .addHeader("Location", server.url("/redirected").toString()));
        // 若错误跟随重定向将命中此 200 响应；断言仅发起 1 次请求并立即拒绝
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setBody("{\"data\":[{\"index\":0,\"embedding\":[0.1,0.2,0.3]}]}"));

        RemoteEmbeddingClient client = new RemoteEmbeddingClient(props, okHttpClient);
        EmbeddingException ex =
                assertThrows(EmbeddingException.class, () -> client.embed(List.of("hello")));
        assertEquals("embedding_upstream_rejected", ex.getCode());
        assertFalse(ex.isRetryable());
        assertEquals(1, server.getRequestCount());
    }

    @Test
    void maps429_500AndTimeoutToRetryableEmbeddingExceptions() {
        EmbeddingProperties props = new EmbeddingProperties();
        props.setBaseUrl(server.url("/v1").toString());
        props.setDimensions(3);
        props.setTimeoutSeconds(0.2);

        RemoteEmbeddingClient client = new RemoteEmbeddingClient(props, okHttpClient);

        // 1. 429 限流 -> embedding_upstream_error (retryable = true)
        server.enqueue(new MockResponse().setResponseCode(429).setBody("{\"error\":\"rate limit\"}"));
        EmbeddingException rateEx =
                assertThrows(EmbeddingException.class, () -> client.embed(List.of("a")));
        assertEquals("embedding_upstream_error", rateEx.getCode());
        assertTrue(rateEx.isRetryable());

        // 2. 500 服务端错误 -> embedding_upstream_error (retryable = true)
        server.enqueue(new MockResponse().setResponseCode(500).setBody("{\"error\":\"internal\"}"));
        EmbeddingException err500Ex =
                assertThrows(EmbeddingException.class, () -> client.embed(List.of("b")));
        assertEquals("embedding_upstream_error", err500Ex.getCode());
        assertTrue(err500Ex.isRetryable());

        // 3. 超时（延迟 800ms > timeoutSeconds=0.2s）-> embedding_upstream_unavailable (retryable = true)
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setHeadersDelay(800, TimeUnit.MILLISECONDS)
                        .setBody("{\"data\":[{\"index\":0,\"embedding\":[0.1,0.2,0.3]}]}"));
        EmbeddingException timeoutEx =
                assertThrows(EmbeddingException.class, () -> client.embed(List.of("c")));
        assertEquals("embedding_upstream_unavailable", timeoutEx.getCode());
        assertTrue(timeoutEx.isRetryable());
    }
}
