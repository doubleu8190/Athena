package com.athena.tool.controller;



import com.athena.security.enums.UserStatus;
import com.athena.security.enums.AuthProvider;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.security.model.AuthContext;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthUser;
import com.athena.security.enums.UserRole;
import com.athena.tool.model.ToolModels.AdminToolListResponse;
import com.athena.tool.model.ToolModels.AdminToolResponse;
import com.athena.tool.model.ToolModels.PublicToolListResponse;
import com.athena.tool.model.ToolModels.PublicToolResponse;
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
import com.athena.tool.service.ToolGovernanceService;

class ToolControllerTest {

    private ToolGovernanceService toolGovernanceService;
    private MockMvc mvc;
    private final Instant now = Instant.parse("2026-06-01T00:00:00Z");

    @BeforeEach
    void setUp() {
        toolGovernanceService = mock(ToolGovernanceService.class);
        ObjectMapper mapper = new ObjectMapper();
        mapper.findAndRegisterModules();
        mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

        ToolController controller = new ToolController(toolGovernanceService);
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

    private AdminToolResponse sampleAdminTool() {
        return new AdminToolResponse(
                "tool_1",
                "mcp__1",
                "查询客户",
                Map.of("type", "object"),
                "mcp_1",
                "query_customer",
                true,
                "查询客户信息",
                "查询客户 {customer_id}",
                Map.of("customer_id", "客户编号"),
                Map.of("name", "客户名称"));
    }

    @Test
    void allSixEndpointsMatchContract() throws Exception {
        AuthContext ctx = adminCtx();
        PublicToolResponse pub = new PublicToolResponse("tool_1", "查询客户信息", "查询客户");
        AdminToolResponse admin = sampleAdminTool();

        when(toolGovernanceService.listPublicTools(ctx, 1, 20))
                .thenReturn(new PublicToolListResponse(List.of(pub), 1L, 1, 20));
        when(toolGovernanceService.getPublicTool(ctx, "tool_1")).thenReturn(pub);
        when(toolGovernanceService.listAdminTools(ctx, 1, 20))
                .thenReturn(new AdminToolListResponse(List.of(admin), 1L, 1, 20));
        when(toolGovernanceService.getAdminTool(ctx, "tool_1")).thenReturn(admin);
        when(toolGovernanceService.batchUpdateToolApproval(eq(ctx), any())).thenReturn(List.of(admin));
        when(toolGovernanceService.updateToolMetadata(eq(ctx), eq("tool_1"), any()))
                .thenReturn(admin);

        // 1. GET /api/v1/tools
        mvc.perform(
                        get("/api/v1/tools")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].tool_id").value("tool_1"))
                .andExpect(jsonPath("$.items[0].function_name").doesNotExist());

        // 2. GET /api/v1/tools/{tool_id}
        mvc.perform(
                        get("/api/v1/tools/tool_1")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.display_name").value("查询客户信息"));

        // 3. GET /api/v1/admin/tools
        mvc.perform(
                        get("/api/v1/admin/tools")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.items[0].function_name").value("mcp__1"));

        // 4. GET /api/v1/admin/tools/{tool_id}
        mvc.perform(
                        get("/api/v1/admin/tools/tool_1")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.parameter_labels.customer_id").value("客户编号"))
                .andExpect(jsonPath("$.result_labels.name").value("客户名称"));

        // 5. PATCH /api/v1/admin/tools/batch-approval
        mvc.perform(
                        patch("/api/v1/admin/tools/batch-approval")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"tool_ids\": [\"tool_1\"], \"requires_approval\": true}"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.updated_count").value(1))
                .andExpect(jsonPath("$.items[0].tool_id").value("tool_1"));

        // 6. PATCH /api/v1/admin/tools/{tool_id}
        mvc.perform(
                        patch("/api/v1/admin/tools/tool_1")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"requires_approval\": true, \"display_name\": \"查询客户信息\"}"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.requires_approval").value(true));
    }
}
