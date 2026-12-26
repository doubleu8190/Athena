package com.athena.knowledge.worker;

import com.athena.common.Ids;
import com.athena.knowledge.client.QdrantClient;
import com.athena.knowledge.client.RemoteEmbeddingClient;
import com.athena.knowledge.client.RemoteEmbeddingClient.EmbeddingException;
import com.athena.knowledge.entity.KnowledgeBaseEntity;
import com.athena.knowledge.entity.KnowledgeDocumentEntity;
import com.athena.knowledge.entity.KnowledgeDocumentVersionEntity;
import com.athena.knowledge.entity.KnowledgeJobEntity;
import com.athena.knowledge.enums.ChunkLocatorKind;
import com.athena.knowledge.enums.KnowledgeJobKind;
import com.athena.knowledge.enums.KnowledgeJobState;
import com.athena.knowledge.mapper.KnowledgeBaseMapper;
import com.athena.knowledge.mapper.KnowledgeChunkMapper;
import com.athena.knowledge.mapper.KnowledgeChunkMapper.ChunkInsertRow;
import com.athena.knowledge.mapper.KnowledgeDocumentMapper;
import com.athena.knowledge.mapper.KnowledgeDocumentVersionMapper;
import com.athena.knowledge.mapper.KnowledgeJobMapper;
import com.athena.knowledge.mapper.KnowledgeIndexStageMapper;
import com.athena.knowledge.mapper.KnowledgeIndexStageMapper.StageInsertRow;
import com.athena.knowledge.model.KnowledgeModels;
import com.athena.knowledge.model.KnowledgeModels.ChunkLocator;
import com.athena.knowledge.model.KnowledgeModels.ParsedDocument;
import com.athena.knowledge.model.KnowledgeModels.TextBlock;
import com.athena.knowledge.pipeline.DocumentParserService;
import com.athena.knowledge.pipeline.TextChunker;
import com.athena.knowledge.pipeline.TextChunker.ChunkPiece;
import com.athena.knowledge.service.KnowledgeIndexService;
import com.athena.knowledge.service.KnowledgeService;
import com.athena.knowledge.worker.KnowledgeWorkerScheduler.ClaimedJob;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 知识库异步任务执行器：负责入库解析、分块向量化、Qdrant 索引发布、重索引、物理清理与失败重试收尾。
 */
final class KnowledgeJobExecutor {

    static final int MAX_ATTEMPTS = 3;
    static final int STAGE_WRITE_BATCH_SIZE = 200;
    static final String LEASE_EXHAUSTED_ERROR_CODE = "knowledge_lease_exhausted";

    private static final Logger log = LoggerFactory.getLogger(KnowledgeJobExecutor.class);

    private final QdrantClient qdrant;
    private final KnowledgeIndexStageMapper stages;
    private final KnowledgeIndexService indexService;
    private final KnowledgeService knowledgeService;
    private final KnowledgeJobMapper jobMapper;
    private final KnowledgeBaseMapper baseMapper;
    private final KnowledgeDocumentMapper documentMapper;
    private final KnowledgeDocumentVersionMapper versionMapper;
    private final KnowledgeChunkMapper chunkMapper;
    private final ObjectStorageService objectStorageService;
    private final DocumentParserService documentParserService;
    private final TextChunker textChunker;
    private final RemoteEmbeddingClient embeddingClient;
    private final TransactionTemplate transactionTemplate;

    KnowledgeJobExecutor(
            KnowledgeJobMapper jobMapper,
            KnowledgeBaseMapper baseMapper,
            KnowledgeDocumentMapper documentMapper,
            KnowledgeDocumentVersionMapper versionMapper,
            KnowledgeChunkMapper chunkMapper,
            ObjectStorageService objectStorageService,
            DocumentParserService documentParserService,
            TextChunker textChunker,
            RemoteEmbeddingClient embeddingClient,
            TransactionTemplate transactionTemplate,
            QdrantClient qdrant,
            KnowledgeIndexStageMapper stages,
            KnowledgeIndexService indexService,
            KnowledgeService knowledgeService) {
        this.qdrant = qdrant;
        this.stages = stages;
        this.indexService = indexService;
        this.knowledgeService = knowledgeService;
        this.jobMapper = jobMapper;
        this.baseMapper = baseMapper;
        this.documentMapper = documentMapper;
        this.versionMapper = versionMapper;
        this.chunkMapper = chunkMapper;
        this.objectStorageService = objectStorageService;
        this.documentParserService = documentParserService;
        this.textChunker = textChunker;
        this.embeddingClient = embeddingClient;
        this.transactionTemplate = transactionTemplate;
    }

