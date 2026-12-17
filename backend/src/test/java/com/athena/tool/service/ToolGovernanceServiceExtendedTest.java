package com.athena.tool.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.access.enums.VisibilityScope;
import com.athena.common.enums.ToolSideEffectLevel;
import com.athena.mcp.entity.McpServerEntity;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.enums.McpTransport;
import com.athena.mcp.model.McpModels.StreamableHttpConfig;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.tool.ToolIntegrationTestSupport;
import com.athena.tool.ToolIntegrationTestSupport.PgToolGovernanceContext;
import com.athena.tool.model.ToolModels.AdminToolListResponse;
import com.athena.tool.model.ToolModels.AdminToolResponse;
import com.athena.tool.model.ToolModels.PublicToolListResponse;
import com.athena.tool.model.ToolModels.ToolBatchApprovalRequest;
import com.athena.tool.model.ToolModels.ToolMetadataPatch;
import com.athena.web.DomainException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ToolGovernanceServiceExtendedTest {

    private static void seedServer(PgToolGovernanceContext ctx, String id, String creatorId) {
        Instant now = ctx.clock().instant();
        McpServerEntity s = new McpServerEntity();
        s.setId(id);
        s.setName("HR");
        s.setTransport(McpTransport.STREAMABLE_HTTP);
        s.setConfig(new StreamableHttpConfig("https://mcp.corp.internal/" + id));
        s.setVisibilityScope(VisibilityScope.COMPANY);
        s.setEnabled(true);
        s.setCreatedBy(creatorId);
        s.setCreatedAt(now);
        s.setUpdatedAt(now);
        ctx.mcpServerMapper().insert(s);
    }

    private static void seedTool(PgToolGovernanceContext ctx, String id, String serverId) {
        Instant now = ctx.clock().instant();
        McpToolEntity t = new McpToolEntity();
        t.setId(id);
        t.setServerId(serverId);
        t.setRemoteName("lookup_" + id);
        t.setFunctionName("mcp__" + id);
        t.setDescription("Lookup");
        t.setInputSchema(Map.of("type", "object"));
        t.setOutputSchema(Map.of("type", "object"));
        t.setRequiresApproval(false);
        t.setSideEffectLevel(ToolSideEffectLevel.UNKNOWN);
        t.setCreatedAt(now);
        ctx.mcpToolMapper().insert(t);
    }

    @Test
    void listAndGetPublicAndAdminTools() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPg(
                "tool_gov_ext_list",
                ctx -> {
                    AuthContext adminActor =
                            ToolIntegrationTestSupport.seedUserWithSession(
                                    ctx.jdbc(),
                                    "u_admin",
                                    "ses_1",
                                    UserRole.SUPER_ADMIN,
                                    "A001",
                                    ctx.clock().instant());
                    AuthContext memberActor =
                            ToolIntegrationTestSupport.seedUserWithSession(
                                    ctx.jdbc(),
                                    "u_mem",
                                    "ses_2",
                                    UserRole.MEMBER,
                                    "M001",
                                    ctx.clock().instant());

                    assertThat(ctx.toolGovernanceService().listPublicTools(memberActor, 1, 10).items())
                            .isEmpty();

                    seedServer(ctx, "srv_1", "u_admin");
                    seedTool(ctx, "tool_1", "srv_1");

                    PublicToolListResponse pubList =
                            ctx.toolGovernanceService().listPublicTools(memberActor, 1, 10);
                    assertThat(pubList.total()).isEqualTo(1L);
                    assertThat(ctx.toolGovernanceService().getPublicTool(memberActor, "tool_1").toolId())
                            .isEqualTo("tool_1");

                    AdminToolListResponse adminList =
                            ctx.toolGovernanceService().listAdminTools(adminActor, 1, 10);
                    assertThat(adminList.total()).isEqualTo(1L);
                    assertThat(ctx.toolGovernanceService().getAdminTool(adminActor, "tool_1").toolId())
                            .isEqualTo("tool_1");

                    assertThatThrownBy(
                                    () -> ctx.toolGovernanceService().listAdminTools(memberActor, 1, 10))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("mcp_admin_required");
                    assertThatThrownBy(
                                    () -> ctx.toolGovernanceService().listAdminTools(adminActor, 0, 10))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("mcp_page_invalid");
                });
    }

    @Test
    void updateToolMetadata_andBatchUpdateToolApproval() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPg(
                "tool_gov_ext_upd",
                ctx -> {
                    AuthContext adminActor =
                            ToolIntegrationTestSupport.seedUserWithSession(
                                    ctx.jdbc(),
                                    "u_admin",
                                    "ses_1",
                                    UserRole.SUPER_ADMIN,
                                    "A001",
                                    ctx.clock().instant());
                    seedServer(ctx, "srv_1", "u_admin");
                    seedTool(ctx, "tool_1", "srv_1");

                    ToolMetadataPatch patch =
                            new ToolMetadataPatch(
                                    true,
                                    true,
                                    true,
                                    "查询员工信息",
                                    true,
                                    "查询 {employee_no}",
                                    true,
                                    Map.of("employee_no", "工号"),
                                    true,
                                    Map.of("name", "姓名"));
                    AdminToolResponse updated =
                            ctx.toolGovernanceService().updateToolMetadata(adminActor, "tool_1", patch);
                    assertThat(updated.requiresApproval()).isTrue();
                    assertThat(updated.displayName()).isEqualTo("查询员工信息");
                    assertThat(ctx.mcpToolMapper().selectById("tool_1").getDisplayName())
                            .isEqualTo("查询员工信息");

                    assertThatThrownBy(
                                    () ->
                                            ctx.toolGovernanceService()
                                                    .batchUpdateToolApproval(
                                                            adminActor,
                                                            new ToolBatchApprovalRequest(
                                                                    List.of(), true)))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("mcp_tool_policy_invalid");
                    assertThatThrownBy(
                                    () ->
                                            ctx.toolGovernanceService()
                                                    .batchUpdateToolApproval(
                                                            adminActor,
                                                            new ToolBatchApprovalRequest(
                                                                    List.of("t1", "t1"), true)))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("mcp_tool_policy_invalid");
                    assertThatThrownBy(
                                    () ->
                                            ctx.toolGovernanceService()
                                                    .batchUpdateToolApproval(
                                                            adminActor,
                                                            new ToolBatchApprovalRequest(
                                                                    List.of("bad\nid"), true)))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("mcp_tool_policy_invalid");

                    // 缺失 tool_2 -> 404
                    assertThatThrownBy(
                                    () ->
                                            ctx.toolGovernanceService()
                                                    .batchUpdateToolApproval(
                                                            adminActor,
                                                            new ToolBatchApprovalRequest(
                                                                    List.of("tool_1", "tool_2"),
                                                                    true)))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("mcp_tool_not_found");

                    // 补齐 tool_2 后批量更新成功
                    seedTool(ctx, "tool_2", "srv_1");
                    List<AdminToolResponse> batch =
                            ctx.toolGovernanceService()
                                    .batchUpdateToolApproval(
                                            adminActor,
                                            new ToolBatchApprovalRequest(
                                                    List.of("tool_1", "tool_2"), true));
                    assertThat(batch).hasSize(2);
                    assertThat(ctx.mcpToolMapper().selectById("tool_2").getRequiresApproval())
                            .isTrue();
                });
    }
}
