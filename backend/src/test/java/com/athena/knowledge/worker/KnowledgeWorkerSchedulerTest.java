package com.athena.knowledge.worker;

import com.athena.knowledge.enums.ChunkLocatorKind;
import com.athena.knowledge.enums.KnowledgeJobState;


import com.athena.knowledge.enums.KnowledgeJobKind;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.common.TestTransactionTemplates;
import com.athena.config.AthenaProperties;
import com.athena.knowledge.client.QdrantClient;
import com.athena.knowledge.client.RemoteEmbeddingClient;
import com.athena.knowledge.client.RemoteEmbeddingClient.EmbeddingException;
import com.athena.knowledge.entity.KnowledgeBaseEntity;
import com.athena.knowledge.entity.KnowledgeDocumentEntity;
import com.athena.knowledge.entity.KnowledgeDocumentVersionEntity;
import com.athena.knowledge.entity.KnowledgeJobEntity;
import com.athena.knowledge.entity.KnowledgeSourceEntity;
import com.athena.knowledge.mapper.KnowledgeBaseMapper;
import com.athena.knowledge.mapper.KnowledgeChunkMapper;
import com.athena.knowledge.mapper.KnowledgeIndexStageMapper;
import com.athena.knowledge.mapper.KnowledgeChunkMapper.ChunkProjection;
import com.athena.knowledge.mapper.KnowledgeDocumentMapper;
import com.athena.knowledge.mapper.KnowledgeDocumentVersionMapper;
import com.athena.knowledge.mapper.KnowledgeJobMapper;
import com.athena.knowledge.mapper.KnowledgeSourceMapper;
import com.athena.knowledge.model.KnowledgeModels.ChunkLocator;
import com.athena.knowledge.enums.DocumentState;
import com.athena.knowledge.model.KnowledgeModels.ParsedDocument;
import com.athena.knowledge.model.KnowledgeModels.TextBlock;
import com.athena.knowledge.pipeline.DocumentParserService;
import com.athena.knowledge.pipeline.TextChunker;
import com.athena.knowledge.service.KnowledgeIndexService;
import com.athena.knowledge.service.KnowledgeService;
import com.athena.llm.client.TokenCounter;
import com.athena.storage.ObjectStorageService;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class KnowledgeWorkerSchedulerTest {

    private KnowledgeJobMapper jobMapper;
    private KnowledgeBaseMapper baseMapper;
    private KnowledgeDocumentMapper documentMapper;
    private KnowledgeDocumentVersionMapper versionMapper;
    private KnowledgeSourceMapper sourceMapper;
    private KnowledgeChunkMapper chunkMapper;
    private ObjectStorageService objectStorageService;
    private DocumentParserService documentParserService;
    private TextChunker textChunker;
    private RemoteEmbeddingClient embeddingClient;
    private AthenaProperties properties;
    private KnowledgeIndexStageMapper stageMapper;
    private KnowledgeIndexService indexService;
    private KnowledgeService knowledgeService;
    private KnowledgeWorkerScheduler scheduler;

    @BeforeEach
    void setUp() {
        jobMapper = mock(KnowledgeJobMapper.class);
        baseMapper = mock(KnowledgeBaseMapper.class);
        documentMapper = mock(KnowledgeDocumentMapper.class);
        versionMapper = mock(KnowledgeDocumentVersionMapper.class);
        sourceMapper = mock(KnowledgeSourceMapper.class);
        chunkMapper = mock(KnowledgeChunkMapper.class);
        objectStorageService = mock(ObjectStorageService.class);
        documentParserService = mock(DocumentParserService.class);
        textChunker = new TextChunker(new TokenCounter());
        embeddingClient = mock(RemoteEmbeddingClient.class);
        var staged = new java.util.ArrayList<com.athena.knowledge.mapper.KnowledgeChunkMapper.ChunkProjection>();
        when(chunkMapper.versionChunks(anyString())).thenAnswer(inv -> List.copyOf(staged));
        org.mockito.Mockito.doAnswer(inv -> {
            var row = new com.athena.knowledge.mapper.KnowledgeChunkMapper.ChunkProjection();
            row.setId(inv.getArgument(0));
            staged.add(row);
            return null;
        }).when(chunkMapper).insertChunk(anyString(), anyString(), anyString(), anyInt(), anyString(), any(ChunkLocator.class), anyInt());
        properties = new AthenaProperties();
        properties.getWorkers().getKnowledge().setWorkerConcurrency(2);
        properties.getWorkers().getKnowledge().setOwnerConcurrency(2);

        when(embeddingClient.profileId()).thenReturn("prof_1");

        stageMapper = mock(com.athena.knowledge.mapper.KnowledgeIndexStageMapper.class);
        indexService = mock(com.athena.knowledge.service.KnowledgeIndexService.class);
        knowledgeService = mock(com.athena.knowledge.service.KnowledgeService.class);
        scheduler = new KnowledgeWorkerScheduler(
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
                TestTransactionTemplates.passthrough(),
                properties,
                mock(com.athena.knowledge.client.QdrantClient.class),
                stageMapper,
                indexService,
                knowledgeService);
    }

    @AfterEach
    void tearDown() {
        scheduler.stop();
    }

    @Test
    void claimNextJob_respectsOwnerLimitAndHandlesDeadJobs() {
        when(jobMapper.findClaimableOwnerIds()).thenReturn(List.of());
        assertThat(scheduler.claimNextJob()).isNull();

        // Owner at concurrency limit
        when(jobMapper.findClaimableOwnerIds()).thenReturn(List.of("u1"));
        when(jobMapper.countActiveProcessingByOwner("u1")).thenReturn(2L);
        assertThat(scheduler.claimNextJob()).isNull();

        // Version missing -> marks job dead
        when(jobMapper.countActiveProcessingByOwner("u1")).thenReturn(0L);
        KnowledgeJobEntity job = new KnowledgeJobEntity();
        job.setId("kjob_1");
        job.setOwnerId("u1");
        job.setKind(KnowledgeJobKind.INGEST);
        job.setTargetId("kver_missing");
        when(jobMapper.claimNextJobForOwner("u1")).thenReturn(job);
        when(versionMapper.selectById("kver_missing")).thenReturn(null);
        assertThat(scheduler.claimNextJob()).isNull();
        assertThat(job.getStatus()).isEqualTo(KnowledgeJobState.FAILED);
        assertThat(job.getErrorCode()).isEqualTo("version_missing");

        // Version not pending -> marks job dead
        KnowledgeJobEntity job2 = new KnowledgeJobEntity();
        job2.setId("kjob_2");
        job2.setOwnerId("u1");
        job2.setKind(KnowledgeJobKind.INGEST);
        job2.setTargetId("kver_old");
        KnowledgeDocumentVersionEntity ver = new KnowledgeDocumentVersionEntity();
        ver.setId("kver_old");
        ver.setDocumentId("kdoc_1");
        KnowledgeDocumentEntity doc = new KnowledgeDocumentEntity();
        doc.setId("kdoc_1");
        doc.setPendingVersionId("kver_other");
        when(jobMapper.claimNextJobForOwner("u1")).thenReturn(job2);
        when(versionMapper.selectById("kver_old")).thenReturn(ver);
        when(documentMapper.selectById("kdoc_1")).thenReturn(doc);
        assertThat(scheduler.claimNextJob()).isNull();
        assertThat(job2.getErrorCode()).isEqualTo("version_not_pending");
    }

    @Test
    void pollAndDispatch_executesTextIngestAndPublishesChunks() throws Exception {
        KnowledgeJobEntity job = new KnowledgeJobEntity();
        job.setId("kjob_ingest");
        job.setOwnerId("u1");
        job.setKind(KnowledgeJobKind.INGEST);
        job.setTargetId("kver_1");
        job.setAttemptCount(0);
        job.setExecutionEpoch(0);

        KnowledgeDocumentVersionEntity ver = new KnowledgeDocumentVersionEntity();
        ver.setId("kver_1");
        ver.setDocumentId("kdoc_1");
        ver.setSourceText("Athena architecture overview.");
        ver.setEmbeddingProfileId("prof_1");
        ver.setStatus(DocumentState.QUEUED);

        KnowledgeDocumentEntity doc = new KnowledgeDocumentEntity();
        doc.setId("kdoc_1");
        doc.setKnowledgeBaseId("kb_1");
        doc.setTitle("Arch");
        doc.setPendingVersionId("kver_1");

        KnowledgeBaseEntity base = new KnowledgeBaseEntity();
        base.setId("kb_1");

        when(jobMapper.findClaimableOwnerIds()).thenReturn(List.of("u1"), List.of());
        when(jobMapper.countActiveProcessingByOwner("u1")).thenReturn(0L);
        when(jobMapper.claimNextJobForOwner("u1")).thenReturn(job, (KnowledgeJobEntity) null);
        when(versionMapper.selectById("kver_1")).thenReturn(ver);
        when(documentMapper.selectById("kdoc_1")).thenReturn(doc);
        when(baseMapper.lockActiveById("kb_1")).thenReturn(base);
        when(documentMapper.lockActiveById("kdoc_1")).thenReturn(doc);
        when(jobMapper.lockById("kjob_ingest")).thenReturn(job);
        when(versionMapper.lockByIdAndDocumentId("kver_1", "kdoc_1")).thenReturn(ver);
        when(embeddingClient.embed(any())).thenReturn(List.of(new float[] {0.1f, 0.2f}));

        CountDownLatch done = new CountDownLatch(1);
        doAnswer(inv -> {
            done.countDown();
            return 1;
        }).when(jobMapper).markDone(eq("kjob_ingest"), any());

        scheduler.start();
        scheduler.pollAndDispatch();
        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();

        assertThat(ver.getStatus()).isEqualTo(DocumentState.READY);
        assertThat(ver.getChunkCount()).isEqualTo(1);
        assertThat(doc.getActiveVersionId()).isEqualTo("kver_1");
        assertThat(doc.getPendingVersionId()).isNull();
        verify(chunkMapper).insertChunk(any(), eq("kdoc_1"), eq("kver_1"), eq(0), any(), any(ChunkLocator.class), anyInt());
    }

    @Test
    void pollAndDispatch_executesCleanupJobAndDeletesStorageKeys() throws Exception {
        KnowledgeJobEntity job = new KnowledgeJobEntity();
        job.setId("kjob_clean");
        job.setOwnerId("u1");
        job.setKind(KnowledgeJobKind.CLEANUP);
        job.setTargetId("doc:kdoc_9");
        job.setAttemptCount(0);
        job.setExecutionEpoch(0);

        when(jobMapper.findClaimableOwnerIds()).thenReturn(List.of("u1"), List.of());
        when(jobMapper.countActiveProcessingByOwner("u1")).thenReturn(0L);
        when(jobMapper.claimNextJobForOwner("u1")).thenReturn(job, (KnowledgeJobEntity) null);
        when(sourceMapper.findExclusiveStorageKeysByDocument("kdoc_9")).thenReturn(List.of("k/1", "k/2"));
        when(jobMapper.lockById("kjob_clean")).thenReturn(job);

        CountDownLatch done = new CountDownLatch(1);
        doAnswer(inv -> {
            done.countDown();
            return 1;
        }).when(jobMapper).markDone(eq("kjob_clean"), any());

        scheduler.start();
        scheduler.pollAndDispatch();
        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();

        verify(objectStorageService).delete("k/1");
        verify(objectStorageService).delete("k/2");
    }

    @Test
    void pollAndDispatch_handlesRetryableAndTerminalIngestFailures() throws Exception {
        // Retryable EmbeddingException on attempt 1 -> state becomes "retry"
        KnowledgeJobEntity retryJob = new KnowledgeJobEntity();
        retryJob.setId("kjob_retry");
        retryJob.setOwnerId("u1");
        retryJob.setKind(KnowledgeJobKind.INGEST);
        retryJob.setTargetId("kver_r");
        retryJob.setAttemptCount(0);
        retryJob.setExecutionEpoch(0);

        KnowledgeDocumentVersionEntity ver = new KnowledgeDocumentVersionEntity();
        ver.setId("kver_r");
        ver.setDocumentId("kdoc_r");
        ver.setSourceId("ksrc_r");
        ver.setEmbeddingProfileId("prof_1");

        KnowledgeDocumentEntity doc = new KnowledgeDocumentEntity();
        doc.setId("kdoc_r");
        doc.setTitle("FileDoc");
        doc.setPendingVersionId("kver_r");

        KnowledgeSourceEntity src = new KnowledgeSourceEntity();
        src.setId("ksrc_r");
        src.setObjectKey("k/f");
        src.setFilename("a.txt");

        when(jobMapper.findClaimableOwnerIds()).thenReturn(List.of("u1"), List.of());
        when(jobMapper.countActiveProcessingByOwner("u1")).thenReturn(0L);
        when(jobMapper.claimNextJobForOwner("u1")).thenReturn(retryJob, (KnowledgeJobEntity) null);
        when(versionMapper.selectById("kver_r")).thenReturn(ver);
        when(documentMapper.selectById("kdoc_r")).thenReturn(doc);
        when(sourceMapper.selectById("ksrc_r")).thenReturn(src);
        when(objectStorageService.getBytes(eq("k/f"), anyInt()))
                .thenReturn("hello".getBytes(StandardCharsets.UTF_8));
        when(documentParserService.parse(eq("a.txt"), any()))
                .thenReturn(new ParsedDocument(List.of(new TextBlock("hello", new ChunkLocator(ChunkLocatorKind.TEXT)))));
        when(embeddingClient.embed(any())).thenThrow(new EmbeddingException("embedding_timeout", true));
        when(jobMapper.lockById("kjob_retry")).thenReturn(retryJob);

        CountDownLatch retried = new CountDownLatch(1);
        doAnswer(inv -> {
            retried.countDown();
            return 1;
        }).when(jobMapper).markRetry(eq("kjob_retry"), any(), anyString(), any());

        scheduler.start();
        scheduler.pollAndDispatch();
        assertThat(retried.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(retryJob.getErrorCode()).isEqualTo("embedding_timeout");

        // Non-retryable profile mismatch -> state becomes "failed" and clears pendingVersionId
        KnowledgeJobEntity failJob = new KnowledgeJobEntity();
        failJob.setId("kjob_fail");
        failJob.setOwnerId("u1");
        failJob.setKind(KnowledgeJobKind.INGEST);
        failJob.setTargetId("kver_f");
        failJob.setAttemptCount(2);
        failJob.setExecutionEpoch(0);

        KnowledgeDocumentVersionEntity verFail = new KnowledgeDocumentVersionEntity();
        verFail.setId("kver_f");
        verFail.setDocumentId("kdoc_r");
        verFail.setSourceText("text");
        verFail.setEmbeddingProfileId("wrong_prof");
        doc.setPendingVersionId("kver_f");

        when(jobMapper.findClaimableOwnerIds()).thenReturn(List.of("u1"), List.of());
        when(jobMapper.claimNextJobForOwner("u1")).thenReturn(failJob, (KnowledgeJobEntity) null);
        when(versionMapper.selectById("kver_f")).thenReturn(verFail);
        when(jobMapper.lockById("kjob_fail")).thenReturn(failJob);
        when(versionMapper.lockByIdAndDocumentId("kver_f", "kdoc_r")).thenReturn(verFail);
        when(documentMapper.lockById("kdoc_r")).thenReturn(doc);

        CountDownLatch failed = new CountDownLatch(1);
        doAnswer(inv -> {
            failed.countDown();
            return 1;
        }).when(documentMapper).clearPendingVersion(eq("kdoc_r"), eq("kver_f"), any());

        scheduler.pollAndDispatch();
        assertThat(failed.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(verFail.getStatus()).isEqualTo(DocumentState.FAILED);
        assertThat(verFail.getErrorCode()).isEqualTo("knowledge_embedding_profile_mismatch");
        assertThat(doc.getPendingVersionId()).isNull();
    }

    @Test
    void pollAndDispatch_retriesCleanupOnStorageFailure() throws Exception {
        KnowledgeJobEntity job = new KnowledgeJobEntity();
        job.setId("kjob_clean_err");
        job.setOwnerId("u1");
        job.setKind(KnowledgeJobKind.CLEANUP);
        job.setTargetId("doc:kdoc_9");
        job.setAttemptCount(0);
        job.setExecutionEpoch(0);

        when(jobMapper.findClaimableOwnerIds()).thenReturn(List.of("u1"), List.of());
        when(jobMapper.countActiveProcessingByOwner("u1")).thenReturn(0L);
        when(jobMapper.claimNextJobForOwner("u1")).thenReturn(job, (KnowledgeJobEntity) null);
        when(sourceMapper.findExclusiveStorageKeysByDocument("kdoc_9")).thenReturn(List.of("k/1"));
        org.mockito.Mockito.doThrow(new RuntimeException("minio_unavailable"))
                .when(objectStorageService).delete("k/1");
        when(jobMapper.lockById("kjob_clean_err")).thenReturn(job);

        CountDownLatch retried = new CountDownLatch(1);
        doAnswer(inv -> {
            retried.countDown();
            return 1;
        }).when(jobMapper).markRetry(eq("kjob_clean_err"), any(), anyString(), any());

        scheduler.start();
        scheduler.pollAndDispatch();
        assertThat(retried.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void pollAndDispatch_cleansUpOrphanIndexWhenDocumentDeletedDuringPublish() throws Exception {
        KnowledgeJobEntity job = new KnowledgeJobEntity();
        job.setId("kjob_del");
        job.setOwnerId("u1");
        job.setKind(KnowledgeJobKind.INGEST);
        job.setTargetId("kver_del");
        job.setAttemptCount(0);
        job.setExecutionEpoch(0);

        KnowledgeDocumentVersionEntity ver = new KnowledgeDocumentVersionEntity();
        ver.setId("kver_del");
        ver.setDocumentId("kdoc_del");
        ver.setSourceText("正文");
        ver.setEmbeddingProfileId("prof_1");

        KnowledgeDocumentEntity doc = new KnowledgeDocumentEntity();
        doc.setId("kdoc_del");
        doc.setKnowledgeBaseId("kb_1");
        doc.setTitle("Doc");
        doc.setPendingVersionId("kver_del");

        when(jobMapper.findClaimableOwnerIds()).thenReturn(List.of("u1"), List.of());
        when(jobMapper.countActiveProcessingByOwner("u1")).thenReturn(0L);
        when(jobMapper.claimNextJobForOwner("u1")).thenReturn(job, (KnowledgeJobEntity) null);
        when(versionMapper.selectById("kver_del")).thenReturn(ver);
        when(documentMapper.selectById("kdoc_del")).thenReturn(doc);
        when(baseMapper.lockActiveById("kb_1")).thenReturn(new KnowledgeBaseEntity());
        when(documentMapper.lockActiveById("kdoc_del")).thenReturn(null);
        when(jobMapper.lockById("kjob_del")).thenReturn(job);
        when(versionMapper.lockByIdAndDocumentId("kver_del", "kdoc_del")).thenReturn(ver);
        when(embeddingClient.embed(any())).thenReturn(List.of(new float[] {0.1f, 0.2f}));

        CountDownLatch done = new CountDownLatch(1);
        doAnswer(inv -> {
            done.countDown();
            return 1;
        }).when(jobMapper).markDone(eq("kjob_del"), any());

        scheduler.start();
        scheduler.pollAndDispatch();
        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        verify(knowledgeService).enqueueIndexJob(eq("u1"), eq("index_cleanup"), eq("ver:kver_del"), any());
        verify(stageMapper).deleteVersion("kver_del");
    }

    @Test
    void pollAndDispatch_requeuesReindexWhenTitleChangesMidFlightWithoutConsumingAttempt() throws Exception {
        KnowledgeJobEntity job = new KnowledgeJobEntity();
        job.setId("kjob_reidx");
        job.setOwnerId("u1");
        job.setKind(KnowledgeJobKind.REINDEX);
        job.setTargetId("kver_reidx");
        job.setAttemptCount(2);
        job.setExecutionEpoch(0);

        KnowledgeDocumentVersionEntity ver = new KnowledgeDocumentVersionEntity();
        ver.setId("kver_reidx");
        ver.setDocumentId("kdoc_reidx");
        ver.setEmbeddingProfileId("prof_1");

        KnowledgeDocumentEntity docInitial = new KnowledgeDocumentEntity();
        docInitial.setId("kdoc_reidx");
        docInitial.setKnowledgeBaseId("kb_1");
        docInitial.setTitle("OldTitle");
        docInitial.setActiveVersionId("kver_reidx");

        KnowledgeDocumentEntity docRenamed = new KnowledgeDocumentEntity();
        docRenamed.setId("kdoc_reidx");
        docRenamed.setKnowledgeBaseId("kb_1");
        docRenamed.setTitle("NewTitle");
        docRenamed.setActiveVersionId("kver_reidx");

        when(jobMapper.findClaimableOwnerIds()).thenReturn(List.of("u1"), List.of());
        when(jobMapper.countActiveProcessingByOwner("u1")).thenReturn(0L);
        when(jobMapper.claimNextJobForOwner("u1")).thenReturn(job, (KnowledgeJobEntity) null);
        when(versionMapper.selectById("kver_reidx")).thenReturn(ver);
        when(documentMapper.selectById("kdoc_reidx")).thenReturn(docInitial);
        when(baseMapper.lockActiveById("kb_1")).thenReturn(new KnowledgeBaseEntity());
        when(documentMapper.lockActiveById("kdoc_reidx")).thenReturn(docRenamed);
        when(jobMapper.lockById("kjob_reidx")).thenReturn(job);

        CountDownLatch requeued = new CountDownLatch(1);
        doAnswer(inv -> {
            requeued.countDown();
            return 1;
        }).when(jobMapper).requeueJob(eq("kjob_reidx"), eq(0), any(), eq("knowledge_index_title_changed"), any());

        scheduler.start();
        scheduler.pollAndDispatch();
        assertThat(requeued.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(job.getAttemptCount()).isZero();
        assertThat(job.getErrorCode()).isEqualTo("knowledge_index_title_changed");
    }

    @Test
    void claimNextJob_finalizesExpiredIngestJobAtMaxAttemptsAndEnqueuesCleanup() {
        KnowledgeJobEntity expiredJob = new KnowledgeJobEntity();
        expiredJob.setId("kjob_oom");
        expiredJob.setOwnerId("u1");
        expiredJob.setKind(KnowledgeJobKind.INGEST);
        expiredJob.setTargetId("kver_oom");
        expiredJob.setStatus(KnowledgeJobState.PROCESSING);
        expiredJob.setAttemptCount(3);
        expiredJob.setExecutionEpoch(3);
        expiredJob.setLeaseExpiresAt(java.time.Instant.now().minusSeconds(30));

        KnowledgeDocumentVersionEntity ver = new KnowledgeDocumentVersionEntity();
        ver.setId("kver_oom");
        ver.setDocumentId("kdoc_oom");
        ver.setStatus(DocumentState.PROCESSING);

        KnowledgeDocumentEntity doc = new KnowledgeDocumentEntity();
        doc.setId("kdoc_oom");
        doc.setKnowledgeBaseId("kb_1");
        doc.setPendingVersionId("kver_oom");

        when(jobMapper.findClaimableOwnerIds()).thenReturn(List.of("u1"));
        when(jobMapper.countActiveProcessingByOwner("u1")).thenReturn(0L);
        when(jobMapper.claimNextJobForOwner("u1")).thenReturn(expiredJob);
        when(versionMapper.selectById("kver_oom")).thenReturn(ver);
        when(documentMapper.selectById("kdoc_oom")).thenReturn(doc);
        when(baseMapper.lockActiveById("kb_1")).thenReturn(new KnowledgeBaseEntity());
        when(documentMapper.lockById("kdoc_oom")).thenReturn(doc);
        when(jobMapper.lockById("kjob_oom")).thenReturn(expiredJob);
        when(versionMapper.lockByIdAndDocumentId("kver_oom", "kdoc_oom")).thenReturn(ver);

        assertThat(scheduler.claimNextJob()).isNull();

        verify(jobMapper).markFailed(eq("kjob_oom"), eq("knowledge_lease_exhausted"), any());
        verify(versionMapper).markFailed(eq("kver_oom"), eq("kdoc_oom"), eq("knowledge_lease_exhausted"), any());
        verify(documentMapper).clearPendingVersion(eq("kdoc_oom"), eq("kver_oom"), any());
        verify(stageMapper).deleteVersion("kver_oom");
        verify(knowledgeService).enqueueIndexJob(eq("u1"), eq("index_cleanup"), eq("ver:kver_oom"), any());
    }

    @Test
    void claimNextJob_waitsWhenVersionIndexCleanupIsActive() {
        KnowledgeJobEntity retryJob = new KnowledgeJobEntity();
        retryJob.setId("kjob_retry_wait");
        retryJob.setOwnerId("u1");
        retryJob.setKind(KnowledgeJobKind.INGEST);
        retryJob.setTargetId("kver_busy");
        retryJob.setStatus(KnowledgeJobState.QUEUED);
        retryJob.setAttemptCount(0);
        retryJob.setExecutionEpoch(0);

        when(jobMapper.findClaimableOwnerIds()).thenReturn(List.of("u1"));
        when(jobMapper.countActiveProcessingByOwner("u1")).thenReturn(0L);
        when(jobMapper.claimNextJobForOwner("u1")).thenReturn(retryJob);
        when(jobMapper.hasActiveVersionCleanup("kver_busy")).thenReturn(true);

        assertThat(scheduler.claimNextJob()).isNull();
        verify(jobMapper, never()).updateById(any(KnowledgeJobEntity.class));
        verify(versionMapper, never()).selectById(anyString());
    }
}