    void processJob(ClaimedJob job, AtomicBoolean lostLease) {
        try {
            if (job.kind() == KnowledgeJobKind.CLEANUP || job.kind() == KnowledgeJobKind.INDEX_CLEANUP) {
                executeCleanup(job, lostLease);
                return;
            }
            if (job.kind() == KnowledgeJobKind.REINDEX) {
                executeReindex(job, lostLease);
                return;
            }
            executeIngest(job, lostLease);
        } catch (Exception e) {
            String code = extractErrorCode(e);
            boolean retryable = isRetryable(e, job.kind());
            log.warn(
                    "knowledge_index_job_failed job_id={} kind={} code={} retryable={}",
                    job.jobId(),
                    job.kind(),
                    code,
                    retryable);
            failJob(job, code, retryable);
        }
    }

    private void executeCleanup(ClaimedJob job, AtomicBoolean lostLease) {
        String target = job.targetId();
        if (target.startsWith("ver:")) {
            qdrant.delete("version_id", target.substring(4));
        } else if (target.startsWith("doc:")) {
            qdrant.delete("document_id", target.substring(4));
        } else {
            qdrant.delete("base_id", target);
        }
        for (String key : job.cleanupKeys()) {
            objectStorageService.delete(key);
        }
        if (!lostLease.get()) {
            finishCleanupJob(job);
        }
    }

    private void executeReindex(ClaimedJob job, AtomicBoolean lostLease) {
        KnowledgeDocumentEntity doc = documentMapper.selectById(job.documentId());
        if (doc != null && doc.getDeletedAt() == null) {
            indexService.indexVersion(
                    job.versionId(), doc.getKnowledgeBaseId(), job.title(), job.profileId());
        }
        if (!lostLease.get()) {
            finishReindexJob(job);
        }
    }

    private void executeIngest(ClaimedJob job, AtomicBoolean lostLease) {
        if (!embeddingClient.profileId().equals(job.profileId())) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_embedding_profile_mismatch");
        }
        if (!chunkMapper.versionChunks(job.versionId()).isEmpty()) {
            indexAndPublish(job, lostLease);
            return;
        }

        // 1. 解析原文或原件字节
        ParsedDocument parsed = parseJobSource(job);

