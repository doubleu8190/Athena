package com.athena.subagent.controller;

import static com.athena.subagent.SubagentPostgresTestSupport.DEFAULT_NOW;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.access.enums.VisibilityScope;
import com.athena.security.enums.UserRole;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.athena.subagent.SubagentPostgresTestSupport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

class SubagentControllerTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void allSevenSubagentAdminEndpointsWorkEndToEndWithPostgres() throws Exception {
        SubagentPostgresTestSupport.withIsolatedSchema(
                "subagent_ctrl",
                ctx -> {
                    SubagentPostgresTestSupport.seedUser(
                            ctx.jdbc(),
                            "usr_admin",
                            "admin@athena.local",
                            UserRole.SUPER_ADMIN,
                            DEFAULT_NOW);
                    SubagentPostgresTestSupport.seedMcpServer(
                            ctx.jdbc(),
                            "srv_1",
                            "CRM MCP",
                            true,
                            VisibilityScope.COMPANY,
                            null,
                            DEFAULT_NOW);
                    SubagentPostgresTestSupport.seedMcpTool(
                            ctx.jdbc(),
                            "tool_crm_1",
                            "srv_1",
                            "crm_query",
                            "Query CRM",
                            false,
                            DEFAULT_NOW);

                    AuthContext adminAuth =
                            SubagentPostgresTestSupport.authContext(
                                    "usr_admin", "admin@athena.local", UserRole.SUPER_ADMIN);
                    MockMvc mvc = SubagentPostgresTestSupport.buildMockMvc(ctx.subagentController());

                    // 1. GET /available-tools
                    mvc.perform(
                                    get("/api/v1/admin/subagents/available-tools")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    adminAuth))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.groups.length()").value(1))
                            .andExpect(jsonPath("$.groups[0].group_key").value("mcp"))
                            .andExpect(jsonPath("$.groups[0].items[0].tool_id").value("tool_crm_1"));

                    // 2. POST /
                    MvcResult createdResult =
                            mvc.perform(
                                            post("/api/v1/admin/subagents")
                                                    .requestAttr(
                                                            AuthPrecheckFilter
                                                                    .PRE_AUTH_CONTEXT_ATTR,
                                                            adminAuth)
                                                    .contentType(MediaType.APPLICATION_JSON)
                                                    .content(
                                                            """
                                                            {
                                                              "slug": "code-reviewer",
                                                              "name": "代码审查",
                                                              "description": "审查代码",
                                                              "system_prompt": "严格检查",
                                                              "allowed_tool_ids": ["builtin_knowledge_search", "tool_crm_1"]
                                                            }
                                                            """))
                                    .andExpect(status().isCreated())
                                    .andExpect(jsonPath("$.slug").value("code-reviewer"))
                                    .andExpect(jsonPath("$.version").value(1))
                                    .andExpect(jsonPath("$.allowed_tool_ids.length()").value(1))
                                    .andExpect(jsonPath("$.allowed_tool_ids[0]").value("tool_crm_1"))
                                    .andReturn();
                    JsonNode createdJson =
                            JSON.readTree(createdResult.getResponse().getContentAsString());
                    String subagentId = createdJson.get("id").asText();

                    // 3. GET /
                    mvc.perform(
                                    get("/api/v1/admin/subagents")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    adminAuth))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.total").value(1))
                            .andExpect(jsonPath("$.items[0].id").value(subagentId));

                    // 4. GET /{subagent_id}
                    mvc.perform(
                                    get("/api/v1/admin/subagents/" + subagentId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    adminAuth))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.slug").value("code-reviewer"));

                    // 5. PATCH /{subagent_id}
                    mvc.perform(
                                    patch("/api/v1/admin/subagents/" + subagentId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    adminAuth)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content("{\"version\":1,\"name\":\"新名称\"}"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.name").value("新名称"))
                            .andExpect(jsonPath("$.version").value(2));

                    // 6. PUT /{subagent_id}/enabled
                    mvc.perform(
                                    put("/api/v1/admin/subagents/" + subagentId + "/enabled")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    adminAuth)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content("{\"enabled\":false}"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.enabled").value(false))
                            .andExpect(jsonPath("$.version").value(3));

                    // 7. DELETE /{subagent_id}
                    mvc.perform(
                                    delete("/api/v1/admin/subagents/" + subagentId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    adminAuth))
                            .andExpect(status().isNoContent());

                    // Deleted resource returns 404
                    mvc.perform(
                                    get("/api/v1/admin/subagents/" + subagentId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    adminAuth))
                            .andExpect(status().isNotFound());
                });
    }
}
