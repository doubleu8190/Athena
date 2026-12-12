package com.athena.knowledge.worker;

import com.athena.knowledge.enums.ChunkLocatorKind;
import com.athena.common.Ids;
import com.athena.config.AthenaProperties;
import com.athena.config.AthenaProperties.KnowledgeWorkerProperties;
import com.athena.knowledge.model.KnowledgeModels.ChunkLocator;
import com.athena.knowledge.enums.DocumentState;
import com.athena.knowledge.enums.KnowledgeJobKind;
import com.athena.knowledge.enums.KnowledgeJobState;
import com.athena.knowledge.model.KnowledgeModels.ParsedDocument;
import com.athena.knowledge.model.KnowledgeModels.TextBlock;
import com.athena.knowledge.client.RemoteEmbeddingClient.EmbeddingException;
import com.athena.knowledge.pipeline.TextChunker.ChunkPiece;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import com.athena.knowledge.client.RemoteEmbeddingClient;
import com.athena.knowledge.client.QdrantClient;
import com.athena.knowledge.mapper.KnowledgeIndexStageMapper;
import com.athena.knowledge.service.KnowledgeIndexService;
import com.athena.knowledge.service.KnowledgeService;
import com.athena.knowledge.entity.KnowledgeBaseEntity;
import com.athena.knowledge.entity.KnowledgeDocumentEntity;
import com.athena.knowledge.entity.KnowledgeDocumentVersionEntity;
import com.athena.knowledge.entity.KnowledgeJobEntity;
import com.athena.knowledge.entity.KnowledgeSourceEntity;
import com.athena.knowledge.mapper.KnowledgeBaseMapper;
import com.athena.knowledge.mapper.KnowledgeChunkMapper;
import com.athena.knowledge.mapper.KnowledgeDocumentMapper;
import com.athena.knowledge.mapper.KnowledgeDocumentVersionMapper;
import com.athena.knowledge.mapper.KnowledgeJobMapper;
import com.athena.knowledge.mapper.KnowledgeSourceMapper;
import com.athena.knowledge.model.KnowledgeModels;
import com.athena.knowledge.pipeline.DocumentParserService;
import com.athena.knowledge.pipeline.TextChunker;

/**
 * 知识库异步入库与清理调度器：基于 Java 21 虚拟线程、全局并发信号量与单 owner 并发上限执行任务。
 */
