package com.athena.knowledge.worker;

import com.athena.config.AthenaProperties;
import com.athena.config.properties.KnowledgeWorkerProperties;
import com.athena.knowledge.client.QdrantClient;
import com.athena.knowledge.client.RemoteEmbeddingClient;
import com.athena.knowledge.entity.KnowledgeDocumentEntity;
import com.athena.knowledge.entity.KnowledgeDocumentVersionEntity;
import com.athena.knowledge.entity.KnowledgeJobEntity;
import com.athena.knowledge.entity.KnowledgeSourceEntity;
import com.athena.knowledge.enums.DocumentState;
import com.athena.knowledge.enums.KnowledgeJobKind;
import com.athena.knowledge.enums.KnowledgeJobState;
import com.athena.knowledge.mapper.KnowledgeBaseMapper;
import com.athena.knowledge.mapper.KnowledgeChunkMapper;
import com.athena.knowledge.mapper.KnowledgeDocumentMapper;
import com.athena.knowledge.mapper.KnowledgeDocumentVersionMapper;
import com.athena.knowledge.mapper.KnowledgeIndexStageMapper;
import com.athena.knowledge.mapper.KnowledgeJobMapper;
import com.athena.knowledge.mapper.KnowledgeSourceMapper;
import com.athena.knowledge.pipeline.DocumentParserService;
import com.athena.knowledge.pipeline.TextChunker;
import com.athena.knowledge.service.KnowledgeIndexService;
import com.athena.knowledge.service.KnowledgeService;
import com.athena.storage.ObjectStorageService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 知识库异步入库与清理调度器：基于 Java 21 虚拟线程、全局并发信号量与单 owner 并发上限执行任务。
 */
