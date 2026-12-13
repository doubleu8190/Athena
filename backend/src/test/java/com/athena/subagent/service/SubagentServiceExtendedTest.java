package com.athena.subagent.service;



import com.athena.security.enums.UserStatus;
import com.athena.security.enums.AuthProvider;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.access.model.AccessModels.ResolvedVisibilityConfig;
import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.model.AccessModels.UserAccessSnapshot;
import com.athena.access.model.AccessModels.VisibilityGrantInput;
import com.athena.access.enums.GrantTargetType;
import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.access.service.AccessPolicyService;
import com.athena.llm.entity.LlmModelProfileVersionEntity;
import com.athena.llm.mapper.LlmModelProfileVersionMapper;
import com.athena.mcp.entity.McpServerEntity;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.mapper.McpServerMapper;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.security.enums.UserRole;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.mapper.SubagentMapper;
import com.athena.subagent.model.SubagentModels.SubagentAvailableToolsResponse;
import com.athena.subagent.model.SubagentModels.SubagentCreateRequest;
import com.athena.subagent.model.SubagentModels.SubagentEnabledRequest;
import com.athena.subagent.model.SubagentModels.SubagentListResponse;
import com.athena.subagent.model.SubagentModels.SubagentResponse;
import com.athena.subagent.model.SubagentModels.SubagentUpdateRequest;
import com.athena.tool.runtime.BuiltinToolExecutor;
import com.athena.web.DomainException;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;

class SubagentServiceExtendedTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    private SubagentMapper subagentMapper;
    private McpServerMapper mcpServerMapper;
    private McpToolMapper mcpToolMapper;
    private LlmModelProfileVersionMapper modelProfileMapper;
    private AccessPolicyService accessPolicyService;
    private SubagentService service;
    private AuthContext adminActor;
    private AuthContext memberActor;

    @BeforeEach
    void setUp() {
        subagentMapper = mock(SubagentMapper.class);
        mcpServerMapper = mock(McpServerMapper.class);
        mcpToolMapper = mock(McpToolMapper.class);
        modelProfileMapper = mock(LlmModelProfileVersionMapper.class);
        accessPolicyService = mock(AccessPolicyService.class);
        service = new SubagentService(
                subagentMapper, mcpServerMapper, mcpToolMapper, modelProfileMapper, accessPolicyService);
        adminActor = new AuthContext(
                new AuthUser("u_admin", "a@b.com", "Admin", UserStatus.ACTIVE, UserRole.SUPER_ADMIN, AuthProvider.LOCAL, null, null, NOW, NOW),
                "ses_1");
        memberActor = new AuthContext(
                new AuthUser("u_mem", "m@b.com", "M", UserStatus.ACTIVE, UserRole.MEMBER, AuthProvider.LOCAL, null, null, NOW, NOW),
                "ses_2");
    }

    private static SubagentEntity subagent(String id, String slug, String scope) {
        SubagentEntity e = new SubagentEntity();
        e.setId(id);
        e.setSlug(slug);
        e.setName("Researcher");
        e.setDescription("Helps research");
        e.setSystemPrompt("Be thorough.");
        e.setAllowedToolIds(List.of(BuiltinToolExecutor.KNOWLEDGE_SEARCH_TOOL_ID));
        e.setEnabled(true);
        e.setVisibilityScope(VisibilityScope.fromValue(scope));
        e.setVersion(1);
        e.setCreatedBy("u_admin");
        e.setCreatedAt(NOW);
        e.setUpdatedAt(NOW);
        return e;
    }

    @Test
    void listSubagents_andListAvailableTools_andListEnabledForUser() {
        assertThatThrownBy(() -> service.listSubagents(memberActor, 0, 10, null))
                .isInstanceOf(DomainException.class)
                .hasMessage("admin_required");

        SubagentEntity s1 = subagent("sub_1", "researcher", "company");
        when(subagentMapper.selectList(any())).thenReturn(List.of(s1));
        when(accessPolicyService.getUserSnapshot("u_admin"))
                .thenReturn(new UserAccessSnapshot("u_admin", UserRole.SUPER_ADMIN, true, Set.of(), Set.of(), Set.of(), Set.of()));
        when(accessPolicyService.listGrantsForResources(ResourceType.SUBAGENT, List.of("sub_1"))).thenReturn(java.util.Map.of());

        SubagentListResponse list = service.listSubagents(adminActor, 0, 10, true);
        assertThat(list.total()).isEqualTo(1);
        assertThat(list.items()).hasSize(1);

        // listAvailableTools with MCP tools
        McpServerEntity srv = new McpServerEntity();
        srv.setId("srv_1");
        srv.setName("HR MCP");
        srv.setVisibilityScope(VisibilityScope.COMPANY);
        when(mcpServerMapper.selectList(any())).thenReturn(List.of(srv));
        when(accessPolicyService.filterReadableTargets(eq("u_admin"), eq(ResourceType.MCP_SERVER), any()))
                .thenReturn(List.of(new ResourceAccessTarget(ResourceType.MCP_SERVER, "srv_1", VisibilityScope.COMPANY, null, null)));
        McpToolEntity tool = new McpToolEntity();
        tool.setId("tool_1");
        tool.setServerId("srv_1");
        tool.setFunctionName("hr_lookup");
        tool.setDescription("Lookup HR");
        tool.setRequiresApproval(true);
        when(mcpToolMapper.selectList(any())).thenReturn(List.of(tool));

        SubagentAvailableToolsResponse toolsResp = service.listAvailableTools(adminActor);
        assertThat(toolsResp.groups()).hasSize(2);

        // listEnabledSubagentsForUser
        when(accessPolicyService.filterReadableTargets(eq("u_mem"), eq(ResourceType.SUBAGENT), any()))
                .thenReturn(List.of(new ResourceAccessTarget(ResourceType.SUBAGENT, "sub_1", VisibilityScope.COMPANY, null, null)));
        assertThat(service.listEnabledSubagentsForUser("u_mem")).hasSize(1);
    }

    @Test
    void createUpdateEnableAndDeleteSubagent() {
        when(modelProfileMapper.selectById("prof_1")).thenReturn(new LlmModelProfileVersionEntity());
        McpToolEntity mcpTool = new McpToolEntity();
        mcpTool.setId("tool_mcp_1");
        when(mcpToolMapper.selectList(any())).thenReturn(List.of(mcpTool));
        when(accessPolicyService.resolveAndValidateVisibility(any(), eq(ResourceType.SUBAGENT), any(), any(), any(), eq(true), any(), eq(false)))
                .thenReturn(new ResolvedVisibilityConfig(
                        VisibilityScope.DEPARTMENT, "dept_1",
                        List.of(new VisibilityGrantInput(GrantTargetType.DEPARTMENT, "dept_1", true))));
        when(accessPolicyService.canCreateResource("u_admin", ResourceType.SUBAGENT, VisibilityScope.DEPARTMENT, "dept_1"))
                .thenReturn(true);
        when(subagentMapper.selectCount(any())).thenReturn(0L);
        when(accessPolicyService.replaceResourceGrants(eq(ResourceType.SUBAGENT), any(), any())).thenReturn(List.of());

        SubagentCreateRequest createReq = new SubagentCreateRequest(
                "research-agent",
                "Research Agent",
                "Does research",
                "You are a researcher.",
                "prof_1",
                List.of(BuiltinToolExecutor.KNOWLEDGE_SEARCH_TOOL_ID, "tool_mcp_1"),
                true,
                10,
                60,
                VisibilityScope.DEPARTMENT,
                "dept_1",
                null);
        SubagentResponse created = service.createSubagent(adminActor, createReq);
        assertThat(created.slug()).isEqualTo("research-agent");
        verify(subagentMapper).insert(any(SubagentEntity.class));

        // getSubagent
        SubagentEntity existing = subagent("sub_1", "research-agent", "department");
        existing.setOwnerDepartmentId("dept_1");
        when(subagentMapper.selectById("sub_1")).thenReturn(existing);
        when(accessPolicyService.listGrants(ResourceType.SUBAGENT, "sub_1")).thenReturn(List.of());
        assertThat(service.getSubagent(adminActor, "sub_1").id()).isEqualTo("sub_1");

        // updateSubagent: version invalid & conflict
        assertThatThrownBy(() -> service.updateSubagent(adminActor, "sub_1", new SubagentUpdateRequest(
                0, null, null, null, null, null, null, null, null, null, null, null)))
                .isInstanceOf(DomainException.class)
                .hasMessage("subagent_version_invalid");

        when(subagentMapper.selectByIdForUpdate("sub_1")).thenReturn(existing);
        assertThatThrownBy(() -> service.updateSubagent(adminActor, "sub_1", new SubagentUpdateRequest(
                99, null, null, null, null, null, null, null, null, null, null, null)))
                .isInstanceOf(DomainException.class)
                .hasMessage("subagent_version_conflict")
                .extracting(e -> ((DomainException) e).getStatus())
                .isEqualTo(HttpStatus.CONFLICT);

        // updateSubagent success -> switch to company scope deletes grants
        when(accessPolicyService.resolveAndValidateVisibility(any(), eq(ResourceType.SUBAGENT), any(), any(), any(), eq(false), any(), eq(true)))
                .thenReturn(new ResolvedVisibilityConfig(VisibilityScope.COMPANY, null, List.of()));
        SubagentResponse updated = service.updateSubagent(adminActor, "sub_1", new SubagentUpdateRequest(
                1, "research-v2", "New Name", "New Desc", "New Prompt", "", List.of(), 8, 90, VisibilityScope.COMPANY, null, null));
        assertThat(updated.slug()).isEqualTo("research-v2");
        assertThat(updated.version()).isEqualTo(2);
        verify(accessPolicyService).deleteResourceGrants(ResourceType.SUBAGENT, "sub_1");

        // setSubagentEnabled
        SubagentResponse disabled = service.setSubagentEnabled(adminActor, "sub_1", new SubagentEnabledRequest(false));
        assertThat(disabled.enabled()).isFalse();

        // deleteSubagent (active + idempotent already deleted)
        service.deleteSubagent(adminActor, "sub_1");
        assertThat(existing.getDeletedAt()).isNotNull();
        service.deleteSubagent(adminActor, "sub_1"); // idempotent no-op
    }

    @Test
    void validationHelpers_rejectInvalidValuesAndDbIntegrityViolation() {
        assertThatThrownBy(() -> SubagentService.validateSlug(null)).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> SubagentService.validateSlug("BAD SLUG")).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> SubagentService.validateName("  ")).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> SubagentService.validateDescription("bad\u0000desc")).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> SubagentService.validateSystemPrompt("")).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> SubagentService.validateMaxLlmRequests(0)).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> SubagentService.validateTimeoutSeconds(1)).isInstanceOf(DomainException.class);

        when(accessPolicyService.resolveAndValidateVisibility(any(), any(), any(), any(), any(), eq(true), any(), eq(false)))
                .thenReturn(new ResolvedVisibilityConfig(VisibilityScope.COMPANY, null, List.of()));
        when(accessPolicyService.canCreateResource(any(), any(), any(), any())).thenReturn(true);
        when(subagentMapper.selectCount(any())).thenReturn(0L);
        when(subagentMapper.insert(any(SubagentEntity.class))).thenThrow(new DataIntegrityViolationException("dup"));

        SubagentCreateRequest req = new SubagentCreateRequest(
                "valid-slug", "Name", "Desc", "Prompt", null, List.of(), true, null, null, VisibilityScope.COMPANY, null, null);
        assertThatThrownBy(() -> service.createSubagent(adminActor, req))
                .isInstanceOf(DomainException.class)
                .hasMessage("subagent_slug_conflict");
    }
}
