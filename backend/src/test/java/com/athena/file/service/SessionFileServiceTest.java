package com.athena.file.service;

import static com.athena.file.SessionFileIntegrationTestSupport.DEFAULT_NOW;
import static com.athena.file.SessionFileIntegrationTestSupport.seedQuotaDummyUploadRows;
import static com.athena.file.SessionFileIntegrationTestSupport.seedUserAndSession;
import static com.athena.file.SessionFileIntegrationTestSupport.withIsolatedPgAndMinio;
import static com.athena.file.SessionFileIntegrationTestSupport.zipBytes;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.file.model.FileModels.DownloadedFileStream;
import com.athena.file.model.FileModels.SessionFileContentResponse;
import com.athena.file.model.FileModels.SessionFileListResponse;
import com.athena.file.model.FileModels.SessionFileResponse;
import com.athena.web.DomainException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;

class SessionFileServiceTest {

    private static SessionFileService offlineService() {
        return new SessionFileService(
                null, null, null, null, null, Clock.fixed(DEFAULT_NOW, ZoneOffset.UTC));
    }

    @Test
    void uploadAndListReadText_offlineValidationGuards() throws Exception {
        SessionFileService service = offlineService();

        assertThatThrownBy(() -> service.upload("sess_1", "u1", "bad key", null))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_idempotency_key_invalid");
        assertThatThrownBy(() -> service.upload("sess_1", "u1", "key1", null))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_upload_invalid");

        MockMultipartFile badName =
                new MockMultipartFile("file", "..", "text/plain", "hi".getBytes());
        assertThatThrownBy(() -> service.upload("sess_1", "u1", "key1", badName))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_name_invalid");

        MockMultipartFile badType =
                new MockMultipartFile(
                        "file", "a.exe", "application/octet-stream", "hi".getBytes());
        assertThatThrownBy(() -> service.upload("sess_1", "u1", "key1", badType))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_type_unsupported");

        MockMultipartFile badMime =
                new MockMultipartFile("file", "a.txt", "image/png", "hi".getBytes());
        assertThatThrownBy(() -> service.upload("sess_1", "u1", "key1", badMime))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_mime_mismatch");

        MockMultipartFile badJson =
                new MockMultipartFile("file", "a.json", "application/json", "{bad".getBytes());
        assertThatThrownBy(() -> service.upload("sess_1", "u1", "key1", badJson))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_content_mismatch");

        byte[] badZip = zipBytes("other.xml", "<x/>");
        assertThatThrownBy(
                        () ->
                                service.upload(
                                        "sess_1",
                                        "u1",
                                        "k_badzip",
                                        new MockMultipartFile(
                                                "f", "a.xlsx", "application/zip", badZip)))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_content_mismatch");

        byte[] traversalZip = zipBytes("../word/document.xml", "<w:document/>");
        assertThatThrownBy(
                        () ->
                                service.upload(
                                        "sess_1",
                                        "u1",
                                        "k_trav",
                                        new MockMultipartFile(
                                                "f", "a.docx", "application/zip", traversalZip)))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_content_mismatch");

        assertThatThrownBy(() -> service.list("sess_1", "u1", null, 0))
                .isInstanceOf(DomainException.class)
                .hasMessage("session_file_page_invalid");
        assertThatThrownBy(() -> service.readText("sess_1", "u1", "f1", -1, 10))
                .isInstanceOf(DomainException.class)
                .hasMessage("session_file_range_invalid");
    }

