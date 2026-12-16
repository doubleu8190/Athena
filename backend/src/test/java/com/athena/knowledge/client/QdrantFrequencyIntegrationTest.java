package com.athena.knowledge.client;

import static org.assertj.core.api.Assertions.*;
import com.athena.config.TestProperties;
import com.athena.config.properties.EmbeddingProperties;
import com.athena.config.properties.QdrantProperties;
import com.athena.config.JacksonConfig;
import com.athena.knowledge.pipeline.ChineseTokenizer;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

@EnabledIfEnvironmentVariable(named="QDRANT_TEST_URL", matches=".+")
class QdrantFrequencyIntegrationTest {
    @Test
    void payloadRefreshRestoresFrequencyRankingAndPreservesDenseVectorsAndMetadata() throws Exception {
        var qdrantProps = TestProperties.qdrant()
                .url(System.getenv("QDRANT_TEST_URL"))
                .collection("frequency_validation_" + UUID.randomUUID().toString().replace("-", ""))
                .build();
        var embeddingProps = TestProperties.embedding().dimensions(2).build();
        var http = new OkHttpClient();
        var client = new QdrantClient(qdrantProps, embeddingProps, http);
        client.upsert(List.of(
                new QdrantClient.IndexPoint("frequent", "kb", "doc1", "v1", "p1", "报销 差旅", new float[] {1, 0}),
                new QdrantClient.IndexPoint("once", "kb", "doc2", "v2", "p1", "报销 财务 差旅 流程", new float[] {0, 1})));
        JsonNode before = retrieve(qdrantProps, http);
        String indexText = new ChineseTokenizer().buildSearchDocumentText("报销 报销 报销 差旅");
        client.updateIndexText("frequent", indexText);
        JsonNode after = retrieve(qdrantProps, http);
        assertThat(after.path("vector")).isEqualTo(before.path("vector"));
        var expectedPayload = before.path("payload").deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) expectedPayload).put("index_text", indexText);
        assertThat(after.path("payload")).isEqualTo(expectedPayload);
        assertThat(indexText.split(" ")).containsExactly("报销", "报销", "报销", "差旅");
        var hits = client.query(List.of("v1", "v2"), "报销", null, "p1", 0, 40);
        assertThat(hits).hasSize(2);
        assertThat(hits.get(0).chunkId()).isEqualTo("frequent");
        assertThat(hits.get(0).score()).isGreaterThan(hits.get(1).score());
        client.updateIndexText("frequent", indexText);
        assertThat(client.query(List.of("v1", "v2"), "报销", null, "p1", 0, 40)).isEqualTo(hits);
        assertThat(client.count()).isEqualTo(2);
    }

    private static JsonNode retrieve(QdrantProperties qdrantProps, OkHttpClient http) throws Exception {
        var body = Map.of("ids", List.of(QdrantClient.pointId("frequent")), "with_payload", true, "with_vector", true);
        var request = new Request.Builder()
                .url(qdrantProps.url() + "/collections/" + qdrantProps.collection() + "/points")
                .post(RequestBody.create(
                        JacksonConfig.sharedJsonMapper().writeValueAsBytes(body), MediaType.get("application/json")))
                .build();
        try (var response = http.newCall(request).execute()) {
            assertThat(response.code()).isEqualTo(200);
            return JacksonConfig.sharedJsonMapper().readTree(response.body().byteStream()).path("result").get(0);
        }
    }
}
