package com.athena.subagent.service;

import static com.athena.subagent.SubagentPostgresTestSupport.DEFAULT_NOW;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.access.enums.VisibilityScope;
import com.athena.common.BuiltinToolIds;
import com.athena.common.PatchField;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.subagent.SubagentPostgresTestSupport;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.enums.SubagentExecutionMode;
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
                                SubagentService.normalizeAndValidateAllowedTools(
                                        List.of(SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID)));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, ex.getStatus());
        assertEquals("subagent_tool_forbidden", ex.getCode());

        DomainException byFuncName =
                assertThrows(
                        DomainException.class,
                        () ->
                                SubagentService.normalizeAndValidateAllowedTools(
                                        List.of(SubagentModels.DISPATCH_SUBAGENTS_FUNCTION_NAME)));
        assertEquals("subagent_tool_forbidden", byFuncName.getCode());
    }

    @Test
    void defaultSubagentBuiltinToolsNeverIncludesDispatchSubagents() {
        boolean containsDispatch =
                BuiltinToolIds.SUBAGENT_DEFAULT_TOOL_IDS.stream()
                        .anyMatch(SubagentModels.FORBIDDEN_TOOL_IDS::contains);
        assertFalse(containsDispatch);
        assertFalse(BuiltinToolIds.isDefaultSubagentTool(BuiltinToolIds.KNOWLEDGE_SEARCH_TOOL_ID));
        assertTrue(BuiltinToolIds.isDefaultSubagentTool(BuiltinToolIds.SANDBOX_EXECUTE_TOOL_ID));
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
                                    List.of(BuiltinToolIds.MEMORY_SEARCH_TOOL_ID),
                                    true,
                                    10,
                                    120,
                                    VisibilityScope.COMPANY,
                                    null,
                                    null,
                                    SubagentExecutionMode.REACT,
                                    null,
                                    null);
                    SubagentResponse created = ctx.subagentService().createSubagent(adminAuth, req);
                    assertEquals("code-reviewer", created.slug());
                    assertEquals(1, created.version());
                    assertEquals(List.of(), created.allowedToolIds());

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
                                                    null,
                                                    SubagentExecutionMode.REACT,
                                                    null,
                                                    null));

                    SubagentUpdateRequest staleReq =
                            new SubagentUpdateRequest(
                                    99,
                                    null,
                                    "新名称",
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    PatchField.absent(),
                                    PatchField.absent());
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
                    assertEquals(1, tools.groups().size());
                    assertEquals("mcp", tools.groups().get(0).groupKey());
                    assertEquals(1, tools.groups().get(0).items().size());
                    assertEquals("tool_hr_1", tools.groups().get(0).items().get(0).toolId());
                    assertEquals("HR MCP", tools.groups().get(0).items().get(0).serverName());
                    assertTrue(tools.groups().get(0).items().get(0).requiresApproval());
                });
    }

    @Test
    void declarativeGraphBindingValidationAndBuiltinDeleteForbidden() throws Exception {
        SubagentPostgresTestSupport.withIsolatedSchema(
                "subagent_builtin_rag",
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

                    DomainException missingGraph =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.subagentService()
                                                    .createSubagent(
                                                            adminAuth,
                                                            new SubagentCreateRequest(
                                                                    "rag_missing_ref",
                                                                    "RAG Missing Ref",
                                                                    "desc",
                                                                    "",
                                                                    null,
                                                                    List.of(),
                                                                    true,
                                                                    10,
                                                                    120,
                                                                    VisibilityScope.COMPANY,
                                                                    null,
                                                                    List.of(),
                                                                    SubagentExecutionMode
                                                                            .DECLARATIVE_GRAPH,
                                                                    null,
                                                                    null)));
                    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, missingGraph.getStatus());
                    assertEquals("subagent_graph_ref_required", missingGraph.getCode());

                    ctx.subagentService()
                            .ensureBuiltInDeclarativeSubagent(
                                    new SubagentModels.BuiltInDeclarativeSubagentSpec(
                                            "subagent_builtin_rag_1",
                                            "knowledge_rag_test",
                                            "Built-in RAG",
                                            "Built-in declarative RAG subagent",
                                            "rag_corrective_default",
                                            10,
                                            180));

                    DomainException deleteBuiltin =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.subagentService()
                                                    .deleteSubagent(
                                                            adminAuth, "subagent_builtin_rag_1"));
                    assertEquals(HttpStatus.CONFLICT, deleteBuiltin.getStatus());
                    assertEquals("subagent_builtin_delete_forbidden", deleteBuiltin.getCode());

                    DomainException missingTargetGraph =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.subagentService()
                                                    .createSubagent(
                                                            adminAuth,
                                                            new SubagentCreateRequest(
                                                                    "rag_unknown_graph",
                                                                    "RAG Unknown Graph",
                                                                    "desc",
                                                                    "",
                                                                    null,
                                                                    List.of(),
                                                                    true,
                                                                    10,
                                                                    120,
                                                                    VisibilityScope.COMPANY,
                                                                    null,
                                                                    List.of(),
                                                                    SubagentExecutionMode
                                                                            .DECLARATIVE_GRAPH,
                                                                    "non_existent_graph",
                                                                    null)));
                    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, missingTargetGraph.getStatus());
                    assertEquals("subagent_graph_not_found", missingTargetGraph.getCode());

                    DomainException switchBackEmptyPrompt =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.subagentService()
                                                    .updateSubagent(
                                                            adminAuth,
                                                            "subagent_builtin_rag_1",
                                                            new SubagentUpdateRequest(
                                                                    1,
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    SubagentExecutionMode.REACT,
                                                                    PatchField.absent(),
                                                                    PatchField.absent())));
                    assertEquals(
                            HttpStatus.UNPROCESSABLE_ENTITY, switchBackEmptyPrompt.getStatus());
                    assertEquals("subagent_system_prompt_invalid", switchBackEmptyPrompt.getCode());
                });
    }

    @Test
    void updateSubagentSupportsPatchFieldThreeStateForGraphVersionId() throws Exception {
        SubagentPostgresTestSupport.withIsolatedSchema(
                "subagent_patch_graph",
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
                                                    "rag-pinned",
                                                    "RAG Pinned",
                                                    "Pinned version",
                                                    "",
                                                    null,
                                                    List.of(),
                                                    true,
                                                    10,
                                                    120,
                                                    VisibilityScope.COMPANY,
                                                    null,
                                                    List.of(),
                                                    SubagentExecutionMode.DECLARATIVE_GRAPH,
                                                    "rag_corrective_default",
                                                    "gver_rag_corrective_default_v1"));
                    assertEquals("gver_rag_corrective_default_v1", created.graphVersionId());

                    com.fasterxml.jackson.databind.ObjectMapper mapper =
                            com.athena.config.JacksonConfig.sharedJsonMapper();
                    SubagentUpdateRequest absentPatch =
                            mapper.readValue(
                                    "{\"version\":1,\"name\":\"RAG Pinned Updated\"}",
                                    SubagentUpdateRequest.class);
                    SubagentResponse afterAbsent =
                            ctx.subagentService()
                                    .updateSubagent(adminAuth, created.id(), absentPatch);
                    assertEquals("gver_rag_corrective_default_v1", afterAbsent.graphVersionId());

                    SubagentUpdateRequest clearPatch =
                            mapper.readValue(
                                    "{\"version\":2,\"graph_version_id\":null}",
                                    SubagentUpdateRequest.class);
                    SubagentResponse afterClear =
                            ctx.subagentService()
                                    .updateSubagent(adminAuth, created.id(), clearPatch);
                    assertEquals(null, afterClear.graphVersionId());
                    assertEquals("rag_corrective_default", afterClear.graphSlug());
                    SubagentEntity reloaded = ctx.subagentMapper().selectById(created.id());
                    assertEquals(null, reloaded.getGraphVersionId());
                });
    }

    @Test
    void rejectsBuiltinSlugMutationAndGraphRefMismatchAndAllowsOmittedDeclarativePrompt()
            throws Exception {
        SubagentPostgresTestSupport.withIsolatedSchema(
                "subagent_guards_and_bootstrap",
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

                    // P0-8: BuiltInRagGraphBootstrap 首次写入与重复执行幂等性
                    var bootstrap =
                            new com.athena.knowledge.nodes.BuiltInRagGraphBootstrap(
                                    ctx.graphBootstrapService(),
                                    ctx.subagentService(),
                                    com.athena.config.TestProperties.ragExecution());
                    bootstrap.syncBuiltInRagGraphAndSubagent();
                    bootstrap.syncBuiltInRagGraphAndSubagent();
                    SubagentEntity builtin =
                            ctx.subagentMapper()
                                    .selectById(
                                            com.athena.knowledge.nodes.BuiltInRagGraphBootstrap
                                                    .RAG_SUBAGENT_ID);
                    assertEquals(SubagentModels.BUILTIN_RAG_SUBAGENT_SLUG, builtin.getSlug());
                    assertTrue(Boolean.TRUE.equals(builtin.getIsBuiltin()));

                    // P1-3: 禁止修改内置子智能体 slug
                    DomainException slugImmutable =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.subagentService()
                                                    .updateSubagent(
                                                            adminAuth,
                                                            builtin.getId(),
                                                            new SubagentUpdateRequest(
                                                                    builtin.getVersion(),
                                                                    "renamed-rag",
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    PatchField.absent(),
                                                                    PatchField.absent())));
                    assertEquals(HttpStatus.CONFLICT, slugImmutable.getStatus());
                    assertEquals("subagent_builtin_slug_immutable", slugImmutable.getCode());

                    // P2-1: graph_version_id 与 graph_slug 不匹配返回 422
                    DomainException refMismatch =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.subagentService()
                                                    .createSubagent(
                                                            adminAuth,
                                                            new SubagentCreateRequest(
                                                                    "rag-mismatch",
                                                                    "RAG Mismatch",
                                                                    "Mismatch test",
                                                                    "",
                                                                    null,
                                                                    List.of(),
                                                                    true,
                                                                    10,
                                                                    120,
                                                                    VisibilityScope.COMPANY,
                                                                    null,
                                                                    List.of(),
                                                                    SubagentExecutionMode
                                                                            .DECLARATIVE_GRAPH,
                                                                    "other_graph_slug",
                                                                    "gver_rag_corrective_default_v1")));
                    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, refMismatch.getStatus());
                    assertEquals("subagent_graph_ref_mismatch", refMismatch.getCode());

                    // P1-1: 通过 MockMvc 创建 DECLARATIVE_GRAPH 子智能体时省略 system_prompt 可成功
                    var mvc = SubagentPostgresTestSupport.buildMockMvc(ctx.subagentController());
                    mvc.perform(
                                    org.springframework.test.web.servlet.request
                                            .MockMvcRequestBuilders.post("/api/v1/admin/subagents")
                                            .requestAttr(
                                                    com.athena.security.filter.AuthPrecheckFilter
                                                            .PRE_AUTH_CONTEXT_ATTR,
                                                    adminAuth)
                                            .contentType(
                                                    org.springframework.http.MediaType
                                                            .APPLICATION_JSON)
                                            .content(
                                                    """
                                                    {
                                                      "slug": "rag-no-prompt",
                                                      "name": "RAG No Prompt",
                                                      "description": "Allow omitted prompt",
                                                      "execution_mode": "DECLARATIVE_GRAPH",
                                                      "graph_slug": "rag_corrective_default"
                                                    }
                                                    """))
                            .andExpect(
                                    org.springframework.test.web.servlet.result
                                            .MockMvcResultMatchers.status()
                                            .isCreated())
                            .andExpect(
                                    org.springframework.test.web.servlet.result
                                            .MockMvcResultMatchers.jsonPath("$.system_prompt")
                                            .value(""));

                    // P0-7: SubagentToolProvider 在 knowledgeBaseIds=[] 时过滤 knowledge_rag
                    var toolProvider =
                            new com.athena.tool.runtime.SubagentToolProvider(
                                    ctx.subagentService(),
                                    new com.athena.tool.runtime.ToolArgumentsValidator());
                    var disabledKbRun =
                            new com.athena.tool.runtime.ToolRunView(
                                    "usr_admin",
                                    "sess_1",
                                    0,
                                    java.util.Set.of(),
                                    java.util.Set.of(),
                                    List.of(),
                                    List.of(),
                                    com.athena.common.policy.CapabilityPolicy.defaults());
                    var disabledTools =
                            toolProvider.listTools(
                                    disabledKbRun, com.athena.tool.runtime.ToolOptions.DEFAULT);
                    assertEquals(1, disabledTools.size());
                    String disabledDesc = disabledTools.getFirst().definition().description();
                    assertFalse(disabledDesc.contains(SubagentModels.BUILTIN_RAG_SUBAGENT_SLUG));
                    assertTrue(disabledDesc.contains("rag-no-prompt"));

                    var enabledKbRun =
                            new com.athena.tool.runtime.ToolRunView(
                                    "usr_admin",
                                    "sess_1",
                                    0,
                                    java.util.Set.of(),
                                    java.util.Set.of(),
                                    List.of(),
                                    null,
                                    com.athena.common.policy.CapabilityPolicy.defaults());
                    var enabledTools =
                            toolProvider.listTools(
                                    enabledKbRun, com.athena.tool.runtime.ToolOptions.DEFAULT);
                    assertEquals(1, enabledTools.size());
                    String enabledDesc = enabledTools.getFirst().definition().description();
                    assertTrue(enabledDesc.contains(SubagentModels.BUILTIN_RAG_SUBAGENT_SLUG));
                    assertTrue(enabledDesc.contains("rag-no-prompt"));

                    // P2-2: REACT 模式下传入超长 graph_slug/graph_version_id 自动置空且不触发 503
                    String overlongSlug = "g".repeat(200);
                    String overlongVersion = "v".repeat(120);
                    mvc.perform(
                                    org.springframework.test.web.servlet.request
                                            .MockMvcRequestBuilders.post("/api/v1/admin/subagents")
                                            .requestAttr(
                                                    com.athena.security.filter.AuthPrecheckFilter
                                                            .PRE_AUTH_CONTEXT_ATTR,
                                                    adminAuth)
                                            .contentType(
                                                    org.springframework.http.MediaType
                                                            .APPLICATION_JSON)
                                            .content(
                                                    """
                                                    {
                                                      "slug": "react-clears-graph",
                                                      "name": "React Clears Graph",
                                                      "description": "Clears graph refs in REACT mode",
                                                      "system_prompt": "You are a helpful assistant.",
                                                      "execution_mode": "REACT",
                                                      "graph_slug": "%s",
                                                      "graph_version_id": "%s"
                                                    }
                                                    """
                                                            .formatted(
                                                                    overlongSlug, overlongVersion)))
                            .andExpect(
                                    org.springframework.test.web.servlet.result
                                            .MockMvcResultMatchers.status()
                                            .isCreated())
                            .andExpect(
                                    org.springframework.test.web.servlet.result
                                            .MockMvcResultMatchers.jsonPath("$.graph_slug")
                                            .value(org.hamcrest.Matchers.nullValue()))
                            .andExpect(
                                    org.springframework.test.web.servlet.result
                                            .MockMvcResultMatchers.jsonPath("$.graph_version_id")
                                            .value(org.hamcrest.Matchers.nullValue()));
                });
    }
}
