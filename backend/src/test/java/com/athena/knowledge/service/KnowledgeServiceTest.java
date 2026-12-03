package com.athena.knowledge.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.access.model.AccessModels.ResolvedVisibilityConfig;
import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.service.AccessPolicyService;
import com.athena.access.model.ResourceType;
import com.athena.access.model.VisibilityScope;
import com.athena.knowledge.client.RemoteRerankClient;
import com.athena.knowledge.client.RemoteRerankClient.RerankException;
import com.athena.knowledge.client.RemoteRerankClient.RerankItem;
import com.athena.knowledge.mapper.KnowledgeChunkMapper.ChunkProjection;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseRequest;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseResponse;
import com.athena.knowledge.model.KnowledgeModels.SearchResult;
import com.athena.llm.client.TokenCounter;
import com.athena.project.model.ProjectModels.ProjectResponse;
import com.athena.project.service.ProjectService;
import com.athena.web.DomainException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import com.athena.knowledge.client.RemoteEmbeddingClient;
import com.athena.knowledge.entity.KnowledgeBaseEntity;
import com.athena.knowledge.mapper.KnowledgeBaseMapper;
import com.athena.knowledge.mapper.KnowledgeChunkMapper;
import com.athena.knowledge.mapper.KnowledgeJobMapper;
import com.athena.knowledge.mapper.ProjectKnowledgeBaseMapper;
import com.athena.knowledge.pipeline.ChineseTokenizer;

/**
 * KnowledgeService 单元测试：验证三层权限隔离、混合检索 RRF 融合、相邻片段合并与项目知识库绑定。
 */
class KnowledgeServiceTest {

    private KnowledgeBaseMapper baseMapper;
    private KnowledgeChunkMapper chunkMapper;
    private KnowledgeJobMapper jobMapper;
    private ProjectKnowledgeBaseMapper projectKnowledgeMapper;
    private AccessPolicyService accessPolicyService;
    private ProjectService projectService;
    private RemoteEmbeddingClient embeddingClient;
    private KnowledgeService service;
    private KnowledgeSearchService searchService;

