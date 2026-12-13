package com.athena.file.service;

import static com.athena.file.SessionFileIntegrationTestSupport.DEFAULT_NOW;
import static com.athena.file.SessionFileIntegrationTestSupport.seedRunAndToolCall;
import static com.athena.file.SessionFileIntegrationTestSupport.seedUserAndSession;
import static com.athena.file.SessionFileIntegrationTestSupport.withIsolatedPgAndMinio;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.athena.common.Hashes;
import com.athena.file.entity.SessionFileEntity;
import com.athena.file.enums.SessionFileSource;
import com.athena.file.model.FileModels.SessionFileResponse;
import com.athena.web.DomainException;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class SessionFileServiceArtifactTest {

    @Test
    void saveArtifactPersistsCsvAndAssignsNonInlineMimeToHtmlOrSvg() throws Exception {
        withIsolatedPgAndMinio(
                "file_art_csv",
                ctx -> {
                    seedUserAndSession(ctx.jdbc(), "usr_1", "sess_1", DEFAULT_NOW);
                    seedRunAndToolCall(
                            ctx.jdbc(), "usr_1", "sess_1", "run_1", "rtcall_1", DEFAULT_NOW);
                    seedRunAndToolCall(
                            ctx.jdbc(), "usr_1", "sess_1", "run_2", "rtcall_2", DEFAULT_NOW);
                    SessionFileService service = ctx.sessionFileService();

                    byte[] csvBytes = "a,b\n1,2\n".getBytes(StandardCharsets.UTF_8);
                    SessionFileResponse csvRes =
                            service.saveArtifact(
                                    "sess_1", "usr_1", "rtcall_1", 0, "report.csv", csvBytes);
                    assertEquals(SessionFileSource.ARTIFACT, csvRes.source());
                    assertEquals("text/csv", csvRes.mimeType());
                    assertEquals("report.csv", csvRes.filename());

                    SessionFileEntity stored = ctx.sessionFileMapper().selectById(csvRes.id());
                    assertNotNull(stored);
                    assertEquals("rtcall_1", stored.getSourceToolCallId());
                    assertEquals(0, stored.getOutputIndex());
                    assertNull(stored.getIdempotencyKey());
                    assertEquals(
                            "a,b\n1,2\n",
                            new String(
                                    ctx.objectStorageService().getRange(stored.getObjectKey(), 0, 100),
                                    StandardCharsets.UTF_8));

                    // Verify .html / .svg never receive inline preview MIME types
                    SessionFileResponse htmlRes =
                            service.saveArtifact(
                                    "sess_1",
                                    "usr_1",
                                    "rtcall_2",
                                    1,
                                    "chart.html",
                                    "<script>alert(1)</script>".getBytes(StandardCharsets.UTF_8));
                    assertEquals("application/octet-stream", htmlRes.mimeType());

                    SessionFileResponse svgRes =
                            service.saveArtifact(
                                    "sess_1",
                                    "usr_1",
                                    "rtcall_2",
                                    2,
                                    "diagram.svg",
                                    "<svg/>".getBytes(StandardCharsets.UTF_8));
                    assertEquals("application/octet-stream", svgRes.mimeType());
                });
    }

    @Test
    void saveArtifactRejectsFakePngContentAndReplaysExistingOriginIdempotently() throws Exception {
        withIsolatedPgAndMinio(
                "file_art_png",
                ctx -> {
                    seedUserAndSession(ctx.jdbc(), "usr_1", "sess_1", DEFAULT_NOW);
                    seedRunAndToolCall(
                            ctx.jdbc(), "usr_1", "sess_1", "run_3", "rtcall_3", DEFAULT_NOW);
                    seedRunAndToolCall(
                            ctx.jdbc(), "usr_1", "sess_1", "run_4", "rtcall_4", DEFAULT_NOW);
                    SessionFileService service = ctx.sessionFileService();

                    byte[] fakePngBytes = "<html>xss</html>".getBytes(StandardCharsets.UTF_8);
                    String prefix =
                            "session-artifacts/"
                                    + Hashes.sha256Hex(fakePngBytes).substring(0, 2)
                                    + "/";
                    Set<String> keysBefore =
                            ctx.objectStorageService().list(prefix, null, 1000).stream()
                                    .map(o -> o.objectKey())
                                    .collect(Collectors.toSet());

                    DomainException badPng =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            service.saveArtifact(
                                                    "sess_1",
                                                    "usr_1",
                                                    "rtcall_3",
                                                    0,
                                                    "fake.png",
                                                    fakePngBytes));
                    assertEquals("file_content_mismatch", badPng.getCode());

                    Set<String> keysAfter =
                            ctx.objectStorageService().list(prefix, null, 1000).stream()
                                    .map(o -> o.objectKey())
                                    .collect(Collectors.toSet());
                    assertEquals(keysBefore, keysAfter);

                    SessionFileResponse first =
                            service.saveArtifact(
                                    "sess_1",
                                    "usr_1",
                                    "rtcall_4",
                                    0,
                                    "out.txt",
                                    "test".getBytes(StandardCharsets.UTF_8));
                    SessionFileResponse replay =
                            service.saveArtifact(
                                    "sess_1",
                                    "usr_1",
                                    "rtcall_4",
                                    0,
                                    "out.txt",
                                    "test".getBytes(StandardCharsets.UTF_8));
                    assertEquals(first.id(), replay.id());
                    assertEquals(
                            1L,
                            ctx.sessionFileMapper().countBySessionId("sess_1"));
                });
    }
}
