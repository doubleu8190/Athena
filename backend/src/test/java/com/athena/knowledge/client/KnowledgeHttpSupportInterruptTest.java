package com.athena.knowledge.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.config.TestProperties;
import com.athena.config.properties.EmbeddingProperties;
import com.athena.config.properties.RerankProperties;
import com.athena.knowledge.client.LocalHttpTestServer.StubResponse;
import com.athena.knowledge.client.RemoteEmbeddingClient.EmbeddingException;
import com.athena.knowledge.client.RemoteRerankClient.RerankException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;

class KnowledgeHttpSupportInterruptTest {

    @Test
    void interruptDuringSlowEmbeddingCancelsRequestAndRestoresInterruptFlag() throws Exception {
        try (LocalHttpTestServer server = new LocalHttpTestServer()) {
            OkHttpClient http = new OkHttpClient.Builder().build();
            try {
                server.enqueue(StubResponse.delayedOkJson(
                        "{\"data\":[{\"index\":0,\"embedding\":[0.1,0.2,0.3]}]}", 10_000));
                EmbeddingProperties props = TestProperties.embedding()
                        .baseUrl(server.url("/v1"))
                        .dimensions(3)
                        .timeoutSeconds(30.0)
                        .build();
                RemoteEmbeddingClient client = new RemoteEmbeddingClient(props, http);

                CompletableFuture<Throwable> failure = new CompletableFuture<>();
                AtomicBoolean interruptFlagAfterFailure = new AtomicBoolean();
                AtomicReference<Long> elapsedMs = new AtomicReference<>();
                Thread caller = Thread.ofVirtual().name("embed-interrupt-test").start(() -> {
                    long startedAt = System.nanoTime();
                    try {
                        client.embed(List.of("slow"));
                        failure.complete(null);
                    } catch (Throwable t) {
                        interruptFlagAfterFailure.set(Thread.currentThread().isInterrupted());
                        failure.complete(t);
                    } finally {
                        elapsedMs.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt));
                    }
                });
                server.takeRequest();
                caller.interrupt();
                Throwable thrown = failure.get(2, TimeUnit.SECONDS);

                EmbeddingException ex = assertInstanceOf(EmbeddingException.class, thrown);
                assertEquals("embedding_request_interrupted", ex.getCode());
                assertTrue(ex.isRetryable());
                assertTrue(interruptFlagAfterFailure.get());
                assertTrue(elapsedMs.get() < 1_000L, "elapsedMs=" + elapsedMs.get());
            } finally {
                http.dispatcher().executorService().shutdown();
                http.connectionPool().evictAll();
            }
        }
    }

    @Test
    void alreadyInterruptedCallerFailsWithoutSendingRequest() throws Exception {
        try (LocalHttpTestServer server = new LocalHttpTestServer()) {
            OkHttpClient http = new OkHttpClient.Builder().build();
            try {
                EmbeddingProperties props = TestProperties.embedding()
                        .baseUrl(server.url("/v1"))
                        .dimensions(3)
                        .timeoutSeconds(30.0)
                        .build();
                RemoteEmbeddingClient client = new RemoteEmbeddingClient(props, http);

                AtomicReference<Throwable> failure = new AtomicReference<>();
                AtomicBoolean interruptFlagAfterFailure = new AtomicBoolean();
                Thread caller = Thread.ofVirtual().start(() -> {
                    Thread.currentThread().interrupt();
                    try {
                        client.embed(List.of("pre-interrupted"));
                    } catch (Throwable t) {
                        interruptFlagAfterFailure.set(Thread.currentThread().isInterrupted());
                        failure.set(t);
                    }
                });
                caller.join(2_000L);

                assertFalse(caller.isAlive());
                EmbeddingException ex = assertInstanceOf(EmbeddingException.class, failure.get());
                assertEquals("embedding_request_interrupted", ex.getCode());
                assertTrue(interruptFlagAfterFailure.get());
                assertEquals(0, server.getRequestCount());
            } finally {
                http.dispatcher().executorService().shutdown();
                http.connectionPool().evictAll();
            }
        }
    }

    @Test
    void interruptDuringSlowRerankReturnsNonRetryableInterruptedErrorWithoutRetrying() throws Exception {
        try (LocalHttpTestServer server = new LocalHttpTestServer()) {
            OkHttpClient http = new OkHttpClient.Builder().build();
            try {
                server.enqueue(StubResponse.delayedOkJson(
                        "{\"results\":[{\"index\":0,\"relevance_score\":0.9}]}", 10_000));
                server.enqueue(StubResponse.okJson(
                        "{\"results\":[{\"index\":0,\"relevance_score\":0.9}]}"));
                RerankProperties props = TestProperties.rerank()
                        .baseUrl(server.url("/v1"))
                        .timeoutSeconds(30.0)
                        .maxRetries(2)
                        .build();
                RemoteRerankClient client =
                        new RemoteRerankClient(
                                props,
                                http,
                                new org.springframework.beans.factory.support.StaticListableBeanFactory()
                                        .getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class));

                CompletableFuture<Throwable> failure = new CompletableFuture<>();
                AtomicReference<Long> elapsedMs = new AtomicReference<>();
                Thread caller = Thread.ofVirtual().name("rerank-interrupt-test").start(() -> {
                    long startedAt = System.nanoTime();
                    try {
                        client.rerank("q", List.of("doc"), 1);
                        failure.complete(null);
                    } catch (Throwable t) {
                        failure.complete(t);
                    } finally {
                        elapsedMs.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt));
                    }
                });
                server.takeRequest();
                caller.interrupt();
                Throwable thrown = failure.get(2, TimeUnit.SECONDS);

                RerankException ex = assertInstanceOf(RerankException.class, thrown);
                assertEquals("rerank_request_interrupted", ex.getCode());
                assertFalse(ex.isRetryable());
                assertTrue(elapsedMs.get() < 1_000L, "elapsedMs=" + elapsedMs.get());
                assertEquals(1, server.getRequestCount());
            } finally {
                http.dispatcher().executorService().shutdown();
                http.connectionPool().evictAll();
            }
        }
    }
}
