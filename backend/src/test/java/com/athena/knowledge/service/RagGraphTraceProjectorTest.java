package com.athena.knowledge.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.config.properties.OtlpTracingProperties;
import com.athena.graph.declarative.RagNodeContract;
import com.athena.graph.middleware.NodeStepMetricRecord;
import com.athena.knowledge.service.RagGraphTraceProjector.RawCandidateMode;
import com.athena.knowledge.service.RagGraphTraceProjector.SpanExportContext;
import com.athena.tracing.OtlpTraceExporter;
import com.athena.tracing.OtlpTraceExporter.TraceParent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

class RagGraphTraceProjectorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void buildRagTraceCompactsSingleAndMultiRoundCandidatesAndPreservesFullMode() {
        Map<String, Object> hit =
                Map.of(
                        "chunk_id", "chk_1",
                        RagNodeContract.PAYLOAD_TEXT_KEY, "敏感或冗余长文本",
                        "score", 0.91);
        Map<String, Object> round1 =
                Map.of(
                        "round", 1,
                        RagNodeContract.PAYLOAD_QUERY_RESULTS_KEY,
                        List.of(Map.of("query", "q1", RagNodeContract.PAYLOAD_HITS_KEY, List.of(hit))));
        Map<String, Object> round2 =
                Map.of(
                        "round", 2,
                        RagNodeContract.PAYLOAD_QUERY_RESULTS_KEY,
                        List.of(Map.of("query", "q2", RagNodeContract.PAYLOAD_HITS_KEY, List.of(hit))));

        Map<String, Object> singleState =
                Map.of(
                        RagNodeContract.CHANNEL_RETRY_COUNT, 1,
                        RagNodeContract.CHANNEL_RAW_CANDIDATES, round1);
        Map<String, Object> singleCompact =
                RagGraphTraceProjector.buildRagTrace(
                        singleState, List.of(), 120L, RawCandidateMode.COMPACT);
        assertThat(singleCompact.toString()).doesNotContain("敏感或冗余长文本").contains("chk_1");

        Map<String, Object> multiState =
                Map.of(
                        RagNodeContract.CHANNEL_RETRY_COUNT, 2,
                        RagNodeContract.CHANNEL_RAW_CANDIDATES, List.of(round1, round2));
        Map<String, Object> multiCompact =
                RagGraphTraceProjector.buildRagTrace(
                        multiState, List.of(), 240L, RawCandidateMode.COMPACT);
        assertThat(multiCompact.get("rounds")).isEqualTo(2);
        assertThat(multiCompact.toString()).doesNotContain("敏感或冗余长文本").contains("q1").contains("q2");

