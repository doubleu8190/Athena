package com.athena.memory.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.config.TestProperties;
import com.athena.config.properties.EmbeddingProperties;
import com.athena.config.properties.QdrantProperties;
import com.athena.knowledge.client.RemoteEmbeddingClient;
import com.athena.knowledge.pipeline.ChineseTokenizer;
import com.athena.memory.client.MemoryQdrantClient;
import com.athena.memory.client.MemoryQdrantClient.RankedMemoryPoint;
import com.athena.memory.service.MemoryIndexService.SearchCandidatesResult;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;

class MemorySearchEmbeddingTimeoutTest {

    @Test
    void slowHttpEmbeddingTimeoutFreesConcurrencySlot() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/v1/embeddings", exchange -> handle(exchange, requests));
        server.start();
        OkHttpClient http = new OkHttpClient.Builder().build();
        try {
            EmbeddingProperties props = TestProperties.embedding()
                    .baseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1")
                    .dimensions(3)
                    .timeoutSeconds(30.0)
                    .build();
            RemoteEmbeddingClient embedding = new RemoteEmbeddingClient(props, http);
            MemoryIndexService service = new MemoryIndexService(
                    new StubQdrant(),
                    embedding,
                    new ChineseTokenizer(),
                    1,
                    1,
                    4);
            try {
                SearchCandidatesResult first = service.searchCandidates(
                        "u1", null, null, null, null, "slow", 5, 200L);
                assertTrue(first.degraded());

                SearchCandidatesResult second = service.searchCandidates(
                        "u1", null, null, null, null, "fast", 5, 2_000L);
                assertFalse(second.degraded());
                assertTrue(requests.get() >= 2);
            } finally {
                service.shutdown();
            }
        } finally {
            http.dispatcher().executorService().shutdown();
            http.connectionPool().evictAll();
            server.stop(0);
        }
    }

    private static void handle(HttpExchange exchange, AtomicInteger requests) throws IOException {
        int seq = requests.incrementAndGet();
        exchange.getRequestBody().readAllBytes();
        if (seq == 1) {
            try {
                Thread.sleep(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        byte[] body = "{\"data\":[{\"index\":0,\"embedding\":[0.1,0.2,0.3]}]}"
                .getBytes(StandardCharsets.UTF_8);
        try {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        } catch (IOException ignored) {
            // 首个请求超时后客户端已关闭连接
        } finally {
            exchange.close();
        }
    }

    private static final class StubQdrant extends MemoryQdrantClient {
        StubQdrant() {
            super(QdrantProperties.defaults(), EmbeddingProperties.defaults(), new OkHttpClient());
        }

        @Override
        public List<RankedMemoryPoint> hybridSearch(
                String userId,
                String projectId,
                String scopeFilter,
                String category,
                Boolean pinnedFilter,
                String keywords,
                float[] vector,
                int limit,
                long timeoutMs) {
            return List.of();
        }
    }
}
