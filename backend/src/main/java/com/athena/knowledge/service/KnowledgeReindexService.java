package com.athena.knowledge.service;

import com.athena.knowledge.enums.ChunkLocatorKind;
import com.athena.config.JacksonConfig;
import com.athena.knowledge.client.QdrantClient;
import com.athena.knowledge.client.RemoteEmbeddingClient;
import com.athena.knowledge.model.KnowledgeModels.ChunkLocator;
import com.athena.knowledge.pipeline.ChineseTokenizer;
import com.athena.knowledge.pipeline.TextChunker;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Offline, keyset-paginated backfill. Checkpoints advance only after Qdrant
 * acknowledged a full batch.
 */
@Service
public class KnowledgeReindexService {
    private final JdbcTemplate jdbc;
    private final QdrantClient qdrant;
    private final RemoteEmbeddingClient embeddings;
    private final ChineseTokenizer tokenizer;

    public KnowledgeReindexService(
            JdbcTemplate jdbc,
            QdrantClient qdrant,
            RemoteEmbeddingClient embeddings,
            ChineseTokenizer tokenizer) {
        this.jdbc = jdbc;
        this.qdrant = qdrant;
        this.embeddings = embeddings;
        this.tokenizer = tokenizer;
    }

    public void rebuild(String afterId, int pageSize, PrintStream out) {
        rebuild(afterId, pageSize, out, false);
    }

    public void refreshKeywords(String afterId, int pageSize, PrintStream out) {
        rebuild(afterId, pageSize, out, true);
    }

    private void rebuild(String afterId, int pageSize, PrintStream out, boolean keywordsOnly) {
        validateRebuildPreconditions(pageSize);
        if (!keywordsOnly) {
            qdrant.initialize();
        }
        String cursor = afterId == null ? "" : afterId;
        long indexed = 0;
        long incompatible = 0;
        long regenerated = 0;
        while (true) {
            List<Map<String, Object>> rows = fetchActiveChunkBatch(cursor, pageSize);
            if (rows.isEmpty()) {
                break;
            }
            BatchPlan plan = buildIndexBatch(rows, keywordsOnly);
            incompatible += plan.incompatible();
            regenerated += attachEmbeddings(plan.points(), plan.embeddingIndices(), plan.embeddingTexts());
            writeBatchToQdrant(plan.points(), keywordsOnly);
            indexed += plan.points().size();
            cursor = plan.points().get(plan.points().size() - 1).chunkId();
            out.printf("indexed=%d incompatible=%d regenerated=%d after_chunk_id=%s%n",
                    indexed, incompatible, regenerated, cursor);
        }
        long verified = verifyAllActiveChunks(pageSize);
        out.printf("knowledge_reindex_verified active_chunks=%d keywords_only=%s%n", verified, keywordsOnly);
        out.printf("knowledge_reindex_completed indexed=%d incompatible=%d regenerated=%d collection_points=%d%n",
                indexed, incompatible, regenerated, qdrant.count());
    }

    private void validateRebuildPreconditions(int pageSize) {
        if (pageSize < 1 || pageSize > 1000) {
            throw new IllegalArgumentException("knowledge_reindex_page_size_invalid");
        }
        Long pending = jdbc.queryForObject(
                "SELECT count(*) FROM knowledge_jobs WHERE status IN ('queued','retry','processing')", Long.class);
        if (pending != null && pending > 0) {
            throw new IllegalStateException("knowledge_reindex_jobs_not_drained");
        }
    }

    private List<Map<String, Object>> fetchActiveChunkBatch(String cursor, int pageSize) {
        return jdbc.queryForList("""
                SELECT c.id, c.document_id, c.version_id, c.content, c.locator::text AS locator,
                       d.title, d.knowledge_base_id, v.embedding_profile_id
                FROM knowledge_chunks c
                JOIN knowledge_documents d ON d.id=c.document_id AND d.active_version_id=c.version_id
                JOIN knowledge_document_versions v ON v.id=c.version_id
                JOIN knowledge_bases kb ON kb.id=d.knowledge_base_id
                WHERE d.deleted_at IS NULL AND kb.deleted_at IS NULL AND c.id > ?
                ORDER BY c.id LIMIT ?
                """, cursor, pageSize);
    }

