package com.athena.knowledge.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import com.athena.knowledge.mapper.KnowledgeChunkMapper.ChunkProjection;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseRequest;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseResponse;
import com.athena.knowledge.model.KnowledgeModels.SearchResult;
import com.athena.llm.client.TokenCounter;
import com.athena.project.model.ProjectModels.ProjectResponse;
import com.athena.project.service.ProjectService;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import com.athena.knowledge.client.RemoteEmbeddingClient;
import com.athena.knowledge.entity.KnowledgeBaseEntity;
import com.athena.knowledge.mapper.KnowledgeBaseMapper;
import com.athena.knowledge.mapper.KnowledgeChunkMapper;
import com.athena.knowledge.mapper.KnowledgeDocumentMapper;
import com.athena.knowledge.mapper.KnowledgeDocumentVersionMapper;
import com.athena.knowledge.mapper.KnowledgeJobMapper;
import com.athena.knowledge.mapper.KnowledgeRequestMapper;
import com.athena.knowledge.mapper.KnowledgeSourceMapper;
import com.athena.knowledge.mapper.ProjectKnowledgeBaseMapper;
import com.athena.knowledge.pipeline.ChineseTokenizer;
import com.athena.knowledge.pipeline.DocumentParserService;

/**
 * KnowledgeService 单元测试：验证三层权限隔离、混合检索 RRF 融合、相邻片段合并与项目知识库绑定。
 */
class KnowledgeServiceTest {

    private KnowledgeBaseMapper baseMapper;
    private KnowledgeSourceMapper sourceMapper;
    private KnowledgeDocumentMapper documentMapper;
    private KnowledgeDocumentVersionMapper versionMapper;
    private KnowledgeChunkMapper chunkMapper;
    private KnowledgeJobMapper jobMapper;
    private KnowledgeRequestMapper requestMapper;
    private ProjectKnowledgeBaseMapper projectKnowledgeMapper;
    private AccessPolicyService accessPolicyService;
    private ProjectService projectService;
    private ObjectStorageService objectStorageService;
    private RemoteEmbeddingClient embeddingClient;
    private KnowledgeService service;

    @BeforeEach
    void setUp() {
        baseMapper = mock(KnowledgeBaseMapper.class);
        sourceMapper = mock(KnowledgeSourceMapper.class);
        documentMapper = mock(KnowledgeDocumentMapper.class);
        versionMapper = mock(KnowledgeDocumentVersionMapper.class);
        chunkMapper = mock(KnowledgeChunkMapper.class);
        jobMapper = mock(KnowledgeJobMapper.class);
        requestMapper = mock(KnowledgeRequestMapper.class);
        projectKnowledgeMapper = mock(ProjectKnowledgeBaseMapper.class);
        accessPolicyService = mock(AccessPolicyService.class);
        projectService = mock(ProjectService.class);
        objectStorageService = mock(ObjectStorageService.class);
        embeddingClient = mock(RemoteEmbeddingClient.class);

        when(embeddingClient.profileId()).thenReturn("openai_compatible:BAAI/bge-m3:3");
        when(embeddingClient.getDimensions()).thenReturn(3);
        when(embeddingClient.isConfigured()).thenReturn(true);

        service =
                new KnowledgeService(
                        baseMapper,
                        sourceMapper,
                        documentMapper,
                        versionMapper,
                        chunkMapper,
                        jobMapper,
                        requestMapper,
                        projectKnowledgeMapper,
                        accessPolicyService,
                        projectService,
                        objectStorageService,
                        new DocumentParserService(),
                        new ChineseTokenizer(),
                        embeddingClient,
                        new TokenCounter(),
                        0.35,
                        Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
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
                service.search("usr_1", List.of("kb_1"), "差旅住宿标准", 5, 2000, true);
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
                service.resolveSearchableBaseIds("usr_1", null, List.of()));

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
                service.resolveSearchableBaseIds("usr_1", null, null);
        assertTrue(resolved.isPresent());
        // 部门库优先于公司库
        assertEquals(List.of("kb_dept", "kb_comp"), resolved.get());
    }
}
