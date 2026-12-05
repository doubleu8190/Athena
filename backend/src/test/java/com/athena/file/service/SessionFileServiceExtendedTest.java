package com.athena.file.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.common.TestTransactionTemplates;
import com.athena.file.entity.SessionFileEntity;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.file.model.FileModels.SessionFileContentResponse;
import com.athena.file.model.FileModels.SessionFileResponse;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

class SessionFileServiceExtendedTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    private SessionFileMapper fileMapper;
    private SessionMapper sessionMapper;
    private ObjectStorageService storage;
    private SessionFileService service;

    @BeforeEach
    void setUp() {
        fileMapper = mock(SessionFileMapper.class);
        sessionMapper = mock(SessionMapper.class);
        storage = mock(ObjectStorageService.class);
        service = new SessionFileService(
                fileMapper, sessionMapper, storage, TestTransactionTemplates.passthrough(), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static SessionEntity session() {
        SessionEntity s = new SessionEntity();
        s.setId("ses_1");
        s.setOwnerId("usr_1");
        return s;
    }

    private static byte[] zipWith(String entryName) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bos, StandardCharsets.UTF_8)) {
            zos.putNextEntry(new ZipEntry(entryName));
            zos.write("x".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return bos.toByteArray();
    }

    @Test
    void saveArtifact_coversValidationMimeDetectionIdempotencyAndQuota() throws Exception {
        assertThatThrownBy(() -> service.saveArtifact(" ", "usr_1", "call_1", 0, "a.txt", new byte[1]))
                .isInstanceOf(DomainException.class).hasMessage("file_artifact_invalid");
        assertThatThrownBy(() -> service.saveArtifact("ses_1", "usr_1", "call_1", 0, "a.txt", null))
                .isInstanceOf(DomainException.class).hasMessage("document_file_too_large");

        when(sessionMapper.selectOne(any())).thenReturn(session());
        when(sessionMapper.selectActiveByIdAndOwnerForUpdate("ses_1", "usr_1")).thenReturn(session());

        // Existing artifact from another owner -> conflict
        SessionFileEntity other = new SessionFileEntity();
        other.setId("f_old");
        other.setSessionId("ses_other");
        other.setOwnerId("usr_other");
        when(fileMapper.findByArtifactOrigin("call_conflict", 0)).thenReturn(other);
        assertThatThrownBy(() -> service.saveArtifact("ses_1", "usr_1", "call_conflict", 0, "a.txt", "hi".getBytes()))
                .isInstanceOf(DomainException.class).hasMessage("artifact_origin_conflict");

        // Same owner replay
        other.setSessionId("ses_1");
        other.setOwnerId("usr_1");
        other.setFilename("a.txt");
        other.setMimeType("text/plain");
        other.setSizeBytes(2L);
        assertThat(service.saveArtifact("ses_1", "usr_1", "call_conflict", 0, "a.txt", "hi".getBytes()).id())
                .isEqualTo("f_old");

        // Fallback MIME types: .zip, .tsv (valid & invalid utf8), .py (valid & invalid utf8), .bin, .docx, .pdf, .png, .jpg, .webp
        when(fileMapper.findByArtifactOrigin(any(), eq(1))).thenReturn(null);
        when(fileMapper.countBySessionId("ses_1")).thenReturn(0L);

        assertThat(service.saveArtifact("ses_1", "usr_1", "c1", 1, "out.zip", new byte[] {1, 2}).mimeType())
                .isEqualTo("application/zip");
        assertThat(service.saveArtifact("ses_1", "usr_1", "c2", 1, "out.tsv", "a\tb".getBytes(StandardCharsets.UTF_8)).mimeType())
                .isEqualTo("text/tab-separated-values");
        assertThat(service.saveArtifact("ses_1", "usr_1", "c3", 1, "out.tsv", new byte[] {(byte) 0xFF}).mimeType())
                .isEqualTo("application/octet-stream");
        assertThat(service.saveArtifact("ses_1", "usr_1", "c4", 1, "script.py", "print(1)".getBytes(StandardCharsets.UTF_8)).mimeType())
                .isEqualTo("text/plain");
        assertThat(service.saveArtifact("ses_1", "usr_1", "c5", 1, "script.py", new byte[] {(byte) 0xFF}).mimeType())
                .isEqualTo("application/octet-stream");
        assertThat(service.saveArtifact("ses_1", "usr_1", "c6", 1, "raw.bin", new byte[] {1}).mimeType())
                .isEqualTo("application/octet-stream");
        assertThat(service.saveArtifact("ses_1", "usr_1", "c7", 1, "doc.docx", zipWith("word/document.xml")).mimeType())
                .contains("wordprocessingml");
        assertThat(service.saveArtifact("ses_1", "usr_1", "c8", 1, "doc.pdf", "%PDF-1.7".getBytes(StandardCharsets.US_ASCII)).mimeType())
                .isEqualTo("application/pdf");
        assertThat(service.saveArtifact("ses_1", "usr_1", "c9", 1, "img.png", new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'}).mimeType())
                .isEqualTo("image/png");
        assertThat(service.saveArtifact("ses_1", "usr_1", "c10", 1, "img.jpg", new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF}).mimeType())
                .isEqualTo("image/jpeg");
        assertThat(service.saveArtifact("ses_1", "usr_1", "c11", 1, "img.webp", "RIFF1234WEBP".getBytes(StandardCharsets.US_ASCII)).mimeType())
                .isEqualTo("image/webp");

        // Invalid magic bytes & quota exceeded
        assertThatThrownBy(() -> service.saveArtifact("ses_1", "usr_1", "c12", 1, "bad.pdf", "notpdf".getBytes()))
                .isInstanceOf(DomainException.class).hasMessage("file_content_mismatch");
        when(fileMapper.countBySessionId("ses_1")).thenReturn(100L);
        assertThatThrownBy(() -> service.saveArtifact("ses_1", "usr_1", "c13", 1, "a.txt", "hi".getBytes()))
                .isInstanceOf(DomainException.class).hasMessage("session_file_quota_exceeded");
        verify(storage).delete(any());
    }

    @Test
    void upload_andReadText_utf8Boundaries() {
        when(sessionMapper.selectOne(any())).thenReturn(session());
        MockMultipartFile badExt = new MockMultipartFile("file", "a.exe", "application/octet-stream", "x".getBytes());
        assertThatThrownBy(() -> service.upload("ses_1", "usr_1", "key_1", badExt))
                .isInstanceOf(DomainException.class).hasMessage("file_type_unsupported");

        MockMultipartFile badMime = new MockMultipartFile("file", "a.txt", "image/png", "hello".getBytes());
        assertThatThrownBy(() -> service.upload("ses_1", "usr_1", "key_1", badMime))
                .isInstanceOf(DomainException.class).hasMessage("file_mime_mismatch");

        // UTF-8 multibyte boundary handling in readText
        byte[] chinese = "你好".getBytes(StandardCharsets.UTF_8); // 6 bytes
        SessionFileEntity txt = new SessionFileEntity();
        txt.setId("f_utf8");
        txt.setSessionId("ses_1");
        txt.setOwnerId("usr_1");
        txt.setFilename("note.txt");
        txt.setMimeType("text/plain");
        txt.setObjectKey("k_utf8");
        txt.setSizeBytes((long) chinese.length);
        when(fileMapper.getVisible("ses_1", "usr_1", "f_utf8")).thenReturn(txt);

        // Slice ends mid-character (4 bytes -> rolls back to 3 bytes "你")
        byte[] fourBytes = new byte[] {chinese[0], chinese[1], chinese[2], chinese[3]};
        when(storage.getRange("k_utf8", 0L, 4)).thenReturn(fourBytes);
        SessionFileContentResponse res = service.readText("ses_1", "usr_1", "f_utf8", 0L, 4);
        assertThat(res.content()).isEqualTo("你");
        assertThat(res.nextOffset()).isEqualTo(3L);

        // Slice starts on continuation byte -> file_offset_invalid
        when(storage.getRange("k_utf8", 1L, 3)).thenReturn(new byte[] {chinese[1], chinese[2]});
        assertThatThrownBy(() -> service.readText("ses_1", "usr_1", "f_utf8", 1L, 3))
                .isInstanceOf(DomainException.class).hasMessage("file_offset_invalid");

        // Slice too small for single 3-byte char -> file_range_too_small
        when(storage.getRange("k_utf8", 0L, 1)).thenReturn(new byte[] {chinese[0]});
        assertThatThrownBy(() -> service.readText("ses_1", "usr_1", "f_utf8", 0L, 1))
                .isInstanceOf(DomainException.class).hasMessage("file_range_too_small");
    }
}
