package com.athena.knowledge.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.access.enums.VisibilityScope;
import com.athena.config.AthenaProperties;
import com.athena.config.properties.KnowledgeWorkerProperties;
import com.athena.config.properties.StorageProperties;
import com.athena.knowledge.KnowledgeIntegrationTestSupport;
import com.athena.knowledge.entity.KnowledgeDocumentVersionEntity;
import com.athena.knowledge.enums.DocumentState;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseRequest;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeDocumentListResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeDocumentResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeImportResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeVersionResponse;
import com.athena.security.enums.UserRole;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class KnowledgeDocumentServiceTest {

    @Test
    void createTextDocument_createsReplaysIdempotentlyAndDetectsConflictAndQuota()
            throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPg(
                "kb_doc_text",
                ctx -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "u1", UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeBaseResponse kb =
                            ctx.knowledgeService()
                                    .createBase(
                                            "u1",
                                            new KnowledgeBaseRequest(
                                                    "DocKB",
                                                    null,
                                                    VisibilityScope.PERSONAL,
                                                    null,
                                                    null));

                    KnowledgeImportResponse resp =
                            ctx.documentService()
                                    .createTextDocument(
                                            "u1", kb.id(), "My Doc", "Hello world", "req_1");
                    assertThat(resp.documentId()).startsWith("kdoc_");
                    assertThat(resp.versionId()).startsWith("kver_");
                    assertThat(resp.status()).isEqualTo(DocumentState.QUEUED);

                    // Same idempotency key + same payload replays idempotently
                    KnowledgeImportResponse replay =
                            ctx.documentService()
                                    .createTextDocument(
                                            "u1", kb.id(), "My Doc", "Hello world", "req_1");
                    assertThat(replay.documentId()).isEqualTo(resp.documentId());
                    assertThat(replay.versionId()).isEqualTo(resp.versionId());

                    // Same idempotency key + different payload -> 409 idempotency_conflict
                    assertThatThrownBy(
                                    () ->
                                            ctx.documentService()
                                                    .createTextDocument(
                                                            "u1",
                                                            kb.id(),
                                                            "My Doc",
                                                            "Different text",
                                                            "req_1"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("idempotency_conflict");

                    // Validation errors
                    assertThatThrownBy(
                                    () ->
                                            ctx.documentService()
                                                    .createTextDocument(
                                                            "u1", kb.id(), "Title", "   ", "req_3"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("document_text_invalid");
                    assertThatThrownBy(
                                    () ->
                                            ctx.documentService()
                                                    .createTextDocument(
                                                            "u1", kb.id(), "Title", "ok", "  "))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("idempotency_key_required");
                    assertThatThrownBy(
                                    () ->
                                            ctx.documentService()
                                                    .createTextDocument(
                                                            "u1",
                                                            kb.id(),
                                                            "Title",
                                                            "ok",
                                                            "x".repeat(129)))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("idempotency_key_invalid");

                    // Document quota exceeded (fill up to MAX_OWNER_DOCUMENTS directly in PG)
                    int toInsert = KnowledgeDocumentService.MAX_OWNER_DOCUMENTS - 1;
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO knowledge_documents (id, owner_id,"
                                            + " knowledge_base_id, title, created_at, updated_at)"
                                            + " SELECT 'kdoc_q_' || g, 'u1', ?, 'Doc ' || g, now(),"
                                            + " now() FROM generate_series(1, ?) AS g",
                                    kb.id(),
                                    toInsert);
                    assertThatThrownBy(
                                    () ->
                                            ctx.documentService()
                                                    .createTextDocument(
                                                            "u1",
                                                            kb.id(),
                                                            "Over Quota",
                                                            "Hello",
                                                            "req_quota"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("knowledge_document_quota_exceeded")
                            .extracting(e -> ((DomainException) e).getStatus())
                            .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                });
    }

    @Test
    void createFileDocument_uploadsToStorageAndChecksQuotaAndMediaType() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedFullStack(
                "kb_doc_file",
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
                                                    "FileKB",
                                                    null,
                                                    VisibilityScope.PERSONAL,
                                                    null,
                                                    null));

                    byte[] bytes = "markdown content".getBytes(StandardCharsets.UTF_8);
                    KnowledgeImportResponse resp =
                            ctx.documentService()
                                    .createFileDocument(
                                            "u1", kb.id(), "Report", "dir/report.md", bytes, "req_f1");
                    assertThat(resp.documentId()).startsWith("kdoc_");

                    // Verify file actually stored in MinIO and downloadable
                    KnowledgeDocumentService.DownloadedSource downloaded =
                            ctx.documentService()
                                    .downloadSource("u1", kb.id(), resp.documentId(), resp.versionId());
                    assertThat(downloaded.filename()).isEqualTo("report.md");
                    assertThat(downloaded.mediaType()).isEqualTo("text/markdown");
                    assertThat(new String(downloaded.content(), StandardCharsets.UTF_8))
                            .isEqualTo("markdown content");

                    // Unsupported media type
                    assertThatThrownBy(
                                    () ->
                                            ctx.documentService()
                                                    .createFileDocument(
                                                            "u1",
                                                            kb.id(),
                                                            "Bad",
                                                            "bad.exe",
                                                            bytes,
                                                            "req_f2"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("knowledge_file_type_unsupported");

                    // Blank filename
                    assertThatThrownBy(
                                    () ->
                                            ctx.documentService()
                                                    .createFileDocument(
                                                            "u1",
                                                            kb.id(),
                                                            "Bad",
                                                            "   ",
                                                            bytes,
                                                            "req_f2b"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("document_type_unsupported");

                    // Storage quota exceeded
                    ctx.jdbc()
                            .update(
                                    "UPDATE knowledge_sources SET size_bytes = ? WHERE owner_id ="
                                            + " 'u1'",
                                    KnowledgeDocumentService.MAX_OWNER_STORAGE_BYTES);
                    assertThatThrownBy(
                                    () ->
                                            ctx.documentService()
                                                    .createFileDocument(
                                                            "u1",
                                                            kb.id(),
                                                            "Report2",
                                                            "report2.md",
                                                            bytes,
                                                            "req_f3"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("knowledge_storage_quota_exceeded");
                });
    }

    @Test
    void replaceTextAndFileDocument_appendsVersionAndRejectsConcurrentUpdate() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedFullStack(
                "kb_doc_rep",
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
                                                    "RepKB",
                                                    null,
                                                    VisibilityScope.PERSONAL,
                                                    null,
                                                    null));

                    KnowledgeImportResponse initial =
                            ctx.documentService()
                                    .createTextDocument(
                                            "u1", kb.id(), "Doc", "Initial text", "init_1");
                    // Clear pending version to simulate published document
                    ctx.jdbc()
                            .update(
                                    "UPDATE knowledge_documents SET active_version_id = ?,"
                                            + " pending_version_id = NULL WHERE id = ?",
                                    initial.versionId(),
                                    initial.documentId());

                    KnowledgeImportResponse r1 =
                            ctx.documentService()
                                    .replaceTextDocument(
                                            "u1", kb.id(), initial.documentId(), "Updated text", "rep_1");
                    assertThat(r1.documentId()).isEqualTo(initial.documentId());

                    // Concurrent update while pendingVersionId is set -> 409
                    assertThatThrownBy(
                                    () ->
                                            ctx.documentService()
                                                    .replaceTextDocument(
                                                            "u1",
                                                            kb.id(),
                                                            initial.documentId(),
                                                            "Another",
                                                            "rep_2"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("document_update_in_progress")
                            .extracting(e -> ((DomainException) e).getStatus())
                            .isEqualTo(HttpStatus.CONFLICT);

                    // Clear pending version then replace with file
                    ctx.jdbc()
                            .update(
                                    "UPDATE knowledge_documents SET pending_version_id = NULL"
                                            + " WHERE id = ?",
                                    initial.documentId());
                    byte[] bytes = "new file".getBytes(StandardCharsets.UTF_8);
                    KnowledgeImportResponse r2 =
                            ctx.documentService()
                                    .replaceFileDocument(
                                            "u1",
                                            kb.id(),
                                            initial.documentId(),
                                            "v2.md",
                                            bytes,
                                            "rep_f1");
                    assertThat(r2.documentId()).isEqualTo(initial.documentId());
                    KnowledgeDocumentService.DownloadedSource ds =
                            ctx.documentService()
                                    .downloadSource("u1", kb.id(), initial.documentId(), r2.versionId());
                    assertThat(ds.filename()).isEqualTo("v2.md");
                    assertThat(new String(ds.content(), StandardCharsets.UTF_8))
                            .isEqualTo("new file");
                });
    }

    @Test
    void listGetVersionsRenameDeleteAndRetry() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPg(
                "kb_doc_ops",
                ctx -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "u1", UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeBaseResponse kb =
                            ctx.knowledgeService()
                                    .createBase(
                                            "u1",
                                            new KnowledgeBaseRequest(
                                                    "OpsKB",
                                                    null,
                                                    VisibilityScope.PERSONAL,
                                                    null,
                                                    null));

                    assertThatThrownBy(
                                    () ->
                                            ctx.documentService()
                                                    .listDocuments("u1", kb.id(), 0, 10))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("invalid_pagination");

                    KnowledgeImportResponse imp =
                            ctx.documentService()
                                    .createTextDocument(
                                            "u1", kb.id(), "Doc 1", "Body text", "ops_1");
                    String docId = imp.documentId();
                    String verId = imp.versionId();

                    KnowledgeDocumentListResponse list =
                            ctx.documentService().listDocuments("u1", kb.id(), 1, 10);
                    assertThat(list.items()).hasSize(1);
                    assertThat(list.items().get(0).id()).isEqualTo(docId);

                    assertThat(ctx.documentService().getDocument("u1", kb.id(), docId).title())
                            .isEqualTo("Doc 1");
                    assertThatThrownBy(
                                    () ->
                                            ctx.documentService()
                                                    .getDocument("u1", kb.id(), "missing"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("document_not_found");

                    List<KnowledgeVersionResponse> vers =
                            ctx.documentService().listVersions("u1", kb.id(), docId);
                    assertThat(vers).hasSize(1);

                    // Mark version failed with persisted chunk, chunkCount=2 and warnings
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO knowledge_chunks (id, document_id, version_id,"
                                            + " ordinal, content, locator, token_count)"
                                            + " VALUES ('kchk_retry_1', ?, ?, 0, 'Body text',"
                                            + " '{}'::jsonb, 4)",
                                    docId,
                                    verId);
                    ctx.jdbc()
                            .update(
                                    "UPDATE knowledge_document_versions SET status = 'failed',"
                                            + " chunk_count = 2, warnings ="
                                            + " '[\"ocr_low_confidence\"]'::jsonb WHERE id = ?",
                                    verId);
                    ctx.jdbc()
                            .update(
                                    "UPDATE knowledge_documents SET pending_version_id = NULL"
                                            + " WHERE id = ?",
                                    docId);

                    KnowledgeVersionResponse retried =
                            ctx.documentService().retryVersion("u1", kb.id(), docId, verId);
                    assertThat(retried.status()).isEqualTo(DocumentState.QUEUED);
                    assertThat(retried.chunkCount()).isEqualTo(2);
                    String storedWarnings =
                            ctx.jdbc()
                                    .queryForObject(
                                            "SELECT warnings::text FROM"
                                                    + " knowledge_document_versions WHERE id = ?",
                                            String.class,
                                            verId);
                    assertThat(storedWarnings).contains("ocr_low_confidence");

                    // Mark version ready -> retry not allowed
                    ctx.jdbc()
                            .update(
                                    "UPDATE knowledge_document_versions SET status = 'ready'"
                                            + " WHERE id = ?",
                                    verId);
                    ctx.jdbc()
                            .update(
                                    "UPDATE knowledge_documents SET active_version_id = ?,"
                                            + " pending_version_id = NULL WHERE id = ?",
                                    verId,
                                    docId);
                    assertThatThrownBy(
                                    () ->
                                            ctx.documentService()
                                                    .retryVersion("u1", kb.id(), docId, verId))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("version_retry_not_allowed");

                    // Rename
                    KnowledgeDocumentResponse renamed =
                            ctx.documentService()
                                    .renameDocument("u1", kb.id(), docId, "Renamed Title");
                    assertThat(renamed.title()).isEqualTo("Renamed Title");

                    // Download text source & missing version
                    KnowledgeDocumentService.DownloadedSource textSrc =
                            ctx.documentService().downloadSource("u1", kb.id(), docId, verId);
                    assertThat(textSrc.filename()).isEqualTo("Renamed Title.txt");
                    assertThat(new String(textSrc.content(), StandardCharsets.UTF_8))
                            .isEqualTo("Body text");
                    assertThatThrownBy(
                                    () ->
                                            ctx.documentService()
                                                    .downloadSource(
                                                            "u1", kb.id(), docId, "kver_missing"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("source_not_found");

                    // Delete document enqueues cleanup job
                    ctx.documentService().deleteDocument("u1", kb.id(), docId);
                    assertThat(
                                    ctx.jdbc()
                                            .queryForObject(
                                                    "SELECT count(*) FROM knowledge_jobs WHERE"
                                                            + " kind = 'cleanup' AND target_id = ?",
                                                    Integer.class,
                                                    "doc:" + docId))
                            .isEqualTo(1);
                });
    }

    @Test
    void listAndDetailLoadLatestVersionMetadataWithoutSourceText() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPg(
                "kb_doc_latest",
                ctx -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "u1", UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeBaseResponse kb =
                            ctx.knowledgeService()
                                    .createBase(
                                            "u1",
                                            new KnowledgeBaseRequest(
                                                    "LatestKB",
                                                    null,
                                                    VisibilityScope.PERSONAL,
                                                    null,
                                                    null));
                    KnowledgeImportResponse docA =
                            ctx.documentService()
                                    .createTextDocument("u1", kb.id(), "Doc A", "A body", "latest_a");
                    KnowledgeImportResponse docB =
                            ctx.documentService()
                                    .createTextDocument("u1", kb.id(), "Doc B", "B body", "latest_b");
                    ctx.jdbc()
                            .update(
                                    "UPDATE knowledge_document_versions SET created_at ="
                                            + " TIMESTAMPTZ '2026-01-01T00:00:00Z'"
                                            + " WHERE document_id IN (?, ?)",
                                    docA.documentId(),
                                    docB.documentId());
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO knowledge_document_versions (id, document_id,"
                                            + " owner_id, source_text, content_sha256,"
                                            + " embedding_profile_id, status, error_code, warnings,"
                                            + " chunk_count, created_at, completed_at) VALUES"
                                            + " ('kver_latest_a_1', ?, 'u1', 'old A', 'sha-a1',"
                                            + " 'profile', 'ready', NULL, '[]'::jsonb, 1,"
                                            + " TIMESTAMPTZ '2026-01-02T00:00:00Z', NULL),"
                                            + " ('kver_latest_a_2', ?, 'u1', 'new A', 'sha-a2',"
                                            + " 'profile', 'failed', 'embedding_failed',"
                                            + " '[\"ocr_low_confidence\"]'::jsonb, 7,"
                                            + " TIMESTAMPTZ '2026-01-02T00:00:00Z',"
                                            + " TIMESTAMPTZ '2026-01-02T00:00:01Z'),"
                                            + " ('kver_latest_b_1', ?, 'u1', 'new B', 'sha-b1',"
                                            + " 'profile', 'ready', NULL, '[]'::jsonb, 4,"
                                            + " TIMESTAMPTZ '2026-01-04T00:00:00Z', NULL),"
                                            + " ('kver_latest_b_2', ?, 'u1', 'old B', 'sha-b2',"
                                            + " 'profile', 'ready', NULL, '[]'::jsonb, 2,"
                                            + " TIMESTAMPTZ '2026-01-03T00:00:00Z', NULL)",
                                    docA.documentId(),
                                    docA.documentId(),
                                    docB.documentId(),
                                    docB.documentId());

                    List<KnowledgeDocumentVersionEntity> latest =
                            ctx.versionMapper()
                                    .findLatestVersions(
                                            List.of(docA.documentId(), docB.documentId()));
                    assertThat(latest).hasSize(2);
                    assertThat(latest).allSatisfy(v -> assertThat(v.getSourceText()).isNull());
                    Map<String, KnowledgeDocumentVersionEntity> byDoc =
                            latest.stream()
                                    .collect(
                                            Collectors.toMap(
                                                    KnowledgeDocumentVersionEntity::getDocumentId,
                                                    Function.identity()));
                    KnowledgeDocumentVersionEntity latestA = byDoc.get(docA.documentId());
                    assertThat(latestA.getId()).isEqualTo("kver_latest_a_2");
                    assertThat(latestA.getStatus()).isEqualTo(DocumentState.FAILED);
                    assertThat(latestA.getErrorCode()).isEqualTo("embedding_failed");
                    assertThat(latestA.getWarnings()).containsExactly("ocr_low_confidence");
                    assertThat(latestA.getChunkCount()).isEqualTo(7);
                    assertThat(latestA.getCreatedAt())
                            .isEqualTo(Instant.parse("2026-01-02T00:00:00Z"));
                    assertThat(latestA.getCompletedAt())
                            .isEqualTo(Instant.parse("2026-01-02T00:00:01Z"));
                    KnowledgeDocumentVersionEntity latestB = byDoc.get(docB.documentId());
                    assertThat(latestB.getId()).isEqualTo("kver_latest_b_1");
                    assertThat(latestB.getChunkCount()).isEqualTo(4);

                    KnowledgeDocumentListResponse list =
                            ctx.documentService().listDocuments("u1", kb.id(), 1, 10);
                    assertThat(list.items()).hasSize(2);
                    KnowledgeDocumentResponse itemA =
                            list.items().stream()
                                    .filter(item -> item.id().equals(docA.documentId()))
                                    .findFirst()
                                    .orElseThrow();
                    assertThat(itemA.latestVersion().id()).isEqualTo("kver_latest_a_2");
                    assertThat(itemA.latestVersion().status())
                            .isEqualTo(DocumentState.FAILED);
                    assertThat(itemA.latestVersion().errorCode())
                            .isEqualTo("embedding_failed");
                    assertThat(itemA.latestVersion().warnings())
                            .containsExactly("ocr_low_confidence");
                    assertThat(itemA.latestVersion().chunkCount()).isEqualTo(7);
                    KnowledgeDocumentResponse itemB =
                            list.items().stream()
                                    .filter(item -> item.id().equals(docB.documentId()))
                                    .findFirst()
                                    .orElseThrow();
                    assertThat(itemB.latestVersion().id()).isEqualTo("kver_latest_b_1");
                    assertThat(itemB.latestVersion().chunkCount()).isEqualTo(4);

                    KnowledgeDocumentResponse detail =
                            ctx.documentService().getDocument("u1", kb.id(), docB.documentId());
                    assertThat(detail.latestVersion().id()).isEqualTo("kver_latest_b_1");
                });
    }

    @Test
    void createFileDocument_cleansUpUploadedMinioObjectWhenTransactionRollsBack() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedFullStack(
                "kb_doc_rb",
                false,
                null,
                ctx -> {
                    String ownerId = "u_rb_" + UUID.randomUUID().toString().replace("-", "");
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), ownerId, UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeBaseResponse kb =
                            ctx.knowledgeService()
                                    .createBase(
                                            ownerId,
                                            new KnowledgeBaseRequest(
                                                    "RollbackKB",
                                                    null,
                                                    VisibilityScope.PERSONAL,
                                                    null,
                                                    null));

                    // 在知识库文档表注入触发器，模拟 storeFileSource 上传并写入 knowledge_sources 后写库失败触发事务回滚
                    ctx.jdbc()
                            .execute(
                                    "CREATE OR REPLACE FUNCTION fail_doc_insert() RETURNS trigger"
                                            + " AS $$ BEGIN RAISE EXCEPTION 'simulated_db_failure';"
                                            + " END; $$ LANGUAGE plpgsql");
                    ctx.jdbc()
                            .execute(
                                    "CREATE TRIGGER trg_fail_doc_insert BEFORE INSERT ON"
                                            + " knowledge_documents FOR EACH ROW EXECUTE FUNCTION"
                                            + " fail_doc_insert()");

                    byte[] bytes = "rollback test content".getBytes(StandardCharsets.UTF_8);
                    assertThatThrownBy(
                                    () ->
                                            ctx.documentService()
                                                    .createFileDocument(
                                                            ownerId,
                                                            kb.id(),
                                                            "Rollback Doc",
                                                            "rollback.md",
                                                            bytes,
                                                            "req_rb_1"))
                            .isInstanceOf(RuntimeException.class);

                    assertThat(
                                    ctx.jdbc()
                                            .queryForObject(
                                                    "SELECT count(*) FROM knowledge_sources WHERE"
                                                            + " owner_id = ?",
                                                    Integer.class,
                                                    ownerId))
                            .isEqualTo(0);

                    String ownerScope =
                            KnowledgeService.sha256Hex(ownerId.getBytes(StandardCharsets.UTF_8));
                    assertThat(
                                    ctx.objectStorageService()
                                            .list("knowledge/" + ownerScope + "/", null, 10))
                            .isEmpty();
                });
    }

    @Test
    void afterCompletionUnknownStatus_preservesMinioObjectEvenWhenSourceRowMissing()
            throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedFullStack(
                "kb_doc_unk",
                false,
                null,
                ctx -> {
                    String ownerId = "u_unk_" + UUID.randomUUID().toString().replace("-", "");
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), ownerId, UserRole.MEMBER, ctx.clock().instant());
                    byte[] bytes = "unknown status content".getBytes(StandardCharsets.UTF_8);
                    String sha = KnowledgeService.sha256Hex(bytes);
                    TransactionSynchronizationManager.initSynchronization();
                    String storageKey = null;
                    try {
                        String sourceId =
                                ctx.documentService()
                                        .storeFileSource(
                                                ownerId,
                                                "unknown.md",
                                                "text/markdown",
                                                bytes,
                                                sha,
                                                ctx.clock().instant());
                        storageKey = ctx.sourceMapper().selectById(sourceId).getObjectKey();
                        List<TransactionSynchronization> cleanupSyncs =
                                TransactionSynchronizationManager.getSynchronizations().stream()
                                        .filter(
                                                sync ->
                                                        sync.getClass()
                                                                .getName()
                                                                .startsWith(
                                                                        KnowledgeDocumentService
                                                                                .class
                                                                                .getName()))
                                        .toList();
                        assertThat(cleanupSyncs).hasSize(1);
                        ctx.sourceMapper().deleteById(sourceId);

                        cleanupSyncs.forEach(
                                sync ->
                                        sync.afterCompletion(
                                                TransactionSynchronization.STATUS_UNKNOWN));
                        assertThat(ctx.objectStorageService().stat(storageKey)).isNotNull();

                        cleanupSyncs.forEach(
                                sync ->
                                        sync.afterCompletion(
                                                TransactionSynchronization.STATUS_ROLLED_BACK));
                        assertThat(ctx.objectStorageService().stat(storageKey)).isNull();
                    } finally {
                        TransactionSynchronizationManager.clear();
                        if (storageKey != null) {
                            try {
                                ctx.objectStorageService().delete(storageKey);
                            } catch (Exception ignored) {
                            }
                        }
                    }
                });
    }

    @Test
    void createFileDocument_uploadsOutsideTransactionAndCompensatesOnRollback() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedFullStack(
                "kb_doc_outside_tx",
                false,
                null,
                ctx -> {
                    String ownerId = "u_outside_" + UUID.randomUUID().toString().replace("-", "");
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), ownerId, UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeBaseResponse kb =
                            ctx.knowledgeService()
                                    .createBase(
                                            ownerId,
                                            new KnowledgeBaseRequest(
                                                    "OutsideTxKB",
                                                    null,
                                                    VisibilityScope.PERSONAL,
                                                    null,
                                                    null));
                    RecordingStorage storage = new RecordingStorage();
                    KnowledgeDocumentService service =
                            new KnowledgeDocumentService(
                                    ctx.knowledgeService(),
                                    ctx.sourceMapper(),
                                    ctx.documentMapper(),
                                    ctx.versionMapper(),
                                    ctx.jobMapper(),
                                    ctx.requestMapper(),
                                    storage,
                                    ctx.documentParserService(),
                                    ctx.embeddingClient(),
                                    new KnowledgeDocumentQueryService(
                                            ctx.knowledgeService(),
                                            ctx.sourceMapper(),
                                            ctx.documentMapper(),
                                            ctx.versionMapper(),
                                            storage),
                                    ctx.transactionTemplate(),
                                    ctx.clock());

                    ctx.jdbc()
                            .execute(
                                    "CREATE OR REPLACE FUNCTION fail_doc_insert_outside_tx()"
                                            + " RETURNS trigger AS $$ BEGIN RAISE EXCEPTION"
                                            + " 'simulated_db_failure'; END; $$ LANGUAGE plpgsql");
                    ctx.jdbc()
                            .execute(
                                    "CREATE TRIGGER trg_fail_doc_insert_outside_tx BEFORE INSERT ON"
                                            + " knowledge_documents FOR EACH ROW EXECUTE FUNCTION"
                                            + " fail_doc_insert_outside_tx()");

                    byte[] bytes = "outside tx content".getBytes(StandardCharsets.UTF_8);
                    assertThatThrownBy(
                                    () ->
                                            service.createFileDocument(
                                                    ownerId,
                                                    kb.id(),
                                                    "Outside Tx Doc",
                                                    "outside.md",
                                                    bytes,
                                                    "req_outside_tx_1"))
                            .isInstanceOf(RuntimeException.class);

                    assertThat(storage.transactionActiveOnUpload).containsExactly(false);
                    assertThat(storage.uploadedKeys).hasSize(1);
                    assertThat(storage.deletedKeys).containsExactlyElementsOf(storage.uploadedKeys);
                    assertThat(
                                    ctx.jdbc()
                                            .queryForObject(
                                                    "SELECT count(*) FROM knowledge_sources WHERE"
                                                            + " owner_id = ?",
                                                    Integer.class,
                                                    ownerId))
                            .isEqualTo(0);
                });
    }

    @Test
    void replaceFileDocument_validatesTargetBeforeUpload() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedFullStack(
                "kb_doc_preflight",
                false,
                null,
                ctx -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "u_pre", UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeBaseResponse kb =
                            ctx.knowledgeService()
                                    .createBase(
                                            "u_pre",
                                            new KnowledgeBaseRequest(
                                                    "PreflightKB",
                                                    null,
                                                    VisibilityScope.PERSONAL,
                                                    null,
                                                    null));
                    KnowledgeImportResponse initial =
                            ctx.documentService()
                                    .createTextDocument(
                                            "u_pre", kb.id(), "Doc", "Initial", "pre_init");
                    RecordingStorage storage = new RecordingStorage();
                    KnowledgeDocumentService service =
                            new KnowledgeDocumentService(
                                    ctx.knowledgeService(),
                                    ctx.sourceMapper(),
                                    ctx.documentMapper(),
                                    ctx.versionMapper(),
                                    ctx.jobMapper(),
                                    ctx.requestMapper(),
                                    storage,
                                    ctx.documentParserService(),
                                    ctx.embeddingClient(),
                                    new KnowledgeDocumentQueryService(
                                            ctx.knowledgeService(),
                                            ctx.sourceMapper(),
                                            ctx.documentMapper(),
                                            ctx.versionMapper(),
                                            storage),
                                    ctx.transactionTemplate(),
                                    ctx.clock());

                    assertThatThrownBy(
                                    () ->
                                            service.replaceFileDocument(
                                                    "u_pre",
                                                    kb.id(),
                                                    initial.documentId(),
                                                    "v2.md",
                                                    "new".getBytes(StandardCharsets.UTF_8),
                                                    "pre_replace"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("document_update_in_progress");
                    assertThat(storage.uploadedKeys).isEmpty();
                    assertThat(storage.deletedKeys).isEmpty();
                });
    }

    @Test
    void concurrentFileImportsWithSameKeyReplayAndCleanExtraUpload() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedFullStack(
                "kb_doc_concurrent",
                false,
                null,
                ctx -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "u_con", UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeBaseResponse kb =
                            ctx.knowledgeService()
                                    .createBase(
                                            "u_con",
                                            new KnowledgeBaseRequest(
                                                    "ConcurrentKB",
                                                    null,
                                                    VisibilityScope.PERSONAL,
                                                    null,
                                                    null));
                    CountDownLatch bothUploaded = new CountDownLatch(2);
                    ConcurrentRecordingStorage storage =
                            new ConcurrentRecordingStorage(bothUploaded);
                    KnowledgeDocumentService service =
                            new KnowledgeDocumentService(
                                    ctx.knowledgeService(),
                                    ctx.sourceMapper(),
                                    ctx.documentMapper(),
                                    ctx.versionMapper(),
                                    ctx.jobMapper(),
                                    ctx.requestMapper(),
                                    storage,
                                    ctx.documentParserService(),
                                    ctx.embeddingClient(),
                                    new KnowledgeDocumentQueryService(
                                            ctx.knowledgeService(),
                                            ctx.sourceMapper(),
                                            ctx.documentMapper(),
                                            ctx.versionMapper(),
                                            storage),
                                    ctx.transactionTemplate(),
                                    ctx.clock());
                    ExecutorService executor = Executors.newFixedThreadPool(2);
                    try {
                        byte[] bytes = "concurrent content".getBytes(StandardCharsets.UTF_8);
                        Future<KnowledgeImportResponse> first =
                                executor.submit(
                                        () ->
                                                service.createFileDocument(
                                                        "u_con",
                                                        kb.id(),
                                                        "Concurrent",
                                                        "concurrent.md",
                                                        bytes,
                                                        "same_key"));
                        Future<KnowledgeImportResponse> second =
                                executor.submit(
                                        () ->
                                                service.createFileDocument(
                                                        "u_con",
                                                        kb.id(),
                                                        "Concurrent",
                                                        "concurrent.md",
                                                        bytes,
                                                        "same_key"));
                        KnowledgeImportResponse firstResponse = first.get(30, TimeUnit.SECONDS);
                        KnowledgeImportResponse secondResponse = second.get(30, TimeUnit.SECONDS);
                        assertThat(secondResponse.documentId())
                                .isEqualTo(firstResponse.documentId());
                        assertThat(secondResponse.versionId()).isEqualTo(firstResponse.versionId());
                        assertThat(storage.uploadedKeys).hasSize(2);
                        assertThat(storage.deletedKeys).hasSize(1);
                        assertThat(
                                        ctx.jdbc()
                                                .queryForObject(
                                                        "SELECT count(*) FROM knowledge_documents"
                                                                + " WHERE owner_id = 'u_con'",
                                                        Integer.class))
                                .isEqualTo(1);
                    } finally {
                        executor.shutdownNow();
                    }
                });
    }

    private static final class RecordingStorage extends ObjectStorageService {
        private final List<Boolean> transactionActiveOnUpload = new ArrayList<>();
        private final List<String> uploadedKeys = new ArrayList<>();
        private final List<String> deletedKeys = new ArrayList<>();

        private RecordingStorage() {
            super(StorageProperties.defaults());
        }

        @Override
        public void putBytes(String key, byte[] content, String contentType) {
            transactionActiveOnUpload.add(
                    TransactionSynchronizationManager.isActualTransactionActive());
            uploadedKeys.add(key);
        }

        @Override
        public void delete(String key) {
            deletedKeys.add(key);
        }
    }

    private static final class ConcurrentRecordingStorage extends ObjectStorageService {
        private final CountDownLatch bothUploaded;
        private final List<String> uploadedKeys = new CopyOnWriteArrayList<>();
        private final List<String> deletedKeys = new CopyOnWriteArrayList<>();

        private ConcurrentRecordingStorage(CountDownLatch bothUploaded) {
            super(StorageProperties.defaults());
            this.bothUploaded = bothUploaded;
        }

        @Override
        public void putBytes(String key, byte[] content, String contentType) {
            uploadedKeys.add(key);
            bothUploaded.countDown();
            try {
                bothUploaded.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public void delete(String key) {
            deletedKeys.add(key);
        }
    }

    @Test
    void knowledgeWorkerProperties_rejectsOutOfRangeDefaultContextBudgetDuringBinding() {
        for (String invalid : List.of("0", "-1", "20001")) {
            Binder binder =
                    new Binder(
                            new MapConfigurationPropertySource(
                                    Map.of(
                                            "athena.workers.knowledge.default-context-budget",
                                            invalid)));
            assertThatThrownBy(() -> binder.bind("athena.workers.knowledge", KnowledgeWorkerProperties.class))
                    .isInstanceOf(BindException.class);
        }

        for (int valid : List.of(
                KnowledgeWorkerProperties.MIN_CONTEXT_BUDGET,
                4000,
                KnowledgeWorkerProperties.MAX_CONTEXT_BUDGET)) {
            Binder binder =
                    new Binder(
                            new MapConfigurationPropertySource(
                                    Map.of(
                                            "athena.workers.knowledge.default-context-budget",
                                            String.valueOf(valid))));
            KnowledgeWorkerProperties bound = binder.bind("athena.workers.knowledge", KnowledgeWorkerProperties.class).get();
            assertThat(bound.defaultContextBudget())
                    .isEqualTo(valid);
        }
    }
}
