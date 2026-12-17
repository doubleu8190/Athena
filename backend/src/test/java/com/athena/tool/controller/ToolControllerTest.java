package com.athena.tool.controller;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.access.enums.VisibilityScope;
import com.athena.common.enums.ToolSideEffectLevel;
import com.athena.mcp.entity.McpServerEntity;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.enums.McpTransport;
import com.athena.mcp.model.McpModels.StreamableHttpConfig;
import com.athena.security.enums.UserRole;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.athena.tool.ToolIntegrationTestSupport;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

class ToolControllerTest {

    @Test
    void allSixEndpointsMatchContract() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPg(
                "tool_ctrl_it",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    AuthContext auth =
                            ToolIntegrationTestSupport.seedUserWithSession(
                                    ctx.jdbc(),
                                    "usr_sa",
                                    "ses_sa",
                                    UserRole.SUPER_ADMIN,
                                    "SA001",
                                    now);

                    McpServerEntity server = new McpServerEntity();
                    server.setId("mcp_1");
                    server.setName("CRM");
                    server.setTransport(McpTransport.STREAMABLE_HTTP);
                    server.setConfig(new StreamableHttpConfig("https://mcp.corp.internal/crm"));
                    server.setVisibilityScope(VisibilityScope.COMPANY);
                    server.setEnabled(true);
                    server.setCreatedBy("usr_sa");
                    server.setCreatedAt(now);
                    server.setUpdatedAt(now);
                    ctx.mcpServerMapper().insert(server);

                    McpToolEntity tool = new McpToolEntity();
                    tool.setId("tool_1");
                    tool.setServerId("mcp_1");
                    tool.setRemoteName("query_customer");
                    tool.setFunctionName("mcp__1");
                    tool.setDescription("查询客户");
                    tool.setInputSchema(Map.of("type", "object"));
                    tool.setOutputSchema(Map.of("type", "object"));
                    tool.setRequiresApproval(false);
                    tool.setDisplayName("查询客户信息");
                    tool.setApprovalSummaryTemplate("查询客户 {customer_id}");
                    tool.setParameterLabels(Map.of("customer_id", "客户编号"));
                    tool.setResultLabels(Map.of("name", "客户名称"));
                    tool.setSideEffectLevel(ToolSideEffectLevel.READ_ONLY);
                    tool.setCreatedAt(now);
                    ctx.mcpToolMapper().insert(tool);

                    MockMvc mvc = ctx.mockMvc();

                    // 1. 普通用户工具目录接口已下线，返回 404
                    mvc.perform(
                                    get("/api/v1/tools")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isNotFound());

                    mvc.perform(
                                    get("/api/v1/tools/tool_1")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isNotFound());

                    // 2. GET /api/v1/admin/tools（含 server_id 与 bound_to_main_agent 筛选）
                    mvc.perform(
                                    get("/api/v1/admin/tools")
                                            .param("server_id", "mcp_1")
                                            .param("bound_to_main_agent", "false")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isOk())
                            .andExpect(header().string("Cache-Control", "no-store"))
                            .andExpect(jsonPath("$.items[0].function_name").value("mcp__1"))
                            .andExpect(jsonPath("$.items[0].bound_to_main_agent").value(false));

                    // 3. GET /api/v1/admin/tools/{tool_id}
                    mvc.perform(
                                    get("/api/v1/admin/tools/tool_1")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth))
                            .andExpect(status().isOk())
                            .andExpect(header().string("Cache-Control", "no-store"))
                            .andExpect(jsonPath("$.bound_to_main_agent").value(false))
                            .andExpect(
                                    jsonPath("$.parameter_labels.customer_id").value("客户编号"))
                            .andExpect(jsonPath("$.result_labels.name").value("客户名称"));

                    // 4. PATCH /api/v1/admin/tools/batch-approval
                    mvc.perform(
                                    patch("/api/v1/admin/tools/batch-approval")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(
                                                    "{\"tool_ids\": [\"tool_1\"],"
                                                            + " \"requires_approval\": true}"))
                            .andExpect(status().isOk())
                            .andExpect(header().string("Cache-Control", "no-store"))
                            .andExpect(jsonPath("$.updated_count").value(1))
                            .andExpect(jsonPath("$.items[0].tool_id").value("tool_1"))
                            .andExpect(jsonPath("$.items[0].requires_approval").value(true));

