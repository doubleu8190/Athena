package com.athena.knowledge.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.access.enums.VisibilityScope;
import com.athena.config.properties.StorageProperties;
import com.athena.knowledge.KnowledgeIntegrationTestSupport;
import com.athena.knowledge.enums.KnowledgeJobKind;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseRequest;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeImportResponse;
import com.athena.knowledge.service.KnowledgeIndexService;
import com.athena.security.enums.UserRole;
import com.athena.storage.ObjectStorageService;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class KnowledgeWorkerSchedulerTest {

    @Test
    void claimNextJob_respectsOwnerLimitAndHandlesDeadJobs() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPg(
                "kb_wrk_claim",
                ctx -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "u1", UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeBaseResponse kb =
                            ctx.knowledgeService()
                                    .createBase(
                                            "u1",
                                            new KnowledgeBaseRequest(
                                                    "ClaimKB",
                                                    null,
                                                    VisibilityScope.PERSONAL,
                                                    null,
                                                    null));

                    // Empty queue -> null
                    assertThat(ctx.workerScheduler().claimNextJob()).isNull();

                    // Insert 2 active processing jobs to hit ownerConcurrency=2
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO knowledge_jobs (id, owner_id, kind, target_id,"
                                            + " status, attempt_count, execution_epoch,"
                                            + " lease_expires_at, next_attempt_at, created_at,"
                                            + " updated_at) VALUES"
                                            + " ('kjob_p1', 'u1', 'ingest', 't1', 'processing', 1,"
                                            + " 1, now() + interval '5 minutes', now(), now(),"
                                            + " now()),"
                                            + " ('kjob_p2', 'u1', 'ingest', 't2', 'processing', 1,"
                                            + " 1, now() + interval '5 minutes', now(), now(),"
                                            + " now()),"
                                            + " ('kjob_q1', 'u1', 'ingest', 'kver_missing',"
                                            + " 'queued', 0, 0, NULL, now(), now(), now())");
                    assertThat(ctx.workerScheduler().claimNextJob()).isNull();

                    // Free processing slots -> kver_missing marked failed with version_missing
                    ctx.jdbc()
                            .update(
                                    "DELETE FROM knowledge_jobs WHERE id IN ('kjob_p1',"
                                            + " 'kjob_p2')");
                    assertThat(ctx.workerScheduler().claimNextJob()).isNull();
                    Map<String, Object> dead1 =
                            ctx.jdbc()
                                    .queryForMap(
                                            "SELECT status, error_code FROM knowledge_jobs WHERE"
                                                    + " id = 'kjob_q1'");
                    assertThat(dead1.get("status")).isEqualTo("failed");
                    assertThat(dead1.get("error_code")).isEqualTo("version_missing");

                    // Version exists but is no longer pending -> marked version_not_pending
                    KnowledgeImportResponse imp =
                            ctx.documentService()
                                    .createTextDocument(
                                            "u1", kb.id(), "Doc", "Body", "idem_not_pending");
                    ctx.jdbc()
                            .update(
                                    "UPDATE knowledge_documents SET pending_version_id = NULL"
                                            + " WHERE id = ?",
                                    imp.documentId());
                    // 测试 JVM 与 PostgreSQL 时钟可能存在毫秒级偏差，显式把任务置为 DB 时钟已到期。
                    ctx.jdbc()
                            .update(
                                    "UPDATE knowledge_jobs SET next_attempt_at ="
                                            + " clock_timestamp() - interval '1 second'"
                                            + " WHERE target_id = ?",
                                    imp.versionId());
                    assertThat(ctx.workerScheduler().claimNextJob()).isNull();
                    Map<String, Object> dead2 =
                            ctx.jdbc()
                                    .queryForMap(
                                            "SELECT status, error_code FROM knowledge_jobs WHERE"
                                                    + " target_id = ?",
                                            imp.versionId());
                    assertThat(dead2.get("status")).isEqualTo("failed");
                    assertThat(dead2.get("error_code")).isEqualTo("version_not_pending");
                });
    }

    @Test
    void pollAndDispatch_executesTextIngestAndPublishesChunks() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPgAndQdrant(
                "kb_wrk_ingest",
                false,
                null,
                ctx -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "u1", UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeBaseResponse kb =
                            ctx.knowledgeService()
                                    .createBase(
                                            "u1",
                                            new KnowledgeBaseRequest(
                                                    "IngestKB",
                                                    null,
                                                    VisibilityScope.PERSONAL,
                                                    null,
                                                    null));
                    KnowledgeImportResponse imp =
                            ctx.documentService()
                                    .createTextDocument(
                                            "u1",
                                            kb.id(),
                                            "Arch",
                                            "Athena architecture overview.",
                                            "idem_ing_1");

                    ctx.workerScheduler().start();
                    KnowledgeIntegrationTestSupport.awaitJobState(
                            ctx.jdbc(), "ingest", imp.versionId(), "done");

                    Map<String, Object> ver =
                            ctx.jdbc()
                                    .queryForMap(
                                            "SELECT status, chunk_count FROM"
                                                    + " knowledge_document_versions WHERE id = ?",
                                            imp.versionId());
                    assertThat(ver.get("status")).isEqualTo("ready");
                    assertThat(((Number) ver.get("chunk_count")).intValue()).isEqualTo(1);

                    Map<String, Object> doc =
                            ctx.jdbc()
                                    .queryForMap(
                                            "SELECT active_version_id, pending_version_id FROM"
                                                    + " knowledge_documents WHERE id = ?",
                                            imp.documentId());
                    assertThat(doc.get("active_version_id")).isEqualTo(imp.versionId());
                    assertThat(doc.get("pending_version_id")).isNull();
                    assertThat(ctx.qdrantClient().count()).isEqualTo(1L);
                });
    }

    @Test
    void pollAndDispatch_executesCleanupJobAndDeletesStorageKeys() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedFullStack(
                "kb_wrk_clean",
                false,
                null,
                ctx -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "u1", UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeBaseResponse kb =
                            ctx.knowledgeService()
                                    .createBase(
                                            "u1",
                                            new KnowledgeBaseRequest(
                                                    "CleanKB",
                                                    null,
                                                    VisibilityScope.PERSONAL,
                                                    null,
                                                    null));
                    KnowledgeImportResponse imp =
                            ctx.documentService()
                                    .createFileDocument(
                                            "u1",
                                            kb.id(),
                                            "FileDoc",
                                            "clean.txt",
                                            "to be deleted".getBytes(StandardCharsets.UTF_8),
                                            "idem_clean_1");

                    String objectKey =
                            ctx.jdbc()
                                    .queryForObject(
                                            "SELECT s.object_key FROM knowledge_sources s JOIN"
                                                    + " knowledge_document_versions v ON"
                                                    + " v.source_id = s.id WHERE v.id = ?",
                                            String.class,
                                            imp.versionId());
                    assertThat(objectKey).isNotBlank();

                    ctx.workerScheduler().start();
                    KnowledgeIntegrationTestSupport.awaitJobState(
                            ctx.jdbc(), "ingest", imp.versionId(), "done");

                    ctx.documentService().deleteDocument("u1", kb.id(), imp.documentId());
                    KnowledgeIntegrationTestSupport.awaitJobState(
                            ctx.jdbc(), "cleanup", "doc:" + imp.documentId(), "done");

                    // Object must no longer exist in MinIO
                    assertThatThrownBy(() -> ctx.objectStorageService().getBytes(objectKey, 1024))
                            .isInstanceOf(RuntimeException.class);
                });
    }

    @Test
    void pollAndDispatch_handlesRetryableAndTerminalIngestFailures() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedFullStack(
                "kb_wrk_fail",
                false,
                null,
                ctx -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "u1", UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeBaseResponse kb =
                            ctx.knowledgeService()
                                    .createBase(
                                            "u1",
                                            new KnowledgeBaseRequest(
                                                    "FailKB",
                                                    null,
                                                    VisibilityScope.PERSONAL,
                                                    null,
                                                    null));

                    // 1. Retryable 503 Embedding error -> job moves to retry
                    ctx.embeddingServer().setAlwaysFail(true, 503);
                    KnowledgeImportResponse retryImp =
                            ctx.documentService()
                                    .createFileDocument(
                                            "u1",
                                            kb.id(),
                                            "FileDoc",
                                            "a.txt",
                                            "hello".getBytes(StandardCharsets.UTF_8),
                                            "idem_retry_1");
                    ctx.workerScheduler().start();
                    KnowledgeIntegrationTestSupport.awaitJobState(
                            ctx.jdbc(), "ingest", retryImp.versionId(), "retry");

                    // 2. Non-retryable profile mismatch -> failed & clears pending_version_id
                    ctx.embeddingServer().setAlwaysFail(false, 200);
                    KnowledgeImportResponse mismatchImp =
                            ctx.documentService()
                                    .createTextDocument(
                                            "u1", kb.id(), "MismatchDoc", "text", "idem_mm_1");
                    ctx.jdbc()
                            .update(
                                    "UPDATE knowledge_document_versions SET embedding_profile_id ="
                                            + " 'wrong_prof' WHERE id = ?",
                                    mismatchImp.versionId());
                    KnowledgeIntegrationTestSupport.awaitJobState(
                            ctx.jdbc(), "ingest", mismatchImp.versionId(), "failed");

                    Map<String, Object> verFail =
                            ctx.jdbc()
                                    .queryForMap(
                                            "SELECT status, error_code FROM"
                                                    + " knowledge_document_versions WHERE id = ?",
                                            mismatchImp.versionId());
                    assertThat(verFail.get("status")).isEqualTo("failed");
                    assertThat(verFail.get("error_code"))
                            .isEqualTo("knowledge_embedding_profile_mismatch");
                    assertThat(
                                    ctx.jdbc()
                                            .queryForObject(
                                                    "SELECT pending_version_id FROM"
                                                            + " knowledge_documents WHERE id = ?",
                                                    String.class,
                                                    mismatchImp.documentId()))
                            .isNull();
                });
    }

    @Test
    void pollAndDispatch_retriesCleanupOnStorageFailure() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedFullStack(
                "kb_wrk_cln_err",
                false,
                null,
                ctx -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "u1", UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeBaseResponse kb =
                            ctx.knowledgeService()
                                    .createBase(
                                            "u1",
                                            new KnowledgeBaseRequest(
                                                    "CleanErrKB",
                                                    null,
                                                    VisibilityScope.PERSONAL,
                                                    null,
                                                    null));
                    KnowledgeImportResponse imp =
                            ctx.documentService()
                                    .createFileDocument(
                                            "u1",
                                            kb.id(),
                                            "FileDoc",
                                            "err.txt",
                                            "payload".getBytes(StandardCharsets.UTF_8),
                                            "idem_cln_err_1");
                    ctx.jdbc()
                            .update(
                                    "UPDATE knowledge_jobs SET status = 'done' WHERE target_id = ?",
                                    imp.versionId());
                    ctx.documentService().deleteDocument("u1", kb.id(), imp.documentId());

                    ObjectStorageService failingStorage =
                            new ObjectStorageService(StorageProperties.defaults()) {
                                @Override
                                public void delete(String objectKey) {
                                    throw new RuntimeException("minio_unavailable");
                                }
                            };
                    KnowledgeWorkerScheduler worker =
                            ctx.workerWith(null, null, failingStorage, null);
                    worker.start();
                    try {
                        KnowledgeIntegrationTestSupport.awaitJobState(
                                ctx.jdbc(), "cleanup", "doc:" + imp.documentId(), "retry");
                    } finally {
                        worker.stop();
                    }
                });
    }

    @Test
    void pollAndDispatch_cleansUpOrphanIndexWhenDocumentDeletedDuringPublish() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPgAndQdrant(
                "kb_wrk_orphan",
                false,
                null,
                ctx -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "u1", UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeBaseResponse kb =
                            ctx.knowledgeService()
                                    .createBase(
                                            "u1",
                                            new KnowledgeBaseRequest(
                                                    "OrphanKB",
                                                    null,
                                                    VisibilityScope.PERSONAL,
                                                    null,
                                                    null));
                    KnowledgeImportResponse imp =
                            ctx.documentService()
                                    .createTextDocument(
                                            "u1", kb.id(), "Doc", "正文", "idem_orphan_1");

                    KnowledgeIndexService deleteMidFlightIndex =
                            new KnowledgeIndexService(
                                    ctx.chunkMapper(),
                                    ctx.stageMapper(),
                                    ctx.qdrantClient(),
                                    ctx.embeddingClient(),
                                    ctx.tokenizer()) {
                                @Override
                                public void indexVersion(
                                        String versionId,
                                        String baseId,
                                        String title,
                                        String profileId) {
                                    super.indexVersion(versionId, baseId, title, profileId);
                                    ctx.jdbc()
                                            .update(
                                                    "UPDATE knowledge_documents SET deleted_at ="
                                                            + " now() WHERE id = ?",
                                                    imp.documentId());
                                }
                            };
                    KnowledgeWorkerScheduler worker =
                            ctx.workerWith(null, null, null, deleteMidFlightIndex);
                    worker.start();
                    try {
                        KnowledgeIntegrationTestSupport.awaitJobState(
                                ctx.jdbc(), "ingest", imp.versionId(), "done");
                        assertThat(
                                        ctx.jdbc()
                                                .queryForObject(
                                                        "SELECT count(*) FROM knowledge_jobs WHERE"
                                                                + " kind = 'index_cleanup' AND"
                                                                + " target_id = ?",
                                                        Integer.class,
                                                        "ver:" + imp.versionId()))
                                .isEqualTo(1);
                        assertThat(ctx.stageMapper().load(imp.versionId())).isEmpty();
                    } finally {
                        worker.stop();
                    }
                });
    }

    @Test
    void pollAndDispatch_requeuesReindexWhenTitleChangesMidFlightWithoutConsumingAttempt()
            throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPgAndQdrant(
                "kb_wrk_reidx",
                false,
                null,
                ctx -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "u1", UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeBaseResponse kb =
                            ctx.knowledgeService()
                                    .createBase(
                                            "u1",
                                            new KnowledgeBaseRequest(
                                                    "ReidxKB",
                                                    null,
                                                    VisibilityScope.PERSONAL,
                                                    null,
                                                    null));
                    KnowledgeIntegrationTestSupport.seedActiveDocumentWithChunk(
                            ctx.jdbc(),
                            kb.id(),
                            "kdoc_reidx",
                            "kver_reidx",
                            "kchk_reidx",
                            "u1",
                            "OldTitle",
                            "正文内容",
                            0,
                            "{\"kind\":\"text\"}",
                            ctx.embeddingClient().profileId(),
                            ctx.clock().instant());
                    ctx.knowledgeService()
                            .enqueueIndexJob("u1", KnowledgeJobKind.REINDEX, "kver_reidx", ctx.clock().instant());
                    ctx.jdbc()
                            .update(
                                    "UPDATE knowledge_jobs SET attempt_count = 2,"
                                            + " next_attempt_at = clock_timestamp()"
                                            + " - interval '1 second' WHERE kind ="
                                            + " 'reindex' AND target_id = 'kver_reidx'");

                    KnowledgeIndexService renameMidFlightIndex =
                            new KnowledgeIndexService(
                                    ctx.chunkMapper(),
                                    ctx.stageMapper(),
                                    ctx.qdrantClient(),
                                    ctx.embeddingClient(),
                                    ctx.tokenizer()) {
                                private boolean renamedOnce = false;

                                @Override
                                public void indexVersion(
                                        String versionId,
                                        String baseId,
                                        String title,
                                        String profileId) {
                                    super.indexVersion(versionId, baseId, title, profileId);
                                    if (!renamedOnce) {
                                        renamedOnce = true;
                                        ctx.jdbc()
                                                .update(
                                                        "UPDATE knowledge_documents SET title ="
                                                                + " 'NewTitle' WHERE id ="
                                                                + " 'kdoc_reidx'");
                                    }
                                }
                            };
                    KnowledgeWorkerScheduler worker =
                            ctx.workerWith(null, null, null, renameMidFlightIndex);
                    // Claim once and run via single-shot pollAndDispatch before scheduler loops
                    KnowledgeWorkerScheduler.ClaimedJob claimed = worker.claimNextJob();
                    assertThat(claimed).isNotNull();
                    // Execute directly through KnowledgeJobExecutor so we observe the immediate requeue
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
                                    renameMidFlightIndex,
                                    ctx.knowledgeService())
                            .processJob(claimed, new java.util.concurrent.atomic.AtomicBoolean(false));

                    Map<String, Object> jobRow =
                            ctx.jdbc()
                                    .queryForMap(
                                            "SELECT status, attempt_count, error_code FROM"
                                                    + " knowledge_jobs WHERE kind = 'reindex' AND"
                                                    + " target_id = 'kver_reidx'");
                    assertThat(jobRow.get("status")).isEqualTo("queued");
                    assertThat(((Number) jobRow.get("attempt_count")).intValue()).isZero();
                    assertThat(jobRow.get("error_code"))
                            .isEqualTo("knowledge_index_title_changed");
                });
    }

    @Test
    void claimNextJob_finalizesExpiredIngestAndWaitsWhenVersionCleanupIsActive() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPg(
                "kb_wrk_wait",
                ctx -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "u1", UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeBaseResponse kb =
                            ctx.knowledgeService()
                                    .createBase(
                                            "u1",
                                            new KnowledgeBaseRequest(
                                                    "WaitKB",
                                                    null,
                                                    VisibilityScope.PERSONAL,
                                                    null,
                                                    null));

                    // 1. Expired ingest at max attempts -> finalized + index_cleanup enqueued
                    KnowledgeImportResponse oom =
                            ctx.documentService()
                                    .createTextDocument("u1", kb.id(), "Oom", "body", "idem_oom");
                    ctx.jdbc()
                            .update(
                                    "UPDATE knowledge_jobs SET status = 'processing',"
                                            + " attempt_count = 3, execution_epoch = 3,"
                                            + " lease_expires_at = now() - interval '30 seconds'"
                                            + " WHERE target_id = ?",
                                    oom.versionId());

                    assertThat(ctx.workerScheduler().claimNextJob()).isNull();
                    assertThat(
                                    ctx.jdbc()
                                            .queryForObject(
                                                    "SELECT error_code FROM knowledge_jobs WHERE"
                                                            + " kind = 'ingest' AND target_id = ?",
                                                    String.class,
                                                    oom.versionId()))
                            .isEqualTo("knowledge_lease_exhausted");
                    assertThat(
                                    ctx.jdbc()
                                            .queryForObject(
                                                    "SELECT pending_version_id FROM"
                                                            + " knowledge_documents WHERE id = ?",
                                                    String.class,
                                                    oom.documentId()))
                            .isNull();
                    assertThat(
                                    ctx.jdbc()
                                            .queryForObject(
                                                    "SELECT count(*) FROM knowledge_jobs WHERE"
                                                            + " kind = 'index_cleanup' AND"
                                                            + " target_id = ?",
                                                    Integer.class,
                                                    "ver:" + oom.versionId()))
                            .isEqualTo(1);

                    // 2. When version index_cleanup is active, ingest job waits (is not claimed)
                    ctx.jdbc()
                            .update(
                                    "DELETE FROM knowledge_jobs WHERE kind = 'index_cleanup' AND"
                                            + " target_id = ?",
                                    "ver:" + oom.versionId());
                    KnowledgeImportResponse busy =
                            ctx.documentService()
                                    .createTextDocument("u1", kb.id(), "Busy", "body", "idem_busy");
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO knowledge_jobs (id, owner_id, kind, target_id,"
                                            + " status, attempt_count, execution_epoch,"
                                            + " lease_expires_at, next_attempt_at, created_at,"
                                            + " updated_at) VALUES"
                                            + " ('kjob_ic_busy', 'u1', 'index_cleanup', ?,"
                                            + " 'processing', 1, 1, now() + interval '5 minutes',"
                                            + " now(), now(), now())",
                                    "ver:" + busy.versionId());

                    assertThat(ctx.workerScheduler().claimNextJob()).isNull();
                    assertThat(
                                    ctx.jdbc()
                                            .queryForObject(
                                                    "SELECT status FROM knowledge_jobs WHERE"
                                                            + " kind = 'ingest' AND target_id = ?",
                                                    String.class,
                                                    busy.versionId()))
                            .isEqualTo("queued");
                });
    }
}
