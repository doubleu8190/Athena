package com.athena.sandbox;



import com.athena.file.enums.SessionFileSource;
import com.athena.file.enums.FileExtractionStatus;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.athena.config.AthenaProperties;
import com.athena.file.entity.SessionFileEntity;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.file.model.FileModels.SessionFileResponse;
import com.athena.file.service.SessionFileService;
import com.athena.sandbox.SandboxModels.SandboxArtifactFile;
import com.athena.sandbox.SandboxModels.SandboxInputFile;
import com.athena.sandbox.SandboxModels.SavedArtifactInfo;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SandboxWorkspaceServiceTest {

    private SessionFileMapper sessionFileMapper;
    private ObjectStorageService objectStorageService;
    private SessionFileService sessionFileService;
    private AthenaProperties properties;
    private SandboxWorkspaceService service;

    @BeforeEach
    void setUp() {
        sessionFileMapper = mock(SessionFileMapper.class);
        objectStorageService = mock(ObjectStorageService.class);
        sessionFileService = mock(SessionFileService.class);
        properties = new AthenaProperties();
        properties.getSandbox().setMaxInputTotalBytes(100);
        properties.getSandbox().setMaxArtifactBytes(50);
        properties.getSandbox().setMaxArtifactsTotalBytes(80);
        properties.getSandbox().setMaxArtifacts(3);
        service = new SandboxWorkspaceService(
                sessionFileMapper, objectStorageService, sessionFileService, properties);
    }

    @Test
    void loadInputFiles_handlesEmptyDeduplicationSizeLimitsAndStorageErrors() {
        assertThat(service.loadInputFiles("s1", "u1", null)).isEmpty();
        assertThat(service.loadInputFiles("s1", "u1", List.of("  "))).isEmpty();
        assertThat(service.loadInputFiles(" ", "u1", List.of("f1"))).isEmpty();

        when(sessionFileMapper.getVisible("s1", "u1", "f_missing")).thenReturn(null);
        assertThatThrownBy(() -> service.loadInputFiles("s1", "u1", List.of("f_missing")))
                .isInstanceOf(DomainException.class)
                .hasMessage("session_file_not_found");

        SessionFileEntity f1 = new SessionFileEntity();
        f1.setId("f1");
        f1.setFilename("dir/report.csv");
        f1.setSizeBytes(5L);
        f1.setObjectKey("session-files/01/f1");

        SessionFileEntity f2 = new SessionFileEntity();
        f2.setId("f2");
        f2.setFilename("REPORT.csv");
        f2.setSizeBytes(5L);
        f2.setObjectKey("session-files/01/f2");

        when(sessionFileMapper.getVisible("s1", "u1", "f1")).thenReturn(f1);
        when(sessionFileMapper.getVisible("s1", "u1", "f2")).thenReturn(f2);
        when(objectStorageService.getStream("session-files/01/f1"))
                .thenReturn(new ByteArrayInputStream("12345".getBytes(StandardCharsets.UTF_8)));
        when(objectStorageService.getStream("session-files/01/f2"))
                .thenReturn(new ByteArrayInputStream("67890".getBytes(StandardCharsets.UTF_8)));

        List<SandboxInputFile> loaded = service.loadInputFiles("s1", "u1", List.of("f1", "f1", "f2"));
        assertThat(loaded).hasSize(2);
        assertThat(loaded.get(0).filename()).isEqualTo("report.csv");
        assertThat(loaded.get(1).filename()).isEqualTo("REPORT_2.csv");

        // Declared size exceeds limit
        SessionFileEntity tooBig = new SessionFileEntity();
        tooBig.setId("f_big");
        tooBig.setFilename("big.txt");
        tooBig.setSizeBytes(200L);
        tooBig.setObjectKey("session-files/01/big");
        when(sessionFileMapper.getVisible("s1", "u1", "f_big")).thenReturn(tooBig);
        assertThatThrownBy(() -> service.loadInputFiles("s1", "u1", List.of("f_big")))
                .isInstanceOf(DomainException.class)
                .hasMessage("sandbox_input_files_too_large");

        // IO error reading stream
        SessionFileEntity ioErrFile = new SessionFileEntity();
        ioErrFile.setId("f_io");
        ioErrFile.setFilename("io.txt");
        ioErrFile.setSizeBytes(5L);
        ioErrFile.setObjectKey("session-files/01/io");
        when(sessionFileMapper.getVisible("s1", "u1", "f_io")).thenReturn(ioErrFile);
        when(objectStorageService.getStream("session-files/01/io")).thenReturn(new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("disk fail");
            }
        });
        assertThatThrownBy(() -> service.loadInputFiles("s1", "u1", List.of("f_io")))
                .isInstanceOf(DomainException.class)
                .hasMessage("file_storage_unavailable");
    }

    @Test
    void persistArtifacts_respectsLimitsAndContinuesOnSingleFailure() {
        assertThat(service.persistArtifacts("s1", "u1", "tc1", List.of())).isEmpty();
        assertThat(service.persistArtifacts("", "u1", "tc1", List.of(new SandboxArtifactFile("a.txt", new byte[1], 1L))))
                .isEmpty();

        byte[] okBytes = "hello".getBytes(StandardCharsets.UTF_8);
        byte[] hugeBytes = new byte[60]; // > 50 maxArtifactBytes
        SessionFileResponse savedDto = new SessionFileResponse(
                "file_1", "s1", SessionFileSource.ARTIFACT, "out.txt", null, "text/plain", 5L, FileExtractionStatus.NONE, null, null, Instant.now());
        when(sessionFileService.saveArtifact("s1", "u1", "tc1", 0, "out.txt", okBytes)).thenReturn(savedDto);
        when(sessionFileService.saveArtifact(eq("s1"), eq("u1"), eq("tc1"), eq(2), eq("fail.txt"), any()))
                .thenThrow(new RuntimeException("save failed"));

        List<SavedArtifactInfo> res = service.persistArtifacts("s1", "u1", "tc1", List.of(
                new SandboxArtifactFile("out.txt", okBytes, okBytes.length),
                new SandboxArtifactFile("huge.bin", hugeBytes, hugeBytes.length),
                new SandboxArtifactFile("fail.txt", okBytes, okBytes.length),
                new SandboxArtifactFile("over_max_count.txt", okBytes, okBytes.length)));

        assertThat(res).hasSize(1);
        assertThat(res.get(0).fileId()).isEqualTo("file_1");
    }

    @Test
    void dedupeFilename_handlesExtensionAndNoExtensionCollisions() {
        Set<String> seen = new HashSet<>();
        Map<String, Integer> suffixes = new LinkedHashMap<>();
        assertThat(SandboxWorkspaceService.dedupeFilename("README", seen, suffixes)).isEqualTo("README");
        assertThat(SandboxWorkspaceService.dedupeFilename("readme", seen, suffixes)).isEqualTo("readme_2");
        assertThat(SandboxWorkspaceService.dedupeFilename("readme", seen, suffixes)).isEqualTo("readme_3");
    }
}