    @Test
    void uploadTextValidation_rejectsMalformedUtf8AndInvalidJsonStream() {
        SessionFileService service = offlineService();

        assertThatThrownBy(() -> service.upload(
                        "sess_1",
                        "u1",
                        "k_bad_utf8_txt",
                        new MockMultipartFile(
                                "f", "bad.txt", "text/plain", new byte[] {(byte) 0xC3, 0x28})))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_content_mismatch");

        assertThatThrownBy(() -> service.upload(
                        "sess_1",
                        "u1",
                        "k_truncated_utf8_md",
                        new MockMultipartFile(
                                "f", "bad.md", "text/markdown", new byte[] {(byte) 0xE4, (byte) 0xBD})))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_content_mismatch");

        assertThatThrownBy(() -> service.upload(
                        "sess_1",
                        "u1",
                        "k_bad_utf8_json",
                        new MockMultipartFile(
                                "f",
                                "bad.json",
                                "application/json",
                                new byte[] {
                                    '{', '"', 'a', '"', ':', '"', (byte) 0xC3, 0x28, '"', '}'
                                })))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_content_mismatch");

        assertThatThrownBy(() -> service.upload(
                        "sess_1",
                        "u1",
                        "k_trailing_json",
                        new MockMultipartFile(
                                "f",
                                "bad.json",
                                "application/json",
                                "{} {}".getBytes(StandardCharsets.UTF_8))))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_content_mismatch");

        assertThatThrownBy(() -> service.upload(
                        "sess_1",
                        "u1",
                        "k_empty_json",
                        new MockMultipartFile(
                                "f", "bad.json", "application/json", new byte[0])))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_content_mismatch");
    }

