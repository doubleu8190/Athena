package com.athena.knowledge.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.config.AthenaProperties;
import com.athena.config.JacksonConfig;
import com.athena.knowledge.client.LocalHttpTestServer.StubResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;

class QdrantClientTest {

    @Test
    void sendsFusionAndAppliesScopeAndThresholdInsideBranches() throws Exception {
        try (var server = new LocalHttpTestServer()) {
            var properties = new AthenaProperties();
            properties.getQdrant().setUrl(server.url("/"));
            var client = new QdrantClient(properties.getQdrant(), properties.getEmbedding(), new OkHttpClient());
            server.enqueue(
                    StubResponse.okJson(
                            "{\"status\":\"ok\",\"result\":{\"points\":[{\"score\":0.7,\"payload\":{\"chunk_id\":\"c1\"}}]}}"));
            assertThat(client.query(List.of("v1"), "hr-2026.01", new float[] {1, 0}, "p1", .35, 40))
                    .containsExactly(new QdrantClient.RankedPoint("c1", .7));
            var body = JacksonConfig.sharedJsonMapper().readTree(server.takeRequest().body());
            assertThat(body.path("query").path("fusion").asText()).isEqualTo("rrf");
            assertThat(body.path("limit").asInt()).isEqualTo(80);
            assertThat(body.has("score_threshold")).isFalse();
            assertThat(body.path("prefetch").get(0).path("filter").toString()).contains("v1");
            assertThat(body.path("prefetch").get(1).path("filter").toString()).contains("p1", "v1");
            assertThat(body.path("prefetch").get(1).path("score_threshold").asDouble()).isEqualTo(.35);
        }
    }

    @Test
    void refreshesOnlyIndexTextWithoutReplacingVectorsOrOtherPayload() throws Exception {
        try (var server = new LocalHttpTestServer()) {
            var props = new AthenaProperties();
            props.getQdrant().setUrl(server.url("/"));
            var client = new QdrantClient(props.getQdrant(), props.getEmbedding(), new OkHttpClient());
            server.enqueue(
                    StubResponse.okJson("{\"status\":\"ok\",\"result\":{\"status\":\"completed\"}}"));
            client.updateIndexText("c1", "报销 报销");
            var request = server.takeRequest();
            assertThat(request.path()).endsWith("/points/payload?wait=true");
            var body = JacksonConfig.sharedJsonMapper().readTree(request.body());
            assertThat(body.path("points").get(0).asText()).isEqualTo(QdrantClient.pointId("c1"));
            assertThat(body.path("payload").size()).isEqualTo(1);
            assertThat(body.path("payload").path("index_text").asText()).isEqualTo("报销 报销");
            assertThat(body.has("vector")).isFalse();
        }
    }

    @Test
    void batchRefreshesIndexTextsViaSetPayloadOperations() throws Exception {
        try (var server = new LocalHttpTestServer()) {
            var props = new AthenaProperties();
            props.getQdrant().setUrl(server.url("/"));
            var client = new QdrantClient(props.getQdrant(), props.getEmbedding(), new OkHttpClient());
            server.enqueue(
                    StubResponse.okJson(
                            "{\"status\":\"ok\",\"result\":[{\"status\":\"completed\"},{\"status\":\"completed\"}]}"));
            Map<String, String> updates = new LinkedHashMap<>();
            updates.put("c1", "报销 报销");
            updates.put("c2", "差旅 标准");
            client.updateIndexTexts(updates);

            var request = server.takeRequest();
            assertThat(request.path()).endsWith("/points/batch?wait=true");
            var ops = JacksonConfig.sharedJsonMapper().readTree(request.body()).path("operations");
            assertThat(ops).hasSize(2);
            assertThat(ops.get(0).path("set_payload").path("points").get(0).asText())
                    .isEqualTo(QdrantClient.pointId("c1"));
            assertThat(ops.get(0).path("set_payload").path("payload").path("index_text").asText())
                    .isEqualTo("报销 报销");
            assertThat(ops.get(1).path("set_payload").path("points").get(0).asText())
                    .isEqualTo(QdrantClient.pointId("c2"));
            assertThat(ops.get(1).path("set_payload").path("payload").path("index_text").asText())
                    .isEqualTo("差旅 标准");
        }
    }

    @Test
    void stablePointIdentityAndExplicitFailure() throws Exception {
        assertThat(QdrantClient.pointId("kchk_1"))
                .isEqualTo(QdrantClient.pointId("kchk_1"))
                .isNotEqualTo(QdrantClient.pointId("kchk_2"));
        try (var server = new LocalHttpTestServer()) {
            var props = new AthenaProperties();
            props.getQdrant().setUrl(server.url("/"));
            var client = new QdrantClient(props.getQdrant(), props.getEmbedding(), new OkHttpClient());
            server.enqueue(StubResponse.status(503, "sensitive-upstream-content"));
            assertThatThrownBy(() -> client.query(List.of("v1"), "query", null, "p", 0, 40))
                    .isInstanceOf(QdrantClient.QdrantException.class)
                    .hasMessage("qdrant_http_503");
        }
    }

    @Test
    void supportsBaseIdScopeRejectsBlankUrlAndPreservesCause() throws Exception {
        var invalid = new AthenaProperties();
        invalid.getQdrant().setUrl(" ");
        assertThatThrownBy(() -> new QdrantClient(invalid.getQdrant(), invalid.getEmbedding(), new OkHttpClient()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("qdrant_configuration_invalid");

        try (var server = new LocalHttpTestServer()) {
            var props = new AthenaProperties();
            props.getQdrant().setUrl(server.url("/"));
            var client = new QdrantClient(props.getQdrant(), props.getEmbedding(), new OkHttpClient());
            server.enqueue(StubResponse.okJson("{\"status\":\"ok\",\"result\":{\"points\":[]}}"));
            assertThat(client.query("base_id", List.of("kb_1"), "query", null, "p1", 0, 40)).isEmpty();
            var body = JacksonConfig.sharedJsonMapper().readTree(server.takeRequest().body());
            assertThat(body.path("filter").toString()).contains("base_id", "kb_1");
        }

        var unreachable = new AthenaProperties();
        unreachable.getQdrant().setUrl("http://localhost:1");
        var client = new QdrantClient(unreachable.getQdrant(), unreachable.getEmbedding(), new OkHttpClient());
        assertThatThrownBy(() -> client.query(List.of("v1"), "query", null, "p1", 0, 40))
                .isInstanceOf(QdrantClient.QdrantException.class)
                .hasMessage("qdrant_request_failed")
                .hasCauseInstanceOf(Exception.class);
    }
}
