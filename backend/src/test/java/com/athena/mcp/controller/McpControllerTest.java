package com.athena.mcp.controller;





import com.athena.mcp.enums.McpTransport;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.mcp.model.McpModels.McpHttpConfigResponse;
import com.athena.mcp.model.McpModels.McpSecretMetadataResponse;
import com.athena.mcp.model.McpModels.McpServerListResponse;
import com.athena.mcp.model.McpModels.McpServerResponse;
import com.athena.security.model.AuthContext;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthUser;
import com.athena.security.enums.UserRole;
import com.athena.tool.model.ToolModels.AdminToolListResponse;
import com.athena.tool.model.ToolModels.AdminToolResponse;
import com.athena.web.GlobalExceptionHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import com.athena.mcp.service.McpService;

class McpControllerTest {

    private McpService mcpService;
    private MockMvc mvc;
    private final Instant now = Instant.parse("2026-06-01T00:00:00Z");

    @BeforeEach
    void setUp() {
        mcpService = mock(McpService.class);
        ObjectMapper mapper = new ObjectMapper();
        mapper.findAndRegisterModules();
        mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

        McpController controller = new McpController(mcpService);
        mvc =
                MockMvcBuilders.standaloneSetup(controller)
                        .setControllerAdvice(new GlobalExceptionHandler())
                        .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                        .build();
    }

    private AuthContext adminCtx() {
        return new AuthContext(
                new AuthUser(
                        "usr_sa",
                        "sa@corp.com",
                        "SuperAdmin",
                        UserStatus.ACTIVE,
                        UserRole.SUPER_ADMIN,
                        AuthProvider.LOCAL,
                        null,
                        null,
                        now,
                        now),
                "ses_sa");
    }

    private McpServerResponse sampleServer(int version, boolean enabled) {
        return new McpServerResponse(
                "mcp_01",
                "CRM MCP",
                McpTransport.STREAMABLE_HTTP,
                new McpHttpConfigResponse("https://crm.internal/mcp"),
                List.of(new McpSecretMetadataResponse("Authorization", true)),
                version,
                enabled,
                VisibilityScope.COMPANY,
                null,
                List.of(),
                "usr_sa",
                now,
                now,
                now);
    }

    @Test
    void allNineEndpointsMatchContract() throws Exception {
        AuthContext ctx = adminCtx();
        McpServerResponse created = sampleServer(1, true);
        when(mcpService.registerMcp(eq(ctx), any())).thenReturn(created);
        when(mcpService.listMcpServers(ctx, 1, 20))
                .thenReturn(new McpServerListResponse(List.of(created), 1L, 1, 20));
        when(mcpService.getMcpServer(ctx, "mcp_01")).thenReturn(created);
        when(mcpService.updateMcp(eq(ctx), eq("mcp_01"), any()))
                .thenReturn(sampleServer(2, true));
        when(mcpService.patchMcp(eq(ctx), eq("mcp_01"), any())).thenReturn(sampleServer(3, true));
        when(mcpService.setMcpEnabled(ctx, "mcp_01", false, 3))
                .thenReturn(sampleServer(4, false));
        when(mcpService.rediscoverMcp(ctx, "mcp_01")).thenReturn(sampleServer(5, false));
        when(mcpService.listServerTools(ctx, "mcp_01", 1, 20))
                .thenReturn(
                        new AdminToolListResponse(
                                List.of(
                                        new AdminToolResponse(
                                                "tool_1",
                                                "mcp__1",
                                                "desc",
                                                Map.of("type", "object"),
                                                "mcp_01",
                                                "query",
                                                true,
                                                "查询",
                                                null,
                                                Map.of(),
                                                Map.of())),
                                1L,
                                1,
                                20));

        // 1. POST ""
        mvc.perform(
                        post("/api/v1/admin/mcp/servers")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {
                                          "name": "CRM MCP",
                                          "transport": "streamable_http",
                                          "url": "https://crm.internal/mcp",
                                          "secrets": {"Authorization": "Bearer abc"}
                                        }
                                        """))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", "/api/v1/admin/mcp/servers/mcp_01"))
                .andExpect(jsonPath("$.id").value("mcp_01"))
                .andExpect(jsonPath("$.secrets[0].name").value("Authorization"))
                .andExpect(jsonPath("$.secrets[0].has_value").value(true));

        // 2. GET ""
        mvc.perform(
                        get("/api/v1/admin/mcp/servers")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].id").value("mcp_01"));

        // 3. GET /{server_id}
        mvc.perform(
                        get("/api/v1/admin/mcp/servers/mcp_01")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.config_version").value(1));

        // 4. PUT /{server_id}
        mvc.perform(
                        put("/api/v1/admin/mcp/servers/mcp_01")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {
                                          "expected_config_version": 1,
                                          "name": "CRM MCP",
                                          "transport": "streamable_http",
                                          "url": "https://crm.internal/mcp",
                                          "secrets": {}
                                        }
                                        """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.config_version").value(2));

        // 5. PATCH /{server_id}
        mvc.perform(
                        patch("/api/v1/admin/mcp/servers/mcp_01")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"expected_config_version\": 2, \"name\": \"CRM v2\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.config_version").value(3));

        // 6. PUT /{server_id}/enabled
        mvc.perform(
                        put("/api/v1/admin/mcp/servers/mcp_01/enabled")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"enabled\": false, \"expected_config_version\": 3}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.config_version").value(4));

        // 7. POST /{server_id}/rediscover
        mvc.perform(
                        post("/api/v1/admin/mcp/servers/mcp_01/rediscover")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.config_version").value(5));

        // 8. DELETE /{server_id}
        mvc.perform(
                        delete("/api/v1/admin/mcp/servers/mcp_01")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isNoContent());
        verify(mcpService).unregisterMcp(ctx, "mcp_01");

        // 9. GET /{server_id}/tools
        mvc.perform(
                        get("/api/v1/admin/mcp/servers/mcp_01/tools")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].tool_id").value("tool_1"))
                .andExpect(jsonPath("$.items[0].requires_approval").value(true));
    }
}