    @Test
    void upload_publishesAllSupportedFormatsAndHandlesIdempotencyQuotaAndOrphanCleanup()
            throws Exception {
        withIsolatedPgAndMinio(
                "file_upload",
                ctx -> {
                    seedUserAndSession(ctx.jdbc(), "u1", "sess_1", DEFAULT_NOW);
                    seedUserAndSession(ctx.jdbc(), "u1", "sess_quota", DEFAULT_NOW);
                    SessionFileService service = ctx.sessionFileService();

                    // Valid JSON upload strips path prefix
                    MockMultipartFile goodJson =
                            new MockMultipartFile(
                                    "file",
                                    "sub/data.json",
                                    "application/json",
                                    "{\"a\":1}".getBytes(StandardCharsets.UTF_8));
                    SessionFileResponse jsonRes =
                            service.upload("sess_1", "u1", "key_json", goodJson);
                    assertThat(jsonRes.filename()).isEqualTo("data.json");
                    assertThat(jsonRes.mimeType()).isEqualTo("application/json");
                    assertThat(jsonRes.sizeBytes()).isEqualTo(7L);

                    // Idempotency replay returns same file ID
                    SessionFileResponse replay =
                            service.upload("sess_1", "u1", "key_json", goodJson);
                    assertThat(replay.id()).isEqualTo(jsonRes.id());

                    // Idempotency conflict when filename differs
                    MockMultipartFile differentName =
                            new MockMultipartFile(
                                    "file",
                                    "other.json",
                                    "application/json",
                                    "{\"a\":1}".getBytes(StandardCharsets.UTF_8));
                    assertThatThrownBy(
                                    () ->
                                            service.upload(
                                                    "sess_1", "u1", "key_json", differentName))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("idempotency_conflict");

                    // All remaining supported text formats: .txt, .csv, .md, .log
                    assertThat(
                                    service.upload(
                                                    "sess_1",
                                                    "u1",
                                                    "k_txt",
                                                    new MockMultipartFile(
                                                            "f",
                                                            "note.txt",
                                                            "text/plain",
                                                            "hello".getBytes(
                                                                    StandardCharsets.UTF_8)))
                                            .mimeType())
                            .isEqualTo("text/plain");
                    assertThat(
                                    service.upload(
                                                    "sess_1",
                                                    "u1",
                                                    "k_csv",
                                                    new MockMultipartFile(
                                                            "f",
                                                            "table.csv",
                                                            "text/csv",
                                                            "a,b\n1,2\n"
                                                                    .getBytes(
                                                                            StandardCharsets
                                                                                    .UTF_8)))
                                            .mimeType())
                            .isEqualTo("text/csv");
                    assertThat(
                                    service.upload(
                                                    "sess_1",
                                                    "u1",
                                                    "k_md",
                                                    new MockMultipartFile(
                                                            "f",
                                                            "readme.md",
                                                            "text/markdown",
                                                            "# Title\n"
                                                                    .getBytes(
                                                                            StandardCharsets
                                                                                    .UTF_8)))
                                            .mimeType())
                            .isEqualTo("text/markdown");
                    assertThat(
                                    service.upload(
                                                    "sess_1",
                                                    "u1",
                                                    "k_log",
                                                    new MockMultipartFile(
                                                            "f",
                                                            "app.log",
                                                            "text/plain",
                                                            "INFO ok\n"
                                                                    .getBytes(
                                                                            StandardCharsets
                                                                                    .UTF_8)))
                                            .mimeType())
                            .isEqualTo("text/plain");

                    // All supported binary formats: PNG, JPG/JPEG, WEBP, PDF, DOCX, XLSX, PPTX
                    byte[] png =
                            new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', 0};
                    byte[] jpg = new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0};
                    byte[] webp =
                            new byte[] {'R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'E', 'B', 'P'};
                    byte[] pdf = "%PDF-1.7\n".getBytes(StandardCharsets.US_ASCII);
                    byte[] docx = zipBytes("word/document.xml", "<w:document/>");
                    byte[] xlsx = zipBytes("xl/workbook.xml", "<workbook/>");
                    byte[] pptx = zipBytes("ppt/presentation.xml", "<p:presentation/>");

                    assertThat(
                                    service.upload(
                                                    "sess_1",
                                                    "u1",
                                                    "k_png",
                                                    new MockMultipartFile(
                                                            "f", "a.png", "image/png", png))
                                            .mimeType())
                            .isEqualTo("image/png");
                    assertThat(
                                    service.upload(
                                                    "sess_1",
                                                    "u1",
                                                    "k_jpg",
                                                    new MockMultipartFile(
                                                            "f", "a.jpg", "image/jpeg", jpg))
                                            .mimeType())
                            .isEqualTo("image/jpeg");
                    assertThat(
                                    service.upload(
                                                    "sess_1",
                                                    "u1",
                                                    "k_jpeg",
                                                    new MockMultipartFile(
                                                            "f", "a.jpeg", "image/jpeg", jpg))
                                            .mimeType())
                            .isEqualTo("image/jpeg");
                    assertThat(
                                    service.upload(
                                                    "sess_1",
                                                    "u1",
                                                    "k_webp",
                                                    new MockMultipartFile(
                                                            "f", "a.webp", "image/webp", webp))
                                            .mimeType())
                            .isEqualTo("image/webp");
                    assertThat(
                                    service.upload(
                                                    "sess_1",
                                                    "u1",
                                                    "k_pdf",
                                                    new MockMultipartFile(
                                                            "f", "a.pdf", "application/pdf", pdf))
                                            .mimeType())
                            .isEqualTo("application/pdf");
                    assertThat(
                                    service.upload(
                                                    "sess_1",
                                                    "u1",
                                                    "k_docx",
                                                    new MockMultipartFile(
                                                            "f", "a.docx", "application/zip", docx))
                                            .mimeType())
                            .isEqualTo(
                                    "application/vnd.openxmlformats-officedocument"
                                            + ".wordprocessingml.document");
                    assertThat(
                                    service.upload(
                                                    "sess_1",
                                                    "u1",
                                                    "k_xlsx",
                                                    new MockMultipartFile(
                                                            "f", "a.xlsx", "application/zip", xlsx))
                                            .mimeType())
                            .isEqualTo(
                                    "application/vnd.openxmlformats-officedocument"
                                            + ".spreadsheetml.sheet");
                    assertThat(
                                    service.upload(
                                                    "sess_1",
                                                    "u1",
                                                    "k_pptx",
                                                    new MockMultipartFile(
                                                            "f", "a.pptx", "application/zip", pptx))
                                            .mimeType())
                            .isEqualTo(
                                    "application/vnd.openxmlformats-officedocument"
                                            + ".presentationml.presentation");

                    // Quota exceeded triggers orphan object cleanup in real MinIO
                    seedQuotaDummyUploadRows(
                            ctx.jdbc(),
                            "sess_quota",
                            "u1",
                            SessionFileService.MAX_SESSION_FILES,
                            DEFAULT_NOW);
                    byte[] quotaPayload = "quota-orphan-check".getBytes(StandardCharsets.UTF_8);
                    String shaPrefix =
                            "session-files/"
                                    + com.athena.common.Hashes.sha256Hex(quotaPayload)
                                            .substring(0, 2)
                                    + "/";
                    Set<String> keysBefore =
                            ctx.objectStorageService().list(shaPrefix, null, 1000).stream()
                                    .map(o -> o.objectKey())
                                    .collect(Collectors.toSet());

                    MockMultipartFile quotaFile =
                            new MockMultipartFile("f", "note.txt", "text/plain", quotaPayload);
                    assertThatThrownBy(
                                    () -> service.upload("sess_quota", "u1", "k_quota", quotaFile))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("session_file_quota_exceeded");

                    Set<String> keysAfter =
                            ctx.objectStorageService().list(shaPrefix, null, 1000).stream()
                                    .map(o -> o.objectKey())
                                    .collect(Collectors.toSet());
                    assertThat(keysAfter).isEqualTo(keysBefore);
                });
    }

