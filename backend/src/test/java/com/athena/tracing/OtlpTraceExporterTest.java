package com.athena.tracing;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.tracing.OtlpTraceExporter.SpanRecord;
import com.athena.tracing.OtlpTraceExporter.TraceParent;
import com.athena.config.properties.OtlpTracingProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.lang.Nullable;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

class OtlpTraceExporterTest {

    @Test
    void parsesValidTraceparentAndRejectsInvalidOnes() {
        String valid = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
        TraceParent parsed = OtlpTraceExporter.parseTraceparent(valid).orElseThrow();
        assertThat(parsed.traceId()).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
        assertThat(parsed.spanId()).isEqualTo("00f067aa0ba902b7");
        assertThat(parsed.flags()).isEqualTo("01");

        assertThat(OtlpTraceExporter.parseTraceparent("invalid")).isEmpty();
        assertThat(
                        OtlpTraceExporter.parseTraceparent(
                                "ff-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"))
                .isEmpty();
        assertThat(
                        OtlpTraceExporter.parseTraceparent(
                                "FF-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"))
                .isEmpty();
        assertThat(
                        OtlpTraceExporter.parseTraceparent(
                                "00-00000000000000000000000000000000-00f067aa0ba902b7-01"))
                .isEmpty();
        assertThat(
                        OtlpTraceExporter.parseTraceparent(
                                "00-4bf92f3577b34da6a3ce929d0e0e4736-0000000000000000-01"))
                .isEmpty();
    }

    @Test
    void redactsAuthorizationHeaderInPropertiesToString() {
        OtlpTracingProperties withAuth =
                new OtlpTracingProperties(
                        true,
                        "http://localhost:3000/api/public/otel/v1/traces",
                        "Basic secret-token",
                        "athena-backend",
                        3000,
                        32);
        assertThat(withAuth.toString()).doesNotContain("secret-token").contains("[REDACTED]");
        assertThat(OtlpTracingProperties.defaults().toString()).contains("authorizationHeader=null");
    }

