package com.athena.knowledge.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import com.athena.knowledge.client.QdrantClient;
import com.athena.knowledge.client.RemoteEmbeddingClient;
import com.athena.knowledge.pipeline.ChineseTokenizer;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

class KnowledgeReindexServiceTest {
    @Test
    void keywordRefreshPreservesFrequenciesAndNeverCallsEmbeddingOrUpsert() {
        var jdbc = mock(JdbcTemplate.class);
        var qdrant = mock(QdrantClient.class);
        var embeddings = mock(RemoteEmbeddingClient.class);
        when(jdbc.queryForObject(anyString(), eq(Long.class))).thenReturn(0L);
        Map<String, Object> row = Map.of(
                "id", "c1",
                "document_id", "d1",
                "version_id", "v1",
                "knowledge_base_id", "kb1",
                "profile_id", "p1",
                "title", "标题",
                "content", "报销 报销 报销",
                "locator", "{\"kind\":\"text\"}");
        when(jdbc.queryForList(anyString(), eq(""), eq(100))).thenReturn(List.of(row));
        when(jdbc.queryForList(anyString(), eq("c1"), eq(100))).thenReturn(List.of());
        when(jdbc.queryForList(anyString(), eq(String.class), eq(""), eq(100))).thenReturn(List.of("c1"));
        when(jdbc.queryForList(anyString(), eq(String.class), eq("c1"), eq(100))).thenReturn(List.of());
        var service = new KnowledgeReindexService(jdbc, qdrant, embeddings, new ChineseTokenizer());
        service.refreshKeywords(null, 100, new PrintStream(new ByteArrayOutputStream()));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> texts = ArgumentCaptor.forClass(Map.class);
        verify(qdrant).updateIndexTexts(texts.capture());
        assertThat(texts.getValue()).containsKey("c1");
        assertThat(Collections.frequency(List.of(texts.getValue().get("c1").split(" ")), "报销")).isEqualTo(3);
        verify(qdrant, times(2)).verifyChunkIds(List.of("c1"));
        verify(qdrant, never()).initialize();
        verify(qdrant, never()).upsert(anyList());
        verifyNoInteractions(embeddings);
    }

    @Test
    void rebuildSkipsEmbeddingWhenEmbeddingServiceIsNotConfigured() {
        var jdbc = mock(JdbcTemplate.class);
        var qdrant = mock(QdrantClient.class);
        var embeddings = mock(RemoteEmbeddingClient.class);
        when(embeddings.isConfigured()).thenReturn(false);
        when(embeddings.profileId()).thenReturn("p1");
        when(jdbc.queryForObject(anyString(), eq(Long.class))).thenReturn(0L);
        Map<String, Object> row = Map.of(
                "id", "c1",
                "document_id", "d1",
                "version_id", "v1",
                "knowledge_base_id", "kb1",
                "profile_id", "p1",
                "title", "标题",
                "content", "报销流程",
                "locator", "{\"kind\":\"text\"}");
        when(jdbc.queryForList(anyString(), eq(""), eq(100))).thenReturn(List.of(row));
        when(jdbc.queryForList(anyString(), eq("c1"), eq(100))).thenReturn(List.of());
        when(jdbc.queryForList(anyString(), eq(String.class), eq(""), eq(100))).thenReturn(List.of("c1"));
        when(jdbc.queryForList(anyString(), eq(String.class), eq("c1"), eq(100))).thenReturn(List.of());

        var service = new KnowledgeReindexService(jdbc, qdrant, embeddings, new ChineseTokenizer());
        service.rebuild(null, 100, new PrintStream(new ByteArrayOutputStream()));

        verify(qdrant).initialize();
        verify(qdrant).upsert(anyList());
        verify(embeddings, never()).embed(anyList());
    }
}