        Map<String, Object> fullTrace =
                RagGraphTraceProjector.buildRagTrace(
                        multiState, List.of(), 240L, RawCandidateMode.FULL);
        assertThat(fullTrace.toString()).contains("敏感或冗余长文本");
    }

    @Test
    void exportSpansMapsTopologyGenAiAttributesAndFallsBackToCursorWhenTimestampsMissing()
            throws Exception {
        AtomicReference<String> receivedBody = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/api/public/otel/v1/traces",
                exchange -> {
                    receivedBody.set(
                            new String(
                                    exchange.getRequestBody().readAllBytes(),
                                    StandardCharsets.UTF_8));
                    exchange.sendResponseHeaders(200, -1);
                    exchange.close();
                    latch.countDown();
                });
        server.start();
        String endpoint =
                "http://127.0.0.1:" + server.getAddress().getPort() + "/api/public/otel/v1/traces";
        StaticListableBeanFactory beanFactory = new StaticListableBeanFactory();
        beanFactory.addBean("objectMapper", MAPPER);
        try (OtlpTraceExporter exporter =
                new OtlpTraceExporter(
                        new OtlpTracingProperties(
                                true, endpoint, null, "athena-backend", 3000, 8),
                        beanFactory.getBeanProvider(ObjectMapper.class),
                        beanFactory.getBeanProvider(
                                io.micrometer.core.instrument.MeterRegistry.class))) {
            TraceParent parent =
                    new TraceParent("4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7", "01");
            long rootStart = 1_700_000_000_000_000_000L;
            long rootEnd = rootStart + TimeUnit.MILLISECONDS.toNanos(150L);
            NodeStepMetricRecord realMetric =
                    new NodeStepMetricRecord(
                            "",
                            "query_rewrite",
                            1,
                            35L,
                            18L,
                            120,
                            30,
                            40,
                            "COMPLETED",
                            null,
                            null,
                            rootStart + TimeUnit.MILLISECONDS.toNanos(5L),
                            rootStart + TimeUnit.MILLISECONDS.toNanos(40L));
            NodeStepMetricRecord fallbackMetric =
                    new NodeStepMetricRecord(
                            "",
                            "grade_evidence",
                            3,
                            20L,
                            null,
                            80,
                            10,
                            25,
                            "FAILED",
                            "llm_timeout",
                            null,
                            0L,
                            0L);
            NodeStepMetricRecord fallbackFailedMetric =
                    new NodeStepMetricRecord(
                            "",
                            "retrieve_hybrid",
                            4,
                            15L,
                            null,
                            0,
                            0,
                            0,
                            "FALLBACK_FAILED",
                            null,
                            null,
                            0L,
                            0L);
            NodeStepMetricRecord cancelledMetric =
                    new NodeStepMetricRecord(
                            "",
                            "synthesize_answer",
                            5,
                            10L,
                            null,
                            0,
                            0,
                            0,
                            "CANCELLED",
                            null,
                            null,
                            0L,
                            0L);

            RagGraphTraceProjector.exportSpans(
                    exporter,
                    new SpanExportContext(
                            parent.traceId(),
                            "1111222233334444",
                            parent,
                            "gver_rag_v1",
                            "run_rag_1",
                            "prof_default",
                            rootStart,
                            rootEnd,
                            OtlpTraceExporter.SPAN_STATUS_ERROR,
                            "rag_execution_timeout",
                            List.of(
                                    realMetric,
                                    fallbackMetric,
                                    fallbackFailedMetric,
                                    cancelledMetric)));

            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
            JsonNode spans =
                    MAPPER.readTree(receivedBody.get())
                            .path("resourceSpans")
                            .get(0)
                            .path("scopeSpans")
                            .get(0)
                            .path("spans");
            assertThat(spans).hasSize(5);

            JsonNode root = spans.get(0);
            assertThat(root.path("name").asText()).isEqualTo("rag_graph.execute");
            assertThat(root.path("traceId").asText()).isEqualTo(parent.traceId());
            assertThat(root.path("parentSpanId").asText()).isEqualTo(parent.spanId());
            assertThat(root.path("spanId").asText()).isEqualTo("1111222233334444");

            JsonNode rewrite = spans.get(1);
            assertThat(rewrite.path("parentSpanId").asText()).isEqualTo("1111222233334444");
            Map<String, String> rewriteAttrs = readAttributes(rewrite);
            assertThat(rewriteAttrs)
                    .containsEntry("gen_ai.usage.input_tokens", "120")
                    .containsEntry("gen_ai.usage.cached_input_tokens", "30")
                    .containsEntry("gen_ai.usage.output_tokens", "40")
                    .containsEntry("athena.ttft_ms", "18");

            JsonNode grade = spans.get(2);
            assertThat(grade.path("parentSpanId").asText()).isEqualTo("1111222233334444");
            long rewriteEnd = Long.parseLong(rewrite.path("endTimeUnixNano").asText());
            long gradeStart = Long.parseLong(grade.path("startTimeUnixNano").asText());
            long gradeEnd = Long.parseLong(grade.path("endTimeUnixNano").asText());
            assertThat(gradeStart).isEqualTo(rewriteEnd);
            assertThat(gradeEnd - gradeStart).isEqualTo(TimeUnit.MILLISECONDS.toNanos(20L));
            assertThat(readAttributes(grade)).containsEntry("error.code", "llm_timeout");
            assertThat(grade.path("status").path("code").asText()).isEqualTo("STATUS_CODE_ERROR");
            assertThat(grade.path("status").path("message").asText()).isEqualTo("llm_timeout");

            JsonNode fallbackFailed = spans.get(3);
            assertThat(fallbackFailed.path("status").path("code").asText())
                    .isEqualTo("STATUS_CODE_ERROR");
            assertThat(fallbackFailed.path("status").path("message").asText())
                    .isEqualTo("FALLBACK_FAILED");

            JsonNode cancelled = spans.get(4);
            assertThat(cancelled.path("status").path("code").asText())
                    .isEqualTo("STATUS_CODE_ERROR");
            assertThat(cancelled.path("status").path("message").asText()).isEqualTo("CANCELLED");
        } finally {
            server.stop(0);
        }
    }

    private static Map<String, String> readAttributes(JsonNode span) {
        Map<String, String> out = new LinkedHashMap<>();
        for (JsonNode attr : span.path("attributes")) {
            JsonNode val = attr.path("value");
            if (val.has("stringValue")) {
                out.put(attr.path("key").asText(), val.path("stringValue").asText());
            } else if (val.has("intValue")) {
                out.put(attr.path("key").asText(), val.path("intValue").asText());
            } else if (val.has("boolValue")) {
                out.put(attr.path("key").asText(), String.valueOf(val.path("boolValue").asBoolean()));
            }
        }
        return out;
    }
}
