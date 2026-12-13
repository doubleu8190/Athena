package com.athena.knowledge.controller;




import com.athena.access.enums.VisibilityScope;
import com.athena.security.enums.UserStatus;
import com.athena.security.enums.AuthProvider;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.config.JacksonConfig;
import com.athena.knowledge.enums.DocumentState;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseListResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeDocumentListResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeDocumentResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeImportResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeSearchHit;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeVersionResponse;
import com.athena.knowledge.model.KnowledgeModels.SearchResult;
import com.athena.knowledge.service.KnowledgeDocumentService;
import com.athena.knowledge.service.KnowledgeDocumentService.DownloadedSource;
import com.athena.knowledge.service.KnowledgeSearchService;
import com.athena.knowledge.service.KnowledgeService;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.security.enums.UserRole;
import com.athena.web.GlobalExceptionHandler;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.ByteArrayHttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class KnowledgeControllerExtendedTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    private KnowledgeService knowledgeService;
    private KnowledgeDocumentService documentService;
    private KnowledgeSearchService searchService;
    private MockMvc mockMvc;
    private AuthContext auth;

    @BeforeEach
    void setUp() {
        knowledgeService = mock(KnowledgeService.class);
        documentService = mock(KnowledgeDocumentService.class);
        searchService = mock(KnowledgeSearchService.class);
        KnowledgeController controller = new KnowledgeController(knowledgeService, documentService, searchService);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(
                        new ByteArrayHttpMessageConverter(),
                        new MappingJackson2HttpMessageConverter(JacksonConfig.sharedJsonMapper()))
                .build();
        auth = new AuthContext(
                new AuthUser("u1", "u1@a.com", "U1", UserStatus.ACTIVE, UserRole.SUPER_ADMIN, AuthProvider.LOCAL, null, null, NOW, NOW),
                "ses_1");
    }

    @Test
    void exercisesAllKnowledgeEndpoints() throws Exception {
        KnowledgeBaseResponse kb = new KnowledgeBaseResponse("kb_1", "KB", "D", VisibilityScope.PERSONAL, null, List.of(), NOW, NOW);
        when(knowledgeService.createBase(eq("u1"), any())).thenReturn(kb);
        when(knowledgeService.listBases("u1", 1, 20, null, null)).thenReturn(new KnowledgeBaseListResponse(List.of(kb), 1, 20));
        when(knowledgeService.getBase("u1", "kb_1")).thenReturn(kb);
        when(knowledgeService.updateBase(eq("u1"), eq("kb_1"), any())).thenReturn(kb);

        mockMvc.perform(post("/api/v1/knowledge-bases").requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"KB\"}"))
                .andExpect(status().isCreated());
        mockMvc.perform(get("/api/v1/knowledge-bases").requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/knowledge-bases/kb_1").requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                .andExpect(status().isOk());
        mockMvc.perform(patch("/api/v1/knowledge-bases/kb_1").requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"KB2\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(delete("/api/v1/knowledge-bases/kb_1").requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                .andExpect(status().isNoContent());

        KnowledgeImportResponse imp = new KnowledgeImportResponse("doc_1", "ver_1", DocumentState.QUEUED, "/status");
        when(documentService.createTextDocument(eq("u1"), eq("kb_1"), eq("Doc"), eq("Hello"), eq("k1"))).thenReturn(imp);
        when(documentService.createFileDocument(eq("u1"), eq("kb_1"), eq("Doc"), eq("a.txt"), any(), eq("k2"))).thenReturn(imp);
        when(documentService.replaceFileDocument(eq("u1"), eq("kb_1"), eq("doc_1"), eq("b.txt"), any(), eq("k3"))).thenReturn(imp);
        when(documentService.replaceTextDocument(eq("u1"), eq("kb_1"), eq("doc_1"), eq("Hi2"), eq("k4"))).thenReturn(imp);

        mockMvc.perform(post("/api/v1/knowledge-bases/kb_1/documents/text")
                        .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)
                        .header("Idempotency-Key", "k1")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"Doc\",\"text\":\"Hello\"}"))
                .andExpect(status().isAccepted());

        MockMultipartFile f1 = new MockMultipartFile("file", "a.txt", "text/plain", "abc".getBytes());
        mockMvc.perform(multipart("/api/v1/knowledge-bases/kb_1/documents/upload")
                        .file(f1).param("title", "Doc")
                        .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)
                        .header("Idempotency-Key", "k2"))
                .andExpect(status().isAccepted());

        MockMultipartFile f2 = new MockMultipartFile("file", "b.txt", "text/plain", "def".getBytes());
        mockMvc.perform(multipart("/api/v1/knowledge-bases/kb_1/documents/doc_1/versions/upload")
                        .file(f2)
                        .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)
                        .header("Idempotency-Key", "k3"))
                .andExpect(status().isAccepted());

        mockMvc.perform(post("/api/v1/knowledge-bases/kb_1/documents/doc_1/versions/text")
                        .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)
                        .header("Idempotency-Key", "k4")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"Doc\",\"text\":\"Hi2\"}"))
                .andExpect(status().isAccepted());

        KnowledgeVersionResponse verDto = new KnowledgeVersionResponse("ver_1", "doc_1", DocumentState.QUEUED, null, List.of(), 0, NOW, null);
        KnowledgeDocumentResponse docDto = new KnowledgeDocumentResponse("doc_1", "kb_1", "Doc", "ver_1", null, NOW, NOW, verDto);
        when(documentService.listDocuments("u1", "kb_1", 1, 20)).thenReturn(new KnowledgeDocumentListResponse(List.of(docDto), 1, 20));
        when(documentService.getDocument("u1", "kb_1", "doc_1")).thenReturn(docDto);
        when(documentService.listVersions("u1", "kb_1", "doc_1")).thenReturn(List.of(verDto));
        when(documentService.retryVersion("u1", "kb_1", "doc_1", "ver_1")).thenReturn(verDto);
        when(documentService.renameDocument("u1", "kb_1", "doc_1", "Doc2")).thenReturn(docDto);
        when(documentService.downloadSource("u1", "kb_1", "doc_1", "ver_1"))
                .thenReturn(new DownloadedSource("doc.txt", "text/plain", "body".getBytes(StandardCharsets.UTF_8)));
        when(searchService.search(eq("u1"), eq(List.of("kb_1")), eq("q"), any(Integer.class), any(Integer.class), eq(false)))
                .thenReturn(new SearchResult(List.of(), List.of("keyword"), List.of()));
        when(searchService.getChunk("u1", "kb_1", "chk_1"))
                .thenReturn(new KnowledgeSearchHit("chk_1", List.of("chk_1"), "doc_1", "ver_1", "Doc", "txt", List.of(), List.of("keyword")));

        mockMvc.perform(get("/api/v1/knowledge-bases/kb_1/documents").requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/knowledge-bases/kb_1/documents/doc_1").requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/knowledge-bases/kb_1/documents/doc_1/versions").requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/knowledge-bases/kb_1/documents/doc_1/versions/ver_1/retry").requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                .andExpect(status().isAccepted());
        mockMvc.perform(patch("/api/v1/knowledge-bases/kb_1/documents/doc_1").requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"Doc2\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(delete("/api/v1/knowledge-bases/kb_1/documents/doc_1").requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                .andExpect(status().isNoContent());
        mockMvc.perform(post("/api/v1/knowledge-bases/kb_1/search").requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"query\":\"q\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/knowledge-bases/kb_1/documents/doc_1/versions/ver_1/source").requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Content-Type-Options", "nosniff"));
        mockMvc.perform(get("/api/v1/knowledge-bases/kb_1/chunks/chk_1").requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                .andExpect(status().isOk());

        verify(documentService).deleteDocument("u1", "kb_1", "doc_1");
    }
}