    @Test
    void exportsSpansOverHttpWithAuthorizationHeaderAndStatusMessage() throws Exception {
        AtomicReference<String> receivedAuth = new AtomicReference<>();
        AtomicReference<String> receivedBody = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/api/public/otel/v1/traces",
                exchange -> {
                    receivedAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                    receivedBody.set(
                            new String(
                                    exchange.getRequestBody().readAllBytes(),
                                    StandardCharsets.UTF_8));
                    exchange.sendResponseHeaders(200, -1);
                    exchange.close();
                    latch.countDown();
                });
        server.start();
        try {
            int port = server.getAddress().getPort();
            OtlpTracingProperties props =
                    new OtlpTracingProperties(
                            true,
                            "http://127.0.0.1:" + port + "/api/public/otel/v1/traces",
                            "Basic dGVzdDp0ZXN0",
                            "athena-backend-test",
                            3000,
                            16);
            try (OtlpTraceExporter exporter = newExporter(props, meterRegistry)) {
                assertThat(exporter.getConfig()).isEqualTo(props);
                assertThat(exporter.availablePermits()).isEqualTo(16);
                exporter.exportAsync(
                        List.of(
                                new SpanRecord(
                                        "4bf92f3577b34da6a3ce929d0e0e4736",
                                        "00f067aa0ba902b7",
                                        null,
                                        "rag_graph.execute",
                                        1_000_000L,
                                        2_000_000L,
                                        OtlpTraceExporter.SPAN_STATUS_ERROR,
                                        "rag_execution_timeout",
                                        Map.of("gen_ai.usage.input_tokens", 120))));

                assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(receivedAuth.get()).isEqualTo("Basic dGVzdDp0ZXN0");
                assertThat(receivedBody.get())
                        .contains("\"resourceSpans\"")
                        .contains("\"athena-backend-test\"")
                        .contains("\"rag_graph.execute\"")
                        .contains("\"gen_ai.usage.input_tokens\"")
                        .contains("\"STATUS_CODE_ERROR\"")
                        .contains("\"rag_execution_timeout\"");
                waitForCounter(meterRegistry, "success", 1.0);
                assertThat(
                                meterRegistry
                                        .find("athena.otlp.export.duration")
                                        .tag("outcome", "success")
                                        .timer())
                        .isNotNull();
                assertThat(exporter.inFlightExports()).isEqualTo(0);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void skipsHttpCallWhenDisabled() throws Exception {
        AtomicBoolean called = new AtomicBoolean(false);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/api/public/otel/v1/traces",
                exchange -> {
                    called.set(true);
                    exchange.sendResponseHeaders(200, -1);
                    exchange.close();
                });
        server.start();
        try {
            int port = server.getAddress().getPort();
            OtlpTracingProperties props =
                    new OtlpTracingProperties(
                            false,
                            "http://127.0.0.1:" + port + "/api/public/otel/v1/traces",
                            null,
                            "athena-backend-test",
                            3000,
                            64);
            try (OtlpTraceExporter exporter = newExporter(props, new SimpleMeterRegistry())) {
                assertThat(exporter.isEnabled()).isFalse();
                exporter.exportAsync(sampleSpans());
                assertThat(called.get()).isFalse();
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void recordsMetricsOnEmptyAuthAndHttpErrorAndConnectionFailure() throws Exception {
        AtomicReference<String> receivedAuth = new AtomicReference<>("unset");
        CountDownLatch latch = new CountDownLatch(1);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/api/public/otel/v1/traces",
                exchange -> {
                    receivedAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                    exchange.sendResponseHeaders(500, -1);
                    exchange.close();
                    latch.countDown();
                });
        server.start();
        int port = server.getAddress().getPort();
        try {
            OtlpTracingProperties props =
                    new OtlpTracingProperties(
                            true,
                            "http://127.0.0.1:" + port + "/api/public/otel/v1/traces",
                            null,
                            "athena-backend-test",
                            2000,
                            64);
            try (OtlpTraceExporter exporter = newExporter(props, meterRegistry)) {
                exporter.exportAsync(sampleSpans());

                assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(receivedAuth.get()).isNull();
                waitForCounter(meterRegistry, "http_error", 1.0);
                assertThat(
                                meterRegistry
                                        .find("athena.otlp.export.duration")
                                        .tag("outcome", "http_error")
                                        .timer())
                        .isNotNull();
            }
        } finally {
            server.stop(0);
        }

        OtlpTracingProperties unreachableProps =
                new OtlpTracingProperties(
                        true,
                        "http://127.0.0.1:" + port + "/api/public/otel/v1/traces",
                        null,
                        "athena-backend-test",
                        1000,
                        64);
        try (OtlpTraceExporter unreachableExporter = newExporter(unreachableProps, meterRegistry)) {
            unreachableExporter.exportAsync(sampleSpans());
            waitForCounter(meterRegistry, "failure", 1.0);
            assertThat(meterRegistry.find("athena.otlp.export.in_flight").gauge()).isNotNull();
            assertThat(meterRegistry.find("athena.otlp.export.in_flight").gauge().value())
                    .isEqualTo(0.0);
        }
    }

    @Test
    void dropsSpansWhenMaxInFlightReachedAndReleasesPermitOnEncodeFailure() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/api/public/otel/v1/traces",
                exchange -> {
                    entered.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    exchange.sendResponseHeaders(200, -1);
                    exchange.close();
                    finished.countDown();
                });
        server.start();
        try {
            int port = server.getAddress().getPort();
            OtlpTracingProperties props =
                    new OtlpTracingProperties(
                            true,
                            "http://127.0.0.1:" + port + "/api/public/otel/v1/traces",
                            null,
                            "athena-backend-test",
                            3000,
                            1);
            try (OtlpTraceExporter exporter = newExporter(props, meterRegistry)) {
                exporter.exportAsync(sampleSpans());
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(exporter.availablePermits()).isEqualTo(0);

                exporter.exportAsync(sampleSpans());
                waitForCounter(meterRegistry, "dropped", 1.0);

                release.countDown();
                assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
                waitForCounter(meterRegistry, "success", 1.0);
                assertThat(exporter.availablePermits()).isEqualTo(1);
            }
        } finally {
            server.stop(0);
        }

        OtlpTracingProperties invalidEndpointProps =
                new OtlpTracingProperties(
                        true,
                        "http://[::1",
                        null,
                        "athena-backend-test",
                        1000,
                        1);
        try (OtlpTraceExporter invalidExporter =
                newExporter(invalidEndpointProps, meterRegistry)) {
            invalidExporter.exportAsync(sampleSpans());
            waitForCounter(meterRegistry, "failure", 1.0);
            assertThat(invalidExporter.availablePermits()).isEqualTo(1);
            assertThat(invalidExporter.inFlightExports()).isEqualTo(0);
        }
    }

    private static OtlpTraceExporter newExporter(
            OtlpTracingProperties props, @Nullable MeterRegistry meterRegistry) {
        StaticListableBeanFactory factory = new StaticListableBeanFactory();
        factory.addBean("objectMapper", new ObjectMapper());
        if (meterRegistry != null) {
            factory.addBean("meterRegistry", meterRegistry);
        }
        ObjectProvider<ObjectMapper> mapperProvider = factory.getBeanProvider(ObjectMapper.class);
        ObjectProvider<MeterRegistry> registryProvider =
                factory.getBeanProvider(MeterRegistry.class);
        return new OtlpTraceExporter(props, mapperProvider, registryProvider);
    }

    @Test
    void countsRedirectResponseAsHttpErrorInsteadOfSuccess() throws Exception {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/api/public/otel/v1/traces",
                exchange -> {
                    exchange.getResponseHeaders().add("Location", "http://127.0.0.1/redirected");
                    exchange.sendResponseHeaders(302, -1);
                    exchange.close();
                });
        server.start();
        String endpoint =
                "http://127.0.0.1:" + server.getAddress().getPort() + "/api/public/otel/v1/traces";
        try (OtlpTraceExporter exporter =
                newExporter(
                        new OtlpTracingProperties(
                                true, endpoint, null, "athena-backend", 3000, 8),
                        meterRegistry)) {
            exporter.exportAsync(sampleSpans());
            waitForCounter(meterRegistry, "http_error", 1.0);
            var success =
                    meterRegistry
                            .find("athena.otlp.export.spans")
                            .tag("outcome", "success")
                            .counter();
            assertThat(success).isNotNull();
            assertThat(success.count()).isZero();
        } finally {
            server.stop(0);
        }
    }

    private static List<SpanRecord> sampleSpans() {
        return List.of(
                new SpanRecord(
                        "4bf92f3577b34da6a3ce929d0e0e4736",
                        "00f067aa0ba902b7",
                        null,
                        "rag_graph.execute",
                        1_000_000L,
                        2_000_000L,
                        OtlpTraceExporter.SPAN_STATUS_OK,
                        null,
                        Map.of("gen_ai.usage.input_tokens", 88)));
    }

    private static void waitForCounter(
            SimpleMeterRegistry meterRegistry, String outcome, double expected)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            var counter =
                    meterRegistry.find("athena.otlp.export.spans").tag("outcome", outcome).counter();
            if (counter != null && counter.count() >= expected) {
                return;
            }
            Thread.sleep(25);
        }
        var counter =
                meterRegistry.find("athena.otlp.export.spans").tag("outcome", outcome).counter();
        assertThat(counter).isNotNull();
        assertThat(counter.count()).isEqualTo(expected);
    }
}
