package com.athena.knowledge.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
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
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

/**
 * KnowledgeController 与 ProjectKnowledgeController 真实 PostgreSQL + Qdrant MockMvc HTTP 契约集成测试。
 */
class KnowledgeControllerTest {

    private static final ObjectMapper JSON = JacksonConfig.sharedJsonMapper();

    @Test
    void createBaseImportTextSearchAndDownloadSource() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPgAndQdrant(
                "kb_ctrl_main",
                false,
                null,
                ctx -> {
                    AuthContext auth =
                            KnowledgeIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_m1", UserRole.MEMBER, ctx.clock().instant());

                    MvcResult createRes =
                            ctx.mockMvc()
                                    .perform(
                                            post("/api/v1/knowledge-bases")
                                                    .requestAttr(
                                                            AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                            auth)
                                                    .contentType(MediaType.APPLICATION_JSON)
                                                    .content(
                                                            """
                                                            {"name":"制度库","description":"公司规范","visibility_scope":"personal"}
                                                            """))
                                    .andExpect(status().isCreated())
                                    .andExpect(jsonPath("$.visibility_scope").value("personal"))
                                    .andReturn();
                    String baseId =
                            JSON.readTree(createRes.getResponse().getContentAsString())
                                    .path("id")
                                    .asText();

                    MvcResult importRes =
                            ctx.mockMvc()
                                    .perform(
                                            post("/api/v1/knowledge-bases/" + baseId + "/documents/text")
                                                    .requestAttr(
                                                            AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                            auth)
                                                    .header("Idempotency-Key", "idem-1")
                                                    .contentType(MediaType.APPLICATION_JSON)
                                                    .content(
                                                            """
                                                            {"title":"差旅手册","text":"一线城市上限 800 元"}
                                                            """))
                                    .andExpect(status().isAccepted())
                                    .andExpect(jsonPath("$.status").value("queued"))
                                    .andReturn();
                    JsonNode impBody = JSON.readTree(importRes.getResponse().getContentAsString());
                    String docId = impBody.path("document_id").asText();
                    String verId = impBody.path("version_id").asText();

                    ctx.workerScheduler().start();
                    KnowledgeIntegrationTestSupport.awaitJobState(
                            ctx.jdbc(), "ingest", verId, "done");

                    ctx.mockMvc()
                            .perform(
                                    post("/api/v1/knowledge-bases/" + baseId + "/search")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content("""
                                                    {"query":"差旅"}
                                                    """))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.hits[0].document_id").value(docId))
                            .andExpect(jsonPath("$.channels[0]").value("keyword"));

                    MvcResult dlRes =
                            ctx.mockMvc()
                                    .perform(
                                            get(
                                                            "/api/v1/knowledge-bases/"
                                                                    + baseId
                                                                    + "/documents/"
                                                                    + docId
                                                                    + "/versions/"
                                                                    + verId
                                                                    + "/source")
                                                    .requestAttr(
                                                            AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                            auth))
                                    .andExpect(status().isOk())
                                    .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                                    .andExpect(
                                            header().exists(HttpHeaders.CONTENT_DISPOSITION))
                                    .andReturn();
                    assertThat(dlRes.getResponse().getContentAsString())
                            .isEqualTo("一线城市上限 800 元");
                });
    }

    @Test
    void projectKnowledgeBindAndUnbindEndpoints() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPg(
                "kb_ctrl_proj",
                ctx -> {
                    AuthContext auth =
                            KnowledgeIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_m1", UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeIntegrationTestSupport.seedProject(
                            ctx.jdbc(), "proj_1", "usr_m1", "Project One", ctx.clock().instant());

                    MvcResult createRes =
                            ctx.mockMvc()
                                    .perform(
                                            post("/api/v1/knowledge-bases")
                                                    .requestAttr(
                                                            AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                            auth)
                                                    .contentType(MediaType.APPLICATION_JSON)
                                                    .content("""
                                                            {"name":"项目库","visibility_scope":"personal"}
                                                            """))
                                    .andExpect(status().isCreated())
                                    .andReturn();
                    String baseId =
                            JSON.readTree(createRes.getResponse().getContentAsString())
                                    .path("id")
                                    .asText();

                    ctx.mockMvc()
                            .perform(
                                    get("/api/v1/projects/proj_1/knowledge-bases")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$").isEmpty());

                    ctx.mockMvc()
                            .perform(
                                    put("/api/v1/projects/proj_1/knowledge-bases/" + baseId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isNoContent());

                    ctx.mockMvc()
                            .perform(
                                    get("/api/v1/projects/proj_1/knowledge-bases")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$[0].id").value(baseId));

                    ctx.mockMvc()
                            .perform(
                                    delete("/api/v1/projects/proj_1/knowledge-bases/" + baseId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isNoContent());

                    ctx.mockMvc()
                            .perform(
                                    get("/api/v1/projects/proj_1/knowledge-bases")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$").isEmpty());
                });
    }
}
