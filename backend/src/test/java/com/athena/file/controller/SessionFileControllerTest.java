package com.athena.file.controller;





import com.athena.file.enums.SessionFileSource;
import com.athena.file.enums.FileExtractionStatus;
import com.athena.security.enums.UserStatus;
import com.athena.security.enums.AuthProvider;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.file.model.FileModels.DownloadedFileStream;
import com.athena.file.model.FileModels.SessionFileContentResponse;
import com.athena.file.model.FileModels.SessionFileListResponse;
import com.athena.file.model.FileModels.SessionFileResponse;
import com.athena.security.model.AuthContext;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthUser;
import com.athena.security.enums.UserRole;
import com.athena.web.DomainException;
import com.athena.web.GlobalExceptionHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import com.athena.file.service.SessionFileService;

class SessionFileControllerTest {

    private SessionFileService sessionFileService;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        sessionFileService = mock(SessionFileService.class);

        ObjectMapper mapper = new ObjectMapper();
        mapper.findAndRegisterModules();
        mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

        SessionFileController controller = new SessionFileController(sessionFileService);
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .build();
    }

    private static AuthContext memberContext() {
        return new AuthContext(
                new AuthUser(
                        "usr_m1",
                        "m1@corp.com",
                        "Member",
                        UserStatus.ACTIVE,
                        UserRole.MEMBER,
                        AuthProvider.LOCAL,
                        null,
                        null,
                        Instant.now(),
                        Instant.now()),
                "ses_m1");
    }

    @Test
    void uploadListGetDownloadPreviewAndContent() throws Exception {
        AuthContext ctx = memberContext();
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        SessionFileResponse txtFile = new SessionFileResponse(
                "file_1",
                "sess_1",
                SessionFileSource.UPLOAD,
                "notes.txt",
                null,
                "text/plain",
                12L,
                FileExtractionStatus.NONE,
                null,
                null,
                now);

        when(sessionFileService.upload(eq("sess_1"), eq("usr_m1"), eq("idem_1"), any()))
                .thenReturn(txtFile);

        MockMultipartFile multipart = new MockMultipartFile(
                "file", "notes.txt", "text/plain", "hello world!".getBytes(StandardCharsets.UTF_8));
        mvc.perform(
                        multipart("/api/v1/sessions/sess_1/files")
                                .file(multipart)
                                .header("Idempotency-Key", "idem_1")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value("file_1"))
                .andExpect(jsonPath("$.mime_type").value("text/plain"))
                .andExpect(jsonPath("$.size_bytes").value(12))
                .andExpect(jsonPath("$.extraction_status").value("none"));

        when(sessionFileService.list("sess_1", "usr_m1", null, 50))
                .thenReturn(new SessionFileListResponse(List.of(txtFile), null));
        mvc.perform(
                        get("/api/v1/sessions/sess_1/files")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].filename").value("notes.txt"))
                .andExpect(jsonPath("$.next_after_file_id").doesNotExist());

        when(sessionFileService.get("sess_1", "usr_m1", "file_1")).thenReturn(txtFile);
        mvc.perform(
                        get("/api/v1/sessions/sess_1/files/file_1")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("file_1"));

        when(sessionFileService.openDownload("sess_1", "usr_m1", "file_1"))
                .thenReturn(
                        new DownloadedFileStream(
                                txtFile,
                                new ByteArrayInputStream("hello world!".getBytes(StandardCharsets.UTF_8))));
        mvc.perform(
                        get("/api/v1/sessions/sess_1/files/file_1/download")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(content().string("hello world!"));

        when(sessionFileService.openPreview("sess_1", "usr_m1", "file_1"))
                .thenThrow(
                        new DomainException(
                                HttpStatus.UNSUPPORTED_MEDIA_TYPE, "file_preview_unsupported"));
        mvc.perform(
                        get("/api/v1/sessions/sess_1/files/file_1/preview")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.detail").value("file_preview_unsupported"));

        SessionFileContentResponse slice = new SessionFileContentResponse(
                txtFile, "raw_text", 0L, 12L, "hello world!", true, false);
        when(sessionFileService.readText("sess_1", "usr_m1", "file_1", 0L, 65536))
                .thenReturn(slice);
        mvc.perform(
                        get("/api/v1/sessions/sess_1/files/file_1/content")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "private, no-store"))
                .andExpect(jsonPath("$.source_kind").value("raw_text"))
                .andExpect(jsonPath("$.next_offset").value(12))
                .andExpect(jsonPath("$.eof").value(true));
    }

    @Test
    void readTextNonTextReturns415AndStorageUnavailableReturns503() throws Exception {
        AuthContext ctx = memberContext();
        when(sessionFileService.readText("sess_1", "usr_m1", "file_img", 0L, 65536))
                .thenThrow(new DomainException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "file_not_text"));
        mvc.perform(
                        get("/api/v1/sessions/sess_1/files/file_img/content")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.detail").value("file_not_text"));

        when(sessionFileService.openDownload("sess_1", "usr_m1", "file_1"))
                .thenThrow(
                        new DomainException(
                                HttpStatus.SERVICE_UNAVAILABLE, "file_storage_unavailable"));
        mvc.perform(
                        get("/api/v1/sessions/sess_1/files/file_1/download")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.detail").value("file_storage_unavailable"));
    }
}
