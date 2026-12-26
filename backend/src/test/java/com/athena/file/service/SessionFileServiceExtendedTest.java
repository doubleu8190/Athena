package com.athena.file.service;

import static com.athena.file.SessionFileIntegrationTestSupport.DEFAULT_NOW;
import static com.athena.file.SessionFileIntegrationTestSupport.seedQuotaDummyUploadRows;
import static com.athena.file.SessionFileIntegrationTestSupport.seedRunAndToolCall;
import static com.athena.file.SessionFileIntegrationTestSupport.seedUserAndSession;
import static com.athena.file.SessionFileIntegrationTestSupport.withIsolatedPgAndMinio;
import static com.athena.file.SessionFileIntegrationTestSupport.zipBytes;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.common.Hashes;
import com.athena.web.DomainException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class SessionFileServiceExtendedTest {

    @Test
    void saveArtifact_offlineValidationGuards() {
        SessionFileService service =
                new SessionFileService(
                        null, null, null, null, null, Clock.fixed(DEFAULT_NOW, ZoneOffset.UTC));

        assertThatThrownBy(
                        () ->
                                service.saveArtifact(
                                        " ", "usr_1", "call_1", 0, "a.txt", new byte[1]))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_artifact_invalid");
        assertThatThrownBy(
                        () ->
                                service.saveArtifact(
                                        "ses_1", "usr_1", "call_1", -1, "a.txt", new byte[1]))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_artifact_invalid");
        assertThatThrownBy(
                        () -> service.saveArtifact("ses_1", "usr_1", "call_1", 0, "a.txt", null))
                .isInstanceOf(DomainException.class)
                .hasMessage("document_file_too_large");
    }

    @Test
    void saveArtifact_coversMimeMatrixConflictReplayAndQuotaOrphanCleanup() throws Exception {
        withIsolatedPgAndMinio(
                "file_ext",
                ctx -> {
                    seedUserAndSession(ctx.jdbc(), "usr_1", "ses_1", DEFAULT_NOW);
                    seedUserAndSession(ctx.jdbc(), "usr_other", "ses_other", DEFAULT_NOW);
                    seedUserAndSession(ctx.jdbc(), "usr_1", "ses_quota", DEFAULT_NOW);
                    seedRunAndToolCall(
                            ctx.jdbc(), "usr_other", "ses_other", "run_other", "call_conflict",
                            DEFAULT_NOW);
                    seedRunAndToolCall(
                            ctx.jdbc(), "usr_1", "ses_1", "run_1", "call_matrix", DEFAULT_NOW);
                    seedRunAndToolCall(
                            ctx.jdbc(), "usr_1", "ses_quota", "run_q", "call_quota", DEFAULT_NOW);

                    SessionFileService service = ctx.sessionFileService();

                    // Seed artifact owned by usr_other on ses_other
                    var otherArtifact =
                            service.saveArtifact(
                                    "ses_other",
                                    "usr_other",
                                    "call_conflict",
                                    0,
                                    "a.txt",
                                    "hi".getBytes(StandardCharsets.UTF_8));

                    // Another user/session trying to reuse same (source_tool_call_id, output_index) -> 409
                    assertThatThrownBy(
                                    () ->
                                            service.saveArtifact(
                                                    "ses_1",
                                                    "usr_1",
                                                    "call_conflict",
                                                    0,
                                                    "a.txt",
                                                    "hi".getBytes(StandardCharsets.UTF_8)))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("artifact_origin_conflict");

                    // Same owner replay returns same artifact ID
                    assertThat(
                                    service.saveArtifact(
                                                    "ses_other",
                                                    "usr_other",
                                                    "call_conflict",
                                                    0,
                                                    "a.txt",
                                                    "hi".getBytes(StandardCharsets.UTF_8))
                                            .id())
                            .isEqualTo(otherArtifact.id());

                    // Fallback & binary MIME detection matrix
                    assertThat(
                                    service.saveArtifact(
                                                    "ses_1",
                                                    "usr_1",
                                                    "call_matrix",
                                                    1,
                                                    "out.zip",
                                                    new byte[] {1, 2})
                                            .mimeType())
                            .isEqualTo("application/zip");
                    assertThat(
                                    service.saveArtifact(
                                                    "ses_1",
                                                    "usr_1",
                                                    "call_matrix",
                                                    2,
                                                    "out.tsv",
                                                    "a\tb".getBytes(StandardCharsets.UTF_8))
                                            .mimeType())
                            .isEqualTo("text/tab-separated-values");
                    assertThat(
                                    service.saveArtifact(
                                                    "ses_1",
                                                    "usr_1",
                                                    "call_matrix",
                                                    3,
                                                    "out.tsv",
                                                    new byte[] {(byte) 0xFF})
                                            .mimeType())
                            .isEqualTo("application/octet-stream");
                    assertThat(
                                    service.saveArtifact(
                                                    "ses_1",
                                                    "usr_1",
                                                    "call_matrix",
                                                    4,
                                                    "script.py",
                                                    "print(1)".getBytes(StandardCharsets.UTF_8))
                                            .mimeType())
                            .isEqualTo("text/plain");
                    assertThat(
                                    service.saveArtifact(
                                                    "ses_1",
                                                    "usr_1",
                                                    "call_matrix",
                                                    5,
                                                    "script.py",
                                                    new byte[] {(byte) 0xFF})
                                            .mimeType())
                            .isEqualTo("application/octet-stream");
                    assertThat(
                                    service.saveArtifact(
                                                    "ses_1",
                                                    "usr_1",
                                                    "call_matrix",
                                                    6,
                                                    "raw.bin",
                                                    new byte[] {1})
                                            .mimeType())
                            .isEqualTo("application/octet-stream");
                    assertThat(
                                    service.saveArtifact(
                                                    "ses_1",
                                                    "usr_1",
                                                    "call_matrix",
                                                    7,
                                                    "doc.docx",
                                                    zipBytes("word/document.xml", "<w:document/>"))
                                            .mimeType())
                            .contains("wordprocessingml");
                    assertThat(
                                    service.saveArtifact(
                                                    "ses_1",
                                                    "usr_1",
                                                    "call_matrix",
                                                    8,
                                                    "doc.pdf",
                                                    "%PDF-1.7".getBytes(StandardCharsets.US_ASCII))
                                            .mimeType())
                            .isEqualTo("application/pdf");
                    assertThat(
                                    service.saveArtifact(
                                                    "ses_1",
                                                    "usr_1",
                                                    "call_matrix",
                                                    9,
                                                    "img.png",
                                                    new byte[] {
                                                        (byte) 0x89, 'P', 'N', 'G', '\r', '\n',
                                                        0x1A, '\n'
                                                    })
                                            .mimeType())
                            .isEqualTo("image/png");
                    assertThat(
                                    service.saveArtifact(
                                                    "ses_1",
                                                    "usr_1",
                                                    "call_matrix",
                                                    10,
                                                    "img.jpg",
                                                    new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF})
                                            .mimeType())
                            .isEqualTo("image/jpeg");
                    assertThat(
                                    service.saveArtifact(
                                                    "ses_1",
                                                    "usr_1",
                                                    "call_matrix",
                                                    11,
                                                    "img.webp",
                                                    "RIFF1234WEBP"
                                                            .getBytes(StandardCharsets.US_ASCII))
                                            .mimeType())
                            .isEqualTo("image/webp");

                    // Invalid magic bytes rejected
                    assertThatThrownBy(
                                    () ->
                                            service.saveArtifact(
                                                    "ses_1",
                                                    "usr_1",
                                                    "call_matrix",
                                                    12,
                                                    "bad.pdf",
                                                    "notpdf".getBytes(StandardCharsets.UTF_8)))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("file_content_mismatch");

                    // Quota exceeded cleans up orphan MinIO object
                    seedQuotaDummyUploadRows(
                            ctx.jdbc(),
                            "ses_quota",
                            "usr_1",
                            SessionFileService.MAX_SESSION_FILES,
                            DEFAULT_NOW);
                    byte[] payload = "artifact-quota-orphan".getBytes(StandardCharsets.UTF_8);
                    String shaPrefix =
                            "session-artifacts/"
                                    + Hashes.sha256Hex(payload).substring(0, 2)
                                    + "/";
                    Set<String> keysBefore =
                            ctx.objectStorageService().list(shaPrefix, null, 1000).stream()
                                    .map(o -> o.objectKey())
                                    .collect(Collectors.toSet());

                    assertThatThrownBy(
                                    () ->
                                            service.saveArtifact(
                                                    "ses_quota",
                                                    "usr_1",
                                                    "call_quota",
                                                    0,
                                                    "a.txt",
                                                    payload))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("session_file_quota_exceeded");

                    Set<String> keysAfter =
                            ctx.objectStorageService().list(shaPrefix, null, 1000).stream()
                                    .map(o -> o.objectKey())
                                    .collect(Collectors.toSet());
                    assertThat(keysAfter).isEqualTo(keysBefore);
                });
    }
}