    private record BatchPlan(
            List<QdrantClient.IndexPoint> points,
            List<Integer> embeddingIndices,
            List<String> embeddingTexts,
            long incompatible) {
    }

    private BatchPlan buildIndexBatch(List<Map<String, Object>> rows, boolean keywordsOnly) {
        List<QdrantClient.IndexPoint> points = new ArrayList<>();
        List<Integer> embeddingIndices = new ArrayList<>();
        List<String> embeddingTexts = new ArrayList<>();
        long incompatible = 0;
        for (var row : rows) {
            String profile = (String) row.get("embedding_profile_id");
            boolean compatible = !keywordsOnly && embeddings.isConfigured() && embeddings.profileId().equals(profile);
            String text = TextChunker.buildIndexText(
                    (String) row.get("content"),
                    locator((String) row.get("locator")),
                    (String) row.get("title"));
            if (!keywordsOnly && !compatible) {
                incompatible++;
            }
            if (compatible) {
                embeddingIndices.add(points.size());
                embeddingTexts.add(text);
            }
            points.add(new QdrantClient.IndexPoint(
                    (String) row.get("id"),
                    (String) row.get("knowledge_base_id"),
                    (String) row.get("document_id"),
                    (String) row.get("version_id"),
                    profile,
                    tokenizer.buildSearchDocumentText(text),
                    null));
        }
        return new BatchPlan(points, embeddingIndices, embeddingTexts, incompatible);
    }

    private long attachEmbeddings(
            List<QdrantClient.IndexPoint> points,
            List<Integer> embeddingIndices,
            List<String> embeddingTexts) {
        if (embeddingIndices.isEmpty()) {
            return 0;
        }
        List<float[]> vectors = embeddings.embed(embeddingTexts);
        if (vectors.size() != embeddingIndices.size()) {
            throw new IllegalStateException("embedding_count_mismatch");
        }
        for (int i = 0; i < embeddingIndices.size(); i++) {
            int at = embeddingIndices.get(i);
            var p = points.get(at);
            points.set(at, new QdrantClient.IndexPoint(
                    p.chunkId(), p.baseId(), p.documentId(), p.versionId(), p.profileId(), p.text(), vectors.get(i)));
        }
        return vectors.size();
    }

    @SuppressWarnings("null")
    private void writeBatchToQdrant(List<QdrantClient.IndexPoint> points, boolean keywordsOnly) {
        if (!keywordsOnly) {
            qdrant.upsert(points);
            return;
        }
        // set_payload does not create missing points. Fail before advancing the
        // checkpoint.
        qdrant.verifyChunkIds(points.stream().map(QdrantClient.IndexPoint::chunkId).toList());
        Map<String, String> chunkTexts = new LinkedHashMap<>(points.size());
        for (var point : points) {
            chunkTexts.put(point.chunkId(), point.text());
        }
        qdrant.updateIndexTexts(chunkTexts);
    }

    private long verifyAllActiveChunks(int pageSize) {
        String verifyCursor = "";
        long verified = 0;
        while (true) {
            List<String> ids = jdbc.queryForList("""
                    SELECT c.id FROM knowledge_chunks c
                    JOIN knowledge_documents d ON d.id=c.document_id AND d.active_version_id=c.version_id
                    JOIN knowledge_bases kb ON kb.id=d.knowledge_base_id
                    WHERE d.deleted_at IS NULL AND kb.deleted_at IS NULL AND c.id > ?
                    ORDER BY c.id LIMIT ?
                    """, String.class, verifyCursor, pageSize);
            if (ids.isEmpty()) {
                break;
            }
            qdrant.verifyChunkIds(ids);
            verified += ids.size();
            verifyCursor = ids.get(ids.size() - 1);
        }
        return verified;
    }

    private static ChunkLocator locator(String json) {
        if (json == null || json.isBlank()) {
            return new ChunkLocator(ChunkLocatorKind.TEXT);
        }
        try {
            ChunkLocator parsed = JacksonConfig.sharedJsonMapper().readValue(json, ChunkLocator.class);
            return parsed != null ? parsed : new ChunkLocator(ChunkLocatorKind.TEXT);
        } catch (Exception e) {
            throw new IllegalArgumentException("knowledge_locator_invalid");
        }
    }
}