    @Test
    void uploadTextValidation_acceptsLargeJsonAndScalarJson() throws Exception {
        withIsolatedPgAndMinio(
                "file_stream",
                ctx -> {
                    seedUserAndSession(ctx.jdbc(), "u1", "sess_stream", DEFAULT_NOW);
                    SessionFileService service = ctx.sessionFileService();

                    byte[] scalar = "\"hello 你好\"".getBytes(StandardCharsets.UTF_8);
                    assertThat(
                                    service.upload(
                                                    "sess_stream",
                                                    "u1",
                                                    "k_scalar_json",
                                                    new MockMultipartFile(
                                                            "f",
                                                            "scalar.json",
                                                            "application/json",
                                                            scalar))
                                            .mimeType())
                            .isEqualTo("application/json");

                    StringBuilder json = new StringBuilder("[");
                    for (int i = 0; i < 300_000; i++) {
                        if (i > 0) {
                            json.append(',');
                        }
                        json.append("{\"id\":").append(i).append(",\"name\":\"你好\"}");
                    }
                    json.append(']');
                    byte[] large = json.toString().getBytes(StandardCharsets.UTF_8);
                    assertThat(large.length).isGreaterThan(8 * 1024 * 1024);

                    assertThat(
                                    service.upload(
                                                    "sess_stream",
                                                    "u1",
                                                    "k_large_json",
                                                    new MockMultipartFile(
                                                            "f",
                                                            "large.json",
                                                            "application/json",
                                                            large))
                                            .sizeBytes())
                            .isEqualTo((long) large.length);
                });
    }

