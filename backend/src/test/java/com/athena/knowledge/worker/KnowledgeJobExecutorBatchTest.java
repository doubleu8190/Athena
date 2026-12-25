package com.athena.knowledge.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.access.enums.VisibilityScope;
import com.athena.knowledge.KnowledgeIntegrationTestSupport;
import com.athena.knowledge.enums.ChunkLocatorKind;
import com.athena.knowledge.enums.KnowledgeJobKind;
import com.athena.knowledge.mapper.KnowledgeChunkMapper.ChunkInsertRow;
import com.athena.knowledge.mapper.KnowledgeChunkMapper.ChunkProjection;
import com.athena.knowledge.mapper.KnowledgeIndexStageMapper.Stage;
import com.athena.knowledge.mapper.KnowledgeIndexStageMapper.StageInsertRow;
import com.athena.knowledge.model.KnowledgeModels.ChunkLocator;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseRequest;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeImportResponse;
import com.athena.knowledge.pipeline.TextChunker.ChunkPiece;
import com.athena.knowledge.worker.KnowledgeJobExecutor.PreparedStageRows;
import com.athena.knowledge.worker.KnowledgeWorkerScheduler.ClaimedJob;
import com.athena.security.enums.UserRole;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class KnowledgeJobExecutorBatchTest {

    @Test
    void prepareStageRows_preSerializesVectorsAndDefaultsLocatorOffline() {
        ClaimedJob job =
                new ClaimedJob(
                        "kjob_1",
                        "u1",
                        KnowledgeJobKind.INGEST,
                        "kver_1",
                        1,
                        "kver_1",
                        "kdoc_1",
                        "BatchDoc",
                        "body",
                        null,
                        null,
                        "prof_1",
                        List.of());
        List<ChunkPiece> chunks =
                List.of(
                        new ChunkPiece("chunk-0", null, 12),
                        new ChunkPiece("chunk-1", ChunkLocator.pdfPage(2), 18));
        List<float[]> vectors = List.of(new float[] {0.1f, 0.2f}, new float[] {0.3f, 0.4f});

        PreparedStageRows prepared = KnowledgeJobExecutor.prepareStageRows(job, chunks, vectors);

        assertThat(prepared.chunkRows()).hasSize(2);
        assertThat(prepared.stageRows()).hasSize(2);

        ChunkInsertRow firstChunk = prepared.chunkRows().get(0);
        StageInsertRow firstStage = prepared.stageRows().get(0);
        assertThat(firstChunk.id()).startsWith("kchk_");
        assertThat(firstStage.chunkId()).isEqualTo(firstChunk.id());
        assertThat(firstChunk.ordinal()).isZero();
        assertThat(firstChunk.locator().kind()).isEqualTo(ChunkLocatorKind.TEXT);
        assertThat(firstStage.vector()).isEqualTo("[0.1,0.2]");
        assertThat(firstStage.title()).isEqualTo("BatchDoc");

        ChunkInsertRow secondChunk = prepared.chunkRows().get(1);
        StageInsertRow secondStage = prepared.stageRows().get(1);
        assertThat(secondChunk.id()).isNotEqualTo(firstChunk.id());
        assertThat(secondStage.chunkId()).isEqualTo(secondChunk.id());
        assertThat(secondChunk.ordinal()).isEqualTo(1);
        assertThat(secondChunk.locator().kind()).isEqualTo(ChunkLocatorKind.PDF);
        assertThat(secondChunk.locator().page()).isEqualTo(2);
        assertThat(secondStage.vector()).isEqualTo("[0.3,0.4]");

        assertThatThrownBy(
                        () -> KnowledgeJobExecutor.prepareStageRows(job, chunks, List.of(new float[] {0.1f})))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void stageChunks_persistsMultiBatchChunksAndStageVectorsToPostgres() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPg(
                "kb_wrk_batch",
                ctx -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "u1", UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeBaseResponse kb =
                            ctx.knowledgeService()
                                    .createBase(
                                            "u1",
                                            new KnowledgeBaseRequest(
                                                    "BatchKB",
                                                    null,
                                                    VisibilityScope.PERSONAL,
                                                    null,
                                                    null));
                    KnowledgeImportResponse imp =
                            ctx.documentService()
                                    .createTextDocument(
                                            "u1", kb.id(), "LargeDoc", "seed", "idem_batch_1");

                    ClaimedJob claimed = null;
                    long claimDeadline = System.nanoTime() + 2_000_000_000L;
                    while (claimed == null && System.nanoTime() < claimDeadline) {
                        claimed = ctx.workerScheduler().claimNextJob();
                    }
                    assertThat(claimed)
                            .as(
                                    "待调度任务应在数据库时钟到达 next_attempt_at 后可认领：%s",
                                    ctx.jdbc()
                                            .queryForList(
                                                    "SELECT id, owner_id, kind, status, next_attempt_at,"
                                                            + " lease_expires_at FROM knowledge_jobs"))
                            .isNotNull();

                    int totalChunks = KnowledgeJobExecutor.STAGE_WRITE_BATCH_SIZE * 2 + 50;
                    List<ChunkPiece> chunks = new ArrayList<>(totalChunks);
                    List<float[]> vectors = new ArrayList<>(totalChunks);
                    for (int i = 0; i < totalChunks; i++) {
                        chunks.add(
                                new ChunkPiece(
                                        "content-" + i,
                                        new ChunkLocator(ChunkLocatorKind.TEXT),
                                        10 + (i % 5)));
                        vectors.add(new float[] {i * 0.001f, 1.0f});
                    }

                    KnowledgeJobExecutor executor =
                            new KnowledgeJobExecutor(
                                    ctx.jobMapper(),
                                    ctx.baseMapper(),
                                    ctx.documentMapper(),
                                    ctx.versionMapper(),
                                    ctx.chunkMapper(),
                                    ctx.objectStorageService(),
                                    ctx.documentParserService(),
                                    ctx.textChunker(),
                                    ctx.embeddingClient(),
                                    ctx.transactionTemplate(),
                                    ctx.qdrantClient(),
                                    ctx.stageMapper(),
                                    ctx.indexService(),
                                    ctx.knowledgeService());

                    executor.stageChunks(claimed, chunks, vectors, List.of("ocr_low_confidence"));

                    List<ChunkProjection> persistedChunks =
                            ctx.chunkMapper().versionChunks(imp.versionId());
                    assertThat(persistedChunks).hasSize(totalChunks);
                    assertThat(persistedChunks.get(0).ordinal()).isZero();
                    assertThat(persistedChunks.get(totalChunks - 1).ordinal())
                            .isEqualTo(totalChunks - 1);
                    assertThat(persistedChunks.get(totalChunks - 1).content())
                            .isEqualTo("content-" + (totalChunks - 1));

                    List<Stage> stagedVectors = ctx.stageMapper().load(imp.versionId());
                    assertThat(stagedVectors).hasSize(totalChunks);
                    assertThat(stagedVectors.get(0).indexedTitle()).isEqualTo("LargeDoc");

                    Map<String, Object> versionRow =
                            ctx.jdbc()
                                    .queryForMap(
                                            "SELECT chunk_count FROM knowledge_document_versions"
                                                    + " WHERE id = ?",
                                            imp.versionId());
                    assertThat(((Number) versionRow.get("chunk_count")).intValue())
                            .isEqualTo(totalChunks);

                    // 幂等验证：重复调用不会重复插入分片
                    executor.stageChunks(claimed, chunks, vectors, List.of("ocr_low_confidence"));
                    assertThat(ctx.chunkMapper().versionChunks(imp.versionId()))
                            .hasSize(totalChunks);

                    // 空列表边界验证：直接调用批量接口传入空列表不应报错或影响已有数据
                    ctx.chunkMapper().insertChunksBatch(List.of());
                    ctx.stageMapper().saveBatch(List.of());
                    assertThat(ctx.chunkMapper().versionChunks(imp.versionId()))
                            .hasSize(totalChunks);
                });
    }
}
