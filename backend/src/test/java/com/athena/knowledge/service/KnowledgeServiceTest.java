package com.athena.knowledge.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.access.enums.GrantTargetType;
import com.athena.access.enums.VisibilityScope;
import com.athena.knowledge.KnowledgeIntegrationTestSupport;
import com.athena.knowledge.client.RemoteRerankClient.RerankItem;
import com.athena.knowledge.model.KnowledgeModels;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseRequest;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseResponse;
import com.athena.knowledge.model.KnowledgeModels.SearchResult;
import com.athena.knowledge.model.KnowledgeModels.VisibilityGrantRequest;
import com.athena.security.enums.UserRole;
import com.athena.web.DomainException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/**
 * KnowledgeService 与 KnowledgeSearchService 真实 PostgreSQL + Qdrant + 本地 Rerank 集成测试：
 * 验证三层权限隔离、混合检索 RRF 融合、Rerank 重排降级、相邻片段合并与项目知识库绑定。
 */
class KnowledgeServiceTest {

    @Test
    void createBaseValidatesThreeLayerVisibility() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPg(
                "kb_svc_vis",
                ctx -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "usr_1", UserRole.SUPER_ADMIN, ctx.clock().instant());
                    KnowledgeIntegrationTestSupport.seedDepartment(
                            ctx.jdbc(), "dept_eng", "Engineering", ctx.clock().instant());
                    KnowledgeIntegrationTestSupport.seedUserDepartment(
                            ctx.jdbc(), "usr_1", "dept_eng", true);

