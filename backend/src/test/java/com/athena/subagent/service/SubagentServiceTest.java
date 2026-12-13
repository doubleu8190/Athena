package com.athena.subagent.service;



import com.athena.security.enums.UserStatus;
import com.athena.security.enums.AuthProvider;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.access.model.AccessModels.ResolvedVisibilityConfig;
import com.athena.access.service.AccessPolicyService;
import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.llm.mapper.LlmModelProfileVersionMapper;
import com.athena.mcp.mapper.McpServerMapper;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.security.enums.UserRole;
import com.athena.subagent.model.SubagentModels.SubagentAvailableToolsResponse;
import com.athena.subagent.model.SubagentModels.SubagentCreateRequest;
import com.athena.subagent.model.SubagentModels.SubagentResponse;
import com.athena.subagent.model.SubagentModels.SubagentUpdateRequest;
import com.athena.web.DomainException;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.mapper.SubagentMapper;
import com.athena.subagent.model.SubagentModels;

class SubagentServiceTest {

    private SubagentMapper subagentMapper;
    private McpServerMapper mcpServerMapper;
    private McpToolMapper mcpToolMapper;
    private LlmModelProfileVersionMapper modelProfileMapper;
    private AccessPolicyService accessPolicyService;
    private SubagentService service;
    private AuthContext adminAuth;

    @BeforeEach
    void setUp() {
        subagentMapper = mock(SubagentMapper.class);
        mcpServerMapper = mock(McpServerMapper.class);
        mcpToolMapper = mock(McpToolMapper.class);
        modelProfileMapper = mock(LlmModelProfileVersionMapper.class);
        accessPolicyService = mock(AccessPolicyService.class);
        service =
                new SubagentService(
                        subagentMapper,
                        mcpServerMapper,
                        mcpToolMapper,
                        modelProfileMapper,
                        accessPolicyService);
        java.time.Instant now = java.time.Instant.parse("2026-06-01T00:00:00Z");
        adminAuth =
                new AuthContext(
                        new AuthUser(
                                "usr_admin",
                                "admin@athena.local",
                                "超管",
                                UserStatus.ACTIVE,
                                UserRole.SUPER_ADMIN,
                                AuthProvider.LOCAL,
                                null,
                                null,
                                now,
                                now),
                        "sess_1");
    }

    @Test
    void rejectsReservedSubagentSlugs() {
        SubagentCreateRequest req =
                new SubagentCreateRequest(
                        "default",
                        "默认助手",
                        "描述",
                        "系统提示词",
                        null,
                        List.of(),
                        true,
                        null,
                        null,
                        VisibilityScope.COMPANY,
                        null,
                        null);
        DomainException ex =
                assertThrows(
                        DomainException.class, () -> service.createSubagent(adminAuth, req));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, ex.getStatus());
        assertEquals("subagent_slug_reserved", ex.getCode());
    }

    @Test
    void rejectsDispatchSubagentsInAllowedToolIds() {
        SubagentCreateRequest req =
                new SubagentCreateRequest(
                        "finance-helper",
                        "财务助手",
                        "辅助财务对账",
                        "你是财务专家",
                        null,
                        List.of("builtin_dispatch_subagents"),
                        true,
                        null,
                        null,
                        VisibilityScope.COMPANY,
                        null,
                        null);
        DomainException ex =
                assertThrows(
                        DomainException.class, () -> service.createSubagent(adminAuth, req));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, ex.getStatus());
        assertEquals("subagent_tool_forbidden", ex.getCode());
    }

    @Test
    void updateSubagentRejectsVersionConflict() {
        SubagentEntity existing = new SubagentEntity();
        existing.setId("sub_1");
        existing.setSlug("code-reviewer");
        existing.setVisibilityScope(VisibilityScope.COMPANY);
        existing.setVersion(5);
        when(subagentMapper.selectByIdForUpdate("sub_1")).thenReturn(existing);

        SubagentUpdateRequest req =
                new SubagentUpdateRequest(
                        4, null, "新名称", null, null, null, null, null, null, null, null, null);
        DomainException ex =
                assertThrows(
                        DomainException.class,
                        () -> service.updateSubagent(adminAuth, "sub_1", req));
        assertEquals(HttpStatus.CONFLICT, ex.getStatus());
        assertEquals("subagent_version_conflict", ex.getCode());
        verify(subagentMapper, never()).updateById(any(SubagentEntity.class));
    }

    @Test
    void availableToolsNeverIncludesDispatchSubagents() {
        when(mcpServerMapper.selectList(any())).thenReturn(List.of());
        SubagentAvailableToolsResponse tools = service.listAvailableTools(adminAuth);
        boolean containsDispatch =
                tools.groups().stream()
                        .flatMap(g -> g.items().stream())
                        .anyMatch(
                                item ->
                                        SubagentModels.FORBIDDEN_TOOL_IDS.contains(item.toolId())
                                                || SubagentModels.FORBIDDEN_TOOL_IDS.contains(
                                                        item.name()));
        assertFalse(containsDispatch);
    }

    @Test
    void createSubagentPersistsValidConfig() {
        when(accessPolicyService.resolveAndValidateVisibility(
                        eq("usr_admin"),
                        eq(ResourceType.SUBAGENT),
                        eq(VisibilityScope.COMPANY),
                        any(),
                        any(),
                        eq(true),
                        any(),
                        eq(false)))
                .thenReturn(new ResolvedVisibilityConfig(VisibilityScope.COMPANY, null, null));
        when(accessPolicyService.canCreateResource(
                        "usr_admin", ResourceType.SUBAGENT, VisibilityScope.COMPANY, null))
                .thenReturn(true);
        when(subagentMapper.selectCount(any())).thenReturn(0L);

        SubagentCreateRequest req =
                new SubagentCreateRequest(
                        "code-reviewer",
                        "代码审查助手",
                        "审查 Java 代码质量",
                        "请严格检查并发与边界条件。",
                        null,
                        List.of("builtin_knowledge_search"),
                        true,
                        10,
                        120,
                        VisibilityScope.COMPANY,
                        null,
                        null);
        SubagentResponse created = service.createSubagent(adminAuth, req);
        assertEquals("code-reviewer", created.slug());
        assertEquals(1, created.version());
        verify(subagentMapper).insert(any(SubagentEntity.class));
    }
}
