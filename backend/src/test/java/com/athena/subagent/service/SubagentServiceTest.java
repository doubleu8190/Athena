package com.athena.subagent.service;

import static com.athena.subagent.SubagentPostgresTestSupport.DEFAULT_NOW;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.access.enums.VisibilityScope;
import com.athena.common.BuiltinToolIds;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.subagent.SubagentPostgresTestSupport;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.model.SubagentModels;
import com.athena.subagent.model.SubagentModels.SubagentAvailableToolsResponse;
import com.athena.subagent.model.SubagentModels.SubagentCreateRequest;
import com.athena.subagent.model.SubagentModels.SubagentResponse;
import com.athena.subagent.model.SubagentModels.SubagentUpdateRequest;
import com.athena.web.DomainException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class SubagentServiceTest {

    @Test
    void rejectsReservedAndInvalidSlugs() {
        DomainException reserved =
                assertThrows(DomainException.class, () -> SubagentService.validateSlug("default"));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, reserved.getStatus());
        assertEquals("subagent_slug_reserved", reserved.getCode());

        DomainException invalid =
                assertThrows(DomainException.class, () -> SubagentService.validateSlug("BAD SLUG"));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, invalid.getStatus());
        assertEquals("subagent_slug_invalid", invalid.getCode());
    }

    @Test
    void rejectsDispatchSubagentsInAllowedToolIds() {
        DomainException ex =
                assertThrows(
                        DomainException.class,
                        () ->
                                SubagentValidator.normalizeAndValidateAllowedTools(
                                        List.of(SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID)));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, ex.getStatus());
        assertEquals("subagent_tool_forbidden", ex.getCode());

        DomainException byFuncName =
                assertThrows(
                        DomainException.class,
                        () ->
                                SubagentValidator.normalizeAndValidateAllowedTools(
                                        List.of(SubagentModels.DISPATCH_SUBAGENTS_FUNCTION_NAME)));
        assertEquals("subagent_tool_forbidden", byFuncName.getCode());
    }

    @Test
    void builtinAvailableToolsNeverIncludesDispatchSubagents() {
        boolean containsDispatch =
                SubagentValidator.BUILTIN_AVAILABLE_TOOLS.stream()
                        .anyMatch(
                                item ->
                                        SubagentModels.FORBIDDEN_TOOL_IDS.contains(item.toolId())
                                                || SubagentModels.FORBIDDEN_TOOL_IDS.contains(
                                                        item.name()));
        assertFalse(containsDispatch);
        assertTrue(SubagentValidator.BUILTIN_TOOL_IDS.contains(BuiltinToolIds.KNOWLEDGE_SEARCH_TOOL_ID));
    }

    @Test
    void createSubagentPersistsValidConfigAndRejectsSlugConflict() throws Exception {
        SubagentPostgresTestSupport.withIsolatedSchema(
                "subagent_create",
                ctx -> {
                    SubagentPostgresTestSupport.seedUser(
                            ctx.jdbc(),
                            "usr_admin",
                            "admin@athena.local",
                            UserRole.SUPER_ADMIN,
                            DEFAULT_NOW);
                    AuthContext adminAuth =
                            SubagentPostgresTestSupport.authContext(
                                    "usr_admin", "admin@athena.local", UserRole.SUPER_ADMIN);

                    SubagentCreateRequest req =
                            new SubagentCreateRequest(
                                    "code-reviewer",
                                    "代码审查助手",
                                    "审查 Java 代码质量",
                                    "请严格检查并发与边界条件。",
                                    null,
                                    List.of(BuiltinToolIds.KNOWLEDGE_SEARCH_TOOL_ID),
                                    true,
                                    10,
                                    120,
                                    VisibilityScope.COMPANY,
                                    null,
                                    null);
                    SubagentResponse created = ctx.subagentService().createSubagent(adminAuth, req);
                    assertEquals("code-reviewer", created.slug());
                    assertEquals(1, created.version());
                    assertEquals(
                            List.of(BuiltinToolIds.KNOWLEDGE_SEARCH_TOOL_ID),
                            created.allowedToolIds());

                    SubagentEntity persisted = ctx.subagentMapper().selectById(created.id());
                    assertEquals("code-reviewer", persisted.getSlug());
                    assertEquals(1, persisted.getVersion());

                    DomainException conflict =
                            assertThrows(
                                    DomainException.class,
                                    () -> ctx.subagentService().createSubagent(adminAuth, req));
                    assertEquals(HttpStatus.CONFLICT, conflict.getStatus());
                    assertEquals("subagent_slug_conflict", conflict.getCode());
                });
    }

    @Test
    void updateSubagentRejectsVersionConflictAndPreservesRow() throws Exception {
        SubagentPostgresTestSupport.withIsolatedSchema(
                "subagent_version",
                ctx -> {
                    SubagentPostgresTestSupport.seedUser(
                            ctx.jdbc(),
                            "usr_admin",
                            "admin@athena.local",
                            UserRole.SUPER_ADMIN,
                            DEFAULT_NOW);
                    AuthContext adminAuth =
                            SubagentPostgresTestSupport.authContext(
                                    "usr_admin", "admin@athena.local", UserRole.SUPER_ADMIN);

                    SubagentResponse created =
                            ctx.subagentService()
                                    .createSubagent(
                                            adminAuth,
                                            new SubagentCreateRequest(
                                                    "code-reviewer",
                                                    "代码审查助手",
                                                    "审查 Java 代码质量",
                                                    "请严格检查并发与边界条件。",
                                                    null,
                                                    List.of(),
                                                    true,
                                                    null,
                                                    null,
                                                    VisibilityScope.COMPANY,
                                                    null,
                                                    null));

                    SubagentUpdateRequest staleReq =
                            new SubagentUpdateRequest(
                                    99, null, "新名称", null, null, null, null, null, null, null,
                                    null, null);
                    DomainException ex =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.subagentService()
                                                    .updateSubagent(
                                                            adminAuth, created.id(), staleReq));
                    assertEquals(HttpStatus.CONFLICT, ex.getStatus());
                    assertEquals("subagent_version_conflict", ex.getCode());

                    SubagentEntity unchanged = ctx.subagentMapper().selectById(created.id());
                    assertEquals("代码审查助手", unchanged.getName());
                    assertEquals(1, unchanged.getVersion());
                });
    }

    @Test
    void availableToolsIncludesOnlyEnabledReadableMcpServers() throws Exception {
        SubagentPostgresTestSupport.withIsolatedSchema(
                "subagent_tools",
                ctx -> {
                    SubagentPostgresTestSupport.seedUser(
                            ctx.jdbc(),
                            "usr_admin",
                            "admin@athena.local",
                            UserRole.SUPER_ADMIN,
                            DEFAULT_NOW);
                    SubagentPostgresTestSupport.seedMcpServer(
                            ctx.jdbc(),
                            "srv_enabled",
                            "HR MCP",
                            true,
                            VisibilityScope.COMPANY,
                            null,
                            DEFAULT_NOW);
                    SubagentPostgresTestSupport.seedMcpServer(
                            ctx.jdbc(),
                            "srv_disabled",
                            "Disabled MCP",
                            false,
                            VisibilityScope.COMPANY,
                            null,
                            DEFAULT_NOW);
                    SubagentPostgresTestSupport.seedMcpTool(
                            ctx.jdbc(),
                            "tool_hr_1",
                            "srv_enabled",
                            "hr_lookup",
                            "Lookup HR",
                            true,
                            DEFAULT_NOW);
                    SubagentPostgresTestSupport.seedMcpTool(
                            ctx.jdbc(),
                            "tool_disabled_1",
                            "srv_disabled",
                            "disabled_lookup",
                            "Should not appear",
                            false,
                            DEFAULT_NOW);

                    AuthContext adminAuth =
                            SubagentPostgresTestSupport.authContext(
                                    "usr_admin", "admin@athena.local", UserRole.SUPER_ADMIN);
                    SubagentAvailableToolsResponse tools =
                            ctx.subagentService().listAvailableTools(adminAuth);
                    assertEquals(2, tools.groups().size());
                    assertEquals("builtin", tools.groups().get(0).groupKey());
                    assertEquals("mcp", tools.groups().get(1).groupKey());
                    assertEquals(1, tools.groups().get(1).items().size());
                    assertEquals("tool_hr_1", tools.groups().get(1).items().get(0).toolId());
                    assertEquals("HR MCP", tools.groups().get(1).items().get(0).serverName());
                    assertTrue(tools.groups().get(1).items().get(0).requiresApproval());
                });
    }
}