@Component
@ConditionalOnProperty(
        prefix = "athena.workers.knowledge",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
public class KnowledgeWorkerScheduler {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeWorkerScheduler.class);
    private static final int LEASE_SECONDS = 120;
    private static final int HEARTBEAT_SECONDS = 20;
    private static final int MAX_ATTEMPTS = 3;
    private static final String LEASE_EXHAUSTED_ERROR_CODE = "knowledge_lease_exhausted";

    private final QdrantClient qdrant;
    private final KnowledgeIndexStageMapper stages;
    private final KnowledgeIndexService indexService;
    private final KnowledgeService knowledgeService;
    private final KnowledgeJobMapper jobMapper;
    private final KnowledgeBaseMapper baseMapper;
    private final KnowledgeDocumentMapper documentMapper;
    private final KnowledgeDocumentVersionMapper versionMapper;
    private final KnowledgeSourceMapper sourceMapper;
    private final KnowledgeChunkMapper chunkMapper;
    private final ObjectStorageService objectStorageService;
    private final DocumentParserService documentParserService;
    private final TextChunker textChunker;
    private final RemoteEmbeddingClient embeddingClient;
    private final TransactionTemplate transactionTemplate;
    private final KnowledgeWorkerProperties props;
    private final Semaphore concurrencyLimiter;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private ScheduledExecutorService scheduler;

    public KnowledgeWorkerScheduler(
            KnowledgeJobMapper jobMapper,
            KnowledgeBaseMapper baseMapper,
            KnowledgeDocumentMapper documentMapper,
            KnowledgeDocumentVersionMapper versionMapper,
            KnowledgeSourceMapper sourceMapper,
            KnowledgeChunkMapper chunkMapper,
            ObjectStorageService objectStorageService,
            DocumentParserService documentParserService,
            TextChunker textChunker,
            RemoteEmbeddingClient embeddingClient,
            TransactionTemplate transactionTemplate,
            AthenaProperties properties, QdrantClient qdrant, KnowledgeIndexStageMapper stages,
            KnowledgeIndexService indexService, KnowledgeService knowledgeService) {
        this.qdrant = qdrant;
        this.stages = stages;
        this.indexService = indexService;
        this.knowledgeService = knowledgeService;
        this.jobMapper = jobMapper;
        this.baseMapper = baseMapper;
        this.documentMapper = documentMapper;
        this.versionMapper = versionMapper;
        this.sourceMapper = sourceMapper;
        this.chunkMapper = chunkMapper;
        this.objectStorageService = objectStorageService;
        this.documentParserService = documentParserService;
        this.textChunker = textChunker;
        this.embeddingClient = embeddingClient;
        this.transactionTemplate = transactionTemplate;
        this.props =
                properties != null && properties.getWorkers() != null
                        ? properties.getWorkers().getKnowledge()
                        : new KnowledgeWorkerProperties();
        int concurrency = Math.max(1, this.props.getWorkerConcurrency());
        this.concurrencyLimiter = new Semaphore(concurrency);
    }

    /**
     * 认领后的任务上下文快照。
     */
    record ClaimedJob(
            String jobId,
            String ownerId,
            KnowledgeJobKind kind,
            String targetId,
            int fencingToken,
            String versionId,
            String documentId,
            String title,
            String sourceText,
            String storageKey,
            String filename,
            String profileId,
            List<String> cleanupKeys) {}

    private record ExhaustedIngestRef(String jobId, String ownerId, String versionId) {}

    @PostConstruct
    public void start() {
        if (!props.isEnabled() || !running.compareAndSet(false, true)) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor();
        scheduler.scheduleWithFixedDelay(this::pollAndDispatch, 1000L, 1000L, TimeUnit.MILLISECONDS);
        log.info(
                "knowledge_worker_started worker_concurrency={} owner_concurrency={}",
                props.getWorkerConcurrency(),
                props.getOwnerConcurrency());
    }

    @PreDestroy
    public void stop() {
        running.set(false);
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    /**
     * 轮询抢占队列中的知识库任务并在虚拟线程中执行（受全局并发信号量与单 owner 并发上限控制）。
     */
    void pollAndDispatch() {
        if (!running.get()) {
            return;
        }
        while (running.get() && concurrencyLimiter.tryAcquire()) {
            ClaimedJob claimed = null;
            try {
                claimed = claimNextJob();
            } catch (Exception e) {
                log.warn("knowledge_worker_claim_failed err={}", e.getMessage());
            }
            if (claimed == null) {
                concurrencyLimiter.release();
                return;
            }
            final ClaimedJob target = claimed;
            Thread.ofVirtual()
                    .name("athena-knowledge-exec-", 0)
                    .start(() -> executeWithLeaseHeartbeat(target));
        }
    }

    /**
     * 事务内执行 SKIP LOCKED 抢占与单 owner 活跃任务数校验，并递增 fencing_token。
     */
    ClaimedJob claimNextJob() {
        int ownerLimit = Math.max(1, props.getOwnerConcurrency());
        AtomicReference<ExhaustedIngestRef> exhaustedIngest = new AtomicReference<>();
        ClaimedJob claimed = transactionTemplate.execute(
                status -> {
                    List<String> candidateOwners = jobMapper.findClaimableOwnerIds();
                    if (candidateOwners == null || candidateOwners.isEmpty()) {
                        return null;
                    }
                    Set<String> uniqueOwners = new LinkedHashSet<>(candidateOwners);
                    KnowledgeJobEntity job = null;
                    for (String ownerId : uniqueOwners) {
                        if (jobMapper.countActiveProcessingByOwner(ownerId) >= ownerLimit) {
                            continue;
                        }
                        job = jobMapper.claimNextJobForOwner(ownerId);
                        if (job != null) {
                            break;
                        }
                    }
                    if (job == null) {
                        return null;
                    }

                    Instant now = Instant.now();
                    int currentAttempt = job.getAttemptCount() != null ? job.getAttemptCount() : 0;
                    if (job.getStatus() == KnowledgeJobState.PROCESSING && currentAttempt >= MAX_ATTEMPTS) {
                        if (job.getKind() == KnowledgeJobKind.INGEST) {
                            // 释放 knowledge_jobs 行锁后再按 base -> doc -> job -> version 顺序收尾，避免死锁
                            exhaustedIngest.set(
                                    new ExhaustedIngestRef(job.getId(), job.getOwnerId(), job.getTargetId()));
                            return null;
                        }
                        markJobDead(job, LEASE_EXHAUSTED_ERROR_CODE, now);
                        return null;
                    }

                    int nextToken = (job.getExecutionEpoch() != null ? job.getExecutionEpoch() : 0) + 1;

                    if (job.getKind() == KnowledgeJobKind.CLEANUP || job.getKind() == KnowledgeJobKind.INDEX_CLEANUP) {
                        String targetId = job.getTargetId();
                        List<String> keys =
                                job.getKind() == KnowledgeJobKind.INDEX_CLEANUP ? List.<String>of() : targetId != null && targetId.startsWith("doc:")
                                        ? sourceMapper.findExclusiveStorageKeysByDocument(
                                                targetId.substring("doc:".length()))
                                        : sourceMapper.findExclusiveStorageKeysByBase(targetId);
                        activateJobLease(job, nextToken, now);
                        return new ClaimedJob(
                                job.getId(),
                                job.getOwnerId(),
                                job.getKind(),
                                targetId,
                                nextToken,
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                keys != null ? keys : List.of());
                    }

                    if (jobMapper.hasActiveVersionCleanup(job.getTargetId())) {
                        return null;
                    }

                    KnowledgeDocumentVersionEntity version = versionMapper.selectById(job.getTargetId());
                    if (version == null) {
                        markJobDead(job, "version_missing", now);
                        return null;
                    }
                    KnowledgeDocumentEntity doc = documentMapper.selectById(version.getDocumentId());
                    if (doc == null
                            || doc.getDeletedAt() != null
                            || !(job.getKind() == KnowledgeJobKind.REINDEX ? version.getId().equals(doc.getActiveVersionId())
                                    : version.getId().equals(doc.getPendingVersionId()))) {
                        markJobDead(job, "version_not_pending", now);
                        return null;
                    }
                    KnowledgeSourceEntity src =
                            version.getSourceId() != null
                                    ? sourceMapper.selectById(version.getSourceId())
                                    : null;

                    activateJobLease(job, nextToken, now);
                    if (job.getKind() != KnowledgeJobKind.REINDEX) {
                        version.setStatus(DocumentState.PROCESSING);
                        versionMapper.updateById(version);
                    }

                    return new ClaimedJob(
                            job.getId(),
                            job.getOwnerId(),
                            job.getKind(),
                            version.getId(),
                            nextToken,
                            version.getId(),
                            doc.getId(),
                            doc.getTitle(),
                            version.getSourceText(),
                            src != null ? src.getObjectKey() : null,
                            src != null ? src.getFilename() : null,
                            version.getEmbeddingProfileId(),
                            List.of());
                });
        if (exhaustedIngest.get() != null) {
            finalizeExhaustedIngestJob(exhaustedIngest.get());
            return null;
        }
        return claimed;
    }

    private void finalizeExhaustedIngestJob(ExhaustedIngestRef ref) {
        transactionTemplate.executeWithoutResult(
                status -> {
                    KnowledgeDocumentVersionEntity versionProbe =
                            versionMapper.selectById(ref.versionId());
                    KnowledgeDocumentEntity docProbe =
                            versionProbe != null
                                    ? documentMapper.selectById(versionProbe.getDocumentId())
                                    : null;
                    if (docProbe != null) {
                        baseMapper.lockActiveById(docProbe.getKnowledgeBaseId());
                    }
                    KnowledgeDocumentEntity doc =
                            docProbe != null ? documentMapper.lockById(docProbe.getId()) : null;
                    KnowledgeJobEntity task = jobMapper.lockById(ref.jobId());
                    Instant now = Instant.now();
                    if (task == null
                            || task.getStatus() != KnowledgeJobState.PROCESSING
                            || task.getLeaseExpiresAt() == null
                            || task.getLeaseExpiresAt().isAfter(now)
                            || (task.getAttemptCount() != null ? task.getAttemptCount() : 0) < MAX_ATTEMPTS) {
                        return;
                    }
                    KnowledgeDocumentVersionEntity version =
                            versionProbe != null
                                    ? versionMapper.lockByIdAndDocumentId(
                                            ref.versionId(), versionProbe.getDocumentId())
                                    : null;

                    markJobDead(task, LEASE_EXHAUSTED_ERROR_CODE, now);
                    if (version != null) {
                        version.setStatus(DocumentState.FAILED);
                        version.setErrorCode(LEASE_EXHAUSTED_ERROR_CODE);
                        version.setCompletedAt(now);
                        versionMapper.markFailed(
                                version.getId(),
                                version.getDocumentId(),
                                LEASE_EXHAUSTED_ERROR_CODE,
                                now);
                    }
                    if (doc != null && ref.versionId().equals(doc.getPendingVersionId())) {
                        doc.setPendingVersionId(null);
                        doc.setUpdatedAt(now);
                        documentMapper.clearPendingVersion(doc.getId(), ref.versionId(), now);
                    }
                    stages.deleteVersion(ref.versionId());
                    knowledgeService.enqueueIndexJob(
                            ref.ownerId(), "index_cleanup", "ver:" + ref.versionId(), now);
                });
    }

    private void executeWithLeaseHeartbeat(ClaimedJob job) {
        AtomicBoolean lostLease = new AtomicBoolean(false);
        AtomicBoolean finished = new AtomicBoolean(false);
        Thread heartbeatThread =
                Thread.ofVirtual()
                        .name("athena-knowledge-hb-", 0)
                        .start(() -> runHeartbeatLoop(job, lostLease, finished));
        try {
            processJob(job, lostLease);
        } finally {
            finished.set(true);
            heartbeatThread.interrupt();
            concurrencyLimiter.release();
        }
    }

    private void runHeartbeatLoop(
            ClaimedJob job, AtomicBoolean lostLease, AtomicBoolean finished) {
        while (!finished.get() && running.get()) {
            try {
                Thread.sleep(HEARTBEAT_SECONDS * 1000L);
            } catch (InterruptedException e) {
                return;
            }
            if (finished.get()) {
                return;
            }
            try {
                int updated =
                        jobMapper.renewLease(job.jobId(), job.fencingToken(), LEASE_SECONDS);
                if (updated <= 0) {
                    lostLease.set(true);
                    return;
                }
            } catch (Exception e) {
                log.warn("knowledge_worker_heartbeat_failed job_id={} err={}", job.jobId(), e.getMessage());
            }
        }
    }

    private void processJob(ClaimedJob job, AtomicBoolean lostLease) {
        try {
            if (job.kind() == KnowledgeJobKind.CLEANUP || job.kind() == KnowledgeJobKind.INDEX_CLEANUP) {
                String target = job.targetId();
                if (target.startsWith("ver:")) qdrant.delete("version_id", target.substring(4));
                else if (target.startsWith("doc:")) qdrant.delete("document_id", target.substring(4));
                else qdrant.delete("base_id", target);
                for (String key : job.cleanupKeys()) objectStorageService.delete(key);
                if (!lostLease.get()) finishCleanupJob(job);
                return;
            }
            if (job.kind() == KnowledgeJobKind.REINDEX) {
                KnowledgeDocumentEntity doc = documentMapper.selectById(job.documentId());
                if (doc != null && doc.getDeletedAt() == null) {
                    indexService.indexVersion(
                            job.versionId(), doc.getKnowledgeBaseId(), job.title(), job.profileId());
                }
                if (!lostLease.get()) {
                    finishReindexJob(job);
                }
                return;
            }
            if (!embeddingClient.profileId().equals(job.profileId())) {
                throw new DomainException(
                        org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY,
                        "knowledge_embedding_profile_mismatch");
            }

            if (!chunkMapper.versionChunks(job.versionId()).isEmpty()) {
                indexAndPublish(job, lostLease);
                return;
            }

            // 1. 解析原文或原件字节
            ParsedDocument parsed;
            if (job.sourceText() != null) {
                parsed =
                        new ParsedDocument(
                                List.of(
                                        new TextBlock(
                                                job.sourceText(),
                                                new KnowledgeModels.ChunkLocator(com.athena.knowledge.enums.ChunkLocatorKind.TEXT))));
            } else {
                byte[] content =
                        objectStorageService.getBytes(
                                job.storageKey(), KnowledgeModels.MAX_ORIGINAL_BYTES);
                parsed = documentParserService.parse(job.filename(), content);
            }

            // 2. 分块并生成带上下文的索引文本
            List<ChunkPiece> chunks = textChunker.chunk(parsed.blocks());
            if (chunks.isEmpty()) {
                throw new DomainException(
                        org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY,
                        "document_text_empty");
            }
            if (lostLease.get()) {
                return;
            }

            List<String> indexTexts = new ArrayList<>(chunks.size());
            for (ChunkPiece piece : chunks) {
                indexTexts.add(TextChunker.buildIndexText(piece.content(), piece.locator(), job.title()));
            }

            // 3. 批量调用远程 Embedding
            List<float[]> vectors = embeddingClient.embed(indexTexts);
            if (vectors.size() != chunks.size()) {
                throw new EmbeddingException("embedding_count_mismatch", false);
            }
            if (lostLease.get()) {
                return;
            }

            // 4. Persist slices and vectors before writing Qdrant and publishing the version.
            stageChunks(job, chunks, vectors, parsed.warnings());
            indexAndPublish(job, lostLease);
        } catch (Exception e) {
            String code = extractErrorCode(e);
            boolean retryable = isRetryable(e, job.kind());
            log.warn("knowledge_index_job_failed job_id={} kind={} code={} retryable={}", job.jobId(), job.kind(), code, retryable);
            failJob(job, code, retryable);
        }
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

    private void stageChunks(
            ClaimedJob job,
            List<ChunkPiece> chunks,
            List<float[]> vectors,
            List<String> warnings) {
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
                    KnowledgeDocumentVersionEntity version =
                            versionMapper.lockByIdAndDocumentId(job.versionId(), job.documentId());

                    Instant now = Instant.now();
                    if (base == null
                            || doc == null
                            || task == null
                            || version == null
                            || task.getStatus() != KnowledgeJobState.PROCESSING
                            || !Integer.valueOf(job.fencingToken()).equals(task.getExecutionEpoch())
                            || task.getLeaseExpiresAt() == null || !task.getLeaseExpiresAt().isAfter(now)
                            || !job.versionId().equals(doc.getPendingVersionId())) {
                        return;
                    }

                    if (!chunkMapper.versionChunks(job.versionId()).isEmpty()) return;
                    for (int i = 0; i < chunks.size(); i++) {
                        ChunkPiece piece = chunks.get(i);
                        ChunkLocator locator =
                                piece.locator() != null ? piece.locator() : new ChunkLocator(ChunkLocatorKind.TEXT);
                        String chunkId = Ids.newId("kchk");
                        chunkMapper.insertChunk(
                                chunkId,
                                job.documentId(),
                                job.versionId(),
                                i,
                                piece.content(),
                                locator,
                                piece.tokenCount());
                        stages.save(chunkId, KnowledgeIndexService.json(vectors.get(i)), job.title());
                    }

                    version.setWarnings(warnings != null ? warnings : List.of());
                    version.setChunkCount(chunks.size());
                    versionMapper.updateById(version);
                });
    }

    private void indexAndPublish(ClaimedJob job, AtomicBoolean lostLease) {
        if (lostLease.get()) {
            return;
        }
        KnowledgeDocumentEntity probe = documentMapper.selectById(job.documentId());
        if (probe == null || probe.getDeletedAt() != null) {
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
            return;
        }
        indexService.indexVersion(job.versionId(), probe.getKnowledgeBaseId(), job.title(), job.profileId());
        if (lostLease.get()) {
            return;
        }
        transactionTemplate.executeWithoutResult(
                status -> {
                    KnowledgeBaseEntity base = baseMapper.lockActiveById(probe.getKnowledgeBaseId());
                    KnowledgeDocumentEntity doc = documentMapper.lockActiveById(job.documentId());
                    KnowledgeJobEntity task = jobMapper.lockById(job.jobId());
                    KnowledgeDocumentVersionEntity version =
                            versionMapper.lockByIdAndDocumentId(job.versionId(), job.documentId());
                    Instant now = Instant.now();
                    if (!validLease(task, job, now)) {
                        return;
                    }
                    if (base == null
                            || doc == null
                            || version == null
                            || !job.versionId().equals(doc.getPendingVersionId())) {
                        knowledgeService.enqueueIndexJob(
                                job.ownerId(), "index_cleanup", "ver:" + job.versionId(), now);
                        stages.deleteVersion(job.versionId());
                        completeTask(task, now);
                        return;
                    }
                    if (!job.title().equals(doc.getTitle())) {
                        requeueForTitleChange(task, now);
                        return;
                    }
                    String oldVersion = doc.getActiveVersionId();
                    version.setStatus(DocumentState.READY);
                    version.setErrorCode(null);
                    version.setCompletedAt(now);
                    versionMapper.markReady(version.getId(), doc.getId(), now);
                    doc.setActiveVersionId(job.versionId());
                    doc.setPendingVersionId(null);
                    doc.setUpdatedAt(now);
                    documentMapper.publishVersion(doc.getId(), job.versionId(), job.versionId(), now);
                    if (oldVersion != null && !oldVersion.equals(job.versionId())) {
                        knowledgeService.enqueueIndexJob(
                                job.ownerId(), "index_cleanup", "ver:" + oldVersion, now);
                    }
                    stages.deleteVersion(job.versionId());
                    completeTask(task, now);
                });
    }

    private void finishReindexJob(ClaimedJob job) {
        transactionTemplate.executeWithoutResult(
                status -> {
                    // Same lock order as publication and deletion.
                    KnowledgeDocumentEntity probe = documentMapper.selectById(job.documentId());
                    KnowledgeBaseEntity base =
                            probe != null ? baseMapper.lockActiveById(probe.getKnowledgeBaseId()) : null;
                    KnowledgeDocumentEntity doc =
                            probe != null ? documentMapper.lockActiveById(job.documentId()) : null;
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
                        // A replacement/deletion can finish while the remote refresh is still in flight.
                        knowledgeService.enqueueIndexJob(
                                job.ownerId(), "index_cleanup", "ver:" + job.versionId(), now);
                    }
                    completeTask(task, now);
                });
    }

    private void requeueForTitleChange(KnowledgeJobEntity task, Instant now) {
        task.setStatus(KnowledgeJobState.QUEUED);
        task.setAttemptCount(0);
        task.setLeaseExpiresAt(null);
        task.setNextAttemptAt(now);
        task.setErrorCode("knowledge_index_title_changed");
        task.setUpdatedAt(now);
        jobMapper.requeueJob(task.getId(), 0, now, "knowledge_index_title_changed", now);
    }

    private static boolean validLease(KnowledgeJobEntity task, ClaimedJob job, Instant now) {
        return task != null && task.getStatus() == KnowledgeJobState.PROCESSING
                && Integer.valueOf(job.fencingToken()).equals(task.getExecutionEpoch())
                && task.getLeaseExpiresAt() != null && task.getLeaseExpiresAt().isAfter(now);
    }

    private void completeTask(KnowledgeJobEntity task, Instant now) {
        task.setStatus(KnowledgeJobState.DONE);
        task.setLeaseExpiresAt(null);
        task.setErrorCode(null);
        task.setUpdatedAt(now);
        jobMapper.markDone(task.getId(), now);
    }

    private void failJob(ClaimedJob job, String errorCode, boolean retryable) {
        transactionTemplate.executeWithoutResult(
                status -> {
                    KnowledgeDocumentEntity failedDoc = null;
                    if (job.kind() == KnowledgeJobKind.INGEST) {
                        KnowledgeDocumentEntity probe = documentMapper.selectById(job.documentId());
                        if (probe != null) {
                            baseMapper.lockActiveById(probe.getKnowledgeBaseId());
                            failedDoc = documentMapper.lockById(job.documentId());
                        }
                    }
                    KnowledgeJobEntity task = jobMapper.lockById(job.jobId());
                    if (!validLease(task, job, Instant.now())) {
                        return;
                    }
                    Instant now = Instant.now();
                    int attempt = task.getAttemptCount() != null ? task.getAttemptCount() : 1;
                    if (retryable && attempt < MAX_ATTEMPTS) {
                        long delaySeconds = (long) Math.min(300, Math.pow(2, attempt) * 5);
                        Instant nextAttemptAt = now.plusSeconds(delaySeconds);
                        task.setStatus(KnowledgeJobState.RETRY);
                        task.setLeaseExpiresAt(null);
                        task.setNextAttemptAt(nextAttemptAt);
                        task.setErrorCode(errorCode);
                        task.setUpdatedAt(now);
                        jobMapper.markRetry(task.getId(), nextAttemptAt, errorCode, now);
                        return;
                    }

                    markJobDead(task, errorCode, now);

                    if (job.kind() == KnowledgeJobKind.INGEST && job.versionId() != null) {
                        KnowledgeDocumentVersionEntity version =
                                versionMapper.lockByIdAndDocumentId(
                                        job.versionId(), job.documentId());
                        if (version != null) {
                            version.setStatus(DocumentState.FAILED);
                            version.setErrorCode(errorCode);
                            version.setCompletedAt(now);
                            versionMapper.markFailed(
                                    version.getId(), job.documentId(), errorCode, now);
                        }
                        KnowledgeDocumentEntity doc = failedDoc;
                        if (doc != null && job.versionId().equals(doc.getPendingVersionId())) {
                            doc.setPendingVersionId(null);
                            doc.setUpdatedAt(now);
                            documentMapper.clearPendingVersion(doc.getId(), job.versionId(), now);
                        }
                        stages.deleteVersion(job.versionId());
                        knowledgeService.enqueueIndexJob(
                                job.ownerId(), "index_cleanup", "ver:" + job.versionId(), now);
                    }
                });
    }

    private void activateJobLease(KnowledgeJobEntity job, int nextToken, Instant now) {
        job.setStatus(KnowledgeJobState.PROCESSING);
        job.setAttemptCount((job.getAttemptCount() != null ? job.getAttemptCount() : 0) + 1);
        job.setExecutionEpoch(nextToken);
        job.setLeaseExpiresAt(now.plusSeconds(LEASE_SECONDS));
        job.setUpdatedAt(now);
        jobMapper.updateById(job);
    }

    private void markJobDead(KnowledgeJobEntity job, String errorCode, Instant now) {
        job.setStatus(KnowledgeJobState.FAILED);
        job.setErrorCode(errorCode);
        job.setLeaseExpiresAt(null);
        job.setUpdatedAt(now);
        jobMapper.markFailed(job.getId(), errorCode, now);
    }

    private static String extractErrorCode(Exception e) {
        if (e instanceof DomainException de) {
            return de.getCode();
        }
        if (e instanceof QdrantClient.QdrantException) return e.getMessage();
        if (e instanceof org.springframework.dao.DataAccessException) return "knowledge_index_publish_failed";
        if (e instanceof EmbeddingException ee) {
            return ee.getCode();
        }
        return "knowledge_ingest_failed";
    }

    private static boolean isRetryable(Exception e, KnowledgeJobKind kind) {
        if (e instanceof QdrantClient.QdrantException || kind == KnowledgeJobKind.REINDEX || kind == KnowledgeJobKind.INDEX_CLEANUP || kind == KnowledgeJobKind.CLEANUP) {
            return true;
        }
        if (e instanceof EmbeddingException ee) {
            return ee.isRetryable();
        }
        if (e instanceof DomainException de) {
            return de.getStatus().is5xxServerError();
        }
        return e instanceof org.springframework.dao.TransientDataAccessException;
    }
}
