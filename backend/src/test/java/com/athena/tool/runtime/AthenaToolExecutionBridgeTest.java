package com.athena.tool.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.access.enums.VisibilityScope;
import com.athena.common.enums.ToolSideEffectLevel;
import com.athena.file.model.FileModels.SessionFileResponse;
import com.athena.mcp.entity.McpServerEntity;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.enums.McpTransport;
import com.athena.mcp.model.McpModels.StdioConfig;
import com.athena.llm.client.LlmToolDefinition;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunSnapshotEntity;
import com.athena.run.model.RunSnapshotModels.RunToolSnapshot;
import com.athena.run.worker.RunEntityToolRunResolver;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.skill.model.SkillModels.AdminSkillMarkdownCreateRequest;
import com.athena.skill.model.SkillModels.SkillAdminDetailsResponse;
import com.athena.skill.model.SkillModels.SkillConfigurationRequest;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.tool.ToolIntegrationTestSupport;
import com.athena.tool.ToolIntegrationTestSupport.FullToolContext;
import com.athena.tool.runtime.ToolExecutionBridge.PreparedToolCall;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionContext;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.tool.runtime.ToolExecutionBridge.ToolInterceptTarget;
import com.athena.tool.runtime.ToolExecutionBridge.ToolInterceptor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

class AthenaToolExecutionBridgeTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static McpServerEntity seedStdioServer(
            FullToolContext env,
            String id,
            VisibilityScope scope,
            String ownerDeptId,
            boolean enabled,
            List<String> shArgs) {
        Instant now = env.clock().instant();
        McpServerEntity srv = new McpServerEntity();
        srv.setId(id);
        srv.setName("MCP " + id);
        srv.setTransport(McpTransport.STDIO);
        srv.setConfig(new StdioConfig("/bin/sh", shArgs, null));
        srv.setVisibilityScope(scope);
        srv.setOwnerDepartmentId(ownerDeptId);
        srv.setEnabled(enabled);
        srv.setCreatedBy("usr_1");
        srv.setCreatedAt(now);
        srv.setUpdatedAt(now);
        env.mcpServerMapper().insert(srv);
        return srv;
    }

    private static McpToolEntity seedMcpTool(
            FullToolContext env,
            String id,
            String serverId,
            String remoteName,
            String functionName,
            String description,
            boolean requiresApproval,
            ToolSideEffectLevel sideEffectLevel,
            Map<String, Object> inputSchema,
            Map<String, String> resultLabels) {
        Instant now = env.clock().instant();
        McpToolEntity tool = new McpToolEntity();
        tool.setId(id);
        tool.setServerId(serverId);
        tool.setRemoteName(remoteName);
        tool.setFunctionName(functionName);
        tool.setDescription(description);
        tool.setRequiresApproval(requiresApproval);
        tool.setSideEffectLevel(sideEffectLevel);
        tool.setInputSchema(inputSchema != null ? inputSchema : Map.of("type", "object", "properties", Map.of()));
        tool.setOutputSchema(Map.of("type", "object", "properties", Map.of()));
        tool.setApprovalSummaryTemplate("调用 " + remoteName);
        tool.setResultSummaryTemplate("执行完成");
        tool.setCreatedAt(now);
        env.mcpToolMapper().insert(tool);
        return tool;
    }

    private static SubagentEntity seedSubagent(
            FullToolContext env, String id, String slug, String name, String description) {
        Instant now = env.clock().instant();
        SubagentEntity sub = new SubagentEntity();
        sub.setId(id);
        sub.setSlug(slug);
        sub.setName(name);
        sub.setDescription(description);
        sub.setSystemPrompt("You are " + name);
        sub.setAllowedToolIds(List.of("builtin_knowledge_search"));
        sub.setEnabled(true);
        sub.setVisibilityScope(VisibilityScope.COMPANY);
        sub.setMaxLlmRequests(4);
        sub.setTimeoutSeconds(60);
        sub.setVersion(1);
        sub.setCreatedBy("usr_1");
        sub.setCreatedAt(now);
        sub.setUpdatedAt(now);
        env.subagentMapper().insert(sub);
        return sub;
    }

    private static SkillAdminDetailsResponse importAndEnablePackageSkill(
            FullToolContext env,
            AuthContext admin,
            String idempotencyKey,
            boolean scriptRequiresApproval,
            Map<String, String> zipEntries)
            throws Exception {
        byte[] zip = ToolIntegrationTestSupport.buildZip(zipEntries);
        SkillAdminDetailsResponse imported =
                env.skillService()
                        .importPackage(admin, zip, idempotencyKey, "v1", "company", null, List.of());
        return env.skillService()
                .configureSkill(
                        admin,
                        imported.id(),
                        new SkillConfigurationRequest(
                                imported.version(),
                                imported.currentVersionId(),
                                true,
                                scriptRequiresApproval,
                                null,
                                false,
                                null));
    }

    @Test
    void listsBuiltinMcpSkillsAndSubagentsFilteredByPermissions() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPgAndMinio(
                "tool_br_list",
                props -> props.security().identityBoundParams(Map.of()),
                env -> {
                    Instant now = env.clock().instant();
                    AuthContext admin =
                            ToolIntegrationTestSupport.seedUserWithSession(
                                    env.jdbc(), "usr_1", "ses_1", UserRole.SUPER_ADMIN, "E001", now);

                    seedStdioServer(
                            env,
                            "srv_1",
                            VisibilityScope.COMPANY,
                            null,
                            true,
                            ToolIntegrationTestSupport.stdioMcpCallArgs(
                                    "{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],\"structuredContent\":{}}"));
                    seedMcpTool(
                            env,
                            "tool_1",
                            "srv_1",
                            "query_customer",
                            "mcp__crm_query_customer",
                            "查询客户",
                            true,
                            ToolSideEffectLevel.READ_ONLY,
                            Map.of("type", "object", "properties", Map.of()),
                            null);

                    env.skillService()
                            .createAdminMarkdown(
                                    admin,
                                    new AdminSkillMarkdownCreateRequest(
                                            "周报规范",
                                            "周报编写指引",
                                            "# 周报规范",
                                            VisibilityScope.COMPANY,
                                            null,
                                            null,
                                            "weekly-report",
                                            true,
                                            false,
                                            null),
                                    "idem_list_md");

                    seedSubagent(env, "sub_1", "reviewer", "代码审查", "负责代码审查");

                    ToolRunView runView =
                            new ToolRunView("usr_1", "sess_1", 0, Set.of(), Set.of(), List.of(), null, null);
                    List<LlmToolDefinition> tools =
                            env.bridge().listToolsForRun(runView, ToolOptions.DEFAULT);
                    List<String> names =
                            tools.stream()
                                    .map(LlmToolDefinition::name)
                                    .toList();

                    assertTrue(names.contains("memory_save"));
                    assertTrue(names.contains("mcp__crm_query_customer"));
                    assertFalse(names.contains("skill_load"));
                    assertFalse(names.contains("knowledge_search"));
                    assertTrue(names.contains("request_user_input"));
                    assertTrue(names.contains("dispatch_subagents"));

                    PreparedToolCall builtinIns =
                            env.bridge()
                                    .prepareToolCall(
                                            runView,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "c_meta_b",
                                                    "memory_save",
                                                    "{\"content\":\"偏好简洁回复\"}",
                                                    null,
                                                    ToolOptions.DEFAULT));
                    assertFalse(builtinIns.requiresApproval());
                    assertTrue(builtinIns.isValid());
                    assertEquals("builtin_memory_save", builtinIns.toolId());
                    assertEquals("builtin", builtinIns.toolKind());

                    PreparedToolCall mcpIns =
                            env.bridge()
                                    .prepareToolCall(
                                            runView,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "c_meta_m",
                                                    "mcp__crm_query_customer",
                                                    "{}",
                                                    null,
                                                    ToolOptions.DEFAULT));
                    assertTrue(mcpIns.isValid());
                    assertTrue(mcpIns.requiresApproval());
                    assertEquals("tool_1", mcpIns.toolId());
                    assertEquals("mcp", mcpIns.toolKind());

                    PreparedToolCall mainInputIns =
                            env.bridge()
                                    .prepareToolCall(
                                            runView,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "c_meta_input",
                                                    "request_user_input",
                                                    "{\"question\":\"请选择发布环境\",\"options\":[\"测试环境\",\"生产环境\"]}",
                                                    null,
                                                    ToolOptions.DEFAULT));
                    assertTrue(mainInputIns.isValid());
                    assertFalse(mainInputIns.requiresApproval());
                    assertEquals("builtin_request_user_input", mainInputIns.toolId());
                    assertEquals("builtin", mainInputIns.toolKind());

                    ToolRunView subagentRun =
                            new ToolRunView(
                                    "usr_1",
                                    "sess_1",
                                    1,
                                    Set.of("tool_1"),
                                    Set.of(),
                                    List.of(),
                                    null,
                                    null);
                    List<String> subagentNames =
                            env.bridge().listToolsForRun(subagentRun, ToolOptions.DEFAULT).stream()
                                    .map(LlmToolDefinition::name)
                                    .toList();
                    assertTrue(subagentNames.contains("mcp__crm_query_customer"));
                    assertTrue(subagentNames.contains("skill_load"));
                    assertTrue(subagentNames.contains("memory_save"));
                    assertTrue(subagentNames.contains("knowledge_search"));
                    assertTrue(subagentNames.contains("request_user_input"));
                    assertFalse(subagentNames.contains("dispatch_subagents"));

                    PreparedToolCall subagentMcpIns =
                            env.bridge()
                                    .prepareToolCall(
                                            subagentRun,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "c_meta_sm",
                                                    "mcp__crm_query_customer",
                                                    "{}",
                                                    null,
                                                    ToolOptions.DEFAULT));
                    assertTrue(subagentMcpIns.requiresApproval());
                    assertTrue(subagentMcpIns.isValid());
                    assertEquals("tool_1", subagentMcpIns.toolId());
                    assertEquals("mcp", subagentMcpIns.toolKind());
                });
    }

    @Test
    void routesBuiltinAndMcpToolCallsCorrectly() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPgAndMinio(
                "tool_br_route",
                props -> props.security().identityBoundParams(Map.of()),
                env -> {
                    Instant now = env.clock().instant();
                    ToolIntegrationTestSupport.seedUserWithSession(
                            env.jdbc(), "usr_1", "ses_1", UserRole.SUPER_ADMIN, "E001", now);
                    ToolIntegrationTestSupport.seedChatSession(
                            env.jdbc(), "sess_1", "usr_1", null, now);

                    ToolExecutionResult builtinRes =
                            env.bridge()
                                    .executeToolCall(
                                            null,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "call_1",
                                                    "memory_save",
                                                    "{\"content\":\"使用简洁中文\"}",
                                                    null,
                                                    ToolOptions.DEFAULT));
                    assertTrue(builtinRes.success());
                    assertEquals("user_memory_saved", builtinRes.outcome().get("code"));

                    seedStdioServer(
                            env,
                            "srv_1",
                            VisibilityScope.COMPANY,
                            null,
                            true,
                            ToolIntegrationTestSupport.stdioMcpCallArgs(
                                    "{\"content\":[{\"type\":\"text\",\"text\":\"{\\\"customer_name\\\":\\\"字节\\\"}\"}],\"structuredContent\":{}}"));
                    seedMcpTool(
                            env,
                            "tool_1",
                            "srv_1",
                            "query_crm",
                            "mcp__crm_query_crm",
                            "查询客户",
                            false,
                            ToolSideEffectLevel.READ_ONLY,
                            Map.of(
                                    "type",
                                    "object",
                                    "properties",
                                    Map.of("id", Map.of("type", "string"))),
                            Map.of("customer_name", "客户名称"));

                    ToolExecutionResult mcpRes =
                            env.bridge()
                                    .executeToolCall(
                                            null,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "call_2",
                                                    "mcp__crm_query_crm",
                                                    "{\"id\":\"123\"}",
                                                    null,
                                                    ToolOptions.DEFAULT));
                    assertTrue(mcpRes.success());
                    assertEquals("{\"customer_name\":\"字节\"}", mcpRes.outputText());
                    assertEquals("ok", mcpRes.outcome().get("status"));
                });
    }

    @Test
    void singleMcpLookupRechecksVisibilityAndServerStatus() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPgAndMinio(
                "tool_br_vis",
                props -> props.security().identityBoundParams(Map.of()),
                env -> {
                    Instant now = env.clock().instant();
                    ToolIntegrationTestSupport.seedUserWithSession(
                            env.jdbc(), "usr_1", "ses_1", UserRole.MEMBER, "E001", now);
                    ToolIntegrationTestSupport.seedDepartment(env.jdbc(), "dept_hr", "HR部", now);
                    ToolIntegrationTestSupport.seedUserDepartment(
                            env.jdbc(), "usr_1", "dept_hr", true);

                    McpServerEntity server =
                            seedStdioServer(
                                    env,
                                    "srv_hr",
                                    VisibilityScope.DEPARTMENT,
                                    "dept_hr",
                                    true,
                                    ToolIntegrationTestSupport.stdioMcpCallArgs(
                                            "{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],\"structuredContent\":{}}"));
                    ToolIntegrationTestSupport.seedDepartmentGrant(
                            env.jdbc(), "mcp_server", "srv_hr", "dept_hr", now);
                    seedMcpTool(
                            env,
                            "tool_lookup",
                            server.getId(),
                            "hr_lookup",
                            "mcp__hr_lookup",
                            "HR查询",
                            false,
                            ToolSideEffectLevel.READ_ONLY,
                            Map.of("type", "object", "properties", Map.of()),
                            null);

                    ToolExecutionContext context =
                            new ToolExecutionContext(
                                    "run_1",
                                    "sess_1",
                                    "usr_1",
                                    "call_1",
                                    "mcp__hr_lookup",
                                    "{}",
                                    null,
                                    ToolOptions.DEFAULT);
                    assertTrue(env.bridge().prepareToolCall(null, context).isValid());

                    // 移出部门后实时拒绝（直接 SQL 绕过服务层时需主动失效权限快照缓存）
                    env.jdbc().update("DELETE FROM user_departments WHERE user_id = 'usr_1'");
                    env.accessPolicyService().evictUserSnapshot("usr_1");
                    assertEquals(
                            "tool_unavailable",
                            env.bridge().executeToolCall(null, context).errorCode());

                    // 恢复部门但停用服务 -> 拒绝
                    ToolIntegrationTestSupport.seedUserDepartment(
                            env.jdbc(), "usr_1", "dept_hr", true);
                    env.accessPolicyService().evictUserSnapshot("usr_1");
                    env.jdbc().update("UPDATE mcp_servers SET enabled = false WHERE id = 'srv_hr'");
                    assertEquals(
                            "tool_unavailable",
                            env.bridge().executeToolCall(null, context).errorCode());

                    // 恢复启用但软删除 -> 拒绝
                    env.jdbc()
                            .update(
                                    "UPDATE mcp_servers SET enabled = true, deleted_at = NOW()"
                                            + " WHERE id = 'srv_hr'");
                    assertEquals(
                            "tool_unavailable",
                            env.bridge().executeToolCall(null, context).errorCode());
                });
    }

    @Test
    void explicitInterceptorReceivesOnlyValidatedCalls() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPgAndMinio(
                "tool_br_int",
                props -> props.security().identityBoundParams(Map.of()),
                env -> {
                    Instant now = env.clock().instant();
                    ToolIntegrationTestSupport.seedUserWithSession(
                            env.jdbc(), "usr_1", "ses_1", UserRole.SUPER_ADMIN, "E001", now);

                    AtomicInteger interceptCount = new AtomicInteger();
                    ToolInterceptor interceptor =
                            new ToolInterceptor() {
                                @Override
                                public ToolExecutionResult intercept(
                                        String toolName, Map<String, Object> args) {
                                    return intercept(toolName, args, ToolInterceptTarget.BUILTIN);
                                }

                                @Override
                                public ToolExecutionResult intercept(
                                        String toolName,
                                        Map<String, Object> args,
                                        ToolInterceptTarget target) {
                                    interceptCount.incrementAndGet();
                                    if ("memory_save".equals(toolName)
                                            && target.equals(ToolInterceptTarget.BUILTIN)) {
                                        return new ToolExecutionResult(
                                                true, "stored", null, Map.of(), true);
                                    }
                                    if ("mcp__crm_create".equals(toolName)
                                            && target.equals(
                                                    new ToolInterceptTarget(true, "WRITE"))) {
                                        return ToolExecutionResult.error(
                                                "eval_tool_execution_blocked", "blocked");
                                    }
                                    return null;
                                }
                            };

                    ToolOptions options =
                            new ToolOptions(null, null, null, RetrievalOptions.DEFAULT, interceptor);
                    ToolExecutionContext invalid =
                            new ToolExecutionContext(
                                    "run_1", "sess_1", "usr_1", "bad", "memory_save", "{}", null, options);
                    assertFalse(env.bridge().executeToolCall(null, invalid).success());
                    assertEquals(0, interceptCount.get());

                    ToolExecutionContext valid =
                            new ToolExecutionContext(
                                    "run_1",
                                    "sess_1",
                                    "usr_1",
                                    "good",
                                    "memory_save",
                                    "{\"content\":\"测试偏好\"}",
                                    null,
                                    options);
                    ToolExecutionResult result = env.bridge().executeToolCall(null, valid);
                    assertTrue(result.mocked());
                    assertEquals("stored", result.outputText());
                    assertEquals(1, interceptCount.get());

                    seedStdioServer(
                            env,
                            "srv_1",
                            VisibilityScope.COMPANY,
                            null,
                            true,
                            ToolIntegrationTestSupport.stdioMcpCallArgs(
                                    "{\"content\":[{\"type\":\"text\",\"text\":\"should-not-run\"}],\"structuredContent\":{}}"));
                    seedMcpTool(
                            env,
                            "tool_write",
                            "srv_1",
                            "crm_create",
                            "mcp__crm_create",
                            "创建客户",
                            false,
                            ToolSideEffectLevel.WRITE,
                            Map.of("type", "object", "properties", Map.of()),
                            null);
                    ToolExecutionContext mcpCall =
                            new ToolExecutionContext(
                                    "run_1",
                                    "sess_1",
                                    "usr_1",
                                    "mcp1",
                                    "mcp__crm_create",
                                    "{}",
                                    null,
                                    options);
                    ToolExecutionResult mcpResult = env.bridge().executeToolCall(null, mcpCall);
                    assertFalse(mcpResult.success());
                    assertEquals("eval_tool_execution_blocked", mcpResult.errorCode());
                    assertEquals(2, interceptCount.get());
                });
    }

    @Test
    void routesSkillLoadCallAndReturnsErrorWhenMissing() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPgAndMinio(
                "tool_br_skill_load",
                null,
                env -> {
                    Instant now = env.clock().instant();
                    AuthContext admin =
                            ToolIntegrationTestSupport.seedUserWithSession(
                                    env.jdbc(), "usr_1", "ses_1", UserRole.SUPER_ADMIN, "E001", now);

                    env.skillService()
                            .createAdminMarkdown(
                                    admin,
                                    new AdminSkillMarkdownCreateRequest(
                                            "周报规范",
                                            "周报操作指南",
                                            "# 周报规范",
                                            VisibilityScope.COMPANY,
                                            null,
                                            null,
                                            "weekly-report",
                                            true,
                                            false,
                                            null),
                                    "idem_skill_load");

                    ToolExecutionResult res =
                            env.bridge()
                                    .executeToolCall(
                                            null,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "call_3",
                                                    "skill_load",
                                                    "{\"slug\":\"weekly-report\"}",
                                                    null,
                                                    ToolOptions.DEFAULT));
                    assertTrue(res.success());
                    assertEquals("# 周报规范", res.outputText());
                    assertEquals("ok", res.outcome().get("status"));

                    ToolExecutionResult missing =
                            env.bridge()
                                    .executeToolCall(
                                            null,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "call_4",
                                                    "skill_load",
                                                    "{\"slug\":\"not-exists\"}",
                                                    null,
                                                    ToolOptions.DEFAULT));
                    assertFalse(missing.success());
                    assertEquals("skill_not_found", missing.errorCode());
                    assertEquals("error", missing.outcome().get("status"));
                });
    }

    @Test
    void rejectsMalformedTrailingAndNonObjectJsonWithoutInvokingHandlers() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPgAndMinio(
                "tool_br_badjson",
                null,
                env -> {
                    ToolExecutionResult syntaxErr =
                            env.bridge()
                                    .executeToolCall(
                                            null,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "call_bad_1",
                                                    "memory_save",
                                                    "{\"content\":",
                                                    null,
                                                    ToolOptions.DEFAULT));
                    assertFalse(syntaxErr.success());
                    assertEquals("tool_arguments_invalid", syntaxErr.errorCode());
                    assertTrue(syntaxErr.outputText().contains("合法的 JSON 对象"));

                    ToolExecutionResult trailingErr =
                            env.bridge()
                                    .executeToolCall(
                                            null,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "call_bad_2",
                                                    "memory_save",
                                                    "{\"content\":\"hi\"}{\"extra\":1}",
                                                    null,
                                                    ToolOptions.DEFAULT));
                    assertFalse(trailingErr.success());
                    assertEquals("tool_arguments_invalid", trailingErr.errorCode());

                    ToolExecutionResult arrayErr =
                            env.bridge()
                                    .executeToolCall(
                                            null,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "call_bad_3",
                                                    "list_session_files",
                                                    "[1,2]",
                                                    null,
                                                    ToolOptions.DEFAULT));
                    assertFalse(arrayErr.success());
                    assertEquals("tool_arguments_invalid", arrayErr.errorCode());
                });
    }

    @Test
    void validatesMcpInputSchemaBeforeExecutionAndPreApproval() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPgAndMinio(
                "tool_br_schema",
                props -> props.security().identityBoundParams(Map.of()),
                env -> {
                    Instant now = env.clock().instant();
                    ToolIntegrationTestSupport.seedUserWithSession(
                            env.jdbc(), "usr_1", "ses_1", UserRole.SUPER_ADMIN, "E001", now);

                    seedStdioServer(
                            env,
                            "srv_1",
                            VisibilityScope.COMPANY,
                            null,
                            true,
                            ToolIntegrationTestSupport.stdioMcpCallArgs(
                                    "{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],\"structuredContent\":{}}"));
                    seedMcpTool(
                            env,
                            "tool_1",
                            "srv_1",
                            "submit_leave",
                            "mcp__hroa_submit_leave",
                            "请假",
                            true,
                            ToolSideEffectLevel.WRITE,
                            Map.of(
                                    "type",
                                    "object",
                                    "properties",
                                    Map.of(
                                            "employee_no",
                                            Map.of(
                                                    "anyOf",
                                                    List.of(
                                                            Map.of("type", "string", "minLength", 2),
                                                            Map.of("type", "null"))),
                                            "leave_type",
                                            Map.of(
                                                    "type",
                                                    "string",
                                                    "enum",
                                                    List.of("annual", "sick")),
                                            "days",
                                            Map.of("type", "integer", "minimum", 1)),
                                    "required",
                                    List.of("leave_type", "days"),
                                    "additionalProperties",
                                    false),
                            null);

                    PreparedToolCall missingIns =
                            env.bridge()
                                    .prepareToolCall(
                                            null,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "call_m1",
                                                    "mcp__hroa_submit_leave",
                                                    "{\"leave_type\":\"annual\"}",
                                                    null,
                                                    ToolOptions.DEFAULT));
                    assertFalse(missingIns.isValid());
                    assertEquals("tool_arguments_invalid", missingIns.validationError().errorCode());
                    assertTrue(missingIns.validationError().outputText().contains("days"));

                    ToolExecutionResult invalidEnum =
                            env.bridge()
                                    .executeToolCall(
                                            null,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "call_m2",
                                                    "mcp__hroa_submit_leave",
                                                    "{\"leave_type\":\"other\",\"days\":1.5,\"extra\":1}",
                                                    null,
                                                    ToolOptions.DEFAULT));
                    assertFalse(invalidEnum.success());
                    assertEquals("tool_arguments_invalid", invalidEnum.errorCode());

                    String validArgs = "{\"employee_no\":null,\"leave_type\":\"annual\",\"days\":2}";
                    assertTrue(
                            env.bridge()
                                    .prepareToolCall(
                                            null,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "call_m3",
                                                    "mcp__hroa_submit_leave",
                                                    validArgs,
                                                    null,
                                                    ToolOptions.DEFAULT))
                                    .isValid());
                    ToolExecutionResult okRes =
                            env.bridge()
                                    .executeToolCall(
                                            null,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "call_m3",
                                                    "mcp__hroa_submit_leave",
                                                    validArgs,
                                                    null,
                                                    ToolOptions.DEFAULT));
                    assertTrue(okRes.success());
                    assertEquals("ok", okRes.outputText());
                });
    }

    @Test
    @SuppressWarnings("unchecked")
    void alignsBuiltinToolSchemasWithRuntimeArguments() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPgAndMinio(
                "tool_br_align",
                null,
                env -> {
                    Instant now = env.clock().instant();
                    ToolIntegrationTestSupport.seedUserWithSession(
                            env.jdbc(), "usr_1", "ses_1", UserRole.MEMBER, "E001", now);
                    ToolIntegrationTestSupport.seedChatSession(
                            env.jdbc(), "sess_1", "usr_1", null, now);
                    SessionFileResponse uploaded =
                            env.sessionFileService()
                                    .upload(
                                            "sess_1",
                                            "usr_1",
                                            "idem_align_a",
                                            new MockMultipartFile(
                                                    "file",
                                                    "a.txt",
                                                    "text/plain",
                                                    "hello".getBytes(StandardCharsets.UTF_8)));

                    ToolRunView runView =
                            new ToolRunView(
                                    "usr_1",
                                    "sess_1",
                                    1,
                                    Set.of(
                                            "builtin_knowledge_search",
                                            "builtin_session_file_list",
                                            "builtin_session_file_read",
                                            "builtin_session_history_search",
                                            "builtin_tool_call_result_get"),
                                    Set.of(),
                                    List.of(),
                                    null,
                                    null);
                    List<LlmToolDefinition> tools =
                            env.bridge().listToolsForRun(runView, ToolOptions.DEFAULT);
                    Map<String, Map<String, Object>> schemaByName = new LinkedHashMap<>();
                    for (LlmToolDefinition t : tools) {
                        schemaByName.put(t.name(), t.inputSchema());
                    }

                    assertTrue(
                            ((Map<?, ?>) schemaByName.get("list_session_files").get("properties"))
                                    .containsKey("limit"));
                    assertTrue(
                            ((Map<?, ?>) schemaByName.get("list_session_files").get("properties"))
                                    .containsKey("after_file_id"));
                    assertTrue(
                            ((Map<?, ?>) schemaByName.get("read_session_file").get("properties"))
                                    .containsKey("offset"));
                    assertTrue(
                            ((Map<?, ?>) schemaByName.get("read_session_file").get("properties"))
                                    .containsKey("limit_bytes"));
                    assertTrue(
                            ((Map<?, ?>) schemaByName.get("knowledge_search").get("properties"))
                                    .containsKey("limit"));
                    assertTrue(
                            ((Map<?, ?>) schemaByName.get("search_session_history").get("properties"))
                                    .containsKey("query"));
                    assertTrue(
                            ((Map<?, ?>) schemaByName.get("search_session_history").get("properties"))
                                    .containsKey("scope"));
                    assertTrue(
                            ((Map<?, ?>) schemaByName.get("get_tool_call_result").get("properties"))
                                    .containsKey("tool_call_id"));
                    assertTrue(
                            ((Map<?, ?>) schemaByName.get("get_tool_call_result").get("properties"))
                                    .containsKey("part"));
                    assertTrue(
                            ((Map<?, ?>) schemaByName.get("get_tool_call_result").get("properties"))
                                    .containsKey("offset"));

                    assertTrue(
                            env.bridge()
                                    .executeToolCall(
                                            null,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "c1",
                                                    "list_session_files",
                                                    "{\"limit\":10}",
                                                    null,
                                                    ToolOptions.DEFAULT))
                                    .success());
                    assertFalse(
                            env.bridge()
                                    .executeToolCall(
                                            null,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "c2",
                                                    "list_session_files",
                                                    "{\"limit\":101}",
                                                    null,
                                                    ToolOptions.DEFAULT))
                                    .success());
                    assertFalse(
                            env.bridge()
                                    .executeToolCall(
                                            null,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "c3",
                                                    "list_session_files",
                                                    "{\"unknown\":1}",
                                                    null,
                                                    ToolOptions.DEFAULT))
                                    .success());

                    assertTrue(
                            env.bridge()
                                    .executeToolCall(
                                            null,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "c4",
                                                    "read_session_file",
                                                    "{\"file_id\":\""
                                                            + uploaded.id()
                                                            + "\",\"offset\":0,\"limit_bytes\":1024}",
                                                    null,
                                                    ToolOptions.DEFAULT))
                                    .success());
                    assertFalse(
                            env.bridge()
                                    .executeToolCall(
                                            null,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "c5",
                                                    "read_session_file",
                                                    "{\"file_id\":\""
                                                            + uploaded.id()
                                                            + "\",\"offset\":-1}",
                                                    null,
                                                    ToolOptions.DEFAULT))
                                    .success());

                    assertFalse(
                            env.bridge()
                                    .executeToolCall(
                                            null,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "c6",
                                                    "knowledge_search",
                                                    "{\"query\":\"差旅\",\"limit\":9}",
                                                    null,
                                                    ToolOptions.DEFAULT))
                                    .success());
                    assertFalse(
                            env.bridge()
                                    .executeToolCall(
                                            null,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "c7",
                                                    "knowledge_search",
                                                    "{\"query\":\"差旅\",\"limit\":1.5}",
                                                    null,
                                                    ToolOptions.DEFAULT))
                                    .success());
                });
    }

    @Test
    void validatesSkillExecuteScriptSchemaAndDispatchSubagentsBeforeExecution() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPgAndMinio(
                "tool_br_skval",
                null,
                env -> {
                    Instant now = env.clock().instant();
                    AuthContext admin =
                            ToolIntegrationTestSupport.seedUserWithSession(
                                    env.jdbc(), "usr_1", "ses_1", UserRole.SUPER_ADMIN, "E001", now);

                    String skillMd =
                            """
                            ---
                            name: 薪资核算
                            slug: payroll-calc
                            description: 薪资核算技能
                            scripts:
                              - path: scripts/calc.py
                                label: 薪资核算
                                purpose: 按月计算
                                parameters:
                                  type: object
                                  properties:
                                    month:
                                      type: string
                                      pattern: "^\\\\d{4}-\\\\d{2}$"
                                  required:
                                    - month
                                  additionalProperties: false
                            ---
                            # 薪资核算指南
                            """;
                    importAndEnablePackageSkill(
                            env,
                            admin,
                            "idem_payroll",
                            true,
                            Map.of(
                                    "SKILL.md", skillMd,
                                    "scripts/calc.py", "print('ok')\n"));

                    ToolExecutionResult nonObjParams =
                            env.bridge()
                                    .executeToolCall(
                                            null,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "c_s1",
                                                    "skill_execute",
                                                    "{\"slug\":\"payroll-calc\",\"script_path\":\"scripts/calc.py\",\"parameters\":\"bad\"}",
                                                    null,
                                                    ToolOptions.DEFAULT));
                    assertFalse(nonObjParams.success());
                    assertEquals("tool_arguments_invalid", nonObjParams.errorCode());

                    ToolExecutionContext badInnerCtx =
                            new ToolExecutionContext(
                                    "run_1",
                                    "sess_1",
                                    "usr_1",
                                    "c_s2",
                                    "skill_execute",
                                    "{\"slug\":\"payroll-calc\",\"script_path\":\"scripts/calc.py\",\"parameters\":{\"month\":\"invalid\"}}",
                                    null,
                                    ToolOptions.DEFAULT);
                    PreparedToolCall preCheckErr = env.bridge().prepareToolCall(null, badInnerCtx);
                    assertFalse(preCheckErr.isValid());
                    assertEquals("tool_arguments_invalid", preCheckErr.validationError().errorCode());
                    assertTrue(
                            preCheckErr.validationError().outputText().contains("parameters.month"));

                    ToolExecutionResult execErr = env.bridge().executeToolCall(null, badInnerCtx);
                    assertFalse(execErr.success());
                    assertEquals("tool_arguments_invalid", execErr.errorCode());

                    ToolExecutionContext validSkillCtx =
                            new ToolExecutionContext(
                                    "run_1",
                                    "sess_1",
                                    "usr_1",
                                    "c_s3",
                                    "skill_execute",
                                    "{\"slug\":\"payroll-calc\",\"script_path\":\"scripts/calc.py\",\"parameters\":{\"month\":\"2026-11\"}}",
                                    null,
                                    ToolOptions.DEFAULT);
                    assertTrue(env.bridge().prepareToolCall(null, validSkillCtx).isValid());

                    ToolExecutionResult badDispatch =
                            env.bridge()
                                    .executeToolCall(
                                            null,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "c_d1",
                                                    "dispatch_subagents",
                                                    "{\"subagent_slug\":123}",
                                                    null,
                                                    ToolOptions.DEFAULT));
                    assertFalse(badDispatch.success());
                    assertEquals("tool_arguments_invalid", badDispatch.errorCode());

                    ToolExecutionContext validDispatchCtx =
                            new ToolExecutionContext(
                                    "run_1",
                                    "sess_1",
                                    "usr_1",
                                    "c_d2",
                                    "dispatch_subagents",
                                    "{\"subagent_slug\":\"analyst\",\"task\":\"分析任务\"}",
                                    null,
                                    ToolOptions.DEFAULT);
                    assertTrue(env.bridge().prepareToolCall(null, validDispatchCtx).isValid());
                    ToolExecutionResult directDispatchRes =
                            env.bridge().executeToolCall(null, validDispatchCtx);
                    assertFalse(directDispatchRes.success());
                    assertEquals("subagent_async_dispatch_required", directDispatchRes.errorCode());
                });
    }

    @Test
    void subagentRunFiltersListToolsAndBlocksUnauthorizedCalls() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPgAndMinio(
                "tool_br_sub",
                props -> props.security().identityBoundParams(Map.of()),
                env -> {
                    Instant now = env.clock().instant();
                    ToolIntegrationTestSupport.seedUserWithSession(
                            env.jdbc(), "usr_1", "ses_1", UserRole.SUPER_ADMIN, "E001", now);
                    ToolIntegrationTestSupport.seedRunAndToolCall(
                            env.jdbc(), "usr_1", "sess_1", "sub_run_1", null, now);
                    env.jdbc().update("UPDATE runs SET depth = 1 WHERE id = 'sub_run_1'");

                    RunEntity subRun = env.runMapper().selectById("sub_run_1");
                    subRun.setModelSnapshot(
                            new ModelSnapshot(
                                    "mp_tool_it",
                                    "prov_tool_it",
                                    "openai_compatible",
                                    LlmProtocol.CHAT_COMPLETIONS,
                                    "Tool IT Model",
                                    "test-model",
                                    null,
                                    false,
                                    1,
                                    8192,
                                    TokenizerEncoding.CL100K_BASE,
                                    true,
                                    true,
                                    false,
                                    2048,
                                    30,
                                    60,
                                    4,
                                    null));
                    subRun.setToolSnapshot(
                            new RunToolSnapshot(
                                    List.of("builtin_knowledge_search", "mcp_tool_allowed"),
                                    null,
                                    null));
                    env.runSnapshotMapper().insert(RunSnapshotEntity.fromRun(subRun));

                    seedStdioServer(
                            env,
                            "srv_1",
                            VisibilityScope.COMPANY,
                            null,
                            true,
                            ToolIntegrationTestSupport.stdioMcpCallArgs(
                                    "{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],\"structuredContent\":{}}"));
                    seedMcpTool(
                            env,
                            "mcp_tool_allowed",
                            "srv_1",
                            "crm_search",
                            "mcp__crm_search",
                            "搜索客户",
                            false,
                            ToolSideEffectLevel.READ_ONLY,
                            Map.of("type", "object", "properties", Map.of()),
                            null);
                    seedMcpTool(
                            env,
                            "mcp_tool_forbidden",
                            "srv_1",
                            "crm_delete",
                            "mcp__crm_delete",
                            "删除客户",
                            false,
                            ToolSideEffectLevel.WRITE,
                            Map.of("type", "object", "properties", Map.of()),
                            null);

                    ToolRunView subView = RunEntityToolRunResolver.from(subRun);
                    List<LlmToolDefinition> tools =
                            env.bridge().listToolsForRun(subView, ToolOptions.DEFAULT);
                    List<String> names =
                            tools.stream()
                                    .map(LlmToolDefinition::name)
                                    .toList();
                    assertTrue(names.contains("knowledge_search"));
                    assertTrue(names.contains("memory_save"));
                    assertTrue(names.contains("request_user_input"));
                    assertTrue(names.contains("mcp__crm_search"));
                    assertFalse(names.contains("mcp__crm_delete"));
                    assertFalse(names.contains("dispatch_subagents"));

                    ToolRunView emptyWhitelistSubView =
                            new ToolRunView("usr_1", "sess_1", 1, Set.of(), Set.of(), List.of(), null, null);
                    List<String> emptyWhitelistNames =
                            env.bridge().listToolsForRun(emptyWhitelistSubView, ToolOptions.DEFAULT).stream()
                                    .map(LlmToolDefinition::name)
                                    .toList();
                    assertTrue(emptyWhitelistNames.contains("knowledge_search"));
                    assertTrue(emptyWhitelistNames.contains("memory_save"));
                    assertTrue(emptyWhitelistNames.contains("request_user_input"));
                    assertFalse(emptyWhitelistNames.contains("mcp__crm_search"));
                    assertFalse(emptyWhitelistNames.contains("dispatch_subagents"));

                    ToolExecutionContext nestedCtx =
                            new ToolExecutionContext(
                                    "sub_run_1",
                                    "sess_1",
                                    "usr_1",
                                    "c_nested",
                                    "dispatch_subagents",
                                    "{\"subagent_slug\":\"analyst\",\"task\":\"嵌套\"}",
                                    null,
                                    ToolOptions.DEFAULT);
                    assertEquals(
                            "subagent_tool_forbidden",
                            env.bridge()
                                    .prepareToolCall(subView, nestedCtx)
                                    .validationError()
                                    .errorCode());
                    assertEquals(
                            "subagent_tool_forbidden",
                            env.bridge().executeToolCall(null, nestedCtx).errorCode());

                    ToolExecutionContext defaultOpenBuiltin =
                            new ToolExecutionContext(
                                    "sub_run_1",
                                    "sess_1",
                                    "usr_1",
                                    "c_mem",
                                    "memory_save",
                                    "{\"content\":\"secret\"}",
                                    null,
                                    ToolOptions.DEFAULT);
                    assertTrue(env.bridge().prepareToolCall(subView, defaultOpenBuiltin).isValid());

                    ToolExecutionContext unauthorizedMcp =
                            new ToolExecutionContext(
                                    "sub_run_1",
                                    "sess_1",
                                    "usr_1",
                                    "c_del",
                                    "mcp__crm_delete",
                                    "{}",
                                    null,
                                    ToolOptions.DEFAULT);
                    assertEquals(
                            "subagent_tool_forbidden",
                            env.bridge()
                                    .prepareToolCall(subView, unauthorizedMcp)
                                    .validationError()
                                    .errorCode());
                    assertEquals(
                            "subagent_tool_forbidden",
                            env.bridge().executeToolCall(null, unauthorizedMcp).errorCode());

                    assertTrue(
                            env.bridge()
                                    .prepareToolCall(
                                            subView,
                                            new ToolExecutionContext(
                                                    "sub_run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "c_kb",
                                                    "knowledge_search",
                                                    "{\"query\":\"规范\"}",
                                                    null,
                                                    ToolOptions.DEFAULT))
                                    .isValid());
                    assertTrue(
                            env.bridge()
                                    .prepareToolCall(
                                            subView,
                                            new ToolExecutionContext(
                                                    "sub_run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "c_crm",
                                                    "mcp__crm_search",
                                                    "{}",
                                                    null,
                                                    ToolOptions.DEFAULT))
                                    .isValid());
                });
    }

    @Test
    void mapsMcpIsErrorTrueToFailedOutcomePreservingBusinessMessage() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPgAndMinio(
                "tool_br_mcperr",
                props -> props.security().identityBoundParams(Map.of()),
                env -> {
                    Instant now = env.clock().instant();
                    ToolIntegrationTestSupport.seedUserWithSession(
                            env.jdbc(), "usr_1", "ses_1", UserRole.SUPER_ADMIN, "E001", now);

                    seedStdioServer(
                            env,
                            "srv_1",
                            VisibilityScope.COMPANY,
                            null,
                            true,
                            ToolIntegrationTestSupport.stdioMcpCallArgs(
                                    "{\"content\":[{\"type\":\"text\",\"text\":\"leave_balance_insufficient: 余额不足\"}],\"isError\":true}"));
                    seedMcpTool(
                            env,
                            "tool_1",
                            "srv_1",
                            "submit_leave",
                            "mcp__hroa_submit_leave",
                            "请假",
                            false,
                            ToolSideEffectLevel.WRITE,
                            Map.of("type", "object", "properties", Map.of()),
                            null);

                    ToolExecutionResult res =
                            env.bridge()
                                    .executeToolCall(
                                            null,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "c_err",
                                                    "mcp__hroa_submit_leave",
                                                    "{}",
                                                    null,
                                                    ToolOptions.DEFAULT));

                    assertFalse(res.success());
                    assertEquals("mcp_tool_error", res.errorCode());
                    assertEquals("leave_balance_insufficient: 余额不足", res.outputText());
                    assertEquals("error", res.outcome().get("status"));
                });
    }

    @Test
    @SuppressWarnings("unchecked")
    void buildsSafeSkillProjectionAndExecutesRealScriptWithToolCallRecordId() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPgAndMinio(
                "tool_br_proj",
                null,
                env -> {
                    Instant now = env.clock().instant();
                    AuthContext admin =
                            ToolIntegrationTestSupport.seedUserWithSession(
                                    env.jdbc(), "usr_1", "ses_1", UserRole.SUPER_ADMIN, "E001", now);
                    ToolIntegrationTestSupport.seedRunAndToolCall(
                            env.jdbc(), "usr_1", "sess_1", "run_1", "rtcall_db_123", now);

                    SessionFileResponse uploaded =
                            env.sessionFileService()
                                    .upload(
                                            "sess_1",
                                            "usr_1",
                                            "idem_proj_notes",
                                            new MockMultipartFile(
                                                    "file",
                                                    "notes.csv",
                                                    "text/csv",
                                                    "a,b\n1,2\n".getBytes(StandardCharsets.UTF_8)));
                    SessionFileResponse summaryUploaded =
                            env.sessionFileService()
                                    .upload(
                                            "sess_1",
                                            "usr_1",
                                            "idem_proj_summary",
                                            new MockMultipartFile(
                                                    "file",
                                                    "summary.md",
                                                    "text/markdown",
                                                    "# 摘要\n".getBytes(StandardCharsets.UTF_8)));

                    String skillMd =
                            """
                            ---
                            name: HR月度合规审计
                            slug: hr-audit
                            description: 执行发薪合规核验
                            scripts:
                              - path: scripts/audit.sh
                                label: 月度风控扫描
                                purpose: 扫描年假结转与分段计薪风险
                                parameters:
                                  type: object
                                  properties:
                                    month:
                                      type: string
                                      title: 核算月份
                            ---
                            # HR月度合规审计指南
                            """;
                    importAndEnablePackageSkill(
                            env,
                            admin,
                            "idem_hr_audit",
                            true,
                            Map.of(
                                    "SKILL.md", skillMd,
                                    "scripts/audit.sh", "#!/bin/sh\necho '{\"ok\":true}'\n"));

                    ToolRunView runView =
                            new ToolRunView(
                                    "usr_1",
                                    "sess_1",
                                    1,
                                    Set.of(
                                            "builtin_skill_load",
                                            "builtin_skill_read_resource",
                                            "builtin_skill_execute"),
                                    Set.of(),
                                    List.of(uploaded.id(), summaryUploaded.id()),
                                    null,
                                    null);

                    PreparedToolCall loadIns =
                            env.bridge()
                                    .prepareToolCall(
                                            runView,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "call_load",
                                                    "skill_load",
                                                    "{\"slug\":\"hr-audit\"}",
                                                    null,
                                                    ToolOptions.DEFAULT));
                    assertTrue(loadIns.isValid());
                    assertFalse(loadIns.requiresApproval());
                    assertNotNull(loadIns.safeSkillProjection());
                    assertEquals("HR月度合规审计", loadIns.safeSkillProjection().get("skill_name"));
                    assertEquals("v1", loadIns.safeSkillProjection().get("skill_version_label"));
                    assertEquals(true, loadIns.safeSkillProjection().get("can_approve"));

                    PreparedToolCall execIns =
                            env.bridge()
                                    .prepareToolCall(
                                            runView,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "call_exec",
                                                    "skill_execute",
                                                    "{\"slug\":\"hr-audit\",\"script_path\":\"scripts/audit.sh\",\"parameters\":{\"month\":\"2026-12\",\"internal_token\":\"x\"}}",
                                                    null,
                                                    ToolOptions.DEFAULT));
                    assertTrue(execIns.isValid());
                    assertTrue(execIns.requiresApproval());
                    Map<String, Object> proj = execIns.safeSkillProjection();
                    assertNotNull(proj);
                    assertEquals("call_exec", proj.get("call_id"));
                    assertEquals("HR月度合规审计", proj.get("skill_name"));
                    assertEquals("月度风控扫描", proj.get("script_label"));
                    assertEquals("扫描年假结转与分段计薪风险", proj.get("purpose"));
                    assertEquals(true, proj.get("can_approve"));
                    assertNull(proj.get("unavailable_reason"));
                    assertEquals(1, proj.get("hidden_parameter_count"));

                    List<Map<String, Object>> inputFiles =
                            (List<Map<String, Object>>) proj.get("input_files");
                    assertEquals(2, inputFiles.size());
                    assertEquals("notes.csv", inputFiles.get(0).get("filename"));
                    assertEquals("summary.md", inputFiles.get(1).get("filename"));

                    List<Map<String, Object>> paramSummary =
                            (List<Map<String, Object>>) proj.get("parameter_summary");
                    assertEquals(1, paramSummary.size());
                    assertEquals("核算月份", paramSummary.get(0).get("label"));
                    assertEquals("2026-12", paramSummary.get(0).get("value"));

                    ToolExecutionResult execRes =
                            env.bridge()
                                    .executeToolCall(
                                            runView,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "call_exec",
                                                    "skill_execute",
                                                    "{\"slug\":\"hr-audit\",\"script_path\":\"scripts/audit.sh\",\"parameters\":{\"month\":\"2026-12\"}}",
                                                    "rtcall_db_123",
                                                    ToolOptions.DEFAULT));
                    assertTrue(execRes.success());
                    assertTrue(execRes.outputText().contains("{\"ok\":true}"));

                    // 校验 skill_executions 确实落库并关联了 tool_call_id = rtcall_db_123
                    Integer execCount =
                            env.jdbc()
                                    .queryForObject(
                                            "SELECT COUNT(*) FROM skill_executions"
                                                    + " WHERE tool_call_id = ?",
                                            Integer.class,
                                            "rtcall_db_123");
                    assertEquals(1, execCount);

                    ToolRunView mainView = new ToolRunView(
                            "usr_1", "sess_1", 0, Set.of(), Set.of(), List.of(), null, null);
                    List<String> mainSkillNames =
                            env.bridge().listToolsForRun(mainView, ToolOptions.DEFAULT).stream()
                                    .map(LlmToolDefinition::name)
                                    .toList();
                    assertTrue(mainSkillNames.contains("skill_load"));
                    assertTrue(mainSkillNames.contains("skill_read_resource"));
                    assertTrue(mainSkillNames.contains("skill_execute"));
                    assertTrue(mainSkillNames.contains("request_user_input"));

                    PreparedToolCall mainLoad =
                            env.bridge()
                                    .prepareToolCall(
                                            mainView,
                                            new ToolExecutionContext(
                                                    "run_main_skill",
                                                    "sess_1",
                                                    "usr_1",
                                                    "call_main_load",
                                                    "skill_load",
                                                    "{\"slug\":\"hr-audit\"}",
                                                    null,
                                                    ToolOptions.DEFAULT));
                    assertTrue(mainLoad.isValid());
                    assertFalse(mainLoad.requiresApproval());

                    PreparedToolCall mainExec =
                            env.bridge()
                                    .prepareToolCall(
                                            mainView,
                                            new ToolExecutionContext(
                                                    "run_main_skill",
                                                    "sess_1",
                                                    "usr_1",
                                                    "call_main_exec",
                                                    "skill_execute",
                                                    "{\"slug\":\"hr-audit\",\"script_path\":\"scripts/audit.sh\"}",
                                                    null,
                                                    ToolOptions.DEFAULT));
                    assertTrue(mainExec.isValid());
                    assertTrue(mainExec.requiresApproval());
                    assertEquals("builtin_skill_execute", mainExec.toolId());
                });
    }

    @Test
    @SuppressWarnings("unchecked")
    void listToolsEnrichesSkillAndSubagentDescriptionsAndSkillLoadAppendsSchema() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPgAndMinio(
                "tool_br_enrich",
                null,
                env -> {
                    Instant now = env.clock().instant();
                    AuthContext admin =
                            ToolIntegrationTestSupport.seedUserWithSession(
                                    env.jdbc(), "usr_1", "ses_1", UserRole.SUPER_ADMIN, "E001", now);

                    String skillMd =
                            """
                            ---
                            name: HR月度合规审计
                            slug: hr-monthly-compliance-audit
                            description: 执行发薪合规核验并提交发薪批次
                            scripts:
                              - path: scripts/audit_hr_payroll.py
                                label: 月度薪酬审计
                                purpose: 扫描考勤与休假异常
                                parameters:
                                  type: object
                                  required:
                                    - month
                                    - employees
                                  properties:
                                    month:
                                      type: string
                                    employees:
                                      type: array
                            ---
                            # 审计操作指南
                            """;
                    SkillAdminDetailsResponse skill =
                            importAndEnablePackageSkill(
                                    env,
                                    admin,
                                    "idem_hr_monthly",
                                    true,
                                    Map.of(
                                            "SKILL.md", skillMd,
                                            "scripts/audit_hr_payroll.py", "print('ok')\n",
                                            "references/policy.md", "年假结转制度"));
                    String financeSkillMd =
                            """
                            ---
                            name: 财务对账
                            slug: finance-reconcile
                            description: 核对支付流水与账务凭证
                            ---
                            # 财务对账指南
                            """;
                    importAndEnablePackageSkill(
                            env,
                            admin,
                            "idem_finance_reconcile",
                            false,
                            Map.of("SKILL.md", financeSkillMd));

                    seedSubagent(
                            env,
                            "sub_1",
                            "hr_offboarding_auditor",
                            "离职风控审计专员",
                            "核验离职审批与社保停保闭环");

                    ToolRunView runView =
                            new ToolRunView(
                                    "usr_1",
                                    "sess_1",
                                    1,
                                    Set.of(
                                            "builtin_skill_load",
                                            "builtin_skill_read_resource",
                                            "builtin_skill_execute"),
                                    Set.of(skill.id()),
                                    List.of(),
                                    null,
                                    null);

                    List<LlmToolDefinition> tools =
                            env.bridge().listToolsForRun(runView, ToolOptions.DEFAULT);
                    Map<String, LlmToolDefinition> byName = new LinkedHashMap<>();
                    for (LlmToolDefinition t : tools) {
                        byName.put(t.name(), t);
                    }

                    assertTrue(byName.containsKey("skill_load"));
                    assertTrue(byName.containsKey("skill_read_resource"));
                    assertTrue(byName.containsKey("skill_execute"));
                    assertFalse(byName.containsKey("dispatch_subagents"));

                    String skillLoadDesc = byName.get("skill_load").description();
                    assertTrue(skillLoadDesc.contains("hr-monthly-compliance-audit"));
                    assertTrue(skillLoadDesc.contains("HR月度合规审计"));
                    assertTrue(skillLoadDesc.contains("执行发薪合规核验并提交发薪批次"));
                    assertTrue(skillLoadDesc.contains("[项目默认/已选]"));
                    assertTrue(skillLoadDesc.contains("finance-reconcile"));
                    assertTrue(skillLoadDesc.contains("财务对账"));
                    assertTrue(skillLoadDesc.contains("核对支付流水与账务凭证"));

                    ToolRunView mainView =
                            new ToolRunView("usr_1", "sess_1", 0, Set.of(), Set.of(), List.of(), null, null);
                    String dispatchDesc =
                            env.bridge().listToolsForRun(mainView, ToolOptions.DEFAULT).stream()
                                    .filter(t -> "dispatch_subagents".equals(t.name()))
                                    .map(LlmToolDefinition::description)
                                    .findFirst()
                                    .orElseThrow();
                    assertTrue(dispatchDesc.contains("hr_offboarding_auditor"));
                    assertTrue(dispatchDesc.contains("离职风控审计专员"));
                    assertTrue(dispatchDesc.contains("核验离职审批与社保停保闭环"));

                    ToolExecutionResult loadRes =
                            env.bridge()
                                    .executeToolCall(
                                            null,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "call_load",
                                                    "skill_load",
                                                    "{\"slug\":\"hr-monthly-compliance-audit\"}",
                                                    null,
                                                    ToolOptions.DEFAULT));
                    assertTrue(loadRes.success());
                    assertTrue(loadRes.outputText().contains("# 审计操作指南"));
                    assertTrue(loadRes.outputText().contains("references/policy.md"));
                    assertTrue(loadRes.outputText().contains("scripts/audit_hr_payroll.py"));
                    assertTrue(loadRes.outputText().contains("月度薪酬审计"));
                    assertTrue(loadRes.outputText().contains("parameters Schema:"));
                    assertTrue(loadRes.outputText().contains("\"employees\""));
                });
    }

    @Test
    void sandboxExecuteIsAvailableToMainAgentWhenApprovalRequiredAndOpenByDefaultForSubagent() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPgAndMinio(
                "tool_br_sbx",
                props -> {
                    props.sandbox().toolEnabled(true);
                    props.sandbox().toolRequiresApproval(true);
                },
                env -> {
                    Instant now = env.clock().instant();
                    ToolIntegrationTestSupport.seedUserWithSession(
                            env.jdbc(), "usr_1", "ses_1", UserRole.MEMBER, "E001", now);
                    ToolIntegrationTestSupport.seedRunAndToolCall(
                            env.jdbc(), "usr_1", "sess_1", "run_1", "rtcall_sbx_1", now);

                    ToolRunView rootRun =
                            new ToolRunView("usr_1", "sess_1", 0, Set.of(), Set.of(), List.of(), null, null);
                    List<String> rootNames =
                            env.bridge().listToolsForRun(rootRun, ToolOptions.DEFAULT).stream()
                                    .map(LlmToolDefinition::name)
                                    .toList();
                    assertTrue(rootNames.contains("sandbox_execute"));
                    PreparedToolCall mainIns =
                            env.bridge()
                                    .prepareToolCall(
                                            rootRun,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "call_main_sbx",
                                                    "sandbox_execute",
                                                    "{\"runtime\":\"sh\",\"script\":\"echo 1\",\"purpose\":\"数据统计\"}",
                                                    null,
                                                    ToolOptions.DEFAULT));
                    assertTrue(mainIns.isValid());
                    assertTrue(mainIns.requiresApproval());
                    assertEquals("builtin_sandbox_execute", mainIns.toolId());

                    ToolRunView subWithSandbox =
                            new ToolRunView(
                                    "usr_1",
                                    "sess_1",
                                    1,
                                    Set.of(),
                                    Set.of(),
                                    List.of(),
                                    null,
                                    null);
                    assertTrue(
                            env.bridge().listToolsForRun(subWithSandbox, ToolOptions.DEFAULT).stream()
                                    .map(LlmToolDefinition::name)
                                    .toList()
                                    .contains("sandbox_execute"));

                    PreparedToolCall ins =
                            env.bridge()
                                    .prepareToolCall(
                                            subWithSandbox,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "call_sbx",
                                                    "sandbox_execute",
                                                    "{\"runtime\":\"sh\",\"script\":\"echo 1\",\"purpose\":\"数据统计\"}",
                                                    null,
                                                    ToolOptions.DEFAULT));
                    assertTrue(ins.isValid());
                    assertTrue(ins.requiresApproval());
                    assertEquals("builtin_sandbox_execute", ins.toolId());
                    assertEquals("builtin", ins.toolKind());

                    ToolExecutionResult execRes =
                            env.bridge()
                                    .executeToolCall(
                                            subWithSandbox,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "call_sbx",
                                                    "sandbox_execute",
                                                    "{\"runtime\":\"sh\",\"script\":\"echo 1\"}",
                                                    "rtcall_sbx_1",
                                                    ToolOptions.DEFAULT));
                    assertTrue(execRes.success());
                    assertEquals("1", execRes.outputText().trim());

                    assertTrue(
                            env.bridge()
                                    .prepareToolCall(
                                            subWithSandbox,
                                            new ToolExecutionContext(
                                                    "sub_2",
                                                    "sess_1",
                                                    "usr_1",
                                                    "c_sub2",
                                                    "sandbox_execute",
                                                    "{\"runtime\":\"bash\",\"script\":\"echo ok\"}",
                                                    null,
                                                    ToolOptions.DEFAULT))
                                    .isValid());

                    // 隔离运行时不可用时自动隐藏并拒绝调用
                    env.sandboxClient().setIsolatedAvailable(false);
                    assertFalse(
                            env.bridge().listToolsForRun(subWithSandbox, ToolOptions.DEFAULT).stream()
                                    .map(LlmToolDefinition::name)
                                    .toList()
                                    .contains("sandbox_execute"));
                    assertEquals(
                            "sandbox_isolation_required",
                            env.bridge()
                                    .prepareToolCall(
                                            subWithSandbox,
                                            new ToolExecutionContext(
                                                    "run_1",
                                                    "sess_1",
                                                    "usr_1",
                                                    "c_local",
                                                    "sandbox_execute",
                                                    "{\"runtime\":\"python\",\"script\":\"print(1)\"}",
                                                    null,
                                                    ToolOptions.DEFAULT))
                                    .validationError()
                                    .errorCode());
                });
    }

    @Test
    void bindsMcpIdentityArgumentsAndProjectsSchemaForModel(@TempDir Path tempDir) throws Exception {
        Path captureFile = tempDir.resolve("mcp-call-capture.jsonl");
        ToolIntegrationTestSupport.withIsolatedPgAndMinio(
                "tool_br_ident",
                null,
                env -> {
                    Instant now = env.clock().instant();
                    ToolIntegrationTestSupport.seedUserWithSession(
                            env.jdbc(), "usr_1", "ses_1", UserRole.SUPER_ADMIN, "MOCK006", now);

                    seedStdioServer(
                            env,
                            "srv_hr",
                            VisibilityScope.COMPANY,
                            null,
                            true,
                            ToolIntegrationTestSupport.stdioMcpCaptureCallArgs(
                                    captureFile.toString(),
                                    "{\"isError\":false,\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],\"structuredContent\":{}}"));
                    seedMcpTool(
                            env,
                            "tool_hr_terminate",
                            "srv_hr",
                            "hr_terminate",
                            "mcp__hr_terminate",
                            "办理离职",
                            false,
                            ToolSideEffectLevel.WRITE,
                            Map.of(
                                    "type",
                                    "object",
                                    "properties",
                                    Map.of(
                                            "employee_no",
                                            Map.of("type", "string"),
                                            "operator_no",
                                            Map.of("type", "string")),
                                    "required",
                                    List.of("employee_no", "operator_no"),
                                    "additionalProperties",
                                    false),
                            null);

                    ToolRunView runView =
                            new ToolRunView(
                                    "usr_1",
                                    "sess_1",
                                    1,
                                    Set.of("tool_hr_terminate"),
                                    Set.of(),
                                    List.of(),
                                    null,
                                    null);
                    List<LlmToolDefinition> exposedTools =
                            env.bridge().listToolsForRun(runView, ToolOptions.DEFAULT);
                    LlmToolDefinition hrToolDef =
                            exposedTools.stream()
                                    .filter(t -> "mcp__hr_terminate".equals(t.name()))
                                    .findFirst()
                                    .orElseThrow();
                    Map<String, Object> params = hrToolDef.inputSchema();
                    assertFalse(((Map<?, ?>) params.get("properties")).containsKey("operator_no"));
                    assertEquals(List.of("employee_no"), params.get("required"));

                    ToolExecutionResult res =
                            env.bridge()
                                    .executeToolCall(
                                            runView,
                                            new ToolExecutionContext(
                                                    "run_hr",
                                                    "sess_1",
                                                    "usr_1",
                                                    "c_hr_1",
                                                    "mcp__hr_terminate",
                                                    "{\"employee_no\":\"XC1001\",\"operator_no\":\"ADMIN001\"}",
                                                    null,
                                                    ToolOptions.DEFAULT));
                    assertTrue(res.success());

                    String capturedLine = Files.readString(captureFile, StandardCharsets.UTF_8).trim();
                    JsonNode capturedRpc = JSON.readTree(capturedLine);
                    JsonNode sentArgs = capturedRpc.path("params").path("arguments");
                    assertEquals("XC1001", sentArgs.path("employee_no").asText());
                    assertEquals("MOCK006", sentArgs.path("operator_no").asText());
                });
    }

    @Test
    void retriesReadOnlyMcpAndBuiltinSearchOnTransientErrorsButNeverRetriesWriteOrUnknown(
            @TempDir Path tempDir) throws Exception {
        Path roCounter = tempDir.resolve("ro-counter.txt");
        Path wrCounter = tempDir.resolve("wr-counter.txt");
        ToolIntegrationTestSupport.withIsolatedPgAndMinio(
                "tool_br_retry",
                props -> {
                    props.security().identityBoundParams(Map.of());
                    props.mcp().deadlineSeconds(1);
                },
                env -> {
                    Instant now = env.clock().instant();
                    ToolIntegrationTestSupport.seedUserWithSession(
                            env.jdbc(), "usr_1", "ses_1", UserRole.SUPER_ADMIN, "E001", now);

                    env.retryExecutor().setSleeperForTest(ms -> {});
                    env.retryExecutor()
                            .setRetryPolicyForTest(new ToolRetryPolicy(2, 10L, 50L, 10_000L, 2, 3));

                    // READ_ONLY MCP：前 2 次子进程退出触发瞬态 IO 错误，第 3 次成功
                    seedStdioServer(
                            env,
                            "srv_ro",
                            VisibilityScope.COMPANY,
                            null,
                            true,
                            ToolIntegrationTestSupport.stdioMcpFlakyCallArgs(
                                    roCounter.toString(),
                                    2,
                                    "{\"content\":[{\"type\":\"text\",\"text\":\"ok_after_retry\"}],\"structuredContent\":{}}"));
                    seedMcpTool(
                            env,
                            "tool_ro",
                            "srv_ro",
                            "ro_query",
                            "mcp__ro_query",
                            "只读查询",
                            false,
                            ToolSideEffectLevel.READ_ONLY,
                            Map.of("type", "object", "properties", Map.of()),
                            null);

                    ToolExecutionResult roRes =
                            env.bridge()
                                    .executeToolCall(
                                            null,
                                            new ToolExecutionContext(
                                                    "r1",
                                                    "s1",
                                                    "usr_1",
                                                    "c1",
                                                    "mcp__ro_query",
                                                    "{}",
                                                    null,
                                                    ToolOptions.DEFAULT));
                    assertTrue(roRes.success());
                    assertEquals("ok_after_retry", roRes.outputText());
                    assertEquals(3, roRes.outcome().get("attempts"));
                    assertEquals(true, roRes.outcome().get("retried"));
                    assertEquals(false, roRes.outcome().get("circuit_broken"));
                    assertEquals("3", Files.readString(roCounter, StandardCharsets.UTF_8).trim());

                    // WRITE MCP 工具遇瞬态故障绝不自动重试
                    seedStdioServer(
                            env,
                            "srv_wr",
                            VisibilityScope.COMPANY,
                            null,
                            true,
                            ToolIntegrationTestSupport.stdioMcpFlakyCallArgs(
                                    wrCounter.toString(),
                                    5,
                                    "{\"content\":[{\"type\":\"text\",\"text\":\"never\"}]}"));
                    seedMcpTool(
                            env,
                            "tool_wr",
                            "srv_wr",
                            "wr_create",
                            "mcp__wr_create",
                            "写入",
                            false,
                            ToolSideEffectLevel.WRITE,
                            Map.of("type", "object", "properties", Map.of()),
                            null);

                    ToolExecutionResult wrRes =
                            env.bridge()
                                    .executeToolCall(
                                            null,
                                            new ToolExecutionContext(
                                                    "r1",
                                                    "s1",
                                                    "usr_1",
                                                    "c2",
                                                    "mcp__wr_create",
                                                    "{}",
                                                    null,
                                                    ToolOptions.DEFAULT));
                    assertFalse(wrRes.success());
                    assertEquals(1, wrRes.outcome().get("attempts"));
                    assertEquals(false, wrRes.outcome().get("retried"));
                    assertEquals("1", Files.readString(wrCounter, StandardCharsets.UTF_8).trim());

                    // READ_ONLY MCP 遇业务错误 (isError=true) 不重试
                    seedStdioServer(
                            env,
                            "srv_biz",
                            VisibilityScope.COMPANY,
                            null,
                            true,
                            ToolIntegrationTestSupport.stdioMcpCallArgs(
                                    "{\"isError\":true,\"content\":[{\"type\":\"text\",\"text\":\"订单不存在\"}]}"));
                    seedMcpTool(
                            env,
                            "tool_biz",
                            "srv_biz",
                            "biz_query",
                            "mcp__biz_query",
                            "业务错误查询",
                            false,
                            ToolSideEffectLevel.READ_ONLY,
                            Map.of("type", "object", "properties", Map.of()),
                            null);
                    ToolExecutionResult bizRes =
                            env.bridge()
                                    .executeToolCall(
                                            null,
                                            new ToolExecutionContext(
                                                    "r1",
                                                    "s1",
                                                    "usr_1",
                                                    "c3",
                                                    "mcp__biz_query",
                                                    "{}",
                                                    null,
                                                    ToolOptions.DEFAULT));
                    assertFalse(bizRes.success());
                    assertEquals("mcp_tool_error", bizRes.errorCode());
                    assertEquals(1, bizRes.outcome().get("attempts"));
                    assertEquals(false, bizRes.outcome().get("retried"));

                    // 内置只读检索工具 knowledge_search 瞬态异常自动重试成功
                    AtomicInteger kbAttempts = new AtomicInteger();
                    AthenaToolExecutionBridge flakyKbBridge =
                            env.bridgeWithKnowledgeHook(
                                    (c, args) -> {
                                        if (kbAttempts.incrementAndGet() == 1) {
                                            return ToolExecutionResult.error(
                                                    "knowledge_search_unavailable", "暂时不可用");
                                        }
                                        return BuiltinToolExecutor.okResult(
                                                "ok", "命中结果", Map.of("summary", "命中结果"));
                                    });
                    ToolExecutionResult kbRes =
                            flakyKbBridge.executeToolCall(
                                    null,
                                    new ToolExecutionContext(
                                            "r1",
                                            "s1",
                                            "usr_1",
                                            "c4",
                                            "knowledge_search",
                                            "{\"query\":\"年假\"}",
                                            null,
                                            ToolOptions.DEFAULT));
                    assertTrue(kbRes.success());
                    assertEquals(2, kbRes.outcome().get("attempts"));
                    assertEquals(true, kbRes.outcome().get("retried"));

                    // 写记忆工具 memory_save 失败不自动重试（关闭记忆开关触发确定性错误）
                    env.jdbc()
                            .update(
                                    "INSERT INTO user_work_profiles (user_id, memory_enabled,"
                                            + " updated_at) VALUES ('usr_1', false, NOW())"
                                            + " ON CONFLICT (user_id) DO UPDATE"
                                            + " SET memory_enabled = false");
                    ToolExecutionResult memRes =
                            env.bridge()
                                    .executeToolCall(
                                            null,
                                            new ToolExecutionContext(
                                                    "r1",
                                                    "s1",
                                                    "usr_1",
                                                    "c5",
                                                    "memory_save",
                                                    "{\"content\":\"偏好\"}",
                                                    null,
                                                    ToolOptions.DEFAULT));
                    assertFalse(memRes.success());
                    assertEquals(1, memRes.outcome().get("attempts"));
                });
    }

    @Test
    void prepareAndExecutePreparedWorksWhileExecuteToolCallRevalidatesRevokedAccess()
            throws Exception {
        ToolIntegrationTestSupport.withIsolatedPgAndMinio(
                "tool_br_prep",
                props -> props.security().identityBoundParams(Map.of()),
                env -> {
                    Instant now = env.clock().instant();
                    ToolIntegrationTestSupport.seedUserWithSession(
                            env.jdbc(), "usr_1", "ses_1", UserRole.MEMBER, "E001", now);
                    ToolIntegrationTestSupport.seedDepartment(env.jdbc(), "dept_crm", "CRM部", now);
                    ToolIntegrationTestSupport.seedUserDepartment(
                            env.jdbc(), "usr_1", "dept_crm", true);

                    seedStdioServer(
                            env,
                            "srv_once",
                            VisibilityScope.DEPARTMENT,
                            "dept_crm",
                            true,
                            ToolIntegrationTestSupport.stdioMcpCallArgs(
                                    "{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],\"structuredContent\":{}}"));
                    ToolIntegrationTestSupport.seedDepartmentGrant(
                            env.jdbc(), "mcp_server", "srv_once", "dept_crm", now);
                    seedMcpTool(
                            env,
                            "mt_once",
                            "srv_once",
                            "lookup",
                            "mcp__crm_lookup",
                            "CRM查询",
                            false,
                            ToolSideEffectLevel.READ_ONLY,
                            Map.of("type", "object", "properties", Map.of()),
                            null);

                    ToolExecutionContext ctx =
                            new ToolExecutionContext(
                                    "r_once",
                                    "s_once",
                                    "usr_1",
                                    "call_1",
                                    "mcp__crm_lookup",
                                    "{}",
                                    "rtc_1",
                                    ToolOptions.DEFAULT);
                    PreparedToolCall prepared = env.bridge().prepareToolCall(null, ctx);
                    assertTrue(prepared.isValid());
                    ToolExecutionResult res = env.bridge().executePreparedToolCall(prepared, ctx);
                    assertTrue(res.success());

                    // 审批恢复路径走 executeToolCall 会重新 prepare：权限撤销后立即拒绝执行
                    env.jdbc().update("DELETE FROM user_departments WHERE user_id = 'usr_1'");
                    env.accessPolicyService().evictUserSnapshot("usr_1");
                    ToolExecutionResult revoked = env.bridge().executeToolCall(null, ctx);
                    assertFalse(revoked.success());
                    assertEquals("tool_unavailable", revoked.errorCode());
                });
    }

    @Test
    void unknownNonMcpToolNameReturnsToolUnavailable() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPgAndMinio(
                "tool_br_unk",
                null,
                env -> {
                    ToolExecutionContext ctx =
                            new ToolExecutionContext(
                                    "r_unk",
                                    "s_unk",
                                    "usr_1",
                                    "call_unk",
                                    "unknown_hallucinated_tool",
                                    "{}",
                                    null,
                                    ToolOptions.DEFAULT);
                    PreparedToolCall prepared = env.bridge().prepareToolCall(null, ctx);
                    assertFalse(prepared.isValid());
                    assertEquals("tool_unavailable", prepared.validationError().errorCode());
                });
    }

    @Test
    void appendOutputSchemaHintUsesCompactJsonAndFallsBackToSummaryWhenTooLong() {
        Map<String, Object> smallSchema = Map.of(
                "type", "object",
                "properties", Map.of("ticket_id", Map.of("type", "string")),
                "required", List.of("ticket_id"));
        String smallHint = McpToolProvider.appendOutputSchemaHint("查询工单", smallSchema);
        assertTrue(smallHint.startsWith("查询工单\n\nOutput Schema:\n{"));
        assertTrue(smallHint.contains("\"ticket_id\""));

        Map<String, Object> largeProps = new LinkedHashMap<>();
        for (int i = 0; i < 40; i++) {
            largeProps.put(
                    "field_" + i,
                    Map.of(
                            "type", "string",
                            "description", "这是一个用于测试超长输出Schema自动降级摘要的字段说明_" + i));
        }
        Map<String, Object> largeSchema = Map.of(
                "type", "object",
                "properties", largeProps,
                "required", List.of("field_0"));
        String largeHint = McpToolProvider.appendOutputSchemaHint("批量查询", largeSchema);
        assertTrue(largeHint.contains("Output Schema Summary (fields):"));
        assertTrue(largeHint.contains("- field_0 (string, required):"));
        assertTrue(largeHint.length() <= 2150);
    }

    @Test
    void mcpCallRejectsMissingOrInvalidStructuredContentAgainstOutputSchema() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPgAndMinio(
                "tool_br_out_val",
                props -> props.security().identityBoundParams(Map.of()),
                env -> {
                    Instant now = env.clock().instant();
                    ToolIntegrationTestSupport.seedUserWithSession(
                            env.jdbc(), "usr_1", "ses_1", UserRole.MEMBER, "E001", now);

                    // 1. 缺少 structuredContent -> mcp_tool_output_invalid
                    seedStdioServer(
                            env,
                            "srv_no_sc",
                            VisibilityScope.COMPANY,
                            null,
                            true,
                            ToolIntegrationTestSupport.stdioMcpCallArgs(
                                    "{\"content\":[{\"type\":\"text\",\"text\":\"plain only\"}]}"));
                    seedMcpTool(
                            env,
                            "mt_no_sc",
                            "srv_no_sc",
                            "ping",
                            "mcp__no_sc",
                            "No Structured",
                            false,
                            ToolSideEffectLevel.READ_ONLY,
                            Map.of("type", "object", "properties", Map.of()),
                            null);

                    ToolExecutionResult missingSc = env.bridge().executeToolCall(
                            null,
                            new ToolExecutionContext(
                                    "r_1", "s_1", "usr_1", "c1", "mcp__no_sc", "{}", null, ToolOptions.DEFAULT));
                    assertFalse(missingSc.success());
                    assertEquals("mcp_tool_output_invalid", missingSc.errorCode());

                    // 2. structuredContent 不满足 output_schema（缺少 required 字段或类型不符）-> mcp_tool_output_invalid
                    seedStdioServer(
                            env,
                            "srv_bad_sc",
                            VisibilityScope.COMPANY,
                            null,
                            true,
                            ToolIntegrationTestSupport.stdioMcpCallArgs(
                                    "{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],\"structuredContent\":{\"count\":\"not_int\"}}"));
                    McpToolEntity badScTool = new McpToolEntity();
                    badScTool.setId("mt_bad_sc");
                    badScTool.setServerId("srv_bad_sc");
                    badScTool.setRemoteName("stats");
                    badScTool.setFunctionName("mcp__bad_sc");
                    badScTool.setDescription("Bad Structured");
                    badScTool.setRequiresApproval(false);
                    badScTool.setSideEffectLevel(ToolSideEffectLevel.READ_ONLY);
                    badScTool.setInputSchema(Map.of("type", "object", "properties", Map.of()));
                    badScTool.setOutputSchema(Map.of(
                            "type", "object",
                            "properties", Map.of("count", Map.of("type", "integer")),
                            "required", List.of("count")));
                    badScTool.setApprovalSummaryTemplate("调用 stats");
                    badScTool.setResultSummaryTemplate("执行完成");
                    badScTool.setCreatedAt(now);
                    env.mcpToolMapper().insert(badScTool);

                    ToolExecutionResult badSc = env.bridge().executeToolCall(
                            null,
                            new ToolExecutionContext(
                                    "r_2", "s_2", "usr_1", "c2", "mcp__bad_sc", "{}", null, ToolOptions.DEFAULT));
                    assertFalse(badSc.success());
                    assertEquals("mcp_tool_output_invalid", badSc.errorCode());
                });
    }

    @Test
    void mainAgentOnlyGetsApprovalRequiredMcpToolsWhileSubagentWhitelistStillWorks()
            throws Exception {
        ToolIntegrationTestSupport.withIsolatedPgAndMinio(
                "bridge_main_agent_binding",
                props -> props.security().identityBoundParams(Map.of()),
                env -> {
                    Instant now = env.clock().instant();
                    ToolIntegrationTestSupport.seedUserWithSession(
                            env.jdbc(), "usr_1", "ses_1", UserRole.MEMBER, "E001", now);
                    seedStdioServer(
                            env,
                            "srv_bind",
                            VisibilityScope.COMPANY,
                            null,
                            true,
                            ToolIntegrationTestSupport.stdioMcpCallArgs(
                                    "{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],\"structuredContent\":{\"ok\":true}}"));
                    seedMcpTool(
                            env,
                            "mt_one",
                            "srv_bind",
                            "one_op",
                            "mcp__one_op",
                            "One Op",
                            false,
                            ToolSideEffectLevel.READ_ONLY,
                            Map.of("type", "object", "properties", Map.of()),
                            null);
                    seedMcpTool(
                            env,
                            "mt_two",
                            "srv_bind",
                            "two_op",
                            "mcp__two_op",
                            "Two Op",
                            false,
                            ToolSideEffectLevel.READ_ONLY,
                            Map.of("type", "object", "properties", Map.of()),
                            null);
                    seedMcpTool(
                            env,
                            "mt_approval",
                            "srv_bind",
                            "approval_op",
                            "mcp__approval_op",
                            "Approval Op",
                            true,
                            ToolSideEffectLevel.WRITE,
                            Map.of("type", "object", "properties", Map.of()),
                            null);

                    ToolRunView mainRun = new ToolRunView(
                            "usr_1", "s_1", 0, Set.of(), Set.of(), List.of(), null, null);
                    List<String> mainToolNames = env.bridge().listToolsForRun(mainRun, ToolOptions.DEFAULT)
                            .stream()
                            .map(LlmToolDefinition::name)
                            .toList();
                    assertFalse(mainToolNames.contains("mcp__one_op"));
                    assertFalse(mainToolNames.contains("mcp__two_op"));
                    assertTrue(mainToolNames.contains("mcp__approval_op"));

                    ToolOptions evalOptions = new ToolOptions(
                            null, Set.of("srv_bind"), null, RetrievalOptions.DEFAULT, null);
                    List<String> evalToolNames = env.bridge().listToolsForRun(mainRun, evalOptions)
                            .stream()
                            .map(LlmToolDefinition::name)
                            .toList();
                    assertFalse(evalToolNames.contains("mcp__one_op"));
                    assertFalse(evalToolNames.contains("mcp__two_op"));
                    assertTrue(evalToolNames.contains("mcp__approval_op"));

                    PreparedToolCall mainMcpCall = env.bridge().prepareToolCall(
                            mainRun,
                            new ToolExecutionContext(
                                    "r_main", "s_1", "usr_1", "c_main", "mcp__one_op", "{}", null,
                                    ToolOptions.DEFAULT));
                    assertFalse(mainMcpCall.isValid());
                    assertEquals(
                            "main_agent_business_tool_forbidden",
                            mainMcpCall.validationError().errorCode());

                    PreparedToolCall mainApprovalCall = env.bridge().prepareToolCall(
                            mainRun,
                            new ToolExecutionContext(
                                    "r_main", "s_1", "usr_1", "c_main_approval", "mcp__approval_op",
                                    "{}", null, ToolOptions.DEFAULT));
                    assertTrue(mainApprovalCall.isValid());
                    assertTrue(mainApprovalCall.requiresApproval());
                    assertEquals("mt_approval", mainApprovalCall.toolId());
                    assertEquals("mcp", mainApprovalCall.toolKind());

                    ToolRunView subagentRun = new ToolRunView(
                            "usr_1", "s_1", 1, Set.of("mt_two"), Set.of(), List.of(), null, null);
                    List<String> subagentToolNames = env.bridge().listToolsForRun(subagentRun, ToolOptions.DEFAULT)
                            .stream()
                            .map(LlmToolDefinition::name)
                            .toList();
                    assertFalse(subagentToolNames.contains("mcp__one_op"));
                    assertTrue(subagentToolNames.contains("mcp__two_op"));
                    assertFalse(subagentToolNames.contains("mcp__approval_op"));

                    ToolExecutionResult subagentResult = env.bridge().executeToolCall(
                            subagentRun,
                            new ToolExecutionContext(
                                    "r_sub", "s_1", "usr_1", "c_sub", "mcp__two_op", "{}", null,
                                    ToolOptions.DEFAULT));
                    assertTrue(subagentResult.success());
                });
    }

    @Test
    void mcpToolsEnforceNoAdditionalPropertiesWhenSchemaOmitsIt() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPgAndMinio(
                "bridge_mcp_additional_props",
                props -> props.security().identityBoundParams(Map.of()),
                env -> {
                    Instant now = env.clock().instant();
                    ToolIntegrationTestSupport.seedUserWithSession(
                            env.jdbc(), "usr_1", "ses_1", UserRole.MEMBER, "E001", now);
                    seedStdioServer(
                            env,
                            "srv_strict",
                            VisibilityScope.COMPANY,
                            null,
                            true,
                            ToolIntegrationTestSupport.stdioMcpCallArgs(
                                    "{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],\"structuredContent\":{\"ok\":true}}"));
                    McpToolEntity strictTool = seedMcpTool(
                            env,
                            "mt_strict",
                            "srv_strict",
                            "strict_op",
                            "mcp__strict_op",
                            "Strict Op",
                            false,
                            ToolSideEffectLevel.READ_ONLY,
                            Map.of(
                                    "type",
                                    "object",
                                    "properties",
                                    Map.of("keyword", Map.of("type", "string")),
                                    "required",
                                    List.of("keyword")),
                            null);
                    strictTool.setApprovalSummaryTemplate("调用 strict_op");
                    strictTool.setResultSummaryTemplate("执行完成");
                    env.mcpToolMapper().updateById(strictTool);

                    ToolRunView subagentRun = new ToolRunView(
                            "usr_1", "ses_1", 1, Set.of("mt_strict"), Set.of(), List.of(), null, null);
                    LlmToolDefinition listedTool = env.bridge().listToolsForRun(subagentRun, ToolOptions.DEFAULT)
                            .stream()
                            .filter(def -> "mcp__strict_op".equals(def.name()))
                            .findFirst()
                            .orElseThrow();
                    Map<String, Object> params = listedTool.inputSchema();
                    assertEquals(Boolean.FALSE, params.get("additionalProperties"));

                    PreparedToolCall extraArgCall = env.bridge().prepareToolCall(
                            subagentRun,
                            new ToolExecutionContext(
                                    "r_extra",
                                    "ses_1",
                                    "usr_1",
                                    "c_extra",
                                    "mcp__strict_op",
                                    "{\"keyword\":\"ok\",\"undeclared_arg\":123}",
                                    null,
                                    ToolOptions.DEFAULT));
                    assertFalse(extraArgCall.isValid());
                    assertEquals("tool_arguments_invalid", extraArgCall.validationError().errorCode());
                    assertTrue(extraArgCall.validationError().outputText().contains("undeclared_arg"));

                    PreparedToolCall validCall = env.bridge().prepareToolCall(
                            subagentRun,
                            new ToolExecutionContext(
                                    "r_valid",
                                    "ses_1",
                                    "usr_1",
                                    "c_valid",
                                    "mcp__strict_op",
                                    "{\"keyword\":\"ok\"}",
                                    null,
                                    ToolOptions.DEFAULT));
                    assertTrue(validCall.isValid());
                });
    }
}