@Component
@ConditionalOnProperty(prefix = "athena.workers.knowledge", name = "enabled", havingValue = "true", matchIfMissing = true)
public class KnowledgeWorkerScheduler {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeWorkerScheduler.class);
    private static final int LEASE_SECONDS = 120;
    private static final int HEARTBEAT_SECONDS = 20;

    private final KnowledgeJobMapper jobMapper;
    private final KnowledgeDocumentMapper documentMapper;
    private final KnowledgeDocumentVersionMapper versionMapper;
    private final KnowledgeSourceMapper sourceMapper;
    private final TransactionTemplate transactionTemplate;
    private final KnowledgeWorkerProperties props;
    private final Semaphore concurrencyLimiter;
    private final KnowledgeJobExecutor executor;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private ScheduledExecutorService scheduler;

    @Autowired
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
            KnowledgeWorkerProperties workerProperties,
            QdrantClient qdrant,
            KnowledgeIndexStageMapper stages,
            KnowledgeIndexService indexService,
            KnowledgeService knowledgeService) {
        this.jobMapper = jobMapper;
        this.documentMapper = documentMapper;
        this.versionMapper = versionMapper;
        this.sourceMapper = sourceMapper;
        this.transactionTemplate = transactionTemplate;
        this.props = workerProperties != null ? workerProperties : new KnowledgeWorkerProperties();
        int concurrency = Math.max(1, this.props.getWorkerConcurrency());
        this.concurrencyLimiter = new Semaphore(concurrency);
        this.executor = new KnowledgeJobExecutor(
                jobMapper,
                baseMapper,
                documentMapper,
                versionMapper,
                chunkMapper,
                objectStorageService,
                documentParserService,
                textChunker,
                embeddingClient,
                transactionTemplate,
                qdrant,
                stages,
                indexService,
                knowledgeService);
    }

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
            AthenaProperties properties,
            QdrantClient qdrant,
            KnowledgeIndexStageMapper stages,
            KnowledgeIndexService indexService,
            KnowledgeService knowledgeService) {
        this(
                jobMapper,
                baseMapper,
                documentMapper,
                versionMapper,
                sourceMapper,
                chunkMapper,
                objectStorageService,
                documentParserService,
                textChunker,
                embeddingClient,
                transactionTemplate,
                properties != null && properties.getWorkers() != null
                        ? properties.getWorkers().getKnowledge()
                        : new KnowledgeWorkerProperties(),
                qdrant,
                stages,
                indexService,
                knowledgeService);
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
            List<String> cleanupKeys) {
    }

    private record ExhaustedIngestRef(String jobId, String ownerId, String versionId) {
    }

    public boolean isRunning() {
        return running.get();
    }

    public KnowledgeWorkerProperties getConfig() {
        return props;
    }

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
                status -> claimInTransaction(ownerLimit, exhaustedIngest));
        if (exhaustedIngest.get() != null) {
            ExhaustedIngestRef ref = exhaustedIngest.get();
            executor.finalizeExhaustedIngestJob(ref.jobId(), ref.ownerId(), ref.versionId());
            return null;
        }
        return claimed;
    }

    private ClaimedJob claimInTransaction(
            int ownerLimit, AtomicReference<ExhaustedIngestRef> exhaustedIngest) {
        KnowledgeJobEntity job = selectClaimableJob(ownerLimit);
        if (job == null) {
            return null;
        }
        Instant now = Instant.now();
        int currentAttempt = job.getAttemptCount() != null ? job.getAttemptCount() : 0;
        if (job.getStatus() == KnowledgeJobState.PROCESSING
                && currentAttempt >= KnowledgeJobExecutor.MAX_ATTEMPTS) {
            handleExhaustedClaim(job, now, exhaustedIngest);
            return null;
        }
        int nextToken = (job.getExecutionEpoch() != null ? job.getExecutionEpoch() : 0) + 1;
        if (job.getKind() == KnowledgeJobKind.CLEANUP
                || job.getKind() == KnowledgeJobKind.INDEX_CLEANUP) {
            return buildCleanupClaim(job, nextToken, now);
        }
        return buildVersionClaim(job, nextToken, now);
    }

    private KnowledgeJobEntity selectClaimableJob(int ownerLimit) {
        List<String> candidateOwners = jobMapper.findClaimableOwnerIds();
        if (candidateOwners == null || candidateOwners.isEmpty()) {
            return null;
        }
        Set<String> uniqueOwners = new LinkedHashSet<>(candidateOwners);
        for (String ownerId : uniqueOwners) {
            if (jobMapper.countActiveProcessingByOwner(ownerId) >= ownerLimit) {
                continue;
            }
            KnowledgeJobEntity job = jobMapper.claimNextJobForOwner(ownerId);
            if (job != null) {
                return job;
            }
        }
        return null;
    }

    private void handleExhaustedClaim(
            KnowledgeJobEntity job,
            Instant now,
            AtomicReference<ExhaustedIngestRef> exhaustedIngest) {
        if (job.getKind() == KnowledgeJobKind.INGEST) {
            // 释放 knowledge_jobs 行锁后再按 base -> doc -> job -> version 顺序收尾，避免死锁
            exhaustedIngest.set(
                    new ExhaustedIngestRef(job.getId(), job.getOwnerId(), job.getTargetId()));
            return;
        }
        executor.markJobDead(job, KnowledgeJobExecutor.LEASE_EXHAUSTED_ERROR_CODE, now);
    }

    private ClaimedJob buildCleanupClaim(KnowledgeJobEntity job, int nextToken, Instant now) {
        String targetId = job.getTargetId();
        List<String> keys = resolveCleanupKeys(job.getKind(), targetId);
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

    private List<String> resolveCleanupKeys(KnowledgeJobKind kind, String targetId) {
        if (kind == KnowledgeJobKind.INDEX_CLEANUP) {
            return List.of();
        }
        if (targetId != null && targetId.startsWith("doc:")) {
            return sourceMapper.findExclusiveStorageKeysByDocument(targetId.substring("doc:".length()));
        }
        return sourceMapper.findExclusiveStorageKeysByBase(targetId);
    }

    private ClaimedJob buildVersionClaim(KnowledgeJobEntity job, int nextToken, Instant now) {
        if (jobMapper.hasActiveVersionCleanup(job.getTargetId())) {
            return null;
        }
        KnowledgeDocumentVersionEntity version = versionMapper.selectById(job.getTargetId());
        if (version == null) {
            executor.markJobDead(job, "version_missing", now);
            return null;
        }
        KnowledgeDocumentEntity doc = documentMapper.selectById(version.getDocumentId());
        if (!isDocumentEligibleForJob(doc, version, job.getKind())) {
            executor.markJobDead(job, "version_not_pending", now);
            return null;
        }
        KnowledgeSourceEntity src = version.getSourceId() != null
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
    }

    private static boolean isDocumentEligibleForJob(
            KnowledgeDocumentEntity doc,
            KnowledgeDocumentVersionEntity version,
            KnowledgeJobKind kind) {
        if (doc == null || doc.getDeletedAt() != null) {
            return false;
        }
        return kind == KnowledgeJobKind.REINDEX
                ? version.getId().equals(doc.getActiveVersionId())
                : version.getId().equals(doc.getPendingVersionId());
    }

    private void executeWithLeaseHeartbeat(ClaimedJob job) {
        AtomicBoolean lostLease = new AtomicBoolean(false);
        AtomicBoolean finished = new AtomicBoolean(false);
        Thread heartbeatThread = Thread.ofVirtual()
                .name("athena-knowledge-hb-", 0)
                .start(() -> runHeartbeatLoop(job, lostLease, finished));
        try {
            executor.processJob(job, lostLease);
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
                int updated = jobMapper.renewLease(job.jobId(), job.fencingToken(), LEASE_SECONDS);
                if (updated <= 0) {
                    lostLease.set(true);
                    return;
                }
            } catch (Exception e) {
                log.warn(
                        "knowledge_worker_heartbeat_failed job_id={} err={}",
                        job.jobId(),
                        e.getMessage());
            }
        }
    }

    private void activateJobLease(KnowledgeJobEntity job, int nextToken, Instant now) {
        job.setStatus(KnowledgeJobState.PROCESSING);
        job.setAttemptCount((job.getAttemptCount() != null ? job.getAttemptCount() : 0) + 1);
        job.setExecutionEpoch(nextToken);
        job.setLeaseExpiresAt(now.plusSeconds(LEASE_SECONDS));
        job.setUpdatedAt(now);
        jobMapper.updateById(job);
    }
}
