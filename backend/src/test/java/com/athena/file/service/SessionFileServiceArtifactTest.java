package com.athena.file.service;



import com.athena.file.enums.SessionFileSource;
import com.athena.file.enums.FileExtractionStatus;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.common.TestTransactionTemplates;
import com.athena.file.entity.SessionFileEntity;
import com.athena.file.enums.SessionFileSource;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.file.model.FileModels.SessionFileResponse;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class SessionFileServiceArtifactTest {

    private SessionFileMapper sessionFileMapper;
    private SessionMapper sessionMapper;
    private ObjectStorageService objectStorageService;
    private SessionFileService service;
    private final Instant now = Instant.parse("2026-12-03T00:00:00Z");

    @BeforeEach
    void setUp() {
        sessionFileMapper = mock(SessionFileMapper.class);
        sessionMapper = mock(SessionMapper.class);
        objectStorageService = mock(ObjectStorageService.class);
        service =
                new SessionFileService(
                        sessionFileMapper,
                        sessionMapper,
                        objectStorageService,
                        TestTransactionTemplates.passthrough(),
                        Clock.fixed(now, ZoneOffset.UTC));
    }

    @Test
    void saveArtifactPersistsCsvAndAssignsNonInlineMimeToHtmlOrSvg() {
        SessionEntity session = new SessionEntity();
        session.setId("sess_1");
        session.setOwnerId("usr_1");
        when(sessionMapper.selectOne(any())).thenReturn(session);
        when(sessionMapper.selectActiveByIdAndOwnerForUpdate("sess_1", "usr_1")).thenReturn(session);
        when(sessionFileMapper.findByArtifactOrigin(any(), eq(0))).thenReturn(null);
        when(sessionFileMapper.countBySessionId("sess_1")).thenReturn(0L);

        SessionFileResponse csvRes =
                service.saveArtifact(
                        "sess_1",
                        "usr_1",
                        "rtcall_1",
                        0,
                        "report.csv",
                        "a,b\n1,2\n".getBytes(StandardCharsets.UTF_8));
        assertEquals(SessionFileSource.ARTIFACT, csvRes.source());
        assertEquals("text/csv", csvRes.mimeType());
        assertEquals("report.csv", csvRes.filename());

        ArgumentCaptor<SessionFileEntity> entityCaptor =
                ArgumentCaptor.forClass(SessionFileEntity.class);
        verify(sessionFileMapper).insert(entityCaptor.capture());
        assertEquals("rtcall_1", entityCaptor.getValue().getSourceToolCallId());
        assertEquals(0, entityCaptor.getValue().getOutputIndex());
        assertNull(entityCaptor.getValue().getIdempotencyKey());
        verify(objectStorageService)
                .putBytes(any(), any(), eq("text/csv"));

        // Verify .svg / .html never receive inline preview MIME types
        when(sessionFileMapper.findByArtifactOrigin("rtcall_2", 1)).thenReturn(null);
        SessionFileResponse htmlRes =
                service.saveArtifact(
                        "sess_1",
                        "usr_1",
                        "rtcall_2",
                        1,
                        "chart.html",
                        "<script>alert(1)</script>".getBytes(StandardCharsets.UTF_8));
        assertEquals("application/octet-stream", htmlRes.mimeType());
    }

    @Test
    void saveArtifactRejectsFakePngContentAndReplaysExistingOriginIdempotently() {
        SessionEntity session = new SessionEntity();
        session.setId("sess_1");
        session.setOwnerId("usr_1");
        when(sessionMapper.selectOne(any())).thenReturn(session);
        when(sessionFileMapper.findByArtifactOrigin("rtcall_3", 0)).thenReturn(null);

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
                                        "<html>xss</html>".getBytes(StandardCharsets.UTF_8)));
        assertEquals("file_content_mismatch", badPng.getCode());
        verify(objectStorageService, never()).putBytes(any(), any(), any());

        SessionFileEntity existing = new SessionFileEntity();
        existing.setId("file_existing");
        existing.setSessionId("sess_1");
        existing.setOwnerId("usr_1");
        existing.setSource(SessionFileSource.ARTIFACT);
        existing.setFilename("out.txt");
        existing.setMimeType("text/plain");
        existing.setSizeBytes(4L);
        existing.setExtractionStatus(FileExtractionStatus.NONE);
        existing.setCreatedAt(now);
        when(sessionFileMapper.findByArtifactOrigin("rtcall_4", 0)).thenReturn(existing);

        SessionFileResponse replay =
                service.saveArtifact(
                        "sess_1",
                        "usr_1",
                        "rtcall_4",
                        0,
                        "out.txt",
                        "test".getBytes(StandardCharsets.UTF_8));
        assertEquals("file_existing", replay.id());
        verify(objectStorageService, never()).putBytes(any(), any(), any());
    }
}