                    // 5. PATCH /api/v1/admin/tools/batch-main-agent-binding
                    mvc.perform(
                                    patch("/api/v1/admin/tools/batch-main-agent-binding")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(
                                                    "{\"tool_ids\": [\"tool_1\"],"
                                                            + " \"bound_to_main_agent\": true}"))
                            .andExpect(status().isOk())
                            .andExpect(header().string("Cache-Control", "no-store"))
                            .andExpect(jsonPath("$.updated_count").value(1))
                            .andExpect(jsonPath("$.items[0].tool_id").value("tool_1"))
                            .andExpect(jsonPath("$.items[0].bound_to_main_agent").value(true));

                    // 6. PATCH /api/v1/admin/tools/{tool_id}
                    mvc.perform(
                                    patch("/api/v1/admin/tools/tool_1")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(
                                                    "{\"requires_approval\": true,"
                                                            + " \"bound_to_main_agent\": false,"
                                                            + " \"display_name\": \"查询客户信息\","
                                                            + " \"result_summary_template\": \"客户：[(${fmt(result['name'])})]\"}"))
                            .andExpect(status().isOk())
                            .andExpect(header().string("Cache-Control", "no-store"))
                            .andExpect(jsonPath("$.requires_approval").value(true))
                            .andExpect(jsonPath("$.bound_to_main_agent").value(false))
                            .andExpect(
                                    jsonPath("$.result_summary_template")
                                            .value("客户：[(${fmt(result['name'])})]"));
                });
    }

    @Test
    void mainAgentBindingRejectsNonSuperAdminAndNullPayload() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPg(
                "tool_ctrl_binding_err",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    AuthContext admin =
                            ToolIntegrationTestSupport.seedUserWithSession(
                                    ctx.jdbc(),
                                    "usr_sa",
                                    "ses_sa",
                                    UserRole.SUPER_ADMIN,
                                    "SA001",
                                    now);
                    AuthContext member =
                            ToolIntegrationTestSupport.seedUserWithSession(
                                    ctx.jdbc(),
                                    "usr_mem",
                                    "ses_mem",
                                    UserRole.MEMBER,
                                    "MEM001",
                                    now);

                    McpServerEntity server = new McpServerEntity();
                    server.setId("mcp_1");
                    server.setName("CRM");
                    server.setTransport(McpTransport.STREAMABLE_HTTP);
                    server.setConfig(new StreamableHttpConfig("https://mcp.corp.internal/crm"));
                    server.setVisibilityScope(VisibilityScope.COMPANY);
                    server.setEnabled(true);
                    server.setCreatedBy("usr_sa");
                    server.setCreatedAt(now);
                    server.setUpdatedAt(now);
                    ctx.mcpServerMapper().insert(server);

                    McpToolEntity tool = new McpToolEntity();
                    tool.setId("tool_1");
                    tool.setServerId("mcp_1");
                    tool.setRemoteName("query_customer");
                    tool.setFunctionName("mcp__1");
                    tool.setDescription("查询客户");
                    tool.setInputSchema(Map.of("type", "object"));
                    tool.setOutputSchema(Map.of("type", "object"));
                    tool.setRequiresApproval(false);
                    tool.setSideEffectLevel(ToolSideEffectLevel.READ_ONLY);
                    tool.setCreatedAt(now);
                    ctx.mcpToolMapper().insert(tool);

                    MockMvc mvc = ctx.mockMvc();

                    // 非超管调用批量主 Agent 绑定返回 403
                    mvc.perform(
                                    patch("/api/v1/admin/tools/batch-main-agent-binding")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    member)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(
                                                    "{\"tool_ids\": [\"tool_1\"],"
                                                            + " \"bound_to_main_agent\": true}"))
                            .andExpect(status().isForbidden());

                    // 批量主 Agent 绑定传入 bound_to_main_agent: null 返回 422
                    mvc.perform(
                                    patch("/api/v1/admin/tools/batch-main-agent-binding")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    admin)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(
                                                    "{\"tool_ids\": [\"tool_1\"],"
                                                            + " \"bound_to_main_agent\": null}"))
                            .andExpect(status().isUnprocessableEntity());

                    // 单条 PATCH 传入 bound_to_main_agent: null 返回 422
                    mvc.perform(
                                    patch("/api/v1/admin/tools/tool_1")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    admin)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content("{\"bound_to_main_agent\": null}"))
                            .andExpect(status().isUnprocessableEntity());
                });
    }
}
