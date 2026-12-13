package com.athena.knowledge.controller;




import com.athena.access.enums.VisibilityScope;
import com.athena.security.enums.UserStatus;
import com.athena.security.enums.AuthProvider;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.knowledge.model.KnowledgeModels.ChunkLocator;
import com.athena.knowledge.enums.DocumentState;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeImportResponse;
import com.athena.knowledge.model.KnowledgeModels.SearchHit;
import com.athena.knowledge.model.KnowledgeModels.SearchResult;
import com.athena.knowledge.service.KnowledgeDocumentService;
import com.athena.knowledge.service.KnowledgeDocumentService.DownloadedSource;
import com.athena.knowledge.service.KnowledgeSearchService;
import com.athena.knowledge.service.KnowledgeService;
import com.athena.security.model.AuthContext;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthUser;
import com.athena.security.enums.UserRole;
import com.athena.web.GlobalExceptionHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.converter.ByteArrayHttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * KnowledgeController 与 ProjectKnowledgeController MockMvc HTTP 契约测试。
 */
class KnowledgeControllerTest {

    private KnowledgeService knowledgeService;
    private KnowledgeDocumentService documentService;
    private KnowledgeSearchService searchService;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        knowledgeService = mock(KnowledgeService.class);
        documentService = mock(KnowledgeDocumentService.class);
        searchService = mock(KnowledgeSearchService.class);

        ObjectMapper mapper = new ObjectMapper();
        mapper.findAndRegisterModules();
        mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

        mvc =
                MockMvcBuilders.standaloneSetup(
                                new KnowledgeController(
                                        knowledgeService, documentService, searchService),
                                new ProjectKnowledgeController(knowledgeService))
                        .setControllerAdvice(new GlobalExceptionHandler())
                        .setMessageConverters(
                                new ByteArrayHttpMessageConverter(),
                                new MappingJackson2HttpMessageConverter(mapper))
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
    void createBaseImportTextSearchAndDownloadSource() throws Exception {
        AuthContext ctx = memberContext();
        Instant now = Instant.parse("2026-01-01T00:00:00Z");

        when(knowledgeService.createBase(eq("usr_m1"), any()))
                .thenReturn(
                        new KnowledgeBaseResponse(
                                "kb_1",
                                "制度库",
                                "公司规范",
                                VisibilityScope.PERSONAL,
                                null,
                                List.of(),
                                now,
                                now));

        mvc.perform(
                        post("/api/v1/knowledge-bases")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"name":"制度库","description":"公司规范","visibility_scope":"personal"}
                                        """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value("kb_1"))
                .andExpect(jsonPath("$.visibility_scope").value("personal"));

        when(documentService.createTextDocument(
                        "usr_m1", "kb_1", "差旅手册", "一线城市上限 800 元", "idem-1"))
                .thenReturn(
                        new KnowledgeImportResponse(
                                "kdoc_1",
                                "kver_1",
                                DocumentState.QUEUED,
                                "/api/v1/knowledge-bases/kb_1/documents/kdoc_1"));

        mvc.perform(
                        post("/api/v1/knowledge-bases/kb_1/documents/text")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                .header("Idempotency-Key", "idem-1")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"title":"差旅手册","text":"一线城市上限 800 元"}
                                        """))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.document_id").value("kdoc_1"))
                .andExpect(jsonPath("$.status").value("queued"));

        when(searchService.search(
                        eq("usr_m1"),
                        eq(List.of("kb_1")),
                        eq("差旅"),
                        eq(8),
                        anyInt(),
                        anyBoolean()))
                .thenReturn(
                        new SearchResult(
                                List.of(
                                        new SearchHit(
                                                "kchk_1",
                                                "kdoc_1",
                                                "kver_1",
                                                "差旅手册",
                                                "一线城市上限 800 元",
                                                List.of(ChunkLocator.textLine(1, 1)),
                                                List.of("keyword", "semantic"),
                                                0.032,
                                                0,
                                                List.of("kchk_1"),
                                                "kb_1")),
                                List.of("keyword", "semantic"),
                                List.of()));

        mvc.perform(
                        post("/api/v1/knowledge-bases/kb_1/search")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"query":"差旅"}
                                        """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hits[0].chunk_id").value("kchk_1"))
                .andExpect(jsonPath("$.channels[0]").value("keyword"));

        when(documentService.downloadSource("usr_m1", "kb_1", "kdoc_1", "kver_1"))
                .thenReturn(
                        new DownloadedSource(
                                "manual.txt",
                                "text/plain",
                                "hello".getBytes(StandardCharsets.UTF_8)));

        mvc.perform(
                        get("/api/v1/knowledge-bases/kb_1/documents/kdoc_1/versions/kver_1/source")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(
                        header().string(
                                        HttpHeaders.CONTENT_DISPOSITION,
                                        "attachment; filename*=UTF-8''manual.txt"));
    }

    @Test
    void projectKnowledgeBindAndUnbindEndpoints() throws Exception {
        AuthContext ctx = memberContext();
        when(knowledgeService.listProjectBases("usr_m1", "proj_1")).thenReturn(List.of());

        mvc.perform(
                        get("/api/v1/projects/proj_1/knowledge-bases")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray());

        mvc.perform(
                        put("/api/v1/projects/proj_1/knowledge-bases/kb_1")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isNoContent());
        verify(knowledgeService).bindProjectBase("usr_m1", "proj_1", "kb_1");

        mvc.perform(
                        delete("/api/v1/projects/proj_1/knowledge-bases/kb_1")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isNoContent());
        verify(knowledgeService).unbindProjectBase("usr_m1", "proj_1", "kb_1");
    }
}
