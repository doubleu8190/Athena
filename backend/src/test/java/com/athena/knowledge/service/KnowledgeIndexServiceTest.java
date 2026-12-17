package com.athena.knowledge.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.access.enums.VisibilityScope;
import com.athena.knowledge.KnowledgeIntegrationTestSupport;
import com.athena.knowledge.client.QdrantClient;
import com.athena.knowledge.mapper.KnowledgeIndexStageMapper.StageInsertRow;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseRequest;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseResponse;
import com.athena.security.enums.UserRole;
import java.util.List;
import org.junit.jupiter.api.Test;

class KnowledgeIndexServiceTest {

    @Test
    void reusesStagedVectorAndBuildsCurrentLexicalText() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPgAndQdrant(
                "kb_idx",
                false,
                null,
                ctx -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "u1", UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeBaseResponse kb =
                            ctx.knowledgeService()
                                    .createBase(
                                            "u1",
                                            new KnowledgeBaseRequest(
                                                    "IndexKB",
                                                    null,
                                                    VisibilityScope.PERSONAL,
                                                    null,
                                                    null));
                    KnowledgeIntegrationTestSupport.seedActiveDocumentWithChunk(
                            ctx.jdbc(),
                            kb.id(),
                            "d1",
                            "v1",
                            "c1",
                            "u1",
                            "Title",
                            "报销 报销 报销",
                            0,
                            "{\"kind\":\"text\"}",
                            ctx.embeddingClient().profileId(),
                            ctx.clock().instant());
                    ctx.stageMapper().saveBatch(List.of(new StageInsertRow("c1", "[1,0,0]", "Title")));
                    ctx.embeddingServer().resetRequestCount();

                    ctx.indexService()
                            .indexVersion("v1", kb.id(), "Title", ctx.embeddingClient().profileId());

                    assertThat(ctx.embeddingServer().requestCount()).isZero();
                    assertThat(ctx.qdrantClient().count()).isEqualTo(1L);
                    List<QdrantClient.RankedPoint> semanticHits =
                            ctx.qdrantClient()
                                    .query(
                                            List.of("v1"),
                                            "",
                                            new float[] {1.0f, 0.0f, 0.0f},
                                            ctx.embeddingClient().profileId(),
                                            0.9,
                                            10);
                    assertThat(semanticHits)
                            .extracting(QdrantClient.RankedPoint::chunkId)
                            .containsExactly("c1");
                    List<QdrantClient.RankedPoint> lexicalHits =
                            ctx.qdrantClient()
                                    .query(
                                            List.of("v1"),
                                            "报销",
                                            null,
                                            ctx.embeddingClient().profileId(),
                                            0.0,
                                            10);
                    assertThat(lexicalHits)
                            .extracting(QdrantClient.RankedPoint::chunkId)
                            .containsExactly("c1");
                });
    }
}