    @Test
    void listGetDownloadPreviewAndReadText_againstRealPgAndMinio() throws Exception {
        withIsolatedPgAndMinio(
                "file_read",
                ctx -> {
                    seedUserAndSession(ctx.jdbc(), "u1", "sess_1", DEFAULT_NOW);
                    SessionFileService service = ctx.sessionFileService();

                    // Missing session
                    assertThatThrownBy(() -> service.list("sess_missing", "u1", null, 10))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("session_not_found");

                    // Upload Chinese UTF-8 text file, PNG, and PDF
                    byte[] chinese = "你好".getBytes(StandardCharsets.UTF_8); // 6 bytes
                    SessionFileResponse txt =
                            service.upload(
                                    "sess_1",
                                    "u1",
                                    "k_txt",
                                    new MockMultipartFile("f", "a.txt", "text/plain", chinese));
                    byte[] png =
                            new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', 1, 2};
                    SessionFileResponse img =
                            service.upload(
                                    "sess_1",
                                    "u1",
                                    "k_png",
                                    new MockMultipartFile("f", "b.png", "image/png", png));
                    byte[] pdfBytes = "%PDF-1.7\n".getBytes(StandardCharsets.US_ASCII);
                    SessionFileResponse pdf =
                            service.upload(
                                    "sess_1",
                                    "u1",
                                    "k_pdf",
                                    new MockMultipartFile(
                                            "f", "doc.pdf", "application/pdf", pdfBytes));

                    // Invalid cursor
                    assertThatThrownBy(() -> service.list("sess_1", "u1", "bad_cursor", 10))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("session_file_cursor_invalid");

                    // Cursor pagination
                    SessionFileListResponse page1 = service.list("sess_1", "u1", null, 1);
                    assertThat(page1.items()).hasSize(1);
                    assertThat(page1.nextAfterFileId()).isEqualTo(page1.items().getFirst().id());

                    SessionFileListResponse page2 =
                            service.list("sess_1", "u1", page1.nextAfterFileId(), 10);
                    assertThat(page2.items()).hasSize(2);
                    assertThat(page2.nextAfterFileId()).isNull();

                    // get, openDownload, openPreview
                    assertThatThrownBy(() -> service.get("sess_1", "u1", "missing"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("session_file_not_found");
                    assertThat(service.get("sess_1", "u1", txt.id()).filename()).isEqualTo("a.txt");

                    DownloadedFileStream dl = service.openDownload("sess_1", "u1", txt.id());
                    try (InputStream in = dl.stream()) {
                        assertThat(in.readAllBytes()).isEqualTo(chinese);
                    }

                    assertThatThrownBy(() -> service.openPreview("sess_1", "u1", txt.id()))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("file_preview_unsupported")
                            .extracting(e -> ((DomainException) e).getStatus())
                            .isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE);

                    DownloadedFileStream prev = service.openPreview("sess_1", "u1", img.id());
                    try (InputStream in = prev.stream()) {
                        assertThat(in.readAllBytes()).isEqualTo(png);
                    }

                    // Raw UTF-8 multi-byte boundary: 4 bytes rolls back to 3 bytes ("你")
                    SessionFileContentResponse slice =
                            service.readText("sess_1", "u1", txt.id(), 0L, 4);
                    assertThat(slice.sourceKind()).isEqualTo("raw_text");
                    assertThat(slice.content()).isEqualTo("你");
                    assertThat(slice.nextOffset()).isEqualTo(3L);
                    assertThat(slice.truncated()).isTrue();
                    assertThat(slice.eof()).isFalse();

                    // Continuation byte offset -> file_offset_invalid
                    assertThatThrownBy(() -> service.readText("sess_1", "u1", txt.id(), 1L, 4))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("file_offset_invalid");

                    // Range too small for 3-byte char -> file_range_too_small
                    assertThatThrownBy(() -> service.readText("sess_1", "u1", txt.id(), 0L, 1))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("file_range_too_small");

                    // Offset == totalBytes -> EOF empty
                    SessionFileContentResponse eofSlice =
                            service.readText("sess_1", "u1", txt.id(), 6L, 4);
                    assertThat(eofSlice.eof()).isTrue();
                    assertThat(eofSlice.content()).isEmpty();

                    // Offset > totalBytes -> file_offset_invalid
                    assertThatThrownBy(() -> service.readText("sess_1", "u1", txt.id(), 99L, 4))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("file_offset_invalid");

                    // Extractable PDF: NONE -> 415 file_not_text
                    assertThatThrownBy(() -> service.readText("sess_1", "u1", pdf.id(), 0, 100))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("file_not_text");

                    // Extractable PDF: FAILED -> custom extraction error code
                    ctx.jdbc()
                            .update(
                                    "UPDATE session_files SET extraction_status = 'failed',"
                                            + " extraction_error_code = 'pdf_encrypted'"
                                            + " WHERE id = ?",
                                    pdf.id());
                    assertThatThrownBy(() -> service.readText("sess_1", "u1", pdf.id(), 0, 100))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("pdf_encrypted");

                    // Extractable PDF: READY -> reads extracted text object from MinIO
                    String extractedKey = "session-files-extracted/ab/" + pdf.id();
                    ctx.trackObjectKey(extractedKey);
                    byte[] extractedBytes = "hello".getBytes(StandardCharsets.UTF_8);
                    ctx.objectStorageService().putBytes(extractedKey, extractedBytes, "text/plain");
                    ctx.jdbc()
                            .update(
                                    "UPDATE session_files SET extraction_status = 'ready',"
                                            + " extracted_text_object_key = ?,"
                                            + " extracted_text_bytes = ?,"
                                            + " extraction_error_code = NULL"
                                            + " WHERE id = ?",
                                    extractedKey,
                                    (long) extractedBytes.length,
                                    pdf.id());

                    SessionFileContentResponse extracted =
                            service.readText("sess_1", "u1", pdf.id(), 0, 100);
                    assertThat(extracted.sourceKind()).isEqualTo("extracted_document");
                    assertThat(extracted.content()).isEqualTo("hello");
                    assertThat(extracted.eof()).isTrue();

                    // Non-text image -> 415 file_not_text
                    assertThatThrownBy(() -> service.readText("sess_1", "u1", img.id(), 0, 10))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("file_not_text");
                });
    }
}
