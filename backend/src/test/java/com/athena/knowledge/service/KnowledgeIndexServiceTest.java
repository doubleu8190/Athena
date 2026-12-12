package com.athena.knowledge.service;

import com.athena.knowledge.enums.ChunkLocatorKind;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.athena.knowledge.client.QdrantClient;
import com.athena.knowledge.client.RemoteEmbeddingClient;
import com.athena.knowledge.mapper.KnowledgeChunkMapper;
import com.athena.knowledge.mapper.KnowledgeIndexStageMapper;
import com.athena.knowledge.model.KnowledgeModels.ChunkLocator;
import com.athena.knowledge.pipeline.ChineseTokenizer;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class KnowledgeIndexServiceTest {
    @Test
    void reusesStagedVectorAndBuildsCurrentLexicalText() {
        var chunks = mock(KnowledgeChunkMapper.class);
        var stages = mock(KnowledgeIndexStageMapper.class);
        var qdrant = mock(QdrantClient.class);
        var embeddings = mock(RemoteEmbeddingClient.class);
        var row = new KnowledgeChunkMapper.ChunkProjection();
        row.setId("c1");
        row.setDocumentId("d1");
        row.setContent("报销 报销 报销");
        row.setLocator(new ChunkLocator(ChunkLocatorKind.TEXT));
        when(chunks.versionChunks("v1")).thenReturn(List.of(row));
        when(stages.load("v1")).thenReturn(List.of(new KnowledgeIndexStageMapper.Stage("[1,0]", "Title")));
        new KnowledgeIndexService(chunks, stages, qdrant, embeddings, new ChineseTokenizer())
                .indexVersion("v1", "kb1", "Title", "p1");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<QdrantClient.IndexPoint>> points = ArgumentCaptor.forClass(List.class);
        verify(qdrant).upsert(points.capture());
        var point = points.getValue().get(0);
        assertThat(point.vector()).containsExactly(1, 0);
        assertThat(Collections.frequency(List.of(point.text().split(" ")), "报销")).isEqualTo(3);
        verifyNoInteractions(embeddings);
    }
}