                    KnowledgeBaseResponse res =
                            ctx.knowledgeService()
                                    .createBase(
                                            "usr_1",
                                            new KnowledgeBaseRequest(
                                                    "研发制度库",
                                                    "工程规范",
                                                    VisibilityScope.DEPARTMENT,
                                                    "dept_eng",
                                                    List.of(
                                                            new VisibilityGrantRequest(
                                                                    GrantTargetType.DEPARTMENT,
                                                                    "dept_eng",
                                                                    true))));
                    assertEquals("研发制度库", res.name());
                    assertEquals(VisibilityScope.DEPARTMENT, res.visibilityScope());
                    assertEquals("dept_eng", res.ownerDepartmentId());
                });
    }

    @Test
    void hybridSearchFusesKeywordAndSemanticAndMergesAdjacentChunks() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPgAndQdrant(
                "kb_svc_merge",
                false,
                null,
                ctx -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "usr_1", UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeBaseResponse kb =
                            ctx.knowledgeService()
                                    .createBase(
                                            "usr_1",
                                            new KnowledgeBaseRequest(
                                                    "财务库",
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
                            "usr_1",
                            "财务制度",
                            "差旅标准：一线城市住宿上限 800 元。",
                            0,
                            "{\"kind\":\"text\",\"start_line\":1,\"end_line\":1}",
                            ctx.embeddingClient().profileId(),
                            ctx.clock().instant());
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO knowledge_chunks (id, document_id, version_id,"
                                            + " ordinal, content, locator, token_count) VALUES"
                                            + " ('chk_2', 'doc_1', 'ver_1', 1,"
                                            + " '二线城市住宿上限 600 元。',"
                                            + " '{\"kind\":\"text\",\"start_line\":2,\"end_line\":2}'::jsonb,"
                                            + " 16)");
                    ctx.indexService()
                            .indexVersion(
                                    "ver_1", kb.id(), "财务制度", ctx.embeddingClient().profileId());

                    SearchResult result =
                            ctx.searchService()
                                    .search("usr_1", List.of(kb.id()), "差旅住宿标准", 5, 2000, true);
                    assertEquals(List.of("keyword", "semantic"), result.channels());
                    assertEquals(1, result.hits().size());
                    assertTrue(result.hits().get(0).text().contains("800 元"));
                    assertTrue(result.hits().get(0).text().contains("600 元"));
                    assertEquals(List.of("chk_1", "chk_2"), result.hits().get(0).chunkIds());
                });
    }

    @Test
    void projectKnowledgeBindEnforcesLimitAndAccess() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPg(
                "kb_svc_limit",
                ctx -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "usr_1", UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeIntegrationTestSupport.seedProject(
                            ctx.jdbc(), "proj_1", "usr_1", "P1", ctx.clock().instant());
                    for (int i = 0; i < KnowledgeModels.MAX_PROJECT_KNOWLEDGE_BASES; i++) {
                        KnowledgeBaseResponse kb =
                                ctx.knowledgeService()
                                        .createBase(
                                                "usr_1",
                                                new KnowledgeBaseRequest(
                                                        "KB_" + i,
                                                        null,
                                                        VisibilityScope.PERSONAL,
                                                        null,
                                                        null));
                        ctx.knowledgeService().bindProjectBase("usr_1", "proj_1", kb.id());
                    }
                    KnowledgeBaseResponse overflowKb =
                            ctx.knowledgeService()
                                    .createBase(
                                            "usr_1",
                                            new KnowledgeBaseRequest(
                                                    "KB_overflow",
                                                    null,
                                                    VisibilityScope.PERSONAL,
                                                    null,
                                                    null));

                    DomainException ex =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.knowledgeService()
                                                    .bindProjectBase(
                                                            "usr_1", "proj_1", overflowKb.id()));
                    assertEquals(HttpStatus.CONFLICT, ex.getStatus());
                    assertEquals("project_knowledge_limit_reached", ex.getCode());
                });
    }

    @Test
    void resolveSearchableBaseIdsHandlesExplicitEmptyAndDefaultScope() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPg(
                "kb_svc_scope",
                ctx -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "usr_1", UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "usr_super", UserRole.SUPER_ADMIN, ctx.clock().instant());
                    KnowledgeIntegrationTestSupport.seedDepartment(
                            ctx.jdbc(), "dept_1", "Dept1", ctx.clock().instant());
                    KnowledgeIntegrationTestSupport.seedUserDepartment(
                            ctx.jdbc(), "usr_1", "dept_1", true);

                    assertEquals(
                            Optional.empty(),
                            ctx.searchService()
                                    .resolveSearchableBaseIds("usr_1", null, List.of()));

                    KnowledgeBaseResponse compKb =
                            ctx.knowledgeService()
                                    .createBase(
                                            "usr_super",
                                            new KnowledgeBaseRequest(
                                                    "CompanyKB",
                                                    null,
                                                    VisibilityScope.COMPANY,
                                                    null,
                                                    null));
                    KnowledgeBaseResponse deptKb =
                            ctx.knowledgeService()
                                    .createBase(
                                            "usr_super",
                                            new KnowledgeBaseRequest(
                                                    "DeptKB",
                                                    null,
                                                    VisibilityScope.DEPARTMENT,
                                                    "dept_1",
                                                    List.of(
                                                            new VisibilityGrantRequest(
                                                                    GrantTargetType.DEPARTMENT,
                                                                    "dept_1",
                                                                    true))));

                    Optional<List<String>> resolved =
                            ctx.searchService().resolveSearchableBaseIds("usr_1", null, null);
                    assertTrue(resolved.isPresent());
                    assertEquals(List.of(deptKb.id(), compKb.id()), resolved.get());
                });
    }

    @Test
    void hybridSearchReordersWithRerankPassesContextTextAndExposesRerankChannel() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPgAndQdrant(
                "kb_svc_rerank",
                true,
                null,
                ctx -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "usr_1", UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeBaseResponse kb =
                            ctx.knowledgeService()
                                    .createBase(
                                            "usr_1",
                                            new KnowledgeBaseRequest(
                                                    "RerankKB",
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
                            "usr_1",
                            "财务制度",
                            "一级标题说明。",
                            0,
                            "{\"kind\":\"md\",\"start_line\":1,\"end_line\":5,\"heading\":\"第一章 差旅\"}",
                            ctx.embeddingClient().profileId(),
                            ctx.clock().instant());
                    KnowledgeIntegrationTestSupport.seedActiveDocumentWithChunk(
                            ctx.jdbc(),
                            kb.id(),
                            "doc_2",
                            "ver_2",
                            "chk_2",
                            "usr_1",
                            "财务制度",
                            "二线城市住宿上限 600 元。",
                            0,
                            "{\"kind\":\"md\",\"start_line\":6,\"end_line\":10,\"heading\":\"第二章 住宿\"}",
                            ctx.embeddingClient().profileId(),
                            ctx.clock().instant());
                    ctx.indexService()
                            .indexVersion(
                                    "ver_1", kb.id(), "财务制度", ctx.embeddingClient().profileId());
                    ctx.indexService()
                            .indexVersion(
                                    "ver_2", kb.id(), "财务制度", ctx.embeddingClient().profileId());

                    ctx.rerankServer()
                            .setScorer(
                                    docs -> {
                                        List<RerankItem> items = new ArrayList<>();
                                        for (int i = 0; i < docs.size(); i++) {
                                            double score =
                                                    docs.get(i).contains("600 元") ? 0.92 : 0.55;
                                            items.add(new RerankItem(i, score));
                                        }
                                        items.sort(
                                                (a, b) ->
                                                        Double.compare(
                                                                b.relevanceScore(),
                                                                a.relevanceScore()));
                                        return items;
                                    });

                    SearchResult result =
                            ctx.searchService()
                                    .search("usr_1", List.of(kb.id()), "差旅住宿标准", 5, 2000, true);

                    assertEquals(List.of("keyword", "semantic", "rerank"), result.channels());
                    assertTrue(result.degradedReasons().isEmpty());
                    assertEquals(2, result.hits().size());
                    assertEquals("chk_2", result.hits().get(0).chunkId());
                    assertEquals(List.of("hybrid"), result.hits().get(0).channels());
                    assertEquals("chk_1", result.hits().get(1).chunkId());
                    assertTrue(
                            ctx.rerankServer()
                                    .lastDocuments()
                                    .contains("财务制度 | 第一章 差旅\n一级标题说明。"));
                    assertTrue(
                            ctx.rerankServer()
                                    .lastDocuments()
                                    .contains("财务制度 | 第二章 住宿\n二线城市住宿上限 600 元。"));
                });
    }

    @Test
    void rerankFiltersLowScoreChunksBeforeAdjacentMergeAndInheritsMaxScore() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPgAndQdrant(
                "kb_svc_rr_filt",
                true,
                null,
                ctx -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "usr_1", UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeBaseResponse kb =
                            ctx.knowledgeService()
                                    .createBase(
                                            "usr_1",
                                            new KnowledgeBaseRequest(
                                                    "FilterKB",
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
                            "usr_1",
                            "制度",
                            "差旅段落一。",
                            0,
                            "{\"kind\":\"text\"}",
                            ctx.embeddingClient().profileId(),
                            ctx.clock().instant());
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO knowledge_chunks (id, document_id, version_id,"
                                            + " ordinal, content, locator, token_count) VALUES"
                                            + " ('chk_2', 'doc_1', 'ver_1', 1, '差旅噪音段落二。',"
                                            + " '{\"kind\":\"text\"}'::jsonb, 10),"
                                            + " ('chk_3', 'doc_1', 'ver_1', 2, '差旅段落三。',"
                                            + " '{\"kind\":\"text\"}'::jsonb, 10),"
                                            + " ('chk_4', 'doc_1', 'ver_1', 3, '差旅段落四。',"
                                            + " '{\"kind\":\"text\"}'::jsonb, 10)");
                    ctx.indexService()
                            .indexVersion(
                                    "ver_1", kb.id(), "制度", ctx.embeddingClient().profileId());

                    ctx.rerankServer()
                            .setScorer(
                                    docs -> {
                                        List<RerankItem> items = new ArrayList<>();
                                        for (int i = 0; i < docs.size(); i++) {
                                            String d = docs.get(i);
                                            double s =
                                                    d.contains("段落四")
                                                            ? 0.92
                                                            : d.contains("段落一")
                                                                    ? 0.85
                                                                    : d.contains("段落三")
                                                                            ? 0.60
                                                                            : 0.15;
                                            items.add(new RerankItem(i, s));
                                        }
                                        items.sort(
                                                (a, b) ->
                                                        Double.compare(
                                                                b.relevanceScore(),
                                                                a.relevanceScore()));
                                        return items;
                                    });

                    SearchResult result =
                            ctx.searchService()
                                    .search("usr_1", List.of(kb.id()), "差旅", 5, 2000, true);

                    assertEquals(2, result.hits().size());
                    assertEquals(List.of("chk_3", "chk_4"), result.hits().get(0).chunkIds());
                    assertEquals(0.92, result.hits().get(0).rank(), 1e-6);
                    assertEquals(List.of("chk_1"), result.hits().get(1).chunkIds());
                    assertEquals(0.85, result.hits().get(1).rank(), 1e-6);
                });
    }

    @Test
    void rerankThresholdGateFailureFallbackAndInactiveFiltering() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPgAndQdrant(
                "kb_svc_rr_gate",
                true,
                null,
                ctx -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "usr_1", UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeBaseResponse kb =
                            ctx.knowledgeService()
                                    .createBase(
                                            "usr_1",
                                            new KnowledgeBaseRequest(
                                                    "GateKB",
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
                            "usr_1",
                            "制度",
                            "差旅有效内容。",
                            0,
                            "{\"kind\":\"text\"}",
                            ctx.embeddingClient().profileId(),
                            ctx.clock().instant());
                    ctx.indexService()
                            .indexVersion(
                                    "ver_1", kb.id(), "制度", ctx.embeddingClient().profileId());

                    // 1. Single candidate below minScore -> empty hits, rerank channel present
                    ctx.rerankServer().setScorer(docs -> List.of(new RerankItem(0, 0.10)));
                    SearchResult gated =
                            ctx.searchService()
                                    .search("usr_1", List.of(kb.id()), "差旅", 5, 2000, true);
                    assertTrue(gated.hits().isEmpty());
                    assertTrue(gated.channels().contains("rerank"));
                    assertTrue(gated.degradedReasons().isEmpty());

                    // 2. Rerank failure -> falls back to RRF and marks rerank_unavailable
                    ctx.rerankServer().setAlwaysFail(true, 503);
                    SearchResult fallback =
                            ctx.searchService()
                                    .search("usr_1", List.of(kb.id()), "差旅", 5, 2000, true);
                    assertEquals(List.of("keyword", "semantic"), fallback.channels());
                    assertFalse(fallback.channels().contains("rerank"));
                    assertEquals(List.of("rerank_unavailable"), fallback.degradedReasons());
                    assertEquals(1, fallback.hits().size());
                    assertEquals("chk_1", fallback.hits().get(0).chunkId());

                    // 3. Inactive document chunk is filtered before calling rerank
                    ctx.rerankServer().setAlwaysFail(false, 200);
                    ctx.rerankServer().setScorer(docs -> List.of(new RerankItem(0, 0.88)));
                    KnowledgeIntegrationTestSupport.seedActiveDocumentWithChunk(
                            ctx.jdbc(),
                            kb.id(),
                            "doc_2",
                            "ver_2",
                            "chk_inactive",
                            "usr_1",
                            "制度",
                            "差旅已过期内容。",
                            0,
                            "{\"kind\":\"text\"}",
                            ctx.embeddingClient().profileId(),
                            ctx.clock().instant());
                    ctx.indexService()
                            .indexVersion(
                                    "ver_2", kb.id(), "制度", ctx.embeddingClient().profileId());
                    ctx.jdbc()
                            .update(
                                    "UPDATE knowledge_documents SET active_version_id = NULL WHERE"
                                            + " id = 'doc_2'");

                    SearchResult filtered =
                            ctx.searchService()
                                    .search("usr_1", List.of(kb.id()), "差旅", 5, 2000, true);
                    assertEquals(List.of("制度\n差旅有效内容。"), ctx.rerankServer().lastDocuments());
                    assertEquals(1, filtered.hits().size());
                    assertEquals("chk_1", filtered.hits().get(0).chunkId());
                });
    }
}
