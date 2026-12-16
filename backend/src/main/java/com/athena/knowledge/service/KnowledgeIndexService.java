package com.athena.knowledge.service;

import com.athena.knowledge.enums.ChunkLocatorKind;
import com.athena.config.JacksonConfig;
import com.athena.knowledge.client.QdrantClient;
import com.athena.knowledge.client.RemoteEmbeddingClient;
import com.athena.knowledge.mapper.KnowledgeChunkMapper;
import com.athena.knowledge.mapper.KnowledgeIndexStageMapper;
import com.athena.knowledge.pipeline.ChineseTokenizer;
import com.athena.knowledge.pipeline.TextChunker;
import com.athena.knowledge.model.KnowledgeModels.ChunkLocator;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Service;

/** Builds remote indexes from durable slice identities, never re-parses the original document. */
@Service
public class KnowledgeIndexService {
    private final KnowledgeChunkMapper chunks;
    private final KnowledgeIndexStageMapper stages;
    private final QdrantClient qdrant;
    private final RemoteEmbeddingClient embeddings;
    private final ChineseTokenizer tokenizer;

    public KnowledgeIndexService(KnowledgeChunkMapper chunks, KnowledgeIndexStageMapper stages,
            QdrantClient qdrant, RemoteEmbeddingClient embeddings, ChineseTokenizer tokenizer) {
        this.chunks = chunks;
        this.stages = stages;
        this.qdrant = qdrant;
        this.embeddings = embeddings;
        this.tokenizer = tokenizer;
    }

    public void indexVersion(String versionId, String baseId, String title, String profileId) {
        var rows = chunks.versionChunks(versionId);
        var saved = stages.load(versionId);
        boolean reusable = saved.size() == rows.size() && saved.stream().allMatch(s -> title.equals(s.indexedTitle()));
        List<String> texts = rows.stream().map(c -> TextChunker.buildIndexText(c.content(),
                c.locator() != null ? c.locator() : new ChunkLocator(ChunkLocatorKind.TEXT), title)).toList();
        List<float[]> vectors =
                !reusable && embeddings.isConfigured() && embeddings.profileId().equals(profileId)
                        ? embedBatch(embeddings, texts)
                        : List.of();
        List<QdrantClient.IndexPoint> points = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            float[] vector = reusable ? vector(saved.get(i).vector()) : vectors.isEmpty() ? null : vectors.get(i);
            points.add(buildIndexPoint(row.id(), baseId, row.documentId(), versionId, profileId, texts.get(i), vector));
        }
        if (points.isEmpty()) {
            throw new IllegalStateException("knowledge_index_chunks_missing");
        }
        qdrant.upsert(points);
    }

    public QdrantClient.IndexPoint buildIndexPoint(
            String chunkId, String baseId, String documentId, String versionId,
            String profileId, String indexText, float[] vector) {
        return new QdrantClient.IndexPoint(
                chunkId, baseId, documentId, versionId, profileId,
                tokenizer.buildSearchDocumentText(indexText), vector);
    }

    public static List<float[]> embedBatch(RemoteEmbeddingClient embeddings, List<String> texts) {
        List<float[]> vectors = embeddings.embed(texts);
        if (vectors.size() != texts.size()) {
            throw new RemoteEmbeddingClient.EmbeddingException("embedding_count_mismatch", false);
        }
        return vectors;
    }

    public static String json(Object value) {
        try {
            return JacksonConfig.sharedJsonMapper().writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalArgumentException("knowledge_index_serialization_failed");
        }
    }

    public static float[] vector(String json) {
        if (json == null || "null".equals(json)) {
            return null;
        }
        try {
            return JacksonConfig.sharedJsonMapper().readValue(json, float[].class);
        } catch (Exception e) {
            throw new IllegalArgumentException("knowledge_index_vector_invalid");
        }
    }
}
