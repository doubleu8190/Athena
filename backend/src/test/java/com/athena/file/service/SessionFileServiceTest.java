package com.athena.file.service;



import com.athena.file.enums.SessionFileSource;
import com.athena.file.enums.FileExtractionStatus;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.common.Hashes;
import com.athena.common.TestTransactionTemplates;
import com.athena.file.entity.SessionFileEntity;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.file.model.FileModels.DownloadedFileStream;
import com.athena.file.model.FileModels.SessionFileContentResponse;
import com.athena.file.model.FileModels.SessionFileListResponse;
import com.athena.file.model.FileModels.SessionFileResponse;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;

class SessionFileServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    private SessionFileMapper sessionFileMapper;
    private SessionMapper sessionMapper;
    private ObjectStorageService objectStorageService;
    private SessionFileService service;

    @BeforeEach
    void setUp() {
        sessionFileMapper = mock(SessionFileMapper.class);
        sessionMapper = mock(SessionMapper.class);
        objectStorageService = mock(ObjectStorageService.class);
        service = new SessionFileService(
                sessionFileMapper,
                sessionMapper,
                objectStorageService,
                TestTransactionTemplates.passthrough(),
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static SessionEntity visibleSession() {
        SessionEntity s = new SessionEntity();
        s.setId("sess_1");
        s.setOwnerId("u1");
        return s;
    }

    private static SessionFileEntity fileEntity(String id, String filename, String mime, long size) {
        SessionFileEntity e = new SessionFileEntity();
        e.setId(id);
        e.setSessionId("sess_1");
        e.setOwnerId("u1");
        e.setSource(SessionFileSource.UPLOAD);
        e.setFilename(filename);
        e.setMimeType(mime);
        e.setSizeBytes(size);
        e.setObjectKey("session-files/ab/" + id);
        e.setCreatedAt(NOW);
        return e;
    }

    private static byte[] zipBytes(String entryName, String content) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry(entryName));
            zos.write(content.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return baos.toByteArray();
    }

    @Test
    void upload_validatesKeyFileSizeMimeContentAndPublishesTextJsonPdfPngJpgWebpDocx() throws Exception {
        assertThatThrownBy(() -> service.upload("sess_1", "u1", "bad key", null))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_idempotency_key_invalid");
        assertThatThrownBy(() -> service.upload("sess_1", "u1", "key1", null))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_upload_invalid");

        MockMultipartFile badName = new MockMultipartFile("file", "..", "text/plain", "hi".getBytes());
        assertThatThrownBy(() -> service.upload("sess_1", "u1", "key1", badName))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_name_invalid");

        MockMultipartFile badType = new MockMultipartFile("file", "a.exe", "application/octet-stream", "hi".getBytes());
        assertThatThrownBy(() -> service.upload("sess_1", "u1", "key1", badType))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_type_unsupported");

        MockMultipartFile badMime = new MockMultipartFile("file", "a.txt", "image/png", "hi".getBytes());
        assertThatThrownBy(() -> service.upload("sess_1", "u1", "key1", badMime))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_mime_mismatch");

        MockMultipartFile badJson = new MockMultipartFile("file", "a.json", "application/json", "{bad".getBytes());
        assertThatThrownBy(() -> service.upload("sess_1", "u1", "key1", badJson))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_content_mismatch");

        // Valid JSON upload
        when(sessionMapper.selectOne(any())).thenReturn(visibleSession());
        when(sessionMapper.selectActiveByIdAndOwnerForUpdate("sess_1", "u1")).thenReturn(visibleSession());
        when(sessionFileMapper.findUploadRequest("sess_1", "u1", "key_json")).thenReturn(null);
        when(sessionFileMapper.countBySessionId("sess_1")).thenReturn(0L);

        MockMultipartFile goodJson = new MockMultipartFile("file", "sub/data.json", "application/json", "{\"a\":1}".getBytes());
        SessionFileResponse res = service.upload("sess_1", "u1", "key_json", goodJson);
        assertThat(res.filename()).isEqualTo("data.json");
        assertThat(res.mimeType()).isEqualTo("application/json");
        verify(objectStorageService).putStream(any(), any(), eq(7L), eq("application/json"));

        // Valid PNG, JPEG, WEBP, PDF, DOCX
        byte[] png = new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', 0};
        byte[] jpg = new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0};
        byte[] webp = new byte[] {'R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'E', 'B', 'P'};
        byte[] pdf = "%PDF-1.7\n".getBytes(StandardCharsets.US_ASCII);
        byte[] docx = zipBytes("word/document.xml", "<w:document/>");

        assertThat(service.upload("sess_1", "u1", "k_png", new MockMultipartFile("f", "a.png", "image/png", png)).mimeType()).isEqualTo("image/png");
        assertThat(service.upload("sess_1", "u1", "k_jpg", new MockMultipartFile("f", "a.jpg", "image/jpeg", jpg)).mimeType()).isEqualTo("image/jpeg");
        assertThat(service.upload("sess_1", "u1", "k_webp", new MockMultipartFile("f", "a.webp", "image/webp", webp)).mimeType()).isEqualTo("image/webp");
        assertThat(service.upload("sess_1", "u1", "k_pdf", new MockMultipartFile("f", "a.pdf", "application/pdf", pdf)).mimeType()).isEqualTo("application/pdf");
        assertThat(service.upload("sess_1", "u1", "k_docx", new MockMultipartFile("f", "a.docx", "application/zip", docx)).mimeType())
                .isEqualTo("application/vnd.openxmlformats-officedocument.wordprocessingml.document");

        // Invalid office zip missing marker
        byte[] badZip = zipBytes("other.xml", "<x/>");
        assertThatThrownBy(() -> service.upload("sess_1", "u1", "k_badzip", new MockMultipartFile("f", "a.xlsx", "application/zip", badZip)))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_content_mismatch");
    }

    @Test
    void upload_handlesIdempotencyReplayConflictQuotaAndOrphanCleanup() {
        byte[] data = "hello".getBytes(StandardCharsets.UTF_8);
        String sha = Hashes.sha256Hex(data);
        MockMultipartFile file = new MockMultipartFile("f", "note.txt", "text/plain", data);

        when(sessionMapper.selectOne(any())).thenReturn(visibleSession());
        SessionFileEntity existing = fileEntity("file_old", "note.txt", "text/plain", 5L);
        existing.setContentSha256(sha);
        when(sessionFileMapper.findUploadRequest("sess_1", "u1", "k_dup")).thenReturn(existing);
        assertThat(service.upload("sess_1", "u1", "k_dup", file).id()).isEqualTo("file_old");

        // Conflict when filename differs
        existing.setFilename("other.txt");
        assertThatThrownBy(() -> service.upload("sess_1", "u1", "k_dup", file))
                .isInstanceOf(DomainException.class)
                .hasMessage("idempotency_conflict");

        // Quota exceeded triggers orphan cleanup
        when(sessionFileMapper.findUploadRequest("sess_1", "u1", "k_quota")).thenReturn(null);
        when(sessionMapper.selectActiveByIdAndOwnerForUpdate("sess_1", "u1")).thenReturn(visibleSession());
        when(sessionFileMapper.countBySessionId("sess_1")).thenReturn((long) SessionFileService.MAX_SESSION_FILES);
        assertThatThrownBy(() -> service.upload("sess_1", "u1", "k_quota", file))
                .isInstanceOf(DomainException.class)
                .hasMessage("session_file_quota_exceeded");
        verify(objectStorageService).delete(any());
    }

    @Test
    void listGetDownloadAndPreview() throws Exception {
        assertThatThrownBy(() -> service.list("sess_1", "u1", null, 0))
                .isInstanceOf(DomainException.class)
                .hasMessage("session_file_page_invalid");

        when(sessionMapper.selectOne(any())).thenReturn(null);
        assertThatThrownBy(() -> service.list("sess_1", "u1", null, 10))
                .isInstanceOf(DomainException.class)
                .hasMessage("session_not_found");

        when(sessionMapper.selectOne(any())).thenReturn(visibleSession());
        when(sessionFileMapper.selectOne(any())).thenReturn(null);
        assertThatThrownBy(() -> service.list("sess_1", "u1", "bad_cursor", 10))
                .isInstanceOf(DomainException.class)
                .hasMessage("session_file_cursor_invalid");

        SessionFileEntity f1 = fileEntity("f1", "a.txt", "text/plain", 10);
        SessionFileEntity f2 = fileEntity("f2", "b.png", "image/png", 20);
        when(sessionFileMapper.listVisible("sess_1", "u1", null, null, 2)).thenReturn(List.of(f1, f2));
        SessionFileListResponse list = service.list("sess_1", "u1", null, 1);
        assertThat(list.items()).hasSize(1);
        assertThat(list.nextAfterFileId()).isEqualTo("f1");

        // get, openDownload, openPreview
        when(sessionFileMapper.getVisible("sess_1", "u1", "f1")).thenReturn(f1);
        when(sessionFileMapper.getVisible("sess_1", "u1", "f2")).thenReturn(f2);
        when(sessionFileMapper.getVisible("sess_1", "u1", "missing")).thenReturn(null);
        assertThatThrownBy(() -> service.get("sess_1", "u1", "missing"))
                .isInstanceOf(DomainException.class)
                .hasMessage("session_file_not_found");
        assertThat(service.get("sess_1", "u1", "f1").id()).isEqualTo("f1");

        when(objectStorageService.getStream(any())).thenReturn(new ByteArrayInputStream("data".getBytes()));
        DownloadedFileStream dl = service.openDownload("sess_1", "u1", "f1");
        assertThat(dl.file().id()).isEqualTo("f1");

        assertThatThrownBy(() -> service.openPreview("sess_1", "u1", "f1"))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_preview_unsupported")
                .extracting(e -> ((DomainException) e).getStatus())
                .isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE);

        DownloadedFileStream prev = service.openPreview("sess_1", "u1", "f2");
        assertThat(prev.file().id()).isEqualTo("f2");
    }

    @Test
    void readText_handlesRawUtf8BoundaryExtractedDocsAndErrors() {
        assertThatThrownBy(() -> service.readText("sess_1", "u1", "f1", -1, 10))
                .isInstanceOf(DomainException.class)
                .hasMessage("session_file_range_invalid");

        // Raw UTF-8 with multi-byte Chinese char ("你好") split mid-character at 4 bytes -> backs off to 3 bytes ("你")
        byte[] chinese = "你好".getBytes(StandardCharsets.UTF_8); // 6 bytes
        SessionFileEntity txt = fileEntity("f_txt", "a.txt", "text/plain", chinese.length);
        when(sessionFileMapper.getVisible("sess_1", "u1", "f_txt")).thenReturn(txt);
        when(objectStorageService.getRange(eq(txt.getObjectKey()), eq(0L), eq(4L)))
                .thenReturn(new byte[] {chinese[0], chinese[1], chinese[2], chinese[3]});

        SessionFileContentResponse slice = service.readText("sess_1", "u1", "f_txt", 0L, 4);
        assertThat(slice.content()).isEqualTo("你");
        assertThat(slice.nextOffset()).isEqualTo(3L);
        assertThat(slice.truncated()).isTrue();
        assertThat(slice.eof()).isFalse();

        // Offset pointing at continuation byte -> file_offset_invalid
        when(objectStorageService.getRange(eq(txt.getObjectKey()), eq(1L), eq(4L)))
                .thenReturn(new byte[] {chinese[1], chinese[2]});
        assertThatThrownBy(() -> service.readText("sess_1", "u1", "f_txt", 1L, 4))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_offset_invalid");

        // Offset == totalBytes -> EOF empty
        SessionFileContentResponse eofSlice = service.readText("sess_1", "u1", "f_txt", 6L, 4);
        assertThat(eofSlice.eof()).isTrue();
        assertThat(eofSlice.content()).isEmpty();

        // Offset > totalBytes -> file_offset_invalid
        assertThatThrownBy(() -> service.readText("sess_1", "u1", "f_txt", 99L, 4))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_offset_invalid");

        // Extractable PDF: failed, pending, ready
        SessionFileEntity pdf = fileEntity("f_pdf", "doc.pdf", "application/pdf", 100);
        pdf.setExtractionStatus(FileExtractionStatus.FAILED);
        pdf.setExtractionErrorCode("pdf_encrypted");
        when(sessionFileMapper.getVisible("sess_1", "u1", "f_pdf")).thenReturn(pdf);
        assertThatThrownBy(() -> service.readText("sess_1", "u1", "f_pdf", 0, 100))
                .isInstanceOf(DomainException.class)
                .hasMessage("pdf_encrypted");

        pdf.setExtractionStatus(FileExtractionStatus.NONE);
        assertThatThrownBy(() -> service.readText("sess_1", "u1", "f_pdf", 0, 100))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_not_text");

        pdf.setExtractionStatus(FileExtractionStatus.READY);
        pdf.setExtractedTextObjectKey("session-files-extracted/ab/f_pdf");
        pdf.setExtractedTextBytes(5L);
        when(objectStorageService.getRange("session-files-extracted/ab/f_pdf", 0L, 100L))
                .thenReturn("hello".getBytes(StandardCharsets.UTF_8));
        SessionFileContentResponse extracted = service.readText("sess_1", "u1", "f_pdf", 0, 100);
        assertThat(extracted.sourceKind()).isEqualTo("extracted_document");
        assertThat(extracted.content()).isEqualTo("hello");

        // Non-text image -> file_not_text
        SessionFileEntity png = fileEntity("f_png", "a.png", "image/png", 10);
        when(sessionFileMapper.getVisible("sess_1", "u1", "f_png")).thenReturn(png);
        assertThatThrownBy(() -> service.readText("sess_1", "u1", "f_png", 0, 10))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_not_text");
    }
}
