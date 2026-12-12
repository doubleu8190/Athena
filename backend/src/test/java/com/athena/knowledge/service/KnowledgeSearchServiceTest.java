package com.athena.knowledge.service;


import com.athena.knowledge.enums.ChunkLocatorKind;
import com.athena.access.enums.VisibilityScope;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.athena.knowledge.client.RemoteEmbeddingClient;
import com.athena.knowledge.client.QdrantClient;
import com.athena.config.AthenaProperties;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import com.athena.knowledge.client.RemoteRerankClient;
import com.athena.knowledge.client.RemoteRerankClient.RerankException;
import com.athena.knowledge.client.RemoteRerankClient.RerankItem;
import com.athena.knowledge.entity.KnowledgeBaseEntity;
import com.athena.knowledge.mapper.KnowledgeBaseMapper;
import com.athena.knowledge.mapper.KnowledgeChunkMapper;
import com.athena.knowledge.mapper.KnowledgeChunkMapper.ChunkProjection;
import com.athena.knowledge.model.KnowledgeModels.ChunkLocator;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseResponse;
import com.athena.knowledge.model.KnowledgeModels.SearchResult;
import com.athena.knowledge.pipeline.ChineseTokenizer;
import com.athena.llm.client.TokenCounter;
import com.athena.web.DomainException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class KnowledgeSearchServiceTest {

    private KnowledgeService knowledgeService;
    private KnowledgeBaseMapper baseMapper;
    private KnowledgeChunkMapper chunkMapper;
    private ChineseTokenizer tokenizer;
    private QdrantClient qdrant = mock(QdrantClient.class);
    private RemoteEmbeddingClient embeddingClient;
    private RemoteRerankClient rerankClient;
    private KnowledgeSearchService service;

    @BeforeEach
    void setUp() {
        knowledgeService = mock(KnowledgeService.class);
        baseMapper = mock(KnowledgeBaseMapper.class);
        chunkMapper = mock(KnowledgeChunkMapper.class);
        tokenizer = new ChineseTokenizer();
        embeddingClient = mock(RemoteEmbeddingClient.class);
        rerankClient = mock(RemoteRerankClient.class);

        when(embeddingClient.profileId()).thenReturn("prof_1");
        when(embeddingClient.isConfigured()).thenReturn(true);
        when(embeddingClient.getDimensions()).thenReturn(2);

        service = new KnowledgeSearchService(
                knowledgeService,
                baseMapper,
                chunkMapper,
                tokenizer,
                embeddingClient,
                new TokenCounter(),
                new AthenaProperties(),
                rerankClient, qdrant);
    }

    private static ChunkProjection chunk(String id, String docId, String verId, int ordinal, String text) {
        ChunkProjection c = new ChunkProjection();
        c.setId(id);
        c.setDocumentId(docId);
        c.setVersionId(verId);
        c.setKnowledgeBaseId("kb_1");
        c.setTitle("Guide");
        c.setContent(text);
        c.setOrdinal(ordinal);
        c.setLocator(new ChunkLocator(ChunkLocatorKind.TEXT));
        return c;
    }

    @Test
    void getChunk_andValidationErrors() {
        when(chunkMapper.getVisibleChunk("u1", "kb_1", "chk_missing")).thenReturn(null);
        assertThatThrownBy(() -> service.getChunk("u1", "kb_1", "chk_missing"))
                .isInstanceOf(DomainException.class)
                .hasMessage("chunk_not_found");

        when(chunkMapper.getVisibleChunk("u1", "kb_1", "chk_1"))
                .thenReturn(chunk("chk_1", "doc_1", "ver_1", 0, "hello"));
        assertThat(service.getChunk("u1", "kb_1", "chk_1").chunkId()).isEqualTo("chk_1");

        assertThatThrownBy(() -> service.search("u1", List.of("kb_1"), "  ", 5, 1000, true))
                .isInstanceOf(DomainException.class)
                .hasMessage("search_request_invalid");
        assertThatThrownBy(() -> service.search("u1", List.of(), "query", 5, 1000, true))
                .isInstanceOf(DomainException.class)
                .hasMessage("knowledge_base_ids_invalid");
        when(knowledgeService.filterReadableBaseIds("u1", List.of("kb_1"))).thenReturn(Set.of());
        assertThatThrownBy(() -> service.search("u1", List.of("kb_1"), "query", 5, 1000, false))
                .isInstanceOf(DomainException.class)
                .hasMessage("knowledge_base_not_found");
    }

    @Test
    void search_mergesAdjacentHitsAppliesRerankAndContextBudgetAndFallsBackOnRerankError() {
        ChunkProjection c0 = chunk("c0", "doc_1", "ver_1", 0, "First part of answer.");
        ChunkProjection c1 = chunk("c1", "doc_1", "ver_1", 1, "Second adjacent part.");
        when(embeddingClient.embed(List.of("deployment guide"))).thenReturn(List.of(new float[] {0.5f, 0.5f}));
        stubSearch(List.of(c0, c1), List.of(c1), List.of("c0", "c1"));

        // Rerank enabled and succeeds
        when(rerankClient.isConfigured()).thenReturn(true);
        when(rerankClient.getCandidateLimit()).thenReturn(10);
        when(rerankClient.getMinScore()).thenReturn(0.2);
        when(rerankClient.rerank(eq("deployment guide"), any(), anyInt()))
                .thenReturn(List.of(new RerankItem(0, 0.9), new RerankItem(1, 0.8)));

        SearchResult res = service.search("u1", List.of("kb_1"), "deployment guide", 5, 2000, true);
        assertThat(res.channels()).contains("keyword", "semantic", "rerank");
        assertThat(res.hits()).hasSize(1); // c0 and c1 merged!
        assertThat(res.hits().get(0).text()).contains("First part").contains("Second adjacent");

        // Rerank fails -> falls back to RRF ordering with degraded reason + tiny budget truncates text
        when(rerankClient.rerank(eq("deployment guide"), any(), anyInt()))
                .thenThrow(new RerankException("rerank_timeout", true));
        SearchResult fallback = service.search("u1", List.of("kb_1"), "deployment guide", 5, 3, true);
        assertThat(fallback.degradedReasons()).contains("rerank_unavailable");
        assertThat(fallback.hits()).hasSize(1);
    }

    @Test
    void resolveSearchableBaseIds_prioritizesProjectThenDeptThenCompany() {
        assertThat(service.resolveSearchableBaseIds("u1", "p1", List.of())).isEmpty();

        when(knowledgeService.filterReadableBaseIds("u1", List.of("kb_1", "kb_2"))).thenReturn(Set.of("kb_1"));
        assertThat(service.resolveSearchableBaseIds("u1", "p1", List.of("kb_1", "kb_2")))
                .contains(List.of("kb_1"));

        // Default resolution: project > department > company
        when(knowledgeService.listProjectBases("u1", "p1")).thenReturn(List.of(
                new KnowledgeBaseResponse("kb_proj", "Proj KB", null, VisibilityScope.PERSONAL, null, List.of(), Instant.now(), Instant.now())));
        KnowledgeBaseEntity deptKb = new KnowledgeBaseEntity();
        deptKb.setId("kb_dept");
        deptKb.setVisibilityScope(VisibilityScope.DEPARTMENT);
        KnowledgeBaseEntity compKb = new KnowledgeBaseEntity();
        compKb.setId("kb_comp");
        compKb.setVisibilityScope(VisibilityScope.COMPANY);
        when(baseMapper.selectList(any())).thenReturn(List.of(compKb, deptKb));
        when(knowledgeService.filterReadableBases("u1", List.of(compKb, deptKb))).thenReturn(List.of(compKb, deptKb));

        Optional<List<String>> resolved = service.resolveSearchableBaseIds("u1", "p1", null);
        assertThat(resolved).contains(List.of("kb_proj", "kb_dept", "kb_comp"));
    }

    @Test
    void embeddingFailureDegradesInsideQdrantAndOutageIsExplicit() {
        var c = chunk("c1", "d1", "v1", 0, "内容");
        stubSearch(List.of(c), List.of(), List.of("c1"));
        when(embeddingClient.embed(List.of("差旅"))).thenThrow(new RuntimeException("offline"));
        var result = service.search("u1", List.of("kb_1"), "差旅", 8, 1000, true);
        assertThat(result.channels()).containsExactly("keyword");
        assertThat(result.hits().get(0).channels()).containsExactly("keyword");
        assertThat(result.degradedReasons()).contains("semantic_unavailable");
        when(qdrant.query(org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyDouble(), org.mockito.ArgumentMatchers.anyInt()))
                .thenThrow(new QdrantClient.QdrantException("qdrant_http_503"));
        assertThatThrownBy(() -> service.search("u1", List.of("kb_1"), "差旅", 8, 1000, true))
                .isInstanceOf(DomainException.class).hasMessage("knowledge_search_unavailable");
    }

    @Test
    void noVisibleVersionsAvoidsRemoteCallsAndIncompatibleProfileIsReported() {
        org.mockito.Mockito.doReturn(Set.of("kb_1")).when(knowledgeService).filterReadableBaseIds("u1", List.of("kb_1"));
        assertThat(service.search("u1", List.of("kb_1"), "差旅", 8, 1000, true).hits()).isEmpty();
        org.mockito.Mockito.verifyNoInteractions(qdrant);
        org.mockito.Mockito.verify(embeddingClient, org.mockito.Mockito.never()).embed(any());
        var c = chunk("c1", "d1", "v1", 0, "内容");
        stubSearch(List.of(c), List.of(), List.of("c1"));
        when(chunkMapper.visibleVersions("u1", List.of("kb_1")))
                .thenReturn(List.of(new KnowledgeChunkMapper.VisibleVersion("v1", "old_profile")));
        when(embeddingClient.embed(List.of("差旅"))).thenReturn(List.of(new float[]{1,0}));
        assertThat(service.search("u1", List.of("kb_1"), "差旅", 8, 1000, true).degradedReasons())
                .contains("semantic_profile_incompatible");
    }

    @Test
    void fallsBackToBaseScopeWhenVisibleVersionsExceedLimit() {
        var c = chunk("c1", "d1", "v1", 0, "内容");
        List<KnowledgeChunkMapper.VisibleVersion> manyVersions = new ArrayList<>();
        for (int i = 0; i <= KnowledgeSearchService.MAX_VERSION_SCOPE_FILTER; i++) {
            manyVersions.add(new KnowledgeChunkMapper.VisibleVersion("v_" + i, "prof_1"));
        }
        org.mockito.Mockito.doReturn(Set.of("kb_1")).when(knowledgeService).filterReadableBaseIds("u1", List.of("kb_1"));
        when(chunkMapper.visibleVersions("u1", List.of("kb_1"))).thenReturn(manyVersions);
        when(embeddingClient.embed(List.of("差旅"))).thenReturn(List.of(new float[] {1, 0}));
        when(qdrant.query(
                        eq("base_id"),
                        eq(List.of("kb_1")),
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.any(),
                        eq("prof_1"),
                        org.mockito.ArgumentMatchers.anyDouble(),
                        eq(KnowledgeSearchService.CHANNEL_CANDIDATE_LIMIT * 2)))
                .thenReturn(List.of(new QdrantClient.RankedPoint("c1", 0.9)));
        when(chunkMapper.activeChunks(eq("u1"), eq(List.of("kb_1")), eq(List.of("c1"))))
                .thenReturn(List.of(c));

        var result = service.search("u1", List.of("kb_1"), "差旅", 8, 1000, true);
        assertThat(result.hits()).hasSize(1);
        assertThat(result.hits().get(0).chunkId()).isEqualTo("c1");
    }

    @Test
    void appliesScoreThresholdEvenWhenRerankDegradesToFallback() {
        ChunkProjection high = chunk("c_high", "doc_1", "ver_1", 0, "High score hit.");
        ChunkProjection low = chunk("c_low", "doc_2", "ver_2", 0, "Low score hit.");
        when(embeddingClient.embed(List.of("deployment guide"))).thenReturn(List.of(new float[] {0.5f, 0.5f}));
        stubSearch(List.of(high, low), List.of(), List.of("c_high", "c_low"));

        when(rerankClient.isConfigured()).thenReturn(true);
        when(rerankClient.getCandidateLimit()).thenReturn(10);
        when(rerankClient.rerank(eq("deployment guide"), any(), anyInt()))
                .thenThrow(new RerankException("rerank_timeout", true));

        SearchResult res = service.search("u1", List.of("kb_1"), "deployment guide", 5, 2000, true, true, 0.3);

        assertThat(res.degradedReasons()).contains("rerank_unavailable");
        assertThat(res.channels()).doesNotContain("rerank");
        assertThat(res.hits()).extracting(hit -> hit.chunkId()).containsExactly("c_high");
    }

    private void stubSearch(List<ChunkProjection> keyword, List<ChunkProjection> semantic, List<String> active) {
        Map<String, ChunkProjection> union = new LinkedHashMap<>();
        keyword.forEach(c -> union.put(c.getId(), c));
        semantic.forEach(c -> union.put(c.getId(), c));
        var versions = union.values().stream().map(c -> new KnowledgeChunkMapper.VisibleVersion(c.getVersionId(), embeddingClient.profileId())).distinct().toList();
        when(chunkMapper.visibleVersions("u1", List.of("kb_1"))).thenReturn(versions);
        List<QdrantClient.RankedPoint> points = new ArrayList<>();
        union.values().forEach(c -> points.add(new QdrantClient.RankedPoint(c.getId(), 0.5 / (points.size()+1))));
        when(qdrant.query(org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyDouble(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(points);
        when(chunkMapper.activeChunks(eq("u1"), eq(List.of("kb_1")), org.mockito.ArgumentMatchers.anyList()))
                .thenReturn(union.values().stream().filter(c -> active.contains(c.getId())).toList());
        org.mockito.Mockito.doReturn(Set.of("kb_1")).when(knowledgeService).filterReadableBaseIds("u1", List.of("kb_1"));
    }
}
