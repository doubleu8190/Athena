package com.athena.knowledge.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.access.enums.VisibilityScope;
import com.athena.knowledge.KnowledgeIntegrationTestSupport;
import com.athena.knowledge.client.QdrantClient;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseRequest;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseResponse;
import com.athena.security.enums.UserRole;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.List;
import org.junit.jupiter.api.Test;

class KnowledgeReindexServiceTest {

    @Test
    void keywordRefreshPreservesFrequenciesAndNeverCallsEmbeddingOrUpsert() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPgAndQdrant(
                "kb_reidx_kw",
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
                                                    "ReindexKB",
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
                            "标题",
                            "初始内容",
                            0,
                            "{\"kind\":\"text\"}",
                            ctx.embeddingClient().profileId(),
                            ctx.clock().instant());

                    // 先通过 rebuild 写入真实 Qdrant
                    ctx.reindexService()
                            .rebuild(null, 100, new PrintStream(new ByteArrayOutputStream()));
                    assertThat(ctx.qdrantClient().count()).isEqualTo(1L);

                    // 更新数据库原文为高频词并重置 Embedding 计数，仅执行关键词刷新
                    ctx.jdbc()
                            .update(
                                    "UPDATE knowledge_chunks SET content = ? WHERE id = ?",
                                    "报销 报销 报销",
                                    "c1");
                    ctx.embeddingServer().resetRequestCount();

                    ctx.reindexService()
                            .refreshKeywords(
                                    null, 100, new PrintStream(new ByteArrayOutputStream()));

                    assertThat(ctx.embeddingServer().requestCount()).isZero();
                    assertThat(ctx.qdrantClient().count()).isEqualTo(1L);
                    List<QdrantClient.RankedPoint> hits =
                            ctx.qdrantClient()
                                    .query(
                                            List.of("v1"),
                                            "报销",
                                            null,
                                            ctx.embeddingClient().profileId(),
                                            0.0,
                                            10);
                    assertThat(hits)
                            .extracting(QdrantClient.RankedPoint::chunkId)
                            .containsExactly("c1");
                });
    }

    @Test
    void rebuildSkipsEmbeddingWhenEmbeddingServiceIsNotConfigured() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPgAndQdrant(
                "kb_reidx_noemb",
                false,
                props -> props.getEmbedding().setBaseUrl(""),
                ctx -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "u1", UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeBaseResponse kb =
                            ctx.knowledgeService()
                                    .createBase(
                                            "u1",
                                            new KnowledgeBaseRequest(
                                                    "NoEmbedKB",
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
                            "标题",
                            "报销流程说明",
                            0,
                            "{\"kind\":\"text\"}",
                            ctx.embeddingClient().profileId(),
                            ctx.clock().instant());

                    ctx.embeddingServer().resetRequestCount();
                    ctx.reindexService()
                            .rebuild(null, 100, new PrintStream(new ByteArrayOutputStream()));

                    assertThat(ctx.embeddingServer().requestCount()).isZero();
                    assertThat(ctx.qdrantClient().isInitialized()).isTrue();
                    assertThat(ctx.qdrantClient().count()).isEqualTo(1L);
                    List<QdrantClient.RankedPoint> hits =
                            ctx.qdrantClient()
                                    .query(
                                            List.of("v1"),
                                            "报销",
                                            null,
                                            ctx.embeddingClient().profileId(),
                                            0.0,
                                            10);
                    assertThat(hits)
                            .extracting(QdrantClient.RankedPoint::chunkId)
                            .containsExactly("c1");
                });
    }
}
