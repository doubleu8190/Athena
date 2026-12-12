package com.athena.knowledge.service;

import com.athena.knowledge.enums.KnowledgeRequestOperation;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.knowledge.client.RemoteEmbeddingClient;
import com.athena.knowledge.entity.KnowledgeDocumentEntity;
import com.athena.knowledge.entity.KnowledgeDocumentVersionEntity;
import com.athena.knowledge.enums.DocumentState;
import com.athena.knowledge.entity.KnowledgeJobEntity;
import com.athena.knowledge.entity.KnowledgeRequestEntity;
import com.athena.knowledge.entity.KnowledgeSourceEntity;
import com.athena.knowledge.mapper.KnowledgeDocumentMapper;
import com.athena.knowledge.mapper.KnowledgeDocumentVersionMapper;
import com.athena.knowledge.mapper.KnowledgeJobMapper;
import com.athena.knowledge.mapper.KnowledgeRequestMapper;
import com.athena.knowledge.mapper.KnowledgeSourceMapper;
import com.athena.knowledge.model.KnowledgeModels;
import com.athena.knowledge.enums.DocumentState;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeDocumentListResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeDocumentResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeImportResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeVersionResponse;
import com.athena.knowledge.pipeline.DocumentParserService;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class KnowledgeDocumentServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    private KnowledgeService knowledgeService;
    private KnowledgeSourceMapper sourceMapper;
    private KnowledgeDocumentMapper documentMapper;
    private KnowledgeDocumentVersionMapper versionMapper;
    private KnowledgeJobMapper jobMapper;
    private KnowledgeRequestMapper requestMapper;
    private ObjectStorageService objectStorageService;
    private DocumentParserService documentParserService;
    private RemoteEmbeddingClient embeddingClient;
    private KnowledgeDocumentService service;

    @BeforeEach
    void setUp() {
        knowledgeService = mock(KnowledgeService.class);
        sourceMapper = mock(KnowledgeSourceMapper.class);
        documentMapper = mock(KnowledgeDocumentMapper.class);
        versionMapper = mock(KnowledgeDocumentVersionMapper.class);
        jobMapper = mock(KnowledgeJobMapper.class);
        requestMapper = mock(KnowledgeRequestMapper.class);
        objectStorageService = mock(ObjectStorageService.class);
        documentParserService = mock(DocumentParserService.class);
        embeddingClient = mock(RemoteEmbeddingClient.class);

        when(embeddingClient.profileId()).thenReturn("prof_bge_m3");

        service = new KnowledgeDocumentService(
                knowledgeService,
                sourceMapper,
                documentMapper,
                versionMapper,
                jobMapper,
                requestMapper,
                objectStorageService,
                documentParserService,
                embeddingClient,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static KnowledgeDocumentEntity doc(String id, String baseId, String title, String pendingVerId) {
        KnowledgeDocumentEntity d = new KnowledgeDocumentEntity();
        d.setId(id);
        d.setOwnerId("u1");
        d.setKnowledgeBaseId(baseId);
        d.setTitle(title);
        d.setPendingVersionId(pendingVerId);
        d.setCreatedAt(NOW);
        d.setUpdatedAt(NOW);
        return d;
    }

    private static KnowledgeDocumentVersionEntity ver(String id, String docId, String state) {
        KnowledgeDocumentVersionEntity v = new KnowledgeDocumentVersionEntity();
        v.setId(id);
        v.setDocumentId(docId);
        v.setOwnerId("u1");
        v.setStatus(DocumentState.fromValue(state));
        v.setEmbeddingProfileId("prof_bge_m3");
        v.setWarnings(List.of());
        v.setChunkCount(2);
        v.setCreatedAt(NOW);
        return v;
    }

    @Test
    void createTextDocument_createsReplaysIdempotentlyAndDetectsConflictAndQuota() {
        when(requestMapper.findByKey("u1", KnowledgeRequestOperation.CREATE, "req_1")).thenReturn(null);
        when(documentMapper.countActiveByOwnerId("u1")).thenReturn(0L);
        when(sourceMapper.sumBytesByOwnerId("u1")).thenReturn(0L);

        KnowledgeImportResponse resp = service.createTextDocument("u1", "kb_1", "My Doc", "Hello world", "req_1");
        assertThat(resp.documentId()).startsWith("kdoc_");
        assertThat(resp.versionId()).startsWith("kver_");
        assertThat(resp.status()).isEqualTo(DocumentState.QUEUED);
        verify(documentMapper).insert(any(KnowledgeDocumentEntity.class));
        verify(versionMapper).insert(any(KnowledgeDocumentVersionEntity.class));
        verify(jobMapper).insert(any(KnowledgeJobEntity.class));
        verify(requestMapper).insertRequest(any(KnowledgeRequestEntity.class));

        // Idempotency conflict with different hash
        KnowledgeRequestEntity existing = new KnowledgeRequestEntity();
        existing.setDocumentId("kdoc_old");
        existing.setVersionId("kver_old");
        existing.setRequestFingerprint("different_hash");
        when(requestMapper.findByKey("u1", KnowledgeRequestOperation.CREATE, "req_1")).thenReturn(existing);
        assertThatThrownBy(() -> service.createTextDocument("u1", "kb_1", "My Doc", "Hello world", "req_1"))
                .isInstanceOf(DomainException.class)
                .hasMessage("idempotency_conflict");

        // Document quota exceeded
        when(requestMapper.findByKey("u1", KnowledgeRequestOperation.CREATE, "req_2")).thenReturn(null);
        when(documentMapper.countActiveByOwnerId("u1")).thenReturn((long) KnowledgeDocumentService.MAX_OWNER_DOCUMENTS);
        assertThatThrownBy(() -> service.createTextDocument("u1", "kb_1", "My Doc", "Hello world", "req_2"))
                .isInstanceOf(DomainException.class)
                .hasMessage("knowledge_document_quota_exceeded")
                .extracting(e -> ((DomainException) e).getStatus())
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);

        // Validation errors
        assertThatThrownBy(() -> service.createTextDocument("u1", "kb_1", "Title", "   ", "req_3"))
                .isInstanceOf(DomainException.class)
                .hasMessage("document_text_invalid");
        assertThatThrownBy(() -> service.createTextDocument("u1", "kb_1", "Title", "ok", "  "))
                .isInstanceOf(DomainException.class)
                .hasMessage("idempotency_key_required");
        assertThatThrownBy(() -> service.createTextDocument("u1", "kb_1", "Title", "ok", "x".repeat(129)))
                .isInstanceOf(DomainException.class)
                .hasMessage("idempotency_key_invalid");
    }

    @Test
    void createFileDocument_uploadsToStorageAndChecksQuotaAndMediaType() {
        byte[] bytes = "pdf content".getBytes(StandardCharsets.UTF_8);
        when(documentParserService.resolveMediaType("report.pdf")).thenReturn("application/pdf");
        when(requestMapper.findByKey("u1", KnowledgeRequestOperation.CREATE, "req_f1")).thenReturn(null);
        when(documentMapper.countActiveByOwnerId("u1")).thenReturn(1L);
        when(sourceMapper.sumBytesByOwnerId("u1")).thenReturn(100L);

        KnowledgeImportResponse resp = service.createFileDocument("u1", "kb_1", "Report", "dir/report.pdf", bytes, "req_f1");
        assertThat(resp.documentId()).startsWith("kdoc_");
        verify(objectStorageService).putBytes(any(), eq(bytes), eq("application/pdf"));
        verify(sourceMapper).insert(any(KnowledgeSourceEntity.class));

        // Unsupported media type
        when(documentParserService.resolveMediaType("bad.exe")).thenReturn(null);
        assertThatThrownBy(() -> service.createFileDocument("u1", "kb_1", "Bad", "bad.exe", bytes, "req_f2"))
                .isInstanceOf(DomainException.class)
                .hasMessage("document_type_unsupported");

        // Blank filename
        assertThatThrownBy(() -> service.createFileDocument("u1", "kb_1", "Bad", "   ", bytes, "req_f2"))
                .isInstanceOf(DomainException.class)
                .hasMessage("document_type_unsupported");

        // Storage quota exceeded
        when(sourceMapper.sumBytesByOwnerId("u1")).thenReturn(KnowledgeDocumentService.MAX_OWNER_STORAGE_BYTES);
        assertThatThrownBy(() -> service.createFileDocument("u1", "kb_1", "Report", "report.pdf", bytes, "req_f3"))
                .isInstanceOf(DomainException.class)
                .hasMessage("knowledge_storage_quota_exceeded");
    }

    @Test
    void replaceTextAndFileDocument_appendsVersionAndRejectsConcurrentUpdate() {
        KnowledgeDocumentEntity existingDoc = doc("kdoc_1", "kb_1", "Doc", null);
        when(documentMapper.lockActiveById("kdoc_1")).thenReturn(existingDoc);
        when(requestMapper.findByKey("u1", KnowledgeRequestOperation.REPLACE, "rep_1")).thenReturn(null);

        KnowledgeImportResponse r1 = service.replaceTextDocument("u1", "kb_1", "kdoc_1", "Updated text", "rep_1");
        assertThat(r1.documentId()).isEqualTo("kdoc_1");
        assertThat(existingDoc.getPendingVersionId()).isEqualTo(r1.versionId());

        // Now pendingVersionId is set -> 409 document_update_in_progress
        when(requestMapper.findByKey("u1", KnowledgeRequestOperation.REPLACE, "rep_2")).thenReturn(null);
        assertThatThrownBy(() -> service.replaceTextDocument("u1", "kb_1", "kdoc_1", "Another", "rep_2"))
                .isInstanceOf(DomainException.class)
                .hasMessage("document_update_in_progress")
                .extracting(e -> ((DomainException) e).getStatus())
                .isEqualTo(HttpStatus.CONFLICT);

        // Replace file document
        existingDoc.setPendingVersionId(null);
        byte[] bytes = "new file".getBytes(StandardCharsets.UTF_8);
        when(documentParserService.resolveMediaType("v2.md")).thenReturn("text/markdown");
        when(requestMapper.findByKey("u1", KnowledgeRequestOperation.REPLACE, "rep_f1")).thenReturn(null);
        KnowledgeImportResponse r2 = service.replaceFileDocument("u1", "kb_1", "kdoc_1", "v2.md", bytes, "rep_f1");
        assertThat(r2.documentId()).isEqualTo("kdoc_1");
        verify(objectStorageService).putBytes(any(), eq(bytes), eq("text/markdown"));
    }

    @Test
    void listGetVersionsRenameDeleteAndRetry() {
        assertThatThrownBy(() -> service.listDocuments("u1", "kb_1", 0, 10))
                .isInstanceOf(DomainException.class)
                .hasMessage("invalid_pagination");

        KnowledgeDocumentEntity d1 = doc("kdoc_1", "kb_1", "Doc 1", null);
        KnowledgeDocumentVersionEntity v1 = ver("kver_1", "kdoc_1", "failed");
        when(documentMapper.listVisibleDocuments("u1", "kb_1", 0, 10)).thenReturn(List.of(d1));
        when(versionMapper.selectList(any())).thenReturn(List.of(v1));

        KnowledgeDocumentListResponse list = service.listDocuments("u1", "kb_1", 1, 10);
        assertThat(list.items()).hasSize(1);
        assertThat(list.items().get(0).id()).isEqualTo("kdoc_1");

        // getDocument & not found
        when(documentMapper.findVisibleDocument("u1", "kb_1", "kdoc_1")).thenReturn(d1);
        assertThat(service.getDocument("u1", "kb_1", "kdoc_1").title()).isEqualTo("Doc 1");
        when(documentMapper.findVisibleDocument("u1", "kb_1", "missing")).thenReturn(null);
        assertThatThrownBy(() -> service.getDocument("u1", "kb_1", "missing"))
                .isInstanceOf(DomainException.class)
                .hasMessage("document_not_found");

        // listVersions
        List<KnowledgeVersionResponse> vers = service.listVersions("u1", "kb_1", "kdoc_1");
        assertThat(vers).hasSize(1);

        // retryVersion
        when(documentMapper.lockActiveById("kdoc_1")).thenReturn(d1);
        when(versionMapper.lockByIdAndDocumentId("kver_1", "kdoc_1")).thenReturn(v1);
        when(versionMapper.findLatestVersionId("kdoc_1")).thenReturn("kver_1");
        KnowledgeVersionResponse retried = service.retryVersion("u1", "kb_1", "kdoc_1", "kver_1");
        assertThat(retried.status()).isEqualTo(DocumentState.QUEUED);
        assertThat(d1.getPendingVersionId()).isEqualTo("kver_1");

        // retryVersion preserves chunkCount and warnings when chunks already exist
        d1.setPendingVersionId(null);
        v1.setStatus(DocumentState.FAILED);
        v1.setChunkCount(2);
        v1.setWarnings(List.of("ocr_low_confidence"));
        KnowledgeVersionResponse retriedWithChunks =
                service.retryVersion("u1", "kb_1", "kdoc_1", "kver_1");
        assertThat(retriedWithChunks.chunkCount()).isEqualTo(2);
        assertThat(retriedWithChunks.warnings()).containsExactly("ocr_low_confidence");

        // retryVersion when superseded by a newer version -> not allowed
        d1.setPendingVersionId(null);
        v1.setStatus(DocumentState.FAILED);
        when(versionMapper.findLatestVersionId("kdoc_1")).thenReturn("kver_2");
        assertThatThrownBy(() -> service.retryVersion("u1", "kb_1", "kdoc_1", "kver_1"))
                .isInstanceOf(DomainException.class)
                .hasMessage("version_retry_not_allowed");
        when(versionMapper.findLatestVersionId("kdoc_1")).thenReturn("kver_1");

        // retryVersion when already ready -> not allowed
        d1.setPendingVersionId(null);
        v1.setStatus(DocumentState.READY);
        assertThatThrownBy(() -> service.retryVersion("u1", "kb_1", "kdoc_1", "kver_1"))
                .isInstanceOf(DomainException.class)
                .hasMessage("version_retry_not_allowed");

        // renameDocument
        KnowledgeDocumentResponse renamed = service.renameDocument("u1", "kb_1", "kdoc_1", "Renamed Title");
        assertThat(renamed.title()).isEqualTo("Renamed Title");

        // deleteDocument
        service.deleteDocument("u1", "kb_1", "kdoc_1");
        assertThat(d1.getDeletedAt()).isEqualTo(NOW);
        verify(knowledgeService).enqueueCleanupJob("u1", "doc:kdoc_1", NOW);
    }

    @Test
    void downloadSource_handlesTextSourceFileSourceAndNotFoundCases() {
        KnowledgeDocumentEntity d1 = doc("kdoc_1", "kb_1", "Guide", null);
        when(documentMapper.findVisibleDocument("u1", "kb_1", "kdoc_1")).thenReturn(d1);

        // Text source
        KnowledgeDocumentVersionEntity textVer = ver("kver_t", "kdoc_1", "ready");
        textVer.setSourceText("Plain text body");
        when(versionMapper.selectOne(any())).thenReturn(textVer);
        KnowledgeDocumentService.DownloadedSource ds1 = service.downloadSource("u1", "kb_1", "kdoc_1", "kver_t");
        assertThat(ds1.filename()).isEqualTo("Guide.txt");
        assertThat(new String(ds1.content(), StandardCharsets.UTF_8)).isEqualTo("Plain text body");

        // File source
        KnowledgeDocumentVersionEntity fileVer = ver("kver_f", "kdoc_1", "ready");
        fileVer.setSourceId("ksrc_1");
        when(versionMapper.selectOne(any())).thenReturn(fileVer);
        KnowledgeSourceEntity src = new KnowledgeSourceEntity();
        src.setId("ksrc_1");
        src.setObjectKey("knowledge/k1");
        src.setFilename("guide.pdf");
        src.setMimeType("application/pdf");
        when(sourceMapper.selectById("ksrc_1")).thenReturn(src);
        when(objectStorageService.getBytes("knowledge/k1", KnowledgeModels.MAX_ORIGINAL_BYTES))
                .thenReturn("PDF".getBytes(StandardCharsets.UTF_8));
        KnowledgeDocumentService.DownloadedSource ds2 = service.downloadSource("u1", "kb_1", "kdoc_1", "kver_f");
        assertThat(ds2.filename()).isEqualTo("guide.pdf");
        assertThat(ds2.mediaType()).isEqualTo("application/pdf");

        // Missing version
        when(versionMapper.selectOne(any())).thenReturn(null);
        assertThatThrownBy(() -> service.downloadSource("u1", "kb_1", "kdoc_1", "kver_missing"))
                .isInstanceOf(DomainException.class)
                .hasMessage("source_not_found");
    }
}
