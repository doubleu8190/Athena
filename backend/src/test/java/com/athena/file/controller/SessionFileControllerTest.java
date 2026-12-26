package com.athena.file.controller;

import static com.athena.file.SessionFileIntegrationTestSupport.DEFAULT_NOW;
import static com.athena.file.SessionFileIntegrationTestSupport.buildMockMvc;
import static com.athena.file.SessionFileIntegrationTestSupport.copyStoragePropertiesWithBucket;
import static com.athena.file.SessionFileIntegrationTestSupport.memberContext;
import static com.athena.file.SessionFileIntegrationTestSupport.seedUserAndSession;
import static com.athena.file.SessionFileIntegrationTestSupport.withIsolatedPgAndMinio;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.config.properties.StorageProperties;
import com.athena.file.service.SessionFileService;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.athena.storage.ObjectStorageService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

class SessionFileControllerTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void uploadListGetDownloadPreviewAndContent_endToEnd() throws Exception {
        withIsolatedPgAndMinio(
                "file_ctrl",
                ctx -> {
                    seedUserAndSession(ctx.jdbc(), "usr_m1", "sess_1", DEFAULT_NOW);
                    AuthContext auth = memberContext("usr_m1");
                    MockMvc mvc = buildMockMvc(ctx.sessionFileService());

                    // 1. Upload text file
                    MockMultipartFile txtMultipart =
                            new MockMultipartFile(
                                    "file",
                                    "notes.txt",
                                    "text/plain",
                                    "hello world!".getBytes(StandardCharsets.UTF_8));
                    MvcResult uploadResult =
                            mvc.perform(
                                            multipart("/api/v1/sessions/sess_1/files")
                                                    .file(txtMultipart)
                                                    .header("Idempotency-Key", "idem_1")
                                                    .requestAttr(
                                                            AuthPrecheckFilter
                                                                    .PRE_AUTH_CONTEXT_ATTR,
                                                            auth))
                                    .andExpect(status().isCreated())
                                    .andExpect(jsonPath("$.mime_type").value("text/plain"))
                                    .andExpect(jsonPath("$.size_bytes").value(12))
                                    .andExpect(jsonPath("$.extraction_status").value("none"))
                                    .andReturn();
                    JsonNode uploaded =
                            JSON.readTree(uploadResult.getResponse().getContentAsString());
                    String txtFileId = uploaded.get("id").asText();

                    // 2. List files
                    mvc.perform(
                                    get("/api/v1/sessions/sess_1/files")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.items[0].id").value(txtFileId))
                            .andExpect(jsonPath("$.items[0].filename").value("notes.txt"))
                            .andExpect(jsonPath("$.next_after_file_id").doesNotExist());

                    // 3. Get metadata
                    mvc.perform(
                                    get("/api/v1/sessions/sess_1/files/" + txtFileId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.id").value(txtFileId));

                    // 4. Download text file
                    MvcResult dlResult =
                            mvc.perform(
                                            get("/api/v1/sessions/sess_1/files/"
                                                            + txtFileId
                                                            + "/download")
                                                    .requestAttr(
                                                            AuthPrecheckFilter
                                                                    .PRE_AUTH_CONTEXT_ATTR,
                                                            auth))
                                    .andExpect(status().isOk())
                                    .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                                    .andExpect(
                                            header().string(
                                                            HttpHeaders.CONTENT_DISPOSITION,
                                                            containsString("attachment")))
                                    .andReturn();
                    // Execute StreamingResponseBody asynchronously in standalone MockMvc
                    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                                    .asyncDispatch(dlResult))
                            .andExpect(status().isOk())
                            .andExpect(content().string("hello world!"));

                    // 5. Preview text file -> 415
                    mvc.perform(
                                    get("/api/v1/sessions/sess_1/files/" + txtFileId + "/preview")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isUnsupportedMediaType())
                            .andExpect(jsonPath("$.detail").value("file_preview_unsupported"));

                    // 6. Content read for text file
                    mvc.perform(
                                    get("/api/v1/sessions/sess_1/files/" + txtFileId + "/content")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isOk())
                            .andExpect(
                                    header().string(HttpHeaders.CACHE_CONTROL, "private, no-store"))
                            .andExpect(jsonPath("$.source_kind").value("raw_text"))
                            .andExpect(jsonPath("$.content").value("hello world!"))
                            .andExpect(jsonPath("$.next_offset").value(12))
                            .andExpect(jsonPath("$.eof").value(true));

                    // 7. Upload PNG -> preview succeeds with CSP, content returns 415
                    byte[] pngBytes =
                            new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', 7, 8};
                    MockMultipartFile pngMultipart =
                            new MockMultipartFile("file", "pic.png", "image/png", pngBytes);
                    MvcResult pngUpload =
                            mvc.perform(
                                            multipart("/api/v1/sessions/sess_1/files")
                                                    .file(pngMultipart)
                                                    .header("Idempotency-Key", "idem_png")
                                                    .requestAttr(
                                                            AuthPrecheckFilter
                                                                    .PRE_AUTH_CONTEXT_ATTR,
                                                            auth))
                                    .andExpect(status().isCreated())
                                    .andReturn();
                    String pngFileId =
                            JSON.readTree(pngUpload.getResponse().getContentAsString())
                                    .get("id")
                                    .asText();

                    MvcResult previewResult =
                            mvc.perform(
                                            get("/api/v1/sessions/sess_1/files/"
                                                            + pngFileId
                                                            + "/preview")
                                                    .requestAttr(
                                                            AuthPrecheckFilter
                                                                    .PRE_AUTH_CONTEXT_ATTR,
                                                            auth))
                                    .andExpect(status().isOk())
                                    .andExpect(
                                            header().string(
                                                            "Content-Security-Policy",
                                                            "default-src 'none'; sandbox"))
                                    .andReturn();
                    mvc.perform(
                                    org.springframework.test.web.servlet.request
                                            .MockMvcRequestBuilders.asyncDispatch(previewResult))
                            .andExpect(status().isOk())
                            .andExpect(content().bytes(pngBytes));

                    mvc.perform(
                                    get("/api/v1/sessions/sess_1/files/" + pngFileId + "/content")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isUnsupportedMediaType())
                            .andExpect(jsonPath("$.detail").value("file_not_text"));

                    // 8. Real ObjectStorageService pointing to missing bucket -> 503
                    StorageProperties brokenProps =
                            copyStoragePropertiesWithBucket(
                                    ctx.storageProperties(),
                                    "missing-bucket-" + UUID.randomUUID().toString().substring(0, 8));
                    ObjectStorageService brokenStorage = new ObjectStorageService(brokenProps);
                    SessionFileService brokenStorageService =
                            new SessionFileService(
                                    ctx.sessionFileMapper(),
                                    new com.athena.session.service.SessionAccessService(ctx.sessionMapper()),
                                    brokenStorage,
                                    ctx.transactionTemplate(),
                                    new com.athena.file.service.SessionFileTextReader(brokenStorage),
                                    ctx.clock());
                    MockMvc brokenMvc = buildMockMvc(brokenStorageService);
                    brokenMvc
                            .perform(
                                    get("/api/v1/sessions/sess_1/files/"
                                                    + txtFileId
                                                    + "/download")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isServiceUnavailable())
                            .andExpect(jsonPath("$.detail").value("file_storage_unavailable"));
                });
    }
}