    @BeforeEach
    void setUp() {
        baseMapper = mock(KnowledgeBaseMapper.class);
        chunkMapper = mock(KnowledgeChunkMapper.class);
        jobMapper = mock(KnowledgeJobMapper.class);
        projectKnowledgeMapper = mock(ProjectKnowledgeBaseMapper.class);
        accessPolicyService = mock(AccessPolicyService.class);
        projectService = mock(ProjectService.class);
        embeddingClient = mock(RemoteEmbeddingClient.class);

        when(embeddingClient.profileId()).thenReturn("openai_compatible:BAAI/bge-m3:3");
        when(embeddingClient.getDimensions()).thenReturn(3);
        when(embeddingClient.isConfigured()).thenReturn(true);

        service =
                new KnowledgeService(
                        baseMapper,
                        jobMapper,
                        projectKnowledgeMapper,
                        accessPolicyService,
                        projectService,
                        Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
        searchService =
                new KnowledgeSearchService(
                        service,
                        baseMapper,
                        chunkMapper,
                        new ChineseTokenizer(),
                        embeddingClient,
                        new TokenCounter(),
                        0.35);
    }

    @Test
    void createBaseValidatesThreeLayerVisibility() {
        when(accessPolicyService.resolveAndValidateVisibility(
                        eq("usr_1"),
                        eq(ResourceType.KNOWLEDGE_BASE),
                        eq(VisibilityScope.DEPARTMENT),
                        eq("dept_eng"),
                        any(),
                        eq(true),
                        eq(null),
                        eq(false)))
                .thenReturn(
                        new ResolvedVisibilityConfig(
                                VisibilityScope.DEPARTMENT, "dept_eng", List.of()));
        when(accessPolicyService.replaceResourceGrants(
                        eq(ResourceType.KNOWLEDGE_BASE), any(), anyList()))
                .thenReturn(List.of());

        KnowledgeBaseResponse res =
                service.createBase(
                        "usr_1",
                        new KnowledgeBaseRequest(
                                "研发制度库", "工程规范", "department", "dept_eng", null));
        assertEquals("研发制度库", res.name());
        assertEquals("department", res.visibilityScope());
        assertEquals("dept_eng", res.ownerDepartmentId());
        verify(baseMapper).insert(any(KnowledgeBaseEntity.class));
    }

    @Test
    void hybridSearchFusesKeywordAndSemanticAndMergesAdjacentChunks() {
        ChunkProjection p1 = new ChunkProjection();
        p1.setId("chk_1");
        p1.setDocumentId("doc_1");
        p1.setVersionId("ver_1");
        p1.setOrdinal(0);
        p1.setContent("差旅标准：一线城市住宿上限 800 元。");
        p1.setLocator(Map.of("kind", "text", "start_line", 1, "end_line", 1));
        p1.setTitle("财务制度");
        p1.setKnowledgeBaseId("kb_1");

        ChunkProjection p2 = new ChunkProjection();
        p2.setId("chk_2");
        p2.setDocumentId("doc_1");
        p2.setVersionId("ver_1");
        p2.setOrdinal(1);
        p2.setContent("二线城市住宿上限 600 元。");
        p2.setLocator(Map.of("kind", "text", "start_line", 2, "end_line", 2));
        p2.setTitle("财务制度");
        p2.setKnowledgeBaseId("kb_1");

        when(chunkMapper.searchKeyword(eq("usr_1"), eq(List.of("kb_1")), any(), anyInt()))
                .thenReturn(List.of(p1));
        when(embeddingClient.embed(List.of("差旅住宿标准"))).thenReturn(List.of(new float[] {0.1f, 0.2f, 0.3f}));
        when(chunkMapper.hasIncompatibleProfile(eq("usr_1"), eq(List.of("kb_1")), any()))
                .thenReturn(null);
        when(chunkMapper.searchSemantic(
                        eq("usr_1"), eq(List.of("kb_1")), any(), anyInt(), any(), any()))
                .thenReturn(List.of(p2));
        when(chunkMapper.filterActiveChunkIds(eq("usr_1"), anyList()))
                .thenReturn(List.of("chk_1", "chk_2"));

        SearchResult result =
                searchService.search("usr_1", List.of("kb_1"), "差旅住宿标准", 5, 2000, true);
        assertEquals(List.of("keyword", "semantic"), result.channels());
        assertEquals(1, result.hits().size());
        assertTrue(result.hits().get(0).text().contains("800 元"));
        assertTrue(result.hits().get(0).text().contains("600 元"));
        assertEquals(List.of("chk_1", "chk_2"), result.hits().get(0).chunkIds());
    }

    @Test
    void projectKnowledgeBindEnforcesLimitAndAccess() {
        when(projectService.get("usr_1", "proj_1"))
                .thenReturn(
                        new ProjectResponse(
                                "proj_1",
                                "P1",
                                null,
                                null,
                                List.of(),
                                Instant.now(),
                                Instant.now()));
        KnowledgeBaseEntity kb = new KnowledgeBaseEntity();
        kb.setId("kb_1");
        kb.setOwnerId("usr_1");
        kb.setVisibilityScope("personal");
        when(baseMapper.selectOne(any())).thenReturn(kb);
        when(projectKnowledgeMapper.existsBinding("proj_1", "kb_1")).thenReturn(0L);
        when(projectKnowledgeMapper.countProjectBases("usr_1", "proj_1")).thenReturn(20L);

        DomainException ex =
                assertThrows(
                        DomainException.class,
                        () -> service.bindProjectBase("usr_1", "proj_1", "kb_1"));
        assertEquals(HttpStatus.CONFLICT, ex.getStatus());
        assertEquals("project_knowledge_limit_reached", ex.getCode());
    }

    @Test
    void resolveSearchableBaseIdsHandlesExplicitEmptyAndDefaultScope() {
        // 显式传 [] 返回 Optional.empty()
        assertEquals(
                Optional.empty(),
                searchService.resolveSearchableBaseIds("usr_1", null, List.of()));

        // 未显式指定（null）时自动聚合可读的部门库与公司库
        KnowledgeBaseEntity deptKb = new KnowledgeBaseEntity();
        deptKb.setId("kb_dept");
        deptKb.setOwnerId("usr_admin");
        deptKb.setVisibilityScope("department");
        deptKb.setOwnerDepartmentId("dept_1");

        KnowledgeBaseEntity compKb = new KnowledgeBaseEntity();
        compKb.setId("kb_comp");
        compKb.setOwnerId("usr_super");
        compKb.setVisibilityScope("company");

        when(baseMapper.selectList(any())).thenReturn(List.of(compKb, deptKb));
        when(accessPolicyService.filterReadableTargets(
                        eq("usr_1"), eq(ResourceType.KNOWLEDGE_BASE), anyList()))
                .thenReturn(
                        List.of(
                                new ResourceAccessTarget(
                                        ResourceType.KNOWLEDGE_BASE,
                                        "kb_comp",
                                        VisibilityScope.COMPANY,
                                        "usr_super",
                                        null),
                                new ResourceAccessTarget(
                                        ResourceType.KNOWLEDGE_BASE,
                                        "kb_dept",
                                        VisibilityScope.DEPARTMENT,
                                        "usr_admin",
                                        "dept_1")));

        Optional<List<String>> resolved =
                searchService.resolveSearchableBaseIds("usr_1", null, null);
        assertTrue(resolved.isPresent());
        // 部门库优先于公司库
        assertEquals(List.of("kb_dept", "kb_comp"), resolved.get());
    }

    @Test
    void hybridSearchReordersWithRerankPassesContextTextAndExposesRerankChannel() {
        RemoteRerankClient rerankClient = configuredRerankMock();
        KnowledgeSearchService rerankSearchService = newSearchServiceWithRerank(rerankClient);

        ChunkProjection p1 =
                chunkProjection(
                        "chk_1",
                        "doc_1",
                        "ver_1",
                        0,
                        "一级标题说明。",
                        Map.of("kind", "markdown", "start_line", 1, "end_line", 5, "heading", "第一章 差旅"),
                        "财务制度");
        ChunkProjection p2 =
                chunkProjection(
                        "chk_2",
                        "doc_2",
                        "ver_2",
                        0,
                        "二线城市住宿上限 600 元。",
                        Map.of("kind", "markdown", "start_line", 6, "end_line", 10, "heading", "第二章 住宿"),
                        "财务制度");

        when(chunkMapper.searchKeyword(eq("usr_1"), eq(List.of("kb_1")), any(), anyInt()))
                .thenReturn(List.of(p1));
        when(embeddingClient.embed(List.of("差旅住宿标准")))
                .thenReturn(List.of(new float[] {0.1f, 0.2f, 0.3f}));
        when(chunkMapper.hasIncompatibleProfile(eq("usr_1"), eq(List.of("kb_1")), any()))
                .thenReturn(null);
        when(chunkMapper.searchSemantic(
                        eq("usr_1"), eq(List.of("kb_1")), any(), anyInt(), any(), any()))
                .thenReturn(List.of(p1, p2));
        when(chunkMapper.filterActiveChunkIds(eq("usr_1"), anyList()))
                .thenReturn(List.of("chk_1", "chk_2"));
        when(rerankClient.rerank(eq("差旅住宿标准"), anyList(), eq(2)))
                .thenReturn(List.of(new RerankItem(1, 0.92), new RerankItem(0, 0.55)));

        SearchResult result =
                rerankSearchService.search("usr_1", List.of("kb_1"), "差旅住宿标准", 5, 2000, true);

        assertEquals(List.of("keyword", "semantic", "rerank"), result.channels());
        assertTrue(result.degradedReasons().isEmpty());
        assertEquals(2, result.hits().size());
        assertEquals("chk_2", result.hits().get(0).chunkId());
        assertEquals(List.of("semantic"), result.hits().get(0).channels());
        assertEquals("chk_1", result.hits().get(1).chunkId());
        assertEquals(List.of("keyword", "semantic"), result.hits().get(1).channels());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> docsCaptor = ArgumentCaptor.forClass(List.class);
        verify(rerankClient).rerank(eq("差旅住宿标准"), docsCaptor.capture(), eq(2));
        assertEquals(
                List.of(
                        "财务制度 | 第一章 差旅\n一级标题说明。",
                        "财务制度 | 第二章 住宿\n二线城市住宿上限 600 元。"),
                docsCaptor.getValue());
    }

    @Test
    void rerankFiltersLowScoreChunksBeforeAdjacentMergeAndInheritsMaxScore() {
        RemoteRerankClient rerankClient = configuredRerankMock();
        KnowledgeSearchService rerankSearchService = newSearchServiceWithRerank(rerankClient);

        ChunkProjection p1 = chunkProjection("chk_1", "doc_1", "ver_1", 0, "段落一。", Map.of("kind", "text"), "制度");
        ChunkProjection p2 = chunkProjection("chk_2", "doc_1", "ver_1", 1, "噪音段落二。", Map.of("kind", "text"), "制度");
        ChunkProjection p3 = chunkProjection("chk_3", "doc_1", "ver_1", 2, "段落三。", Map.of("kind", "text"), "制度");
        ChunkProjection p4 = chunkProjection("chk_4", "doc_1", "ver_1", 3, "段落四。", Map.of("kind", "text"), "制度");

        when(chunkMapper.searchKeyword(eq("usr_1"), eq(List.of("kb_1")), any(), anyInt()))
                .thenReturn(List.of(p1, p2, p3, p4));
        when(embeddingClient.embed(List.of("差旅")))
                .thenReturn(List.of(new float[] {0.1f, 0.2f, 0.3f}));
        when(chunkMapper.hasIncompatibleProfile(eq("usr_1"), eq(List.of("kb_1")), any()))
                .thenReturn(null);
        when(chunkMapper.searchSemantic(
                        eq("usr_1"), eq(List.of("kb_1")), any(), anyInt(), any(), any()))
                .thenReturn(List.of());
        when(chunkMapper.filterActiveChunkIds(eq("usr_1"), anyList()))
                .thenReturn(List.of("chk_1", "chk_2", "chk_3", "chk_4"));
        when(rerankClient.rerank(eq("差旅"), anyList(), eq(4)))
                .thenReturn(
                        List.of(
                                new RerankItem(3, 0.92),
                                new RerankItem(0, 0.85),
                                new RerankItem(2, 0.60),
                                new RerankItem(1, 0.15)));

        SearchResult result =
                rerankSearchService.search("usr_1", List.of("kb_1"), "差旅", 5, 2000, true);

        assertEquals(2, result.hits().size());
        assertEquals(List.of("chk_3", "chk_4"), result.hits().get(0).chunkIds());
        assertEquals(0.92, result.hits().get(0).rank(), 1e-6);
        assertEquals(List.of("chk_1"), result.hits().get(1).chunkIds());
        assertEquals(0.85, result.hits().get(1).rank(), 1e-6);
    }

    @Test
    void rerankAllBelowThresholdReturnsEmptyHits() {
        RemoteRerankClient rerankClient = configuredRerankMock();
        KnowledgeSearchService rerankSearchService = newSearchServiceWithRerank(rerankClient);

        ChunkProjection p1 = chunkProjection("chk_1", "doc_1", "ver_1", 0, "弱相关片段一。", Map.of("kind", "text"), "文档");
        ChunkProjection p2 = chunkProjection("chk_2", "doc_2", "ver_2", 0, "弱相关片段二。", Map.of("kind", "text"), "文档");

        when(chunkMapper.searchKeyword(eq("usr_1"), eq(List.of("kb_1")), any(), anyInt()))
                .thenReturn(List.of(p1, p2));
        when(embeddingClient.embed(List.of("差旅")))
                .thenReturn(List.of(new float[] {0.1f, 0.2f, 0.3f}));
        when(chunkMapper.hasIncompatibleProfile(eq("usr_1"), eq(List.of("kb_1")), any()))
                .thenReturn(null);
        when(chunkMapper.searchSemantic(
                        eq("usr_1"), eq(List.of("kb_1")), any(), anyInt(), any(), any()))
                .thenReturn(List.of());
        when(chunkMapper.filterActiveChunkIds(eq("usr_1"), anyList()))
                .thenReturn(List.of("chk_1", "chk_2"));
        when(rerankClient.rerank(eq("差旅"), anyList(), eq(2)))
                .thenReturn(List.of(new RerankItem(0, 0.19), new RerankItem(1, 0.05)));

        SearchResult result =
                rerankSearchService.search("usr_1", List.of("kb_1"), "差旅", 5, 2000, true);

        assertTrue(result.hits().isEmpty());
        assertTrue(result.channels().contains("rerank"));
        assertTrue(result.degradedReasons().isEmpty());
    }

    @Test
    void rerankGatesSingleCandidateWithMinScore() {
        RemoteRerankClient rerankClient = configuredRerankMock();
        KnowledgeSearchService rerankSearchService = newSearchServiceWithRerank(rerankClient);

        ChunkProjection p1 = chunkProjection("chk_1", "doc_1", "ver_1", 0, "单条弱相关内容。", Map.of("kind", "text"), "文档");

        when(chunkMapper.searchKeyword(eq("usr_1"), eq(List.of("kb_1")), any(), anyInt()))
                .thenReturn(List.of(p1));
        when(embeddingClient.embed(List.of("差旅")))
                .thenReturn(List.of(new float[] {0.1f, 0.2f, 0.3f}));
        when(chunkMapper.hasIncompatibleProfile(eq("usr_1"), eq(List.of("kb_1")), any()))
                .thenReturn(null);
        when(chunkMapper.searchSemantic(
                        eq("usr_1"), eq(List.of("kb_1")), any(), anyInt(), any(), any()))
                .thenReturn(List.of());
        when(chunkMapper.filterActiveChunkIds(eq("usr_1"), anyList()))
                .thenReturn(List.of("chk_1"));
        when(rerankClient.rerank(eq("差旅"), anyList(), eq(1)))
                .thenReturn(List.of(new RerankItem(0, 0.10)));

        SearchResult result =
                rerankSearchService.search("usr_1", List.of("kb_1"), "差旅", 5, 2000, true);

        verify(rerankClient).rerank(eq("差旅"), anyList(), eq(1));
        assertTrue(result.hits().isEmpty());
        assertTrue(result.channels().contains("rerank"));
    }

    @Test
    void rerankFailureFallsBackToRrfAndMarksDegradedReason() {
        RemoteRerankClient rerankClient = configuredRerankMock();
        KnowledgeSearchService rerankSearchService = newSearchServiceWithRerank(rerankClient);

        ChunkProjection p1 = chunkProjection("chk_1", "doc_1", "ver_1", 0, "主命中片段。", Map.of("kind", "text"), "制度");
        ChunkProjection p2 = chunkProjection("chk_2", "doc_2", "ver_2", 0, "次命中片段。", Map.of("kind", "text"), "制度");

        when(chunkMapper.searchKeyword(eq("usr_1"), eq(List.of("kb_1")), any(), anyInt()))
                .thenReturn(List.of(p1));
        when(embeddingClient.embed(List.of("差旅")))
                .thenReturn(List.of(new float[] {0.1f, 0.2f, 0.3f}));
        when(chunkMapper.hasIncompatibleProfile(eq("usr_1"), eq(List.of("kb_1")), any()))
                .thenReturn(null);
        when(chunkMapper.searchSemantic(
                        eq("usr_1"), eq(List.of("kb_1")), any(), anyInt(), any(), any()))
                .thenReturn(List.of(p1, p2));
        when(chunkMapper.filterActiveChunkIds(eq("usr_1"), anyList()))
                .thenReturn(List.of("chk_1", "chk_2"));
        when(rerankClient.rerank(eq("差旅"), anyList(), eq(2)))
                .thenThrow(new RerankException("rerank_upstream_error", true));

        SearchResult result =
                rerankSearchService.search("usr_1", List.of("kb_1"), "差旅", 5, 2000, true);

        assertEquals(List.of("keyword", "semantic"), result.channels());
        assertFalse(result.channels().contains("rerank"));
        assertEquals(List.of("rerank_unavailable"), result.degradedReasons());
        assertEquals(2, result.hits().size());
        assertEquals("chk_1", result.hits().get(0).chunkId());
        assertEquals("chk_2", result.hits().get(1).chunkId());
        assertEquals(2.0 / 61, result.hits().get(0).rank(), 1e-9);
        assertEquals(1.0 / 62, result.hits().get(1).rank(), 1e-9);
    }

    @Test
    void inactiveChunksAreFilteredBeforeCallingRerank() {
        RemoteRerankClient rerankClient = configuredRerankMock();
        KnowledgeSearchService rerankSearchService = newSearchServiceWithRerank(rerankClient);

        ChunkProjection active = chunkProjection("chk_active", "doc_1", "ver_1", 0, "有效内容。", Map.of("kind", "text"), "制度");
        ChunkProjection inactive = chunkProjection("chk_inactive", "doc_2", "ver_1", 0, "已过期内容。", Map.of("kind", "text"), "制度");

        when(chunkMapper.searchKeyword(eq("usr_1"), eq(List.of("kb_1")), any(), anyInt()))
                .thenReturn(List.of(active, inactive));
        when(embeddingClient.embed(List.of("差旅")))
                .thenReturn(List.of(new float[] {0.1f, 0.2f, 0.3f}));
        when(chunkMapper.hasIncompatibleProfile(eq("usr_1"), eq(List.of("kb_1")), any()))
                .thenReturn(null);
        when(chunkMapper.searchSemantic(
                        eq("usr_1"), eq(List.of("kb_1")), any(), anyInt(), any(), any()))
                .thenReturn(List.of());
        when(chunkMapper.filterActiveChunkIds(eq("usr_1"), anyList()))
                .thenReturn(List.of("chk_active"));
        when(rerankClient.rerank(eq("差旅"), anyList(), eq(1)))
                .thenReturn(List.of(new RerankItem(0, 0.88)));

        SearchResult result =
                rerankSearchService.search("usr_1", List.of("kb_1"), "差旅", 5, 2000, true);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> docsCaptor = ArgumentCaptor.forClass(List.class);
        verify(rerankClient).rerank(eq("差旅"), docsCaptor.capture(), eq(1));
        assertEquals(List.of("制度\n有效内容。"), docsCaptor.getValue());
        verify(chunkMapper).filterActiveChunkIds(eq("usr_1"), anyList());
        assertEquals(1, result.hits().size());
        assertEquals("chk_active", result.hits().get(0).chunkId());
    }

    private RemoteRerankClient configuredRerankMock() {
        RemoteRerankClient rerankClient = mock(RemoteRerankClient.class);
        when(rerankClient.isConfigured()).thenReturn(true);
        when(rerankClient.getCandidateLimit()).thenReturn(32);
        when(rerankClient.getMinScore()).thenReturn(0.2);
        return rerankClient;
    }

    private KnowledgeSearchService newSearchServiceWithRerank(RemoteRerankClient rerankClient) {
        return new KnowledgeSearchService(
                service,
                baseMapper,
                chunkMapper,
                new ChineseTokenizer(),
                embeddingClient,
                new TokenCounter(),
                0.35,
                rerankClient);
    }

    private static ChunkProjection chunkProjection(
            String id,
            String documentId,
            String versionId,
            int ordinal,
            String content,
            Map<String, Object> locator,
            String title) {
        ChunkProjection p = new ChunkProjection();
        p.setId(id);
        p.setDocumentId(documentId);
        p.setVersionId(versionId);
        p.setOrdinal(ordinal);
        p.setContent(content);
        p.setLocator(locator);
        p.setTitle(title);
        p.setKnowledgeBaseId("kb_1");
        return p;
    }
}
