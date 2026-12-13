package com.athena.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.common.Hashes;
import com.athena.sandbox.SandboxModels.SandboxArtifactFile;
import com.athena.sandbox.SandboxModels.SandboxInputFile;
import com.athena.sandbox.SandboxModels.SavedArtifactInfo;
import com.athena.web.DomainException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class SandboxWorkspaceServiceTest {

    @Test
    void dedupeFilenameHandlesExtensionAndNoExtensionCollisionsOffline() {
        Set<String> seen = new HashSet<>();
        Map<String, Integer> suffixes = new LinkedHashMap<>();
        assertThat(SandboxWorkspaceService.dedupeFilename("README", seen, suffixes))
                .isEqualTo("README");
        assertThat(SandboxWorkspaceService.dedupeFilename("readme", seen, suffixes))
                .isEqualTo("readme_2");
        assertThat(SandboxWorkspaceService.dedupeFilename("readme", seen, suffixes))
                .isEqualTo("readme_3");
        assertThat(SandboxWorkspaceService.dedupeFilename("report.csv", seen, suffixes))
                .isEqualTo("report.csv");
        assertThat(SandboxWorkspaceService.dedupeFilename("REPORT.csv", seen, suffixes))
                .isEqualTo("REPORT_2.csv");
    }

    @Test
    void loadInputFilesHandlesEmptyDeduplicationSizeLimitsAndMissingStorageInPostgresAndMinio()
            throws Exception {
        SandboxIntegrationTestSupport.withIsolatedPgAndMinio(
                "it_sbx_ws_in",
                props -> props.setMaxInputTotalBytes(100),
                ctx -> {
                    Instant now = ctx.clock().instant();
                    SandboxWorkspaceService service = ctx.workspaceService();
                    SandboxIntegrationTestSupport.seedUserAndSession(ctx.jdbc(), "u1", "s1", now);

                    assertThat(service.loadInputFiles("s1", "u1", null)).isEmpty();
                    assertThat(service.loadInputFiles("s1", "u1", List.of("  "))).isEmpty();
                    assertThat(service.loadInputFiles(" ", "u1", List.of("f1"))).isEmpty();

                    assertThatThrownBy(() -> service.loadInputFiles("s1", "u1", List.of("f_missing")))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("session_file_not_found");

                    String runPrefix = UUID.randomUUID().toString().replace("-", "");
                    String key1 = "session-files/01/it-" + runPrefix + "-f1";
                    String key2 = "session-files/01/it-" + runPrefix + "-f2";
                    String missingKey = "session-files/01/it-" + runPrefix + "-missing";
                    byte[] b1 = "12345".getBytes(StandardCharsets.UTF_8);
                    byte[] b2 = "67890".getBytes(StandardCharsets.UTF_8);
                    try {
                        ctx.objectStorageService().putBytes(key1, b1, "text/csv");
                        ctx.objectStorageService().putBytes(key2, b2, "text/csv");

                        SandboxIntegrationTestSupport.seedSessionFileRow(
                                ctx.jdbc(), "f1", "s1", "u1", "dir/report.csv",
                                "text/csv", b1.length, Hashes.sha256Hex(b1), key1, now);
                        SandboxIntegrationTestSupport.seedSessionFileRow(
                                ctx.jdbc(), "f2", "s1", "u1", "REPORT.csv",
                                "text/csv", b2.length, Hashes.sha256Hex(b2), key2, now);
                        String bigKey = "session-files/01/it-" + runPrefix + "-big";
                        SandboxIntegrationTestSupport.seedSessionFileRow(
                                ctx.jdbc(), "f_big", "s1", "u1", "big.txt",
                                "text/plain", 200L, Hashes.sha256Hex(b1), bigKey, now);
                        SandboxIntegrationTestSupport.seedSessionFileRow(
                                ctx.jdbc(), "f_io", "s1", "u1", "io.txt",
                                "text/plain", 5L, Hashes.sha256Hex(b1), missingKey, now);

                        List<SandboxInputFile> loaded =
                                service.loadInputFiles("s1", "u1", List.of("f1", "f1", "f2"));
                        assertThat(loaded).hasSize(2);
                        assertThat(loaded.get(0).filename()).isEqualTo("report.csv");
                        assertThat(new String(loaded.get(0).content(), StandardCharsets.UTF_8))
                                .isEqualTo("12345");
                        assertThat(loaded.get(1).filename()).isEqualTo("REPORT_2.csv");
                        assertThat(new String(loaded.get(1).content(), StandardCharsets.UTF_8))
                                .isEqualTo("67890");

                        assertThatThrownBy(() -> service.loadInputFiles("s1", "u1", List.of("f_big")))
                                .isInstanceOf(DomainException.class)
                                .hasMessage("sandbox_input_files_too_large");

                        assertThatThrownBy(() -> service.loadInputFiles("s1", "u1", List.of("f_io")))
                                .isInstanceOf(DomainException.class)
                                .hasMessage("file_storage_unavailable");
                    } finally {
                        SandboxIntegrationTestSupport.deleteQuietly(ctx.objectStorageService(), key1);
                        SandboxIntegrationTestSupport.deleteQuietly(ctx.objectStorageService(), key2);
                    }
                });
    }

    @Test
    void persistArtifactsRespectsLimitsAndContinuesOnSingleFailureInPostgresAndMinio()
            throws Exception {
        SandboxIntegrationTestSupport.withIsolatedPgAndMinio(
                "it_sbx_ws_art",
                props -> {
                    props.setMaxArtifactBytes(50);
                    props.setMaxArtifactsTotalBytes(80);
                    props.setMaxArtifacts(3);
                },
                ctx -> {
                    Instant now = ctx.clock().instant();
                    SandboxWorkspaceService service = ctx.workspaceService();
                    SandboxIntegrationTestSupport.seedUserAndSession(ctx.jdbc(), "u1", "s1", now);
                    SandboxIntegrationTestSupport.seedRunAndToolCall(
                            ctx.jdbc(), "u1", "s1", "run_ws_art", "tc1", now);

                    assertThat(service.persistArtifacts("s1", "u1", "tc1", List.of())).isEmpty();
                    assertThat(service.persistArtifacts(
                                    "", "u1", "tc1",
                                    List.of(new SandboxArtifactFile("a.txt", new byte[1], 1L))))
                            .isEmpty();

                    byte[] okBytes = "hello".getBytes(StandardCharsets.UTF_8);
                    byte[] hugeBytes = new byte[60];
                    // Invalid UTF-8 bytes for .txt trigger saveArtifact failure, verifying isolation
                    byte[] invalidUtf8 = new byte[] {(byte) 0xFF, (byte) 0xFE};

                    List<SavedArtifactInfo> saved =
                            service.persistArtifacts(
                                    "s1",
                                    "u1",
                                    "tc1",
                                    List.of(
                                            new SandboxArtifactFile("out.txt", okBytes, okBytes.length),
                                            new SandboxArtifactFile("huge.bin", hugeBytes, hugeBytes.length),
                                            new SandboxArtifactFile("bad.txt", invalidUtf8, invalidUtf8.length),
                                            new SandboxArtifactFile("over_max_count.txt", okBytes, okBytes.length)));

                    assertThat(saved).hasSize(1);
                    assertThat(saved.get(0).filename()).isEqualTo("out.txt");
                    assertThat(saved.get(0).mimeType()).isEqualTo("text/plain");
                    assertThat(saved.get(0).sizeBytes()).isEqualTo(5L);

                    String objectKey =
                            ctx.jdbc()
                                    .queryForObject(
                                            "SELECT object_key FROM session_files WHERE id = ?",
                                            String.class,
                                            saved.get(0).fileId());
                    assertThat(objectKey).isNotBlank();
                    SandboxIntegrationTestSupport.deleteQuietly(
                            ctx.objectStorageService(), objectKey);
                });
    }
}
