package com.athena.knowledge.service;


import com.athena.config.TestProperties;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.access.enums.GrantTargetType;
import com.athena.access.enums.VisibilityScope;
import com.athena.config.properties.QdrantProperties;
import com.athena.knowledge.KnowledgeIntegrationTestSupport;
import com.athena.knowledge.client.QdrantClient;
import com.athena.knowledge.client.RemoteRerankClient.RerankItem;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseRequest;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseResponse;
import com.athena.knowledge.model.KnowledgeModels.SearchResult;
import com.athena.knowledge.model.KnowledgeModels.VisibilityGrantRequest;
import com.athena.security.enums.UserRole;
import com.athena.web.DomainException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class KnowledgeSearchServiceTest {

    @Test
    void getChunk_andValidationErrors() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPg(
                "kb_srch_val",
                ctx -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "u1", UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeBaseResponse kb =
                            ctx.knowledgeService()
                                    .createBase(
                                            "u1",
                                            new KnowledgeBaseRequest(
                                                    "SearchKB",
                                                    null,
                                                    VisibilityScope.PERSONAL,
                                                    null,
                                                    null));
                    KnowledgeIntegrationTestSupport.seedActiveDocumentWithChunk(
                            ctx.jdbc(),
                            kb.id(),
                            "doc_1",
                            "ver_1",
                            "chk_1",
                            "u1",
                            "Guide",
                            "hello",
                            0,
                            "{\"kind\":\"text\"}",
                            ctx.embeddingClient().profileId(),
                            ctx.clock().instant());

                    assertThatThrownBy(
                                    () -> ctx.searchService().getChunk("u1", kb.id(), "chk_missing"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("chunk_not_found");
                    assertThat(ctx.searchService().getChunk("u1", kb.id(), "chk_1").chunkId())
                            .isEqualTo("chk_1");

                    assertThatThrownBy(
                                    () ->
                                            ctx.searchService()
                                                    .search("u1", List.of(kb.id()), "  ", 5, 1000, true))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("search_request_invalid");
                    assertThatThrownBy(
                                    () ->
                                            ctx.searchService()
                                                    .search("u1", List.of(), "query", 5, 1000, true))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("knowledge_base_ids_invalid");
                    assertThatThrownBy(
                                    () ->
                                            ctx.searchService()
                                                    .search(
                                                            "u1",
                                                            List.of("kb_nonexistent"),
                                                            "query",
                                                            5,
                                                            1000,
                                                            false))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("knowledge_base_not_found");
                });
    }

    @Test
    void search_mergesAdjacentHitsAppliesRerankAndContextBudgetAndFallsBackOnRerankError()
            throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPgAndQdrant(
                "kb_srch_rr",
                true,
                null,
                ctx -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "u1", UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeBaseResponse kb =
                            ctx.knowledgeService()
                                    .createBase(
                                            "u1",
                                            new KnowledgeBaseRequest(
                                                    "GuideKB",
                                                    null,
                                                    VisibilityScope.PERSONAL,
                                                    null,
                                                    null));
                    KnowledgeIntegrationTestSupport.seedActiveDocumentWithChunk(
                            ctx.jdbc(),
                            kb.id(),
                            "doc_1",
                            "ver_1",
                            "c0",
                            "u1",
                            "Guide",
                            "First part of deployment guide answer.",
                            0,
                            "{\"kind\":\"text\"}",
                            ctx.embeddingClient().profileId(),
                            ctx.clock().instant());
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO knowledge_chunks (id, document_id, version_id,"
                                            + " ordinal, content, locator, token_count) VALUES"
                                            + " ('c1', 'doc_1', 'ver_1', 1,"
                                            + " 'Second adjacent part of deployment guide.',"
                                            + " '{\"kind\":\"text\"}'::jsonb, 16)");
                    ctx.indexService()
                            .indexVersion(
                                    "ver_1", kb.id(), "Guide", ctx.embeddingClient().profileId());

                    ctx.rerankServer()
                            .setScorer(
                                    docs -> {
                                        List<RerankItem> items = new ArrayList<>();
                                        for (int i = 0; i < docs.size(); i++) {
                                            items.add(new RerankItem(i, 0.9 - i * 0.1));
                                        }
                                        return items;
                                    });

                    SearchResult res =
                            ctx.searchService()
                                    .search("u1", List.of(kb.id()), "deployment guide", 5, 2000, true);
                    assertThat(res.channels()).contains("keyword", "semantic", "rerank");
                    assertThat(res.hits()).hasSize(1);
                    assertThat(res.hits().get(0).text())
                            .contains("First part")
                            .contains("Second adjacent");

                    // Rerank fails -> falls back to RRF ordering with degraded reason + tiny budget
                    ctx.rerankServer().setAlwaysFail(true, 503);
                    SearchResult fallback =
                            ctx.searchService()
                                    .search("u1", List.of(kb.id()), "deployment guide", 5, 3, true);
                    assertThat(fallback.degradedReasons()).contains("rerank_unavailable");
                    assertThat(fallback.hits()).hasSize(1);
                });
    }

    @Test
    void resolveSearchableBaseIds_prioritizesProjectThenDeptThenCompany() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPg(
                "kb_srch_prio",
                ctx -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "u1", UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "u_admin", UserRole.SUPER_ADMIN, ctx.clock().instant());
                    KnowledgeIntegrationTestSupport.seedDepartment(
                            ctx.jdbc(), "dept_1", "Dept1", ctx.clock().instant());
                    KnowledgeIntegrationTestSupport.seedUserDepartment(
                            ctx.jdbc(), "u1", "dept_1", true);
                    KnowledgeIntegrationTestSupport.seedProject(
                            ctx.jdbc(), "p1", "u1", "P1", ctx.clock().instant());

                    assertThat(ctx.searchService().resolveSearchableBaseIds("u1", "p1", List.of()))
                            .isEmpty();

                    KnowledgeBaseResponse projKb =
                            ctx.knowledgeService()
                                    .createBase(
                                            "u1",
                                            new KnowledgeBaseRequest(
                                                    "Proj KB",
                                                    null,
                                                    VisibilityScope.PERSONAL,
                                                    null,
                                                    null));
                    ctx.knowledgeService().bindProjectBase("u1", "p1", projKb.id());

                    KnowledgeBaseResponse compKb =
                            ctx.knowledgeService()
                                    .createBase(
                                            "u_admin",
                                            new KnowledgeBaseRequest(
                                                    "Comp KB",
                                                    null,
                                                    VisibilityScope.COMPANY,
                                                    null,
                                                    null));
                    KnowledgeBaseResponse deptKb =
                            ctx.knowledgeService()
                                    .createBase(
                                            "u_admin",
                                            new KnowledgeBaseRequest(
                                                    "Dept KB",
                                                    null,
                                                    VisibilityScope.DEPARTMENT,
                                                    "dept_1",
                                                    List.of(
                                                            new VisibilityGrantRequest(
                                                                    GrantTargetType.DEPARTMENT,
                                                                    "dept_1",
                                                                    true))));

                    assertThat(
                                    ctx.searchService()
                                            .resolveSearchableBaseIds(
                                                    "u1",
                                                    "p1",
                                                    List.of(projKb.id(), "kb_unreadable")))
                            .contains(List.of(projKb.id()));

                    Optional<List<String>> resolved =
                            ctx.searchService().resolveSearchableBaseIds("u1", "p1", null);
                    assertThat(resolved).contains(List.of(projKb.id(), deptKb.id(), compKb.id()));
                });
    }

    @Test
    void embeddingFailureDegradesInsideQdrantAndOutageIsExplicit() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPgAndQdrant(
                "kb_srch_deg",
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
                                                    "DegKB",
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
                            "差旅",
                            "差旅报销内容",
                            0,
                            "{\"kind\":\"text\"}",
                            ctx.embeddingClient().profileId(),
                            ctx.clock().instant());
                    ctx.indexService()
                            .indexVersion(
                                    "v1", kb.id(), "差旅", ctx.embeddingClient().profileId());

                    ctx.embeddingServer().setAlwaysFail(true, 503);
                    try {
                        SearchResult result =
                                ctx.searchService()
                                        .search("u1", List.of(kb.id()), "差旅", 8, 1000, true);
                        assertThat(result.channels()).containsExactly("keyword");
                        assertThat(result.hits().get(0).channels()).containsExactly("keyword");
                        assertThat(result.degradedReasons()).contains("semantic_unavailable");
                    } finally {
                        ctx.embeddingServer().setAlwaysFail(false, 200);
                    }

                    QdrantProperties brokenProps =
                            TestProperties.qdrant()
                                    .url("http://localhost:1")
                                    .collection(ctx.qdrantProperties().collection())
                                    .timeoutSeconds(1)
                                    .build();
                    QdrantClient brokenQdrant =
                            new QdrantClient(
                                    brokenProps,
                                    ctx.embeddingProperties(),
                                    ctx.okHttpClient());
                    KnowledgeSearchService brokenSearch =
                            ctx.searchServiceWith(brokenQdrant, null, null);
                    assertThatThrownBy(
                                    () ->
                                            brokenSearch.search(
                                                    "u1", List.of(kb.id()), "差旅", 8, 1000, true))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("knowledge_search_unavailable");
                });
    }

    @Test
    void noVisibleVersionsAvoidsRemoteCallsAndIncompatibleProfileIsReported() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPgAndQdrant(
                "kb_srch_novis",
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
                                                    "EmptyKB",
                                                    null,
                                                    VisibilityScope.PERSONAL,
                                                    null,
                                                    null));

                    ctx.embeddingServer().resetRequestCount();
                    assertThat(
                                    ctx.searchService()
                                            .search("u1", List.of(kb.id()), "差旅", 8, 1000, true)
                                            .hits())
                            .isEmpty();
                    assertThat(ctx.embeddingServer().requestCount()).isZero();

                    KnowledgeIntegrationTestSupport.seedActiveDocumentWithChunk(
                            ctx.jdbc(),
                            kb.id(),
                            "d1",
                            "v1",
                            "c1",
                            "u1",
                            "差旅",
                            "差旅内容",
                            0,
                            "{\"kind\":\"text\"}",
                            "old_profile",
                            ctx.clock().instant());
                    ctx.indexService().indexVersion("v1", kb.id(), "差旅", "old_profile");

                    assertThat(
                                    ctx.searchService()
                                            .search("u1", List.of(kb.id()), "差旅", 8, 1000, true)
                                            .degradedReasons())
                            .contains("semantic_profile_incompatible");
                });
    }

    @Test
    void fallsBackToBaseScopeWhenVisibleVersionsExceedLimit() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPgAndQdrant(
                "kb_srch_many",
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
                                                    "ManyKB",
                                                    null,
                                                    VisibilityScope.PERSONAL,
                                                    null,
                                                    null));
                    int count = KnowledgeSearchService.MAX_VERSION_SCOPE_FILTER + 1;
                    String profileId = ctx.embeddingClient().profileId();
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO knowledge_documents (id, owner_id,"
                                            + " knowledge_base_id, title, active_version_id,"
                                            + " created_at, updated_at)"
                                            + " SELECT 'd_' || g, 'u1', ?, 'Doc ' || g, 'v_' || g,"
                                            + " now(), now() FROM generate_series(1, ?) AS g",
                                    kb.id(),
                                    count);
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO knowledge_document_versions (id, document_id,"
                                            + " owner_id, source_text, content_sha256,"
                                            + " embedding_profile_id, status, warnings,"
                                            + " chunk_count, created_at)"
                                            + " SELECT 'v_' || g, 'd_' || g, 'u1', '差旅内容',"
                                            + " 'sha_' || g, ?, 'ready', '[]'::jsonb, 1, now()"
                                            + " FROM generate_series(1, ?) AS g",
                                    profileId,
                                    count);
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO knowledge_chunks (id, document_id, version_id,"
                                            + " ordinal, content, locator, token_count)"
                                            + " VALUES ('c1', 'd_1', 'v_1', 0, '差旅内容',"
                                            + " '{\"kind\":\"text\"}'::jsonb, 10)");
                    ctx.indexService().indexVersion("v_1", kb.id(), "Doc 1", profileId);

                    AtomicReference<String> capturedScope = new AtomicReference<>();
                    QdrantClient recordingQdrant =
                            new QdrantClient(
                                    ctx.qdrantProperties(),
                                    ctx.embeddingProperties(),
                                    ctx.okHttpClient()) {
                                @Override
                                public List<RankedPoint> query(
                                        String scopeField,
                                        List<String> scopeValues,
                                        String keywords,
                                        float[] vector,
                                        String profile,
                                        double minScore,
                                        int branchLimit) {
                                    capturedScope.set(scopeField);
                                    return super.query(
                                            scopeField,
                                            scopeValues,
                                            keywords,
                                            vector,
                                            profile,
                                            minScore,
                                            branchLimit);
                                }
                            };
                    KnowledgeSearchService recordingSearch =
                            ctx.searchServiceWith(recordingQdrant, null, null);

                    SearchResult result =
                            recordingSearch.search("u1", List.of(kb.id()), "差旅", 8, 1000, true);
                    assertThat(capturedScope.get()).isEqualTo("base_id");
                    assertThat(result.hits()).hasSize(1);
                    assertThat(result.hits().get(0).chunkId()).isEqualTo("c1");
                });
    }

    @Test
    void appliesScoreThresholdEvenWhenRerankDegradesToFallback() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPgAndQdrant(
                "kb_srch_thr",
                true,
                null,
                ctx -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "u1", UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeBaseResponse kb =
                            ctx.knowledgeService()
                                    .createBase(
                                            "u1",
                                            new KnowledgeBaseRequest(
                                                    "ThrKB",
                                                    null,
                                                    VisibilityScope.PERSONAL,
                                                    null,
                                                    null));
                    ctx.embeddingServer()
                            .setVectorFactory(
                                    text ->
                                            text.contains("High")
                                                    ? new float[] {1.0f, 0.0f, 0.0f}
                                                    : text.contains("Low")
                                                            ? new float[] {0.0f, 1.0f, 0.0f}
                                                            : new float[] {1.0f, 0.0f, 0.0f});
                    KnowledgeIntegrationTestSupport.seedActiveDocumentWithChunk(
                            ctx.jdbc(),
                            kb.id(),
                            "doc_1",
                            "ver_1",
                            "c_high",
                            "u1",
                            "Guide",
                            "High deployment guide deployment guide.",
                            0,
                            "{\"kind\":\"text\"}",
                            ctx.embeddingClient().profileId(),
                            ctx.clock().instant());
                    KnowledgeIntegrationTestSupport.seedActiveDocumentWithChunk(
                            ctx.jdbc(),
                            kb.id(),
                            "doc_2",
                            "ver_2",
                            "c_low",
                            "u1",
                            "Other",
                            "Low unrelated text.",
                            0,
                            "{\"kind\":\"text\"}",
                            ctx.embeddingClient().profileId(),
                            ctx.clock().instant());
                    ctx.indexService()
                            .indexVersion(
                                    "ver_1", kb.id(), "Guide", ctx.embeddingClient().profileId());
                    ctx.indexService()
                            .indexVersion(
                                    "ver_2", kb.id(), "Other", ctx.embeddingClient().profileId());

                    ctx.rerankServer().setAlwaysFail(true, 503);
                    SearchResult res =
                            ctx.searchService()
                                    .search(
                                            "u1",
                                            List.of(kb.id()),
                                            "deployment guide",
                                            5,
                                            2000,
                                            true,
                                            true,
                                            0.45);

                    assertThat(res.degradedReasons()).contains("rerank_unavailable");
                    assertThat(res.channels()).doesNotContain("rerank");
                    assertThat(res.hits())
                            .extracting(hit -> hit.chunkId())
                            .containsExactly("c_high");
                });
    }
}
