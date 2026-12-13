package com.athena.tool.service;



import com.athena.security.enums.UserStatus;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.AuthProvider;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.access.service.AccessPolicyService;
import com.athena.auth.entity.AuthSessionEntity;
import com.athena.auth.mapper.AuthSessionMapper;
import com.athena.common.TestTransactionTemplates;
import com.athena.mcp.entity.McpServerEntity;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.mapper.McpServerMapper;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.security.enums.UserRole;
import com.athena.tool.model.ToolModels.AdminToolListResponse;
import com.athena.tool.model.ToolModels.AdminToolResponse;
import com.athena.tool.model.ToolModels.PublicToolListResponse;
import com.athena.tool.model.ToolModels.ToolBatchApprovalRequest;
import com.athena.tool.model.ToolModels.ToolMetadataPatch;
import com.athena.web.DomainException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ToolGovernanceServiceExtendedTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    private McpServerMapper serverMapper;
    private McpToolMapper toolMapper;
    private AccessPolicyService accessPolicyService;
    private AuthSessionMapper authSessionMapper;
    private UserMapper userMapper;
    private ToolGovernanceService service;
    private AuthContext adminActor;
    private AuthContext memberActor;

    @BeforeEach
    void setUp() {
        serverMapper = mock(McpServerMapper.class);
        toolMapper = mock(McpToolMapper.class);
        accessPolicyService = mock(AccessPolicyService.class);
        authSessionMapper = mock(AuthSessionMapper.class);
        userMapper = mock(UserMapper.class);

        service = new ToolGovernanceService(
                serverMapper,
                toolMapper,
                accessPolicyService,
                authSessionMapper,
                userMapper,
                TestTransactionTemplates.passthrough(),
                Clock.fixed(NOW, ZoneOffset.UTC));

        adminActor = new AuthContext(
                new AuthUser("u_admin", "a@b.com", "Admin", UserStatus.ACTIVE, UserRole.SUPER_ADMIN, AuthProvider.LOCAL, null, null, NOW, NOW),
                "ses_1");
        memberActor = new AuthContext(
                new AuthUser("u_mem", "m@b.com", "M", UserStatus.ACTIVE, UserRole.MEMBER, AuthProvider.LOCAL, null, null, NOW, NOW),
                "ses_2");
    }

    private void stubSession(String userId, String role) {
        AuthSessionEntity ses = new AuthSessionEntity();
        ses.setId("ses_1");
        when(authSessionMapper.selectOne(any())).thenReturn(ses);
        UserEntity user = new UserEntity();
        user.setId(userId);
        user.setRole(UserRole.fromValue(role));
        user.setStatus(UserStatus.ACTIVE);
        when(userMapper.selectOne(any())).thenReturn(user);
    }

    private static McpServerEntity server(String id) {
        McpServerEntity s = new McpServerEntity();
        s.setId(id);
        s.setName("HR");
        s.setVisibilityScope(VisibilityScope.COMPANY);
        s.setEnabled(true);
        return s;
    }

    private static McpToolEntity tool(String id, String serverId) {
        McpToolEntity t = new McpToolEntity();
        t.setId(id);
        t.setServerId(serverId);
        t.setRemoteName("lookup");
        t.setFunctionName("mcp__" + id);
        t.setDescription("Lookup");
        t.setInputSchema(Map.of("type", "object"));
        t.setRequiresApproval(false);
        t.setCreatedAt(NOW);
        return t;
    }

    @Test
    void listAndGetPublicAndAdminTools() {
        stubSession("u_mem", "member");
        when(serverMapper.selectList(any())).thenReturn(List.of());
        assertThat(service.listPublicTools(memberActor, 1, 10).items()).isEmpty();

        McpServerEntity s1 = server("srv_1");
        McpToolEntity t1 = tool("tool_1", "srv_1");
        when(serverMapper.selectList(any())).thenReturn(List.of(s1));
        when(accessPolicyService.filterReadableTargets(eq("u_mem"), eq(ResourceType.MCP_SERVER), any()))
                .thenReturn(List.of(new ResourceAccessTarget(ResourceType.MCP_SERVER, "srv_1", VisibilityScope.COMPANY, null, null)));
        when(toolMapper.selectCount(any())).thenReturn(1L);
        when(toolMapper.selectList(any())).thenReturn(List.of(t1));

        PublicToolListResponse pubList = service.listPublicTools(memberActor, 1, 10);
        assertThat(pubList.total()).isEqualTo(1L);

        when(toolMapper.selectById("tool_1")).thenReturn(t1);
        when(serverMapper.selectOne(any())).thenReturn(s1);
        when(accessPolicyService.canReadTarget(eq("u_mem"), any())).thenReturn(true);
        assertThat(service.getPublicTool(memberActor, "tool_1").toolId()).isEqualTo("tool_1");

        // Admin list & get
        stubSession("u_admin", "super_admin");
        AdminToolListResponse adminList = service.listAdminTools(adminActor, 1, 10);
        assertThat(adminList.total()).isEqualTo(1L);
        assertThat(service.getAdminTool(adminActor, "tool_1").toolId()).isEqualTo("tool_1");

        assertThatThrownBy(() -> service.listAdminTools(memberActor, 1, 10))
                .isInstanceOf(DomainException.class)
                .hasMessage("mcp_admin_required");
        assertThatThrownBy(() -> service.listAdminTools(adminActor, 0, 10))
                .isInstanceOf(DomainException.class)
                .hasMessage("mcp_page_invalid");
    }

    @Test
    void updateToolMetadata_andBatchUpdateToolApproval() {
        stubSession("u_admin", "super_admin");
        McpToolEntity t1 = tool("tool_1", "srv_1");
        McpToolEntity t2 = tool("tool_2", "srv_1");
        when(toolMapper.selectActiveByIdForUpdate("tool_1")).thenReturn(t1);

        ToolMetadataPatch patch = new ToolMetadataPatch(
                true, true,
                true, "查询员工信息",
                true, "查询 {employee_no}",
                true, Map.of("employee_no", "工号"),
                true, Map.of("name", "姓名"));
        AdminToolResponse updated = service.updateToolMetadata(adminActor, "tool_1", patch);
        assertThat(updated.requiresApproval()).isTrue();
        assertThat(updated.displayName()).isEqualTo("查询员工信息");
        verify(toolMapper).updateById(t1);

        // Batch validation errors
        assertThatThrownBy(() -> service.batchUpdateToolApproval(adminActor, new ToolBatchApprovalRequest(List.of(), true)))
                .isInstanceOf(DomainException.class)
                .hasMessage("mcp_tool_policy_invalid");
        assertThatThrownBy(() -> service.batchUpdateToolApproval(adminActor, new ToolBatchApprovalRequest(List.of("t1", "t1"), true)))
                .isInstanceOf(DomainException.class)
                .hasMessage("mcp_tool_policy_invalid");
        assertThatThrownBy(() -> service.batchUpdateToolApproval(adminActor, new ToolBatchApprovalRequest(List.of("bad\nid"), true)))
                .isInstanceOf(DomainException.class)
                .hasMessage("mcp_tool_policy_invalid");

        // Batch missing tool -> 404
        when(toolMapper.selectActiveByIdsForUpdate(List.of("tool_1", "tool_2"))).thenReturn(List.of(t1));
        assertThatThrownBy(() -> service.batchUpdateToolApproval(adminActor, new ToolBatchApprovalRequest(List.of("tool_1", "tool_2"), true)))
                .isInstanceOf(DomainException.class)
                .hasMessage("mcp_tool_not_found");

        // Batch success
        when(toolMapper.selectActiveByIdsForUpdate(List.of("tool_1", "tool_2"))).thenReturn(List.of(t1, t2));
        List<AdminToolResponse> batch = service.batchUpdateToolApproval(
                adminActor, new ToolBatchApprovalRequest(List.of("tool_1", "tool_2"), true));
        assertThat(batch).hasSize(2);
        assertThat(t2.getRequiresApproval()).isTrue();
    }
}