        // 2. 分块并生成带上下文的索引文本
        List<ChunkPiece> chunks = textChunker.chunk(parsed.blocks());
        if (chunks.isEmpty()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "document_text_empty");
        }
        if (lostLease.get()) {
            return;
        }

        List<String> indexTexts = new ArrayList<>(chunks.size());
        for (ChunkPiece piece : chunks) {
            indexTexts.add(TextChunker.buildIndexText(piece.content(), piece.locator(), job.title()));
        }

        // 3. 批量调用远程 Embedding
        List<float[]> vectors = KnowledgeIndexService.embedBatch(embeddingClient, indexTexts);
        if (lostLease.get()) {
            return;
        }

        // 4. Persist slices and vectors before writing Qdrant and publishing the
        // version.
        stageChunks(job, chunks, vectors, parsed.warnings());
        indexAndPublish(job, lostLease);
    }

    private ParsedDocument parseJobSource(ClaimedJob job) {
        if (job.sourceText() != null) {
            return new ParsedDocument(
                    List.of(new TextBlock(job.sourceText(), new ChunkLocator(ChunkLocatorKind.TEXT))));
        }
        byte[] content = objectStorageService.getBytes(job.storageKey(), KnowledgeModels.MAX_ORIGINAL_BYTES);
        return documentParserService.parse(job.filename(), content);
    }

    void finalizeExhaustedIngestJob(String jobId, String ownerId, String versionId) {
        transactionTemplate.executeWithoutResult(
                status -> {
                    KnowledgeDocumentVersionEntity versionProbe = versionMapper.selectById(versionId);
                    KnowledgeDocumentEntity docProbe = versionProbe != null
                            ? documentMapper.selectById(versionProbe.getDocumentId())
                            : null;
                    if (docProbe != null) {
                        baseMapper.lockActiveById(docProbe.getKnowledgeBaseId());
                    }
                    KnowledgeDocumentEntity doc = docProbe != null ? documentMapper.lockById(docProbe.getId()) : null;
                    KnowledgeJobEntity task = jobMapper.lockById(jobId);
                    Instant now = Instant.now();
                    if (!isLeaseExhausted(task, now)) {
                        return;
                    }
                    KnowledgeDocumentVersionEntity version = versionProbe != null
                            ? versionMapper.lockByIdAndDocumentId(
                                    versionId, versionProbe.getDocumentId())
                            : null;

                    markJobDead(task, LEASE_EXHAUSTED_ERROR_CODE, now);
                    markVersionAndDocFailed(version, doc, versionId, LEASE_EXHAUSTED_ERROR_CODE, now);
                    stages.deleteVersion(versionId);
                    knowledgeService.enqueueIndexJob(
                            ownerId, KnowledgeJobKind.INDEX_CLEANUP, "ver:" + versionId, now);
                });
    }

    private static boolean isLeaseExhausted(KnowledgeJobEntity task, Instant now) {
        return task != null
                && task.getStatus() == KnowledgeJobState.PROCESSING
                && task.getLeaseExpiresAt() != null
                && !task.getLeaseExpiresAt().isAfter(now)
                && (task.getAttemptCount() != null ? task.getAttemptCount() : 0) >= MAX_ATTEMPTS;
    }

    private void finishCleanupJob(ClaimedJob job) {
        transactionTemplate.executeWithoutResult(
                status -> {
                    KnowledgeJobEntity locked = jobMapper.lockById(job.jobId());
                    if (!validLease(locked, job, Instant.now())) {
                        return;
                    }
                    completeTask(locked, Instant.now());
                });
    }

    void stageChunks(
            ClaimedJob job,
            List<ChunkPiece> chunks,
            List<float[]> vectors,
            List<String> warnings) {
        // 在获取数据库行锁前完成分片 ID 分配与向量 JSON 序列化，缩短事务持锁时间
        PreparedStageRows prepared = prepareStageRows(job, chunks, vectors);
        transactionTemplate.executeWithoutResult(
                status -> {
                    // 严格维持 知识库 -> 文档 -> 任务 -> 版本 行锁顺序，避免交叉死锁
                    KnowledgeDocumentEntity docProbe = documentMapper.selectById(job.documentId());
                    if (docProbe == null) {
                        return;
                    }
                    KnowledgeBaseEntity base = baseMapper.lockActiveById(docProbe.getKnowledgeBaseId());
                    KnowledgeDocumentEntity doc = documentMapper.lockActiveById(job.documentId());
                    KnowledgeJobEntity task = jobMapper.lockById(job.jobId());
                    KnowledgeDocumentVersionEntity version = versionMapper.lockByIdAndDocumentId(job.versionId(),
                            job.documentId());

                    Instant now = Instant.now();
                    if (!canStageVersion(base, doc, task, version, job, now)) {
                        return;
                    }
                    if (!chunkMapper.versionChunks(job.versionId()).isEmpty()) {
                        return;
                    }
                    persistChunksAndStageVectors(prepared);
                    version.setWarnings(warnings != null ? warnings : List.of());
                    version.setChunkCount(chunks.size());
                    versionMapper.updateById(version);
                });
    }

    static PreparedStageRows prepareStageRows(
            ClaimedJob job, List<ChunkPiece> chunks, List<float[]> vectors) {
        if (chunks.size() != vectors.size()) {
            throw new IllegalArgumentException(
                    "chunks size (" + chunks.size() + ") != vectors size (" + vectors.size() + ")");
        }
        int size = chunks.size();
        List<ChunkInsertRow> chunkRows = new ArrayList<>(size);
        List<StageInsertRow> stageRows = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            ChunkPiece piece = chunks.get(i);
            ChunkLocator locator = piece.locator() != null ? piece.locator() : new ChunkLocator(ChunkLocatorKind.TEXT);
            String chunkId = Ids.newId("kchk");
            chunkRows.add(new ChunkInsertRow(
                    chunkId,
                    job.documentId(),
                    job.versionId(),
                    i,
                    piece.content(),
                    locator,
                    piece.tokenCount()));
            stageRows.add(new StageInsertRow(
                    chunkId,
                    KnowledgeIndexService.json(vectors.get(i)),
                    job.title()));
        }
        return new PreparedStageRows(chunkRows, stageRows);
    }

    private static boolean canStageVersion(
            KnowledgeBaseEntity base,
            KnowledgeDocumentEntity doc,
            KnowledgeJobEntity task,
            KnowledgeDocumentVersionEntity version,
            ClaimedJob job,
            Instant now) {
        return base != null
                && doc != null
                && version != null
                && validLease(task, job, now)
                && job.versionId().equals(doc.getPendingVersionId());
    }

    private void persistChunksAndStageVectors(PreparedStageRows prepared) {
        List<ChunkInsertRow> chunkRows = prepared.chunkRows();
        List<StageInsertRow> stageRows = prepared.stageRows();
        for (int start = 0; start < chunkRows.size(); start += STAGE_WRITE_BATCH_SIZE) {
            int end = Math.min(start + STAGE_WRITE_BATCH_SIZE, chunkRows.size());
            chunkMapper.insertChunksBatch(chunkRows.subList(start, end));
            stages.saveBatch(stageRows.subList(start, end));
        }
    }

    record PreparedStageRows(List<ChunkInsertRow> chunkRows, List<StageInsertRow> stageRows) {
    }

    private void indexAndPublish(ClaimedJob job, AtomicBoolean lostLease) {
        if (lostLease.get()) {
            return;
        }
        KnowledgeDocumentEntity probe = documentMapper.selectById(job.documentId());
        if (probe == null || probe.getDeletedAt() != null) {
            abortStaleIngest(job);
            return;
        }
        indexService.indexVersion(job.versionId(), probe.getKnowledgeBaseId(), job.title(), job.profileId());
        if (lostLease.get()) {
            return;
        }
        commitPublishedVersion(job, probe.getKnowledgeBaseId());
    }

    private void abortStaleIngest(ClaimedJob job) {
        transactionTemplate.executeWithoutResult(
                status -> {
                    KnowledgeJobEntity task = jobMapper.lockById(job.jobId());
                    Instant now = Instant.now();
                    if (!validLease(task, job, now)) {
                        return;
                    }
                    stages.deleteVersion(job.versionId());
                    markJobDead(task, "version_not_pending", now);
                });
    }

    private void commitPublishedVersion(ClaimedJob job, String baseId) {
        transactionTemplate.executeWithoutResult(
                status -> {
                    KnowledgeBaseEntity base = baseMapper.lockActiveById(baseId);
                    KnowledgeDocumentEntity doc = documentMapper.lockActiveById(job.documentId());
                    KnowledgeJobEntity task = jobMapper.lockById(job.jobId());
                    KnowledgeDocumentVersionEntity version = versionMapper.lockByIdAndDocumentId(job.versionId(),
                            job.documentId());
                    Instant now = Instant.now();
                    if (!validLease(task, job, now)) {
                        return;
                    }
                    if (base == null
                            || doc == null
                            || version == null
                            || !job.versionId().equals(doc.getPendingVersionId())) {
                        knowledgeService.enqueueIndexJob(
                                job.ownerId(), KnowledgeJobKind.INDEX_CLEANUP, "ver:" + job.versionId(), now);
                        stages.deleteVersion(job.versionId());
                        completeTask(task, now);
                        return;
                    }
                    if (!job.title().equals(doc.getTitle())) {
                        requeueForTitleChange(task, now);
                        return;
                    }
                    publishReadyVersion(job, doc, version, task, now);
                });
    }

    private void publishReadyVersion(
            ClaimedJob job,
            KnowledgeDocumentEntity doc,
            KnowledgeDocumentVersionEntity version,
            KnowledgeJobEntity task,
            Instant now) {
        String oldVersion = doc.getActiveVersionId();
        versionMapper.markReady(version.getId(), doc.getId(), now);
        documentMapper.publishVersion(doc.getId(), job.versionId(), job.versionId(), now);
        if (oldVersion != null && !oldVersion.equals(job.versionId())) {
            knowledgeService.enqueueIndexJob(
                    job.ownerId(), KnowledgeJobKind.INDEX_CLEANUP, "ver:" + oldVersion, now);
        }
        stages.deleteVersion(job.versionId());
        completeTask(task, now);
    }

    private void finishReindexJob(ClaimedJob job) {
        transactionTemplate.executeWithoutResult(
                status -> {
                    // Same lock order as publication and deletion.
                    KnowledgeDocumentEntity probe = documentMapper.selectById(job.documentId());
                    KnowledgeBaseEntity base = probe != null ? baseMapper.lockActiveById(probe.getKnowledgeBaseId())
                            : null;
                    KnowledgeDocumentEntity doc = probe != null ? documentMapper.lockActiveById(job.documentId())
                            : null;
                    KnowledgeJobEntity task = jobMapper.lockById(job.jobId());
                    Instant now = Instant.now();
                    if (!validLease(task, job, now)) {
                        return;
                    }
                    if (base != null && doc != null && job.versionId().equals(doc.getActiveVersionId())) {
                        if (!job.title().equals(doc.getTitle())) {
                            requeueForTitleChange(task, now);
                            return;
                        }
                    } else {
                        // A replacement/deletion can finish while the remote refresh is still in
                        // flight.
                        knowledgeService.enqueueIndexJob(
                                job.ownerId(), KnowledgeJobKind.INDEX_CLEANUP, "ver:" + job.versionId(), now);
                    }
                    completeTask(task, now);
                });
    }

    private void failJob(ClaimedJob job, String errorCode, boolean retryable) {
        transactionTemplate.executeWithoutResult(
                status -> {
                    KnowledgeDocumentEntity failedDoc = lockDocForFailedIngest(job);
                    KnowledgeJobEntity task = jobMapper.lockById(job.jobId());
                    Instant now = Instant.now();
                    if (!validLease(task, job, now)) {
                        return;
                    }
                    int attempt = task.getAttemptCount() != null ? task.getAttemptCount() : 1;
                    if (retryable && attempt < MAX_ATTEMPTS) {
                        scheduleRetry(task, attempt, errorCode, now);
                        return;
                    }
                    markJobDead(task, errorCode, now);
                    cleanupFailedIngest(job, failedDoc, errorCode, now);
                });
    }

    private KnowledgeDocumentEntity lockDocForFailedIngest(ClaimedJob job) {
        if (job.kind() != KnowledgeJobKind.INGEST) {
            return null;
        }
        KnowledgeDocumentEntity probe = documentMapper.selectById(job.documentId());
        if (probe == null) {
            return null;
        }
        baseMapper.lockActiveById(probe.getKnowledgeBaseId());
        return documentMapper.lockById(job.documentId());
    }

    private void scheduleRetry(
            KnowledgeJobEntity task, int attempt, String errorCode, Instant now) {
        long delaySeconds = (long) Math.min(300, Math.pow(2, attempt) * 5);
        jobMapper.markRetry(task.getId(), now.plusSeconds(delaySeconds), errorCode, now);
    }

    private void cleanupFailedIngest(
            ClaimedJob job, KnowledgeDocumentEntity failedDoc, String errorCode, Instant now) {
        if (job.kind() != KnowledgeJobKind.INGEST || job.versionId() == null) {
            return;
        }
        KnowledgeDocumentVersionEntity version = versionMapper.lockByIdAndDocumentId(job.versionId(), job.documentId());
        markVersionAndDocFailed(version, failedDoc, job.versionId(), errorCode, now);
        stages.deleteVersion(job.versionId());
        knowledgeService.enqueueIndexJob(
                job.ownerId(), KnowledgeJobKind.INDEX_CLEANUP, "ver:" + job.versionId(), now);
    }

    private void markVersionAndDocFailed(
            KnowledgeDocumentVersionEntity version,
            KnowledgeDocumentEntity doc,
            String versionId,
            String errorCode,
            Instant now) {
        if (version != null) {
            versionMapper.markFailed(version.getId(), version.getDocumentId(), errorCode, now);
        }
        if (doc != null && versionId.equals(doc.getPendingVersionId())) {
            documentMapper.clearPendingVersion(doc.getId(), versionId, now);
        }
    }

    private void requeueForTitleChange(KnowledgeJobEntity task, Instant now) {
        jobMapper.requeueJob(task.getId(), 0, now, "knowledge_index_title_changed", now);
    }

    static boolean validLease(KnowledgeJobEntity task, ClaimedJob job, Instant now) {
        return task != null
                && task.getStatus() == KnowledgeJobState.PROCESSING
                && Integer.valueOf(job.fencingToken()).equals(task.getExecutionEpoch())
                && task.getLeaseExpiresAt() != null
                && task.getLeaseExpiresAt().isAfter(now);
    }

    private void completeTask(KnowledgeJobEntity task, Instant now) {
        jobMapper.markDone(task.getId(), now);
    }

    void markJobDead(KnowledgeJobEntity job, String errorCode, Instant now) {
        jobMapper.markFailed(job.getId(), errorCode, now);
    }

    private static String extractErrorCode(Exception e) {
        if (e instanceof DomainException de) {
            return de.getCode();
        }
        if (e instanceof QdrantClient.QdrantException) {
            return e.getMessage();
        }
        if (e instanceof DataAccessException) {
            return "knowledge_index_publish_failed";
        }
        if (e instanceof EmbeddingException ee) {
            return ee.getCode();
        }
        return "knowledge_ingest_failed";
    }

    private static boolean isRetryable(Exception e, KnowledgeJobKind kind) {
        if (e instanceof QdrantClient.QdrantException
                || kind == KnowledgeJobKind.REINDEX
                || kind == KnowledgeJobKind.INDEX_CLEANUP
                || kind == KnowledgeJobKind.CLEANUP) {
            return true;
        }
        if (e instanceof EmbeddingException ee) {
            return ee.isRetryable();
        }
        if (e instanceof DomainException de) {
            return de.getStatus().is5xxServerError();
        }
        return e instanceof TransientDataAccessException;
    }
}
