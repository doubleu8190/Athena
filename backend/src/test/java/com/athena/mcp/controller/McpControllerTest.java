package com.athena.mcp.controller;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.mcp.McpPostgresTestSupport;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

class McpControllerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void allNineEndpointsMatchContractAgainstRealPostgres() throws Exception {
        McpPostgresTestSupport.withIsolatedSchema(
                "mcp_ctrl_it",
                ctx -> {
                    AuthContext admin =
                            McpPostgresTestSupport.seedActiveSuperAdmin(ctx, "usr_sa", "ses_sa");
                    MockMvc mvc = McpPostgresTestSupport.buildMockMvc(ctx.mcpService());

                    List<String> args =
                            McpPostgresTestSupport.stdioMcpScriptArgs(
                                    "[{\"name\":\"query\",\"description\":\"desc\",\"inputSchema\":{\"type\":\"object\"},\"outputSchema\":{\"type\":\"object\",\"properties\":{\"ok\":{\"type\":\"boolean\"}}}}]");

                    Map<String, Object> createPayload = new LinkedHashMap<>();
                    createPayload.put("name", "CRM MCP");
                    createPayload.put("transport", "stdio");
                    createPayload.put("command", "/bin/sh");
                    createPayload.put("args", args);
                    createPayload.put("cwd", "/tmp");
                    createPayload.put("secrets", Map.of("CRM_TOKEN", "secret-abc"));

                    // 1. POST ""
                    MvcResult createdResult =
                            mvc.perform(
                                            post("/api/v1/admin/mcp/servers")
                                                    .requestAttr(
                                                            AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                            admin)
                                                    .contentType(MediaType.APPLICATION_JSON)
                                                    .content(MAPPER.writeValueAsString(createPayload)))
                                    .andExpect(status().isCreated())
                                    .andExpect(jsonPath("$.name").value("CRM MCP"))
                                    .andExpect(jsonPath("$.secrets[0].name").value("CRM_TOKEN"))
                                    .andExpect(jsonPath("$.secrets[0].has_value").value(true))
                                    .andReturn();

                    JsonNode createdJson =
                            MAPPER.readTree(createdResult.getResponse().getContentAsString());
                    String serverId = createdJson.get("id").asText();
                    String location = createdResult.getResponse().getHeader("Location");
                    org.junit.jupiter.api.Assertions.assertEquals(
                            "/api/v1/admin/mcp/servers/" + serverId, location);

                    // 2. GET ""
                    mvc.perform(
                                    get("/api/v1/admin/mcp/servers")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    admin))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.total").value(1))
                            .andExpect(jsonPath("$.items[0].id").value(serverId));

                    // 3. GET /{server_id}
                    mvc.perform(
                                    get("/api/v1/admin/mcp/servers/" + serverId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    admin))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.config_version").value(1));

                    // 4. PUT /{server_id}
                    Map<String, Object> updatePayload = new LinkedHashMap<>(createPayload);
                    updatePayload.put("expected_config_version", 1);
                    updatePayload.put("secrets", Map.of());
                    mvc.perform(
                                    put("/api/v1/admin/mcp/servers/" + serverId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    admin)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(MAPPER.writeValueAsString(updatePayload)))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.config_version").value(2));

                    // 5. PATCH /{server_id}
                    mvc.perform(
                                    patch("/api/v1/admin/mcp/servers/" + serverId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    admin)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(
                                                    "{\"expected_config_version\": 2, \"name\": \"CRM v2\"}"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.name").value("CRM v2"))
                            .andExpect(jsonPath("$.config_version").value(3));

                    // 6. PUT /{server_id}/enabled
                    mvc.perform(
                                    put("/api/v1/admin/mcp/servers/" + serverId + "/enabled")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    admin)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(
                                                    "{\"enabled\": false, \"expected_config_version\": 3}"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.enabled").value(false))
                            .andExpect(jsonPath("$.config_version").value(4));

                    // 7. POST /{server_id}/rediscover
                    mvc.perform(
                                    post("/api/v1/admin/mcp/servers/" + serverId + "/rediscover")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    admin))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.config_version").value(5));

                    // 8. GET /{server_id}/tools
                    mvc.perform(
                                    get("/api/v1/admin/mcp/servers/" + serverId + "/tools")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    admin))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.total").value(1))
                            .andExpect(jsonPath("$.items[0].remote_name").value("query"))
                            .andExpect(jsonPath("$.items[0].requires_approval").value(false));

                    // 9. DELETE /{server_id}
                    mvc.perform(
                                    delete("/api/v1/admin/mcp/servers/" + serverId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    admin))
                            .andExpect(status().isNoContent());

                    // 验证删除后查询返回 404
                    mvc.perform(
                                    get("/api/v1/admin/mcp/servers/" + serverId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    admin))
                            .andExpect(status().isNotFound())
                            .andExpect(header().doesNotExist("Location"));
                });
    }
}
