package com.athena.knowledge.controller;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.config.JacksonConfig;
import com.athena.knowledge.KnowledgeIntegrationTestSupport;
import com.athena.security.enums.UserRole;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MvcResult;

class KnowledgeControllerExtendedTest {

    private static final ObjectMapper JSON = JacksonConfig.sharedJsonMapper();

    @Test
    void exercisesAllKnowledgeEndpoints() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedFullStack(
                "kb_ctrl_ext",
                false,
                null,
                ctx -> {
                    AuthContext auth =
                            KnowledgeIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "u1", UserRole.SUPER_ADMIN, ctx.clock().instant());

                    // 1-4. Base CRUD (create, list, get, patch)
                    MvcResult createdBase =
                            ctx.mockMvc()
                                    .perform(
                                            post("/api/v1/knowledge-bases")
                                                    .requestAttr(
                                                            AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                            auth)
                                                    .contentType(MediaType.APPLICATION_JSON)
                                                    .content("{\"name\":\"KB\"}"))
                                    .andExpect(status().isCreated())
                                    .andReturn();
                    String kbId =
                            JSON.readTree(createdBase.getResponse().getContentAsString())
                                    .path("id")
                                    .asText();

                    ctx.mockMvc()
                            .perform(
                                    get("/api/v1/knowledge-bases")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.items[0].id").value(kbId));
                    ctx.mockMvc()
                            .perform(
                                    get("/api/v1/knowledge-bases/" + kbId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.name").value("KB"));
                    ctx.mockMvc()
                            .perform(
                                    patch("/api/v1/knowledge-bases/" + kbId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content("{\"name\":\"KB2\"}"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.name").value("KB2"));

                    // 6-7. Import text & upload file
                    MvcResult textImp =
                            ctx.mockMvc()
                                    .perform(
                                            post("/api/v1/knowledge-bases/" + kbId + "/documents/text")
                                                    .requestAttr(
                                                            AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                            auth)
                                                    .header("Idempotency-Key", "k1")
                                                    .contentType(MediaType.APPLICATION_JSON)
                                                    .content(
                                                            "{\"title\":\"Doc\",\"text\":\"Hello"
                                                                    + " knowledge world\"}"))
                                    .andExpect(status().isAccepted())
                                    .andReturn();
                    JsonNode textBody = JSON.readTree(textImp.getResponse().getContentAsString());
                    String textDocId = textBody.path("document_id").asText();
                    String textVerId = textBody.path("version_id").asText();

                    MockMultipartFile f1 =
                            new MockMultipartFile(
                                    "file",
                                    "a.txt",
                                    "text/plain",
                                    "abc file body".getBytes(StandardCharsets.UTF_8));
                    MvcResult fileImp =
                            ctx.mockMvc()
                                    .perform(
                                            multipart(
                                                            "/api/v1/knowledge-bases/"
                                                                    + kbId
                                                                    + "/documents/upload")
                                                    .file(f1)
                                                    .param("title", "FileDoc")
                                                    .requestAttr(
                                                            AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                            auth)
                                                    .header("Idempotency-Key", "k2"))
                                    .andExpect(status().isAccepted())
                                    .andReturn();
                    JsonNode fileBody = JSON.readTree(fileImp.getResponse().getContentAsString());
                    String fileDocId = fileBody.path("document_id").asText();
                    String fileVerId = fileBody.path("version_id").asText();

                    // Wait for initial ingests to complete so replace/search/getChunk work cleanly
                    ctx.workerScheduler().start();
                    KnowledgeIntegrationTestSupport.awaitJobState(
                            ctx.jdbc(), "ingest", textVerId, "done");
                    KnowledgeIntegrationTestSupport.awaitJobState(
                            ctx.jdbc(), "ingest", fileVerId, "done");

                    // 8-9. Replace upload & replace text
                    MockMultipartFile f2 =
                            new MockMultipartFile(
                                    "file",
                                    "b.txt",
                                    "text/plain",
                                    "def updated file".getBytes(StandardCharsets.UTF_8));
                    MvcResult repFileRes =
                            ctx.mockMvc()
                                    .perform(
                                            multipart(
                                                            "/api/v1/knowledge-bases/"
                                                                    + kbId
                                                                    + "/documents/"
                                                                    + fileDocId
                                                                    + "/versions/upload")
                                                    .file(f2)
                                                    .requestAttr(
                                                            AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                            auth)
                                                    .header("Idempotency-Key", "k3"))
                                    .andExpect(status().isAccepted())
                                    .andReturn();
                    String repFileVerId =
                            JSON.readTree(repFileRes.getResponse().getContentAsString())
                                    .path("version_id")
                                    .asText();
                    KnowledgeIntegrationTestSupport.awaitJobState(
                            ctx.jdbc(), "ingest", repFileVerId, "done");

                    MvcResult repTextRes =
                            ctx.mockMvc()
                                    .perform(
                                            post(
                                                            "/api/v1/knowledge-bases/"
                                                                    + kbId
                                                                    + "/documents/"
                                                                    + textDocId
                                                                    + "/versions/text")
                                                    .requestAttr(
                                                            AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                            auth)
                                                    .header("Idempotency-Key", "k4")
                                                    .contentType(MediaType.APPLICATION_JSON)
                                                    .content(
                                                            "{\"title\":\"Doc\",\"text\":\"Hi2"
                                                                    + " updated text\"}"))
                                    .andExpect(status().isAccepted())
                                    .andReturn();
                    String repTextVerId =
                            JSON.readTree(repTextRes.getResponse().getContentAsString())
                                    .path("version_id")
                                    .asText();
                    KnowledgeIntegrationTestSupport.awaitJobState(
                            ctx.jdbc(), "ingest", repTextVerId, "done");

                    // 10-12. List docs, get doc, list versions
                    ctx.mockMvc()
                            .perform(
                                    get("/api/v1/knowledge-bases/" + kbId + "/documents")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.items.length()").value(2));
                    ctx.mockMvc()
                            .perform(
                                    get(
                                                    "/api/v1/knowledge-bases/"
                                                            + kbId
                                                            + "/documents/"
                                                            + textDocId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.id").value(textDocId));
                    ctx.mockMvc()
                            .perform(
                                    get(
                                                    "/api/v1/knowledge-bases/"
                                                            + kbId
                                                            + "/documents/"
                                                            + textDocId
                                                            + "/versions")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.length()").value(2));

                    // 13. Retry a failed version
                    ctx.embeddingServer().setAlwaysFail(true, 400);
                    MvcResult failRes =
                            ctx.mockMvc()
                                    .perform(
                                            post(
                                                            "/api/v1/knowledge-bases/"
                                                                    + kbId
                                                                    + "/documents/"
                                                                    + textDocId
                                                                    + "/versions/text")
                                                    .requestAttr(
                                                            AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                            auth)
                                                    .header("Idempotency-Key", "k5-fail")
                                                    .contentType(MediaType.APPLICATION_JSON)
                                                    .content(
                                                            "{\"title\":\"Doc\",\"text\":\"Will"
                                                                    + " fail once\"}"))
                                    .andExpect(status().isAccepted())
                                    .andReturn();
                    String failVerId =
                            JSON.readTree(failRes.getResponse().getContentAsString())
                                    .path("version_id")
                                    .asText();
                    KnowledgeIntegrationTestSupport.awaitJobState(
                            ctx.jdbc(), "ingest", failVerId, "failed");

                    ctx.embeddingServer().setAlwaysFail(false, 200);
                    ctx.mockMvc()
                            .perform(
                                    post(
                                                    "/api/v1/knowledge-bases/"
                                                            + kbId
                                                            + "/documents/"
                                                            + textDocId
                                                            + "/versions/"
                                                            + failVerId
                                                            + "/retry")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isAccepted());
                    KnowledgeIntegrationTestSupport.awaitJobState(
                            ctx.jdbc(), "ingest", failVerId, "done");

                    // 14, 16-18. Rename, search, downloadSource, getChunk
                    ctx.mockMvc()
                            .perform(
                                    patch(
                                                    "/api/v1/knowledge-bases/"
                                                            + kbId
                                                            + "/documents/"
                                                            + textDocId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content("{\"title\":\"Doc2\"}"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.title").value("Doc2"));

                    MvcResult searchRes =
                            ctx.mockMvc()
                                    .perform(
                                            post("/api/v1/knowledge-bases/" + kbId + "/search")
                                                    .requestAttr(
                                                            AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                            auth)
                                                    .contentType(MediaType.APPLICATION_JSON)
                                                    .content("{\"query\":\"fail once\"}"))
                                    .andExpect(status().isOk())
                                    .andExpect(jsonPath("$.hits[0].document_id").value(textDocId))
                                    .andReturn();
                    String chunkId =
                            JSON.readTree(searchRes.getResponse().getContentAsString())
                                    .path("hits")
                                    .get(0)
                                    .path("chunk_id")
                                    .asText();

                    ctx.mockMvc()
                            .perform(
                                    get(
                                                    "/api/v1/knowledge-bases/"
                                                            + kbId
                                                            + "/documents/"
                                                            + fileDocId
                                                            + "/versions/"
                                                            + repFileVerId
                                                            + "/source")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isOk())
                            .andExpect(header().string("X-Content-Type-Options", "nosniff"));

                    ctx.mockMvc()
                            .perform(
                                    get("/api/v1/knowledge-bases/" + kbId + "/chunks/" + chunkId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.chunk_id").value(chunkId));

                    // 15 & 5. Delete document & delete base
                    ctx.mockMvc()
                            .perform(
                                    delete(
                                                    "/api/v1/knowledge-bases/"
                                                            + kbId
                                                            + "/documents/"
                                                            + textDocId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isNoContent());
                    ctx.mockMvc()
                            .perform(
                                    delete("/api/v1/knowledge-bases/" + kbId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isNoContent());
                });
    }
}
