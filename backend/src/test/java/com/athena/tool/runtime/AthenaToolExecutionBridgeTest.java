package com.athena.tool.runtime;




import com.athena.skill.enums.SkillFormat;
import com.athena.tool.enums.ToolSideEffectLevel;
import com.athena.mcp.enums.McpTransport;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.service.AccessPolicyService;
import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.config.AthenaProperties;
import com.athena.org.enums.UserStatus;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.file.entity.SessionFileEntity;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.mcp.entity.McpServerEntity;
import com.athena.mcp.mapper.McpServerMapper;
import com.athena.mcp.model.McpModels.StreamableHttpConfig;
import com.athena.mcp.service.McpService;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.mcp.client.McpTransportClient;
import com.athena.run.entity.RunEntity;
import com.athena.run.mapper.RunMapper;
import com.athena.session.mapper.SessionMapper;
import com.athena.run.model.RunSnapshotModels.RunSkillSnapshot;
import com.athena.run.model.RunSnapshotModels.RunToolSnapshot;
import com.athena.run.worker.RunExecutionOptions.RetrievalOptions;
import com.athena.run.worker.RunExecutionOptions.ToolOptions;
import com.athena.run.worker.ToolExecutionBridge.PreparedToolCall;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionContext;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionResult;
import com.athena.run.worker.ToolExecutionBridge.ToolInterceptTarget;
import com.athena.run.worker.ToolExecutionBridge.ToolInterceptor;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.JsonNode;
import com.athena.sandbox.SandboxToolExecutor;
import com.athena.skill.entity.SkillEntity;
import com.athena.skill.runtime.SkillScriptExecutor;
import com.athena.skill.service.SkillService;
import com.athena.skill.entity.SkillVersionEntity;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.service.SubagentService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.athena.tool.service.ToolApprovalFormatter;

class AthenaToolExecutionBridgeTest {

    private BuiltinToolExecutor builtinToolExecutor;
    private McpServerMapper mcpServerMapper;
    private McpToolMapper mcpToolMapper;
    private McpService mcpService;
    private McpTransportClient mcpTransportClient;
    private SkillService skillService;
    private SkillScriptExecutor skillScriptExecutor;
    private SubagentService subagentService;
    private AccessPolicyService accessPolicyService;
    private ToolApprovalFormatter approvalFormatter;
    private RunMapper runMapper;
    private SessionFileMapper sessionFileMapper;
    private ToolRetryExecutor retryExecutor;
    private AthenaToolExecutionBridge bridge;

    @BeforeEach
    void setUp() {
        builtinToolExecutor = mock(BuiltinToolExecutor.class);
        mcpServerMapper = mock(McpServerMapper.class);
        mcpToolMapper = mock(McpToolMapper.class);
        mcpService = mock(McpService.class);
        mcpTransportClient = mock(McpTransportClient.class);
        skillService = mock(SkillService.class);
        skillScriptExecutor = mock(SkillScriptExecutor.class);
        subagentService = mock(SubagentService.class);
        accessPolicyService = mock(AccessPolicyService.class);
        approvalFormatter = new ToolApprovalFormatter();
        runMapper = mock(RunMapper.class);
        sessionFileMapper = mock(SessionFileMapper.class);

        retryExecutor = new ToolRetryExecutor(new AthenaProperties());
        bridge =
                AthenaToolExecutionBridgeExtendedTest.createBridge(
                        builtinToolExecutor,
                        mcpServerMapper,
                        mcpToolMapper,
                        mcpService,
                        mcpTransportClient,
                        skillService,
                        skillScriptExecutor,
                        subagentService,
                        accessPolicyService,
                        approvalFormatter,
                        runMapper,
                        mock(SessionMapper.class),
                        sessionFileMapper,
                        new ToolArgumentsValidator(),
                        mock(com.athena.sandbox.SandboxToolExecutor.class),
                        new AthenaProperties(),
                        noBindIdentityBinder(),
                        mock(com.athena.run.service.RunSnapshotService.class),
                        retryExecutor);
    }

    private static McpIdentityArgumentBinder noBindIdentityBinder() {
        AthenaProperties props = new AthenaProperties();
        props.getSecurity().setIdentityBoundParams(Map.of());
        return new McpIdentityArgumentBinder(mock(UserMapper.class), props);
    }

    private void allowMcpLookup(McpServerEntity server, McpToolEntity tool) {
        when(mcpToolMapper.selectByFunctionName(tool.getFunctionName())).thenReturn(tool);
        when(mcpServerMapper.selectById(server.getId())).thenReturn(server);
        when(accessPolicyService.canReadTarget("usr_1", server.toAccessTarget())).thenReturn(true);
    }

    @Test
    void listsBuiltinMcpSkillsAndSubagentsFilteredByPermissions() {
        RunEntity run = new RunEntity();
        run.setId("run_1");
        run.setOwnerId("usr_1");
        run.setDepth(0);

        McpServerEntity srv = new McpServerEntity();
        srv.setId("srv_1");
        srv.setVisibilityScope(VisibilityScope.COMPANY);
        srv.setEnabled(true);
        when(mcpServerMapper.selectList(any())).thenReturn(List.of(srv));
        when(accessPolicyService.filterReadableTargets(
                        eq("usr_1"), eq(ResourceType.MCP_SERVER), any()))
                .thenReturn(
                        List.of(
                                new ResourceAccessTarget(
                                        ResourceType.MCP_SERVER,
                                        "srv_1",
                                        VisibilityScope.COMPANY,
                                        null,
                                        null)));

        McpToolEntity mcpTool = new McpToolEntity();
        mcpTool.setId("tool_1");
        mcpTool.setServerId("srv_1");
        mcpTool.setFunctionName("mcp__crm_query_customer");
        mcpTool.setDescription("查询客户");
        mcpTool.setRequiresApproval(true);
        mcpTool.setInputSchemaJson(Map.of("type", "object", "properties", Map.of()));
        when(mcpToolMapper.selectList(any())).thenReturn(List.of(mcpTool));
        allowMcpLookup(srv, mcpTool);

        SkillEntity skill = new SkillEntity();
        skill.setId("skill_1");
        skill.setSlug("weekly-report");
        skill.setFormat(SkillFormat.MARKDOWN);
        skill.setCurrentVersionId("ver_1");
        when(skillService.listEnabledSkillsForUser("usr_1")).thenReturn(List.of(skill));

        SubagentEntity sub = new SubagentEntity();
        sub.setId("sub_1");
        sub.setSlug("reviewer");
        sub.setName("代码审查");
        when(subagentService.listEnabledSubagentsForUser("usr_1")).thenReturn(List.of(sub));

        List<Map<String, Object>> tools = bridge.listToolsForRun(run, ToolOptions.DEFAULT);
        List<String> names =
                tools.stream()
                        .map(t -> (String) ((Map<?, ?>) t.get("function")).get("name"))
                        .toList();

        assertTrue(names.contains("memory_save"));
        assertTrue(names.contains("mcp__crm_query_customer"));
        assertTrue(names.contains("skill_load"));
        assertTrue(names.contains("dispatch_subagents"));

        PreparedToolCall builtinIns =
                bridge.prepareToolCall(
                        run,
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "c_meta_b",
                                "memory_save",
                                "{\"content\":\"偏好简洁回复\"}", null, ToolOptions.DEFAULT));
        assertFalse(builtinIns.requiresApproval());
        assertTrue(builtinIns.isValid());
        assertEquals("builtin_memory_save", builtinIns.toolId());
        assertEquals("builtin", builtinIns.toolKind());

        PreparedToolCall mcpIns =
                bridge.prepareToolCall(
                        run,
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "c_meta_m",
                                "mcp__crm_query_customer",
                                "{}", null, ToolOptions.DEFAULT));
        assertTrue(mcpIns.requiresApproval());
        assertTrue(mcpIns.isValid());
        assertEquals("tool_1", mcpIns.toolId());
        assertEquals("mcp", mcpIns.toolKind());
    }

    @Test
    void routesBuiltinAndMcpToolCallsCorrectly() throws Exception {
        when(builtinToolExecutor.execute(eq("memory_save"), any(), any()))
                .thenReturn(BuiltinToolExecutor.okResult("saved", "已保存", Map.of("id", "mem_1")));
        ToolExecutionResult builtinRes =
                bridge.executeToolCall(null, 
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "call_1",
                                "memory_save",
                                "{\"content\":\"使用简洁中文\"}", null, ToolOptions.DEFAULT));
        assertTrue(builtinRes.success());
        verify(builtinToolExecutor).execute(eq("memory_save"), any(), any());

        // 验证 MCP 工具调用与结果白名单投影
        McpServerEntity srv = new McpServerEntity();
        srv.setId("srv_1");
        srv.setTransport(McpTransport.STREAMABLE_HTTP);
        srv.setVisibilityScope(VisibilityScope.COMPANY);
        srv.setEnabled(true);
        srv.setConfig(new StreamableHttpConfig("https://mcp.corp.internal/rpc"));
        McpToolEntity mcpTool = new McpToolEntity();
        mcpTool.setId("tool_1");
        mcpTool.setServerId("srv_1");
        mcpTool.setRemoteName("query_crm");
        mcpTool.setFunctionName("mcp__crm_query_crm");
        mcpTool.setResultLabelsJson(Map.of("customer_name", "客户名称"));
        allowMcpLookup(srv, mcpTool);
        when(mcpService.decryptServerSecrets(srv)).thenReturn(Map.of("Authorization", "Bearer t"));
        when(mcpTransportClient.callTool(any(), any(), eq("query_crm"), any(), any()))
                .thenReturn(
                        new ObjectMapper()
                                .readTree(
                                        "{\"content\":[{\"type\":\"text\",\"text\":\"{\\\"customer_name\\\":\\\"字节\\\"}\"}]}"));

        ToolExecutionResult mcpRes =
                bridge.executeToolCall(null, 
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "call_2",
                                "mcp__crm_query_crm",
                                "{\"id\":\"123\"}", null, ToolOptions.DEFAULT));
        assertTrue(mcpRes.success());
        assertEquals("{\"customer_name\":\"字节\"}", mcpRes.outputText());
        assertEquals("ok", mcpRes.outcome().get("status"));
    }

    @Test
    void singleMcpLookupRechecksVisibilityAndServerStatusWithoutLoadingTheCatalog() {
        McpServerEntity server = new McpServerEntity();
        server.setId("srv_hr");
        server.setEnabled(true);
        server.setVisibilityScope(VisibilityScope.DEPARTMENT);
        server.setOwnerDepartmentId("dept_hr");
        McpToolEntity tool = new McpToolEntity();
        tool.setId("tool_lookup");
        tool.setServerId(server.getId());
        tool.setFunctionName("mcp__hr_lookup");
        when(mcpToolMapper.selectByFunctionName("mcp__hr_lookup")).thenReturn(tool);
        when(mcpServerMapper.selectById("srv_hr")).thenReturn(server);
        ResourceAccessTarget target = new ResourceAccessTarget(
                ResourceType.MCP_SERVER, "srv_hr", VisibilityScope.DEPARTMENT, null, "dept_hr");
        when(accessPolicyService.canReadTarget("usr_1", target)).thenReturn(true, false);

        ToolExecutionContext context =
                new ToolExecutionContext("run_1", "sess_1", "usr_1", "call_1", "mcp__hr_lookup", "{}", null, ToolOptions.DEFAULT);
        assertTrue(bridge.prepareToolCall(null, context).isValid());
        assertEquals("tool_unavailable", bridge.executeToolCall(null, context).errorCode());

        when(accessPolicyService.canReadTarget("usr_1", target)).thenReturn(true);
        server.setEnabled(false);
        assertEquals("tool_unavailable", bridge.executeToolCall(null, context).errorCode());
        server.setEnabled(true);
        server.setDeletedAt(java.time.Instant.EPOCH);
        assertEquals("tool_unavailable", bridge.executeToolCall(null, context).errorCode());
        verify(mcpToolMapper, never()).selectList(any());
        verify(mcpServerMapper, never()).selectList(any());
        verifyNoInteractions(mcpTransportClient);
    }

    @Test
    void explicitInterceptorReceivesOnlyValidatedCalls() {
        var interceptor = mock(ToolInterceptor.class);
        var options = new ToolOptions(null, null, null, RetrievalOptions.DEFAULT, interceptor);
        var invalid = new ToolExecutionContext("run_1", "sess_1", "usr_1", "bad", "memory_save",
                "{}", null, options);
        assertFalse(bridge.executeToolCall(null, invalid).success());
        verifyNoInteractions(interceptor, builtinToolExecutor);

        when(interceptor.intercept(
                "memory_save", Map.of("content", "测试偏好"), ToolInterceptTarget.BUILTIN))
                .thenReturn(new ToolExecutionResult(true, "stored", null, Map.of(), true));
        var valid = new ToolExecutionContext("run_1", "sess_1", "usr_1", "good", "memory_save",
                "{\"content\":\"测试偏好\"}", null, options);
        var result = bridge.executeToolCall(null, valid);
        assertTrue(result.mocked());
        assertEquals("stored", result.outputText());
        verifyNoInteractions(builtinToolExecutor);

        McpToolEntity mcpTool = new McpToolEntity();
        mcpTool.setId("tool_write");
        mcpTool.setServerId("srv_1");
        mcpTool.setFunctionName("mcp__crm_create");
        mcpTool.setRemoteName("crm_create");
        mcpTool.setSideEffectLevel(ToolSideEffectLevel.WRITE);
        mcpTool.setInputSchemaJson(Map.of("type", "object", "properties", Map.of()));
        McpServerEntity server = new McpServerEntity();
        server.setId("srv_1");
        server.setEnabled(true);
        server.setVisibilityScope(VisibilityScope.COMPANY);
        server.setTransport(McpTransport.STREAMABLE_HTTP);
        server.setConfig(new StreamableHttpConfig("https://example.com/mcp"));
        allowMcpLookup(server, mcpTool);
        when(interceptor.intercept(
                "mcp__crm_create", Map.of(), new ToolInterceptTarget(true, "WRITE")))
                .thenReturn(ToolExecutionResult.error("eval_tool_execution_blocked", "blocked"));
        var mcpCall = new ToolExecutionContext("run_1", "sess_1", "usr_1", "mcp1", "mcp__crm_create",
                "{}", null, options);
        var mcpResult = bridge.executeToolCall(null, mcpCall);
        assertFalse(mcpResult.success());
        assertEquals("eval_tool_execution_blocked", mcpResult.errorCode());
        verifyNoInteractions(mcpTransportClient);
    }

    @Test
    void routesSkillLoadCall() {
        SkillEntity skill = new SkillEntity();
        skill.setId("skill_1");
        skill.setSlug("weekly-report");
        skill.setCurrentVersionId("ver_1");
        SkillVersionEntity ver = new SkillVersionEntity();
        ver.setId("ver_1");
        ver.setGuide("# 周报规范");

        when(skillService.listEnabledSkillsForUser("usr_1")).thenReturn(List.of(skill));
        when(skillService.getVersionEntity("ver_1")).thenReturn(ver);
        when(skillScriptExecutor.loadSkillGuide(skill, ver)).thenReturn("# 周报规范");

        ToolExecutionResult res =
                bridge.executeToolCall(null, 
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "call_3",
                                "skill_load",
                                "{\"slug\":\"weekly-report\"}", null, ToolOptions.DEFAULT));
        assertTrue(res.success());
        assertEquals("# 周报规范", res.outputText());
        assertEquals("ok", res.outcome().get("status"));
    }

    @Test
    void returnsErrorOutcomeStatusWhenSkillMissing() {
        when(skillService.listEnabledSkillsForUser("usr_1")).thenReturn(List.of());

        ToolExecutionResult res =
                bridge.executeToolCall(null, 
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "call_4",
                                "skill_load",
                                "{\"slug\":\"not-exists\"}", null, ToolOptions.DEFAULT));
        assertFalse(res.success());
        assertEquals("skill_not_found", res.errorCode());
        assertEquals("error", res.outcome().get("status"));
    }

    @Test
    void rejectsMalformedTrailingAndNonObjectJsonWithoutInvokingHandlers() {
        ToolExecutionResult syntaxErr =
                bridge.executeToolCall(null, 
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "call_bad_1",
                                "memory_save",
                                "{\"content\":", null, ToolOptions.DEFAULT));
        assertFalse(syntaxErr.success());
        assertEquals("tool_arguments_invalid", syntaxErr.errorCode());
        assertTrue(syntaxErr.outputText().contains("合法的 JSON 对象"));

        ToolExecutionResult trailingErr =
                bridge.executeToolCall(null, 
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "call_bad_2",
                                "memory_save",
                                "{\"content\":\"hi\"}{\"extra\":1}", null, ToolOptions.DEFAULT));
        assertFalse(trailingErr.success());
        assertEquals("tool_arguments_invalid", trailingErr.errorCode());

        ToolExecutionResult arrayErr =
                bridge.executeToolCall(null, 
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "call_bad_3",
                                "list_session_files",
                                "[1,2]", null, ToolOptions.DEFAULT));
        assertFalse(arrayErr.success());
        assertEquals("tool_arguments_invalid", arrayErr.errorCode());

        verifyNoInteractions(builtinToolExecutor);
    }

    @Test
    void validatesMcpInputSchemaBeforeExecutionAndPreApproval() throws Exception {
        McpServerEntity srv = new McpServerEntity();
        srv.setId("srv_1");
        srv.setTransport(McpTransport.STREAMABLE_HTTP);
        srv.setVisibilityScope(VisibilityScope.COMPANY);
        srv.setEnabled(true);
        srv.setConfig(new StreamableHttpConfig("https://mcp.corp.internal/rpc"));
        McpToolEntity mcpTool = new McpToolEntity();
        mcpTool.setId("tool_1");
        mcpTool.setServerId("srv_1");
        mcpTool.setRemoteName("submit_leave");
        mcpTool.setFunctionName("mcp__hroa_submit_leave");
        mcpTool.setRequiresApproval(true);
        mcpTool.setInputSchemaJson(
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
                                "leave_type", Map.of("type", "string", "enum", List.of("annual", "sick")),
                                "days", Map.of("type", "integer", "minimum", 1)),
                        "required",
                        List.of("leave_type", "days"),
                        "additionalProperties",
                        false));
        allowMcpLookup(srv, mcpTool);

        // 审批前置校验拦截缺少必填参数
        PreparedToolCall missingIns =
                bridge.prepareToolCall(
                        null,
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "call_m1",
                                "mcp__hroa_submit_leave",
                                "{\"leave_type\":\"annual\"}", null, ToolOptions.DEFAULT));
        assertFalse(missingIns.isValid());
        assertEquals("tool_arguments_invalid", missingIns.validationError().errorCode());
        assertTrue(missingIns.validationError().outputText().contains("days"));

        // 枚举非法 / 整数接收浮点 / 未声明额外参数 -> 拦截且不调用远端 MCP
        ToolExecutionResult invalidEnum =
                bridge.executeToolCall(null, 
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "call_m2",
                                "mcp__hroa_submit_leave",
                                "{\"leave_type\":\"other\",\"days\":1.5,\"extra\":1}", null, ToolOptions.DEFAULT));
        assertFalse(invalidEnum.success());
        assertEquals("tool_arguments_invalid", invalidEnum.errorCode());
        verify(mcpTransportClient, never()).callTool(any(), any(), any(), any(), any());

        // 合法参数（含 anyOf null）通过审批预校验并成功调用远端 MCP
        String validArgs = "{\"employee_no\":null,\"leave_type\":\"annual\",\"days\":2}";
        assertTrue(
                bridge.prepareToolCall(
                                null,
                                new ToolExecutionContext(
                                        "run_1",
                                        "sess_1",
                                        "usr_1",
                                        "call_m3",
                                        "mcp__hroa_submit_leave",
                                        validArgs, null, ToolOptions.DEFAULT))
                        .isValid());
        when(mcpService.decryptServerSecrets(srv)).thenReturn(Map.of());
        when(mcpTransportClient.callTool(any(), any(), eq("submit_leave"), any(), any()))
                .thenReturn(
                        new ObjectMapper()
                                .readTree("{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}]}"));
        ToolExecutionResult okRes =
                bridge.executeToolCall(null, 
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "call_m3",
                                "mcp__hroa_submit_leave",
                                validArgs, null, ToolOptions.DEFAULT));
        assertTrue(okRes.success());
        verify(mcpTransportClient).callTool(any(), any(), eq("submit_leave"), any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void alignsBuiltinToolSchemasWithRuntimeArguments() {
        RunEntity run = new RunEntity();
        run.setId("run_1");
        run.setOwnerId("usr_1");
        run.setDepth(0);
        when(mcpServerMapper.selectList(any())).thenReturn(List.of());
        when(skillService.listEnabledSkillsForUser("usr_1")).thenReturn(List.of());
        when(subagentService.listEnabledSubagentsForUser("usr_1")).thenReturn(List.of());

        List<Map<String, Object>> tools = bridge.listToolsForRun(run, ToolOptions.DEFAULT);
        Map<String, Map<String, Object>> schemaByName = new java.util.HashMap<>();
        for (Map<String, Object> t : tools) {
            Map<String, Object> fn = (Map<String, Object>) t.get("function");
            schemaByName.put(
                    (String) fn.get("name"), (Map<String, Object>) fn.get("parameters"));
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

        when(builtinToolExecutor.execute(any(), any(), any()))
                .thenReturn(BuiltinToolExecutor.okResult("ok", "ok", Map.of()));

        assertTrue(
                bridge.executeToolCall(null, 
                                new ToolExecutionContext(
                                        "run_1",
                                        "sess_1",
                                        "usr_1",
                                        "c1",
                                        "list_session_files",
                                        "{\"limit\":10,\"after_file_id\":\"file_0\"}", null, ToolOptions.DEFAULT))
                        .success());
        assertFalse(
                bridge.executeToolCall(null, 
                                new ToolExecutionContext(
                                        "run_1",
                                        "sess_1",
                                        "usr_1",
                                        "c2",
                                        "list_session_files",
                                        "{\"limit\":101}", null, ToolOptions.DEFAULT))
                        .success());
        assertFalse(
                bridge.executeToolCall(null, 
                                new ToolExecutionContext(
                                        "run_1",
                                        "sess_1",
                                        "usr_1",
                                        "c3",
                                        "list_session_files",
                                        "{\"unknown\":1}", null, ToolOptions.DEFAULT))
                        .success());

        assertTrue(
                bridge.executeToolCall(null, 
                                new ToolExecutionContext(
                                        "run_1",
                                        "sess_1",
                                        "usr_1",
                                        "c4",
                                        "read_session_file",
                                        "{\"file_id\":\"f1\",\"offset\":0,\"limit_bytes\":1024}", null, ToolOptions.DEFAULT))
                        .success());
        assertFalse(
                bridge.executeToolCall(null, 
                                new ToolExecutionContext(
                                        "run_1",
                                        "sess_1",
                                        "usr_1",
                                        "c5",
                                        "read_session_file",
                                        "{\"file_id\":\"f1\",\"offset\":-1}", null, ToolOptions.DEFAULT))
                        .success());

        assertFalse(
                bridge.executeToolCall(null, 
                                new ToolExecutionContext(
                                        "run_1",
                                        "sess_1",
                                        "usr_1",
                                        "c6",
                                        "knowledge_search",
                                        "{\"query\":\"差旅\",\"limit\":9}", null, ToolOptions.DEFAULT))
                        .success());
        assertFalse(
                bridge.executeToolCall(null, 
                                new ToolExecutionContext(
                                        "run_1",
                                        "sess_1",
                                        "usr_1",
                                        "c7",
                                        "knowledge_search",
                                        "{\"query\":\"差旅\",\"limit\":1.5}", null, ToolOptions.DEFAULT))
                        .success());
    }

    @Test
    void validatesSkillExecuteScriptSchemaAndDispatchSubagentsBeforeExecution() {
        SkillEntity skill = new SkillEntity();
        skill.setId("skill_1");
        skill.setSlug("payroll-calc");
        skill.setCurrentVersionId("ver_1");
        SkillVersionEntity ver = new SkillVersionEntity();
        ver.setId("ver_1");
        ver.setManifest(
                Map.of(
                        "scripts",
                        List.of(
                                Map.of(
                                        "path",
                                        "scripts/calc.py",
                                        "label",
                                        "薪资核算",
                                        "purpose",
                                        "按月计算",
                                        "parameters",
                                        Map.of(
                                                "type",
                                                "object",
                                                "properties",
                                                Map.of(
                                                        "month",
                                                        Map.of(
                                                                "type",
                                                                "string",
                                                                "pattern",
                                                                "^\\d{4}-\\d{2}$")),
                                                "required",
                                                List.of("month"),
                                                "additionalProperties",
                                                false)))));
        when(skillService.listEnabledSkillsForUser("usr_1")).thenReturn(List.of(skill));
        when(skillService.getVersionEntity("ver_1")).thenReturn(ver);

        // 外层 parameters 非 object -> 拦截
        ToolExecutionResult nonObjParams =
                bridge.executeToolCall(null, 
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "c_s1",
                                "skill_execute",
                                "{\"slug\":\"payroll-calc\",\"script_path\":\"scripts/calc.py\",\"parameters\":\"bad\"}", null, ToolOptions.DEFAULT));
        assertFalse(nonObjParams.success());
        assertEquals("tool_arguments_invalid", nonObjParams.errorCode());

        // 内层脚本参数不符合 manifest Schema -> 审批前置与执行均拦截
        ToolExecutionContext badInnerCtx =
                new ToolExecutionContext(
                        "run_1",
                        "sess_1",
                        "usr_1",
                        "c_s2",
                        "skill_execute",
                        "{\"slug\":\"payroll-calc\",\"script_path\":\"scripts/calc.py\",\"parameters\":{\"month\":\"invalid\"}}", null, ToolOptions.DEFAULT);
        PreparedToolCall preCheckErr = bridge.prepareToolCall(null, badInnerCtx);
        assertFalse(preCheckErr.isValid());
        assertEquals("tool_arguments_invalid", preCheckErr.validationError().errorCode());
        assertTrue(preCheckErr.validationError().outputText().contains("parameters.month"));

        ToolExecutionResult execErr = bridge.executeToolCall(null, badInnerCtx);
        assertFalse(execErr.success());
        assertEquals("tool_arguments_invalid", execErr.errorCode());
        verifyNoInteractions(skillScriptExecutor);

        // 内层脚本参数合法 -> 审批前置校验放行
        ToolExecutionContext validSkillCtx =
                new ToolExecutionContext(
                        "run_1",
                        "sess_1",
                        "usr_1",
                        "c_s3",
                        "skill_execute",
                        "{\"slug\":\"payroll-calc\",\"script_path\":\"scripts/calc.py\",\"parameters\":{\"month\":\"2026-11\"}}", null, ToolOptions.DEFAULT);
        assertTrue(bridge.prepareToolCall(null, validSkillCtx).isValid());

        // dispatch_subagents 缺少 task 或类型错误 -> 参数校验拦截；合法参数校验放行，但直接同步执行返回异步调度提示
        ToolExecutionResult badDispatch =
                bridge.executeToolCall(null, 
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "c_d1",
                                "dispatch_subagents",
                                "{\"subagent_slug\":123}", null, ToolOptions.DEFAULT));
        assertFalse(badDispatch.success());
        assertEquals("tool_arguments_invalid", badDispatch.errorCode());

        ToolExecutionContext validDispatchCtx =
                new ToolExecutionContext(
                        "run_1",
                        "sess_1",
                        "usr_1",
                        "c_d2",
                        "dispatch_subagents",
                        "{\"subagent_slug\":\"analyst\",\"task\":\"分析任务\"}", null, ToolOptions.DEFAULT);
        assertTrue(bridge.prepareToolCall(null, validDispatchCtx).isValid());
        ToolExecutionResult directDispatchRes = bridge.executeToolCall(null, validDispatchCtx);
        assertFalse(directDispatchRes.success());
        assertEquals("subagent_async_dispatch_required", directDispatchRes.errorCode());
    }

    @Test
    void subagentRunFiltersListToolsAndBlocksUnauthorizedCalls() {
        RunEntity subRun = new RunEntity();
        subRun.setId("sub_run_1");
        subRun.setOwnerId("usr_1");
        subRun.setDepth(1);
        subRun.setToolSnapshot(
                new RunToolSnapshot(List.of("builtin_knowledge_search", "mcp_tool_allowed"), null, null));

        McpServerEntity srv = new McpServerEntity();
        srv.setId("srv_1");
        srv.setVisibilityScope(VisibilityScope.COMPANY);
        srv.setEnabled(true);
        when(mcpServerMapper.selectList(any())).thenReturn(List.of(srv));
        when(accessPolicyService.filterReadableTargets(
                        eq("usr_1"), eq(ResourceType.MCP_SERVER), any()))
                .thenReturn(
                        List.of(
                                new ResourceAccessTarget(
                                        ResourceType.MCP_SERVER,
                                        "srv_1",
                                        VisibilityScope.COMPANY,
                                        null,
                                        null)));

        McpToolEntity allowedMcp = new McpToolEntity();
        allowedMcp.setId("mcp_tool_allowed");
        allowedMcp.setServerId("srv_1");
        allowedMcp.setFunctionName("mcp__crm_search");
        allowedMcp.setDescription("搜索客户");
        allowedMcp.setInputSchemaJson(Map.of("type", "object", "properties", Map.of()));

        McpToolEntity forbiddenMcp = new McpToolEntity();
        forbiddenMcp.setId("mcp_tool_forbidden");
        forbiddenMcp.setServerId("srv_1");
        forbiddenMcp.setFunctionName("mcp__crm_delete");
        forbiddenMcp.setDescription("删除客户");
        forbiddenMcp.setInputSchemaJson(Map.of("type", "object", "properties", Map.of()));

        when(mcpToolMapper.selectList(any())).thenReturn(List.of(allowedMcp, forbiddenMcp));
        allowMcpLookup(srv, allowedMcp);
        allowMcpLookup(srv, forbiddenMcp);
        when(skillService.listEnabledSkillsForUser("usr_1")).thenReturn(List.of());
        when(runMapper.selectById("sub_run_1")).thenReturn(subRun);

        List<Map<String, Object>> tools = bridge.listToolsForRun(subRun, ToolOptions.DEFAULT);
        List<String> names =
                tools.stream()
                        .map(t -> (String) ((Map<?, ?>) t.get("function")).get("name"))
                        .toList();
        assertEquals(List.of("knowledge_search", "mcp__crm_search"), names);

        // 禁止嵌套委派
        ToolExecutionContext nestedCtx =
                new ToolExecutionContext(
                        "sub_run_1",
                        "sess_1",
                        "usr_1",
                        "c_nested",
                        "dispatch_subagents",
                        "{\"subagent_slug\":\"analyst\",\"task\":\"嵌套\"}", null, ToolOptions.DEFAULT);
        assertEquals(
                "subagent_tool_forbidden",
                bridge.prepareToolCall(subRun, nestedCtx).validationError().errorCode());
        assertEquals("subagent_tool_forbidden", bridge.executeToolCall(null, nestedCtx).errorCode());

        // 禁止未授权内置工具
        ToolExecutionContext unauthorizedBuiltin =
                new ToolExecutionContext(
                        "sub_run_1",
                        "sess_1",
                        "usr_1",
                        "c_mem",
                        "memory_save",
                        "{\"content\":\"secret\"}", null, ToolOptions.DEFAULT);
        assertEquals(
                "subagent_tool_forbidden",
                bridge.prepareToolCall(subRun, unauthorizedBuiltin).validationError().errorCode());
        assertEquals(
                "subagent_tool_forbidden",
                bridge.executeToolCall(null, unauthorizedBuiltin).errorCode());

        // 禁止未授权 MCP 工具
        ToolExecutionContext unauthorizedMcp =
                new ToolExecutionContext(
                        "sub_run_1", "sess_1", "usr_1", "c_del", "mcp__crm_delete", "{}", null, ToolOptions.DEFAULT);
        assertEquals(
                "subagent_tool_forbidden",
                bridge.prepareToolCall(subRun, unauthorizedMcp).validationError().errorCode());

        // 授权的内置与 MCP 工具校验放行
        assertTrue(
                bridge.prepareToolCall(
                                subRun,
                                new ToolExecutionContext(
                                        "sub_run_1",
                                        "sess_1",
                                        "usr_1",
                                        "c_kb",
                                        "knowledge_search",
                                        "{\"query\":\"规范\"}", null, ToolOptions.DEFAULT))
                        .isValid());
        assertTrue(
                bridge.prepareToolCall(
                                subRun,
                                new ToolExecutionContext(
                                        "sub_run_1", "sess_1", "usr_1", "c_crm", "mcp__crm_search", "{}", null, ToolOptions.DEFAULT))
                        .isValid());
    }

    @Test
    void mapsMcpIsErrorTrueToFailedOutcomePreservingBusinessMessage() throws Exception {
        McpServerEntity srv = new McpServerEntity();
        srv.setId("srv_1");
        srv.setTransport(McpTransport.STREAMABLE_HTTP);
        srv.setVisibilityScope(VisibilityScope.COMPANY);
        srv.setEnabled(true);
        srv.setConfig(new StreamableHttpConfig("https://mcp.corp.internal/rpc"));
        McpToolEntity mcpTool = new McpToolEntity();
        mcpTool.setId("tool_1");
        mcpTool.setServerId("srv_1");
        mcpTool.setRemoteName("submit_leave");
        mcpTool.setFunctionName("mcp__hroa_submit_leave");
        mcpTool.setInputSchemaJson(Map.of("type", "object", "properties", Map.of()));
        allowMcpLookup(srv, mcpTool);
        when(mcpService.decryptServerSecrets(srv)).thenReturn(Map.of());
        when(mcpTransportClient.callTool(any(), any(), eq("submit_leave"), any(), any()))
                .thenReturn(
                        new ObjectMapper()
                                .readTree(
                                        "{\"content\":[{\"type\":\"text\",\"text\":\"leave_balance_insufficient: 余额不足\"}],\"isError\":true}"));

        ToolExecutionResult res =
                bridge.executeToolCall(null, 
                        new ToolExecutionContext(
                                "run_1", "sess_1", "usr_1", "c_err", "mcp__hroa_submit_leave", "{}", null, ToolOptions.DEFAULT));

        assertFalse(res.success());
        assertEquals("mcp_tool_error", res.errorCode());
        assertEquals("leave_balance_insufficient: 余额不足", res.outputText());
        assertEquals("error", res.outcome().get("status"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void buildsSafeSkillProjectionAndPassesToolCallRecordIdToScriptExecutor() {
        RunEntity run = new RunEntity();
        run.setId("run_1");
        run.setSessionId("sess_1");
        run.setOwnerId("usr_1");
        run.setInputFileIds(List.of("file_1"));

        SessionFileEntity file = new SessionFileEntity();
        file.setId("file_1");
        file.setSessionId("sess_1");
        file.setFilename("notes.csv");
        file.setMimeType("text/csv");
        file.setSizeBytes(128L);
        when(sessionFileMapper.selectById("file_1")).thenReturn(file);

        SkillEntity skill = new SkillEntity();
        skill.setId("skill_1");
        skill.setSlug("hr-audit");
        skill.setCurrentVersionId("ver_1");
        skill.setScriptRequiresApproval(true);

        SkillVersionEntity ver = new SkillVersionEntity();
        ver.setId("ver_1");
        ver.setLabel("v2");
        ver.setOrdinal(2);
        ver.setManifest(
                Map.of(
                        "name",
                        "HR月度合规审计",
                        "scripts",
                        List.of(
                                Map.of(
                                        "path",
                                        "scripts/audit.py",
                                        "label",
                                        "月度风控扫描",
                                        "purpose",
                                        "扫描年假结转与分段计薪风险",
                                        "parameters",
                                        Map.of(
                                                "type",
                                                "object",
                                                "properties",
                                                Map.of(
                                                        "month",
                                                        Map.of(
                                                                "type",
                                                                "string",
                                                                "title",
                                                                "核算月份")))))));
        when(skillService.listEnabledSkillsForUser("usr_1")).thenReturn(List.of(skill));
        when(skillService.getVersionEntity("ver_1")).thenReturn(ver);

        PreparedToolCall loadIns =
                bridge.prepareToolCall(
                        run,
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "call_load",
                                "skill_load",
                                "{\"slug\":\"hr-audit\"}", null, ToolOptions.DEFAULT));
        assertTrue(loadIns.isValid());
        assertFalse(loadIns.requiresApproval());
        assertNotNull(loadIns.safeSkillProjection());
        assertEquals("HR月度合规审计", loadIns.safeSkillProjection().get("skill_name"));
        assertEquals("v2", loadIns.safeSkillProjection().get("skill_version_label"));
        assertEquals(true, loadIns.safeSkillProjection().get("can_approve"));

        PreparedToolCall execIns =
                bridge.prepareToolCall(
                        run,
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "call_exec",
                                "skill_execute",
                                "{\"slug\":\"hr-audit\",\"script_path\":\"scripts/audit.py\",\"parameters\":{\"month\":\"2026-12\",\"internal_token\":\"x\"}}", null, ToolOptions.DEFAULT));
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

        List<Map<String, Object>> inputFiles = (List<Map<String, Object>>) proj.get("input_files");
        assertEquals(1, inputFiles.size());
        assertEquals("notes.csv", inputFiles.get(0).get("filename"));

        List<Map<String, Object>> paramSummary =
                (List<Map<String, Object>>) proj.get("parameter_summary");
        assertEquals(1, paramSummary.size());
        assertEquals("核算月份", paramSummary.get(0).get("label"));
        assertEquals("2026-12", paramSummary.get(0).get("value"));

        when(runMapper.selectById("run_1")).thenReturn(run);
        when(skillScriptExecutor.executeScript(
                        eq("run_1"),
                        eq("sess_1"),
                        eq("rtcall_db_123"),
                        eq(skill),
                        eq(ver),
                        eq("scripts/audit.py"),
                        any(),
                        eq(List.of("file_1")),
                        eq("usr_1")))
                .thenReturn(
                        new SkillScriptExecutor.ScriptExecutionOutcome(
                                true, "skillexec_1", "{\"ok\":true}", null));

        ToolExecutionResult execRes =
                bridge.executeToolCall(null, 
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "call_exec",
                                "skill_execute",
                                "{\"slug\":\"hr-audit\",\"script_path\":\"scripts/audit.py\",\"parameters\":{\"month\":\"2026-12\"}}",
                                "rtcall_db_123", ToolOptions.DEFAULT));
        assertTrue(execRes.success());
        verify(skillScriptExecutor)
                .executeScript(
                        eq("run_1"),
                        eq("sess_1"),
                        eq("rtcall_db_123"),
                        eq(skill),
                        eq(ver),
                        eq("scripts/audit.py"),
                        any(),
                        eq(List.of("file_1")),
                        eq("usr_1"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void listToolsEnrichesSkillAndSubagentDescriptionsAndSkillLoadAppendsSchema() {
        SkillEntity skill = new SkillEntity();
        skill.setId("skill_pkg");
        skill.setSlug("hr-monthly-compliance-audit");
        skill.setFormat(SkillFormat.PACKAGE);
        skill.setEnabled(true);
        skill.setScriptRequiresApproval(true);
        skill.setCurrentVersionId("ver_pkg");

        SkillVersionEntity ver = new SkillVersionEntity();
        ver.setId("ver_pkg");
        ver.setSkillId("skill_pkg");
        ver.setOrdinal(1);
        ver.setLabel("v1");
        ver.setGuide("# 审计操作指南");
        ver.setManifest(
                Map.of(
                        "name",
                        "HR月度合规审计",
                        "description",
                        "执行发薪合规核验并提交发薪批次",
                        "files",
                        List.of(
                                Map.of(
                                        "path",
                                        "SKILL.md",
                                        "size_bytes",
                                        100,
                                        "sha256",
                                        "a",
                                        "text",
                                        true),
                                Map.of(
                                        "path",
                                        "references/policy.md",
                                        "size_bytes",
                                        50,
                                        "sha256",
                                        "b",
                                        "text",
                                        true)),
                        "scripts",
                        List.of(
                                Map.of(
                                        "path",
                                        "scripts/audit_hr_payroll.py",
                                        "label",
                                        "月度薪酬审计",
                                        "purpose",
                                        "扫描考勤与休假异常",
                                        "parameters",
                                        Map.of(
                                                "type",
                                                "object",
                                                "required",
                                                List.of("month", "employees"),
                                                "properties",
                                                Map.of(
                                                        "month",
                                                        Map.of("type", "string"),
                                                        "employees",
                                                        Map.of("type", "array")))))));

        when(skillService.listEnabledSkillsForUser("usr_1")).thenReturn(List.of(skill));
        when(skillService.getVersionEntity("ver_pkg")).thenReturn(ver);
        when(skillScriptExecutor.loadSkillGuide(skill, ver)).thenReturn("# 审计操作指南");

        SubagentEntity sub = new SubagentEntity();
        sub.setId("sub_1");
        sub.setSlug("hr_offboarding_auditor");
        sub.setName("离职风控审计专员");
        sub.setDescription("核验离职审批与社保停保闭环");
        when(subagentService.listEnabledSubagentsForUser("usr_1")).thenReturn(List.of(sub));

        RunEntity run = new RunEntity();
        run.setId("run_1");
        run.setOwnerId("usr_1");
        run.setDepth(0);
        run.setSkillSnapshot(new RunSkillSnapshot(1, List.of("skill_pkg"), null));

        List<Map<String, Object>> tools = bridge.listToolsForRun(run, ToolOptions.DEFAULT);
        Map<String, Map<String, Object>> byName = new LinkedHashMap<>();
        for (Map<String, Object> t : tools) {
            Map<String, Object> fn = (Map<String, Object>) t.get("function");
            byName.put((String) fn.get("name"), fn);
        }

        assertTrue(byName.containsKey("skill_load"));
        assertTrue(byName.containsKey("skill_read_resource"));
        assertTrue(byName.containsKey("skill_execute"));
        assertTrue(byName.containsKey("dispatch_subagents"));

        String skillLoadDesc = (String) byName.get("skill_load").get("description");
        assertTrue(skillLoadDesc.contains("hr-monthly-compliance-audit"));
        assertTrue(skillLoadDesc.contains("HR月度合规审计"));
        assertTrue(skillLoadDesc.contains("执行发薪合规核验并提交发薪批次"));
        assertTrue(skillLoadDesc.contains("[项目默认/已选]"));

        String dispatchDesc = (String) byName.get("dispatch_subagents").get("description");
        assertTrue(dispatchDesc.contains("hr_offboarding_auditor"));
        assertTrue(dispatchDesc.contains("离职风控审计专员"));
        assertTrue(dispatchDesc.contains("核验离职审批与社保停保闭环"));

        ToolExecutionResult loadRes =
                bridge.executeToolCall(null, 
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "call_load",
                                "skill_load",
                                "{\"slug\":\"hr-monthly-compliance-audit\"}", null, ToolOptions.DEFAULT));
        assertTrue(loadRes.success());
        assertTrue(loadRes.outputText().contains("# 审计操作指南"));
        assertTrue(loadRes.outputText().contains("references/policy.md"));
        assertTrue(loadRes.outputText().contains("scripts/audit_hr_payroll.py"));
        assertTrue(loadRes.outputText().contains("月度薪酬审计"));
        assertTrue(loadRes.outputText().contains("parameters Schema:"));
        assertTrue(loadRes.outputText().contains("\"employees\""));
    }

    @Test
    void sandboxExecuteSupportsDiscoveryApprovalExecutionAndSubagentFiltering() {
        SandboxToolExecutor sandboxToolExecutor = mock(SandboxToolExecutor.class);
        AthenaProperties props = new AthenaProperties();
        props.getSandbox().setToolEnabled(true);
        props.getSandbox().setToolRequiresApproval(true);

        AthenaToolExecutionBridge sandboxBridge =
                AthenaToolExecutionBridgeExtendedTest.createBridge(
                        builtinToolExecutor,
                        mcpServerMapper,
                        mcpToolMapper,
                        mcpService,
                        mcpTransportClient,
                        skillService,
                        skillScriptExecutor,
                        subagentService,
                        accessPolicyService,
                        approvalFormatter,
                        runMapper,
                        mock(SessionMapper.class),
                        sessionFileMapper,
                        new ToolArgumentsValidator(),
                        sandboxToolExecutor,
                        props,
                        noBindIdentityBinder(),
                        mock(com.athena.run.service.RunSnapshotService.class),
                        retryExecutor);

        when(sandboxToolExecutor.isAvailable()).thenReturn(true);
        when(mcpServerMapper.selectList(any())).thenReturn(List.of());
        when(skillService.listEnabledSkillsForUser("usr_1")).thenReturn(List.of());
        when(subagentService.listEnabledSubagentsForUser("usr_1")).thenReturn(List.of());

        RunEntity rootRun = new RunEntity();
        rootRun.setId("run_1");
        rootRun.setOwnerId("usr_1");
        rootRun.setDepth(0);

        List<String> rootNames =
                sandboxBridge.listToolsForRun(rootRun, ToolOptions.DEFAULT).stream()
                        .map(t -> (String) ((Map<?, ?>) t.get("function")).get("name"))
                        .toList();
        assertTrue(rootNames.contains("sandbox_execute"));

        PreparedToolCall ins =
                sandboxBridge.prepareToolCall(
                        rootRun,
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "call_sbx",
                                "sandbox_execute",
                                "{\"runtime\":\"python\",\"script\":\"print(1)\",\"purpose\":\"数据统计\"}", null, ToolOptions.DEFAULT));
        assertTrue(ins.isValid());
        assertTrue(ins.requiresApproval());
        assertEquals("builtin_sandbox_execute", ins.toolId());
        assertEquals("builtin", ins.toolKind());

        when(sandboxToolExecutor.execute(any(), any(), any()))
                .thenReturn(ToolExecutionResult.ok("1\n", Map.of("status", "ok")));
        ToolExecutionResult execRes =
                sandboxBridge.executeToolCall(null, 
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "call_sbx",
                                "sandbox_execute",
                                "{\"runtime\":\"python\",\"script\":\"print(1)\"}",
                                "rtcall_sbx_1", ToolOptions.DEFAULT));
        assertTrue(execRes.success());
        verify(sandboxToolExecutor).execute(any(), any(), any());

        // Subagent without builtin_sandbox_execute in allowed_tool_ids cannot see or invoke it
        RunEntity subWithoutSandbox = new RunEntity();
        subWithoutSandbox.setId("sub_1");
        subWithoutSandbox.setOwnerId("usr_1");
        subWithoutSandbox.setDepth(1);
        subWithoutSandbox.setToolSnapshot(
                new RunToolSnapshot(List.of("builtin_knowledge_search"), null, null));
        assertFalse(
                sandboxBridge.listToolsForRun(subWithoutSandbox, ToolOptions.DEFAULT).stream()
                        .map(t -> (String) ((Map<?, ?>) t.get("function")).get("name"))
                        .toList()
                        .contains("sandbox_execute"));
        assertEquals(
                "subagent_tool_forbidden",
                sandboxBridge
                        .prepareToolCall(
                                subWithoutSandbox,
                                new ToolExecutionContext(
                                        "sub_1",
                                        "sess_1",
                                        "usr_1",
                                        "c_sub",
                                        "sandbox_execute",
                                        "{\"runtime\":\"bash\",\"script\":\"id\"}", null, ToolOptions.DEFAULT))
                        .validationError()
                        .errorCode());

        // Subagent explicitly granted builtin_sandbox_execute can invoke it
        RunEntity subWithSandbox = new RunEntity();
        subWithSandbox.setId("sub_2");
        subWithSandbox.setOwnerId("usr_1");
        subWithSandbox.setDepth(1);
        subWithSandbox.setToolSnapshot(
                new RunToolSnapshot(List.of("builtin_sandbox_execute"), null, null));
        assertTrue(
                sandboxBridge.listToolsForRun(subWithSandbox, ToolOptions.DEFAULT).stream()
                        .map(t -> (String) ((Map<?, ?>) t.get("function")).get("name"))
                        .toList()
                        .contains("sandbox_execute"));
        assertTrue(
                sandboxBridge
                        .prepareToolCall(
                                subWithSandbox,
                                new ToolExecutionContext(
                                        "sub_2",
                                        "sess_1",
                                        "usr_1",
                                        "c_sub2",
                                        "sandbox_execute",
                                        "{\"runtime\":\"bash\",\"script\":\"echo ok\"}", null, ToolOptions.DEFAULT))
                        .isValid());

        // When isolated remote sandbox runtime is unavailable (e.g., default local mode),
        // sandbox_execute must not be exposed to LLM and direct calls must be rejected.
        when(sandboxToolExecutor.isAvailable()).thenReturn(false);
        assertFalse(
                sandboxBridge.listToolsForRun(rootRun, ToolOptions.DEFAULT).stream()
                        .map(t -> (String) ((Map<?, ?>) t.get("function")).get("name"))
                        .toList()
                        .contains("sandbox_execute"));
        assertEquals(
                "sandbox_isolation_required",
                sandboxBridge
                        .prepareToolCall(
                                rootRun,
                                new ToolExecutionContext(
                                        "run_1",
                                        "sess_1",
                                        "usr_1",
                                        "c_local",
                                        "sandbox_execute",
                                        "{\"runtime\":\"python\",\"script\":\"print(1)\"}", null, ToolOptions.DEFAULT))
                        .validationError()
                        .errorCode());
    }

    @SuppressWarnings("unchecked")
    @Test
    void bindsMcpIdentityArgumentsAndProjectsSchemaForModel() throws Exception {
        UserMapper userMapper = mock(UserMapper.class);
        UserEntity currentUser = new UserEntity();
        currentUser.setId("usr_1");
        currentUser.setEmployeeNo("MOCK006");
        currentUser.setStatus(UserStatus.ACTIVE);
        when(userMapper.selectById("usr_1")).thenReturn(currentUser);

        McpIdentityArgumentBinder identityBinder =
                new McpIdentityArgumentBinder(userMapper, new AthenaProperties());
        AthenaToolExecutionBridge boundBridge =
                AthenaToolExecutionBridgeExtendedTest.createBridge(
                        builtinToolExecutor,
                        mcpServerMapper,
                        mcpToolMapper,
                        mcpService,
                        mcpTransportClient,
                        skillService,
                        skillScriptExecutor,
                        subagentService,
                        accessPolicyService,
                        approvalFormatter,
                        runMapper,
                        mock(SessionMapper.class),
                        sessionFileMapper,
                        new ToolArgumentsValidator(),
                        mock(com.athena.sandbox.SandboxToolExecutor.class),
                        new AthenaProperties(),
                        identityBinder,
                        mock(com.athena.run.service.RunSnapshotService.class),
                        retryExecutor);

        McpServerEntity srv = new McpServerEntity();
        srv.setId("srv_hr");
        srv.setTransport(McpTransport.STREAMABLE_HTTP);
        srv.setVisibilityScope(VisibilityScope.COMPANY);
        srv.setEnabled(true);
        srv.setConfig(new StreamableHttpConfig("https://mcp.corp.internal/hr"));

        McpToolEntity mcpTool = new McpToolEntity();
        mcpTool.setId("tool_hr_terminate");
        mcpTool.setServerId("srv_hr");
        mcpTool.setRemoteName("hr_terminate");
        mcpTool.setFunctionName("mcp__hr_terminate");
        mcpTool.setDescription("办理离职");
        mcpTool.setRequiresApproval(false);
        mcpTool.setInputSchemaJson(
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
                        false));

        when(mcpServerMapper.selectList(any())).thenReturn(List.of(srv));
        when(accessPolicyService.filterReadableTargets(
                        eq("usr_1"), eq(ResourceType.MCP_SERVER), any()))
                .thenReturn(List.of(srv.toAccessTarget()));
        when(mcpToolMapper.selectList(any())).thenReturn(List.of(mcpTool));
        allowMcpLookup(srv, mcpTool);
        when(mcpService.decryptServerSecrets(srv)).thenReturn(Map.of());
        when(mcpTransportClient.callTool(any(), any(), eq("hr_terminate"), any(), any()))
                .thenReturn(
                        new ObjectMapper()
                                .readTree(
                                        "{\"isError\":false,\"content\":[{\"type\":\"text\",\"text\":\"ok\"}]}"));

        RunEntity run = new RunEntity();
        run.setId("run_hr");
        run.setOwnerId("usr_1");
        run.setDepth(0);

        List<Map<String, Object>> exposedTools = boundBridge.listToolsForRun(run, ToolOptions.DEFAULT);
        Map<String, Object> hrToolDef =
                exposedTools.stream()
                        .filter(
                                t ->
                                        "mcp__hr_terminate"
                                                .equals(
                                                        ((Map<?, ?>) t.get("function"))
                                                                .get("name")))
                        .findFirst()
                        .orElseThrow();
        Map<?, ?> params = (Map<?, ?>) ((Map<?, ?>) hrToolDef.get("function")).get("parameters");
        assertFalse(((Map<?, ?>) params.get("properties")).containsKey("operator_no"));
        assertEquals(List.of("employee_no"), params.get("required"));

        // 即使模型伪造了 ADMIN001，执行时也会被强绑定为 MOCK006，同时保留目标 employee_no=XC1001
        ToolExecutionResult res =
                boundBridge.executeToolCall(null, 
                        new ToolExecutionContext(
                                "run_hr",
                                "sess_1",
                                "usr_1",
                                "c_hr_1",
                                "mcp__hr_terminate",
                                "{\"employee_no\":\"XC1001\",\"operator_no\":\"ADMIN001\"}", null, ToolOptions.DEFAULT));
        assertTrue(res.success());

        ArgumentCaptor<Map<String, Object>> argsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(mcpTransportClient)
                .callTool(any(), any(), eq("hr_terminate"), argsCaptor.capture(), any());
        assertEquals("XC1001", argsCaptor.getValue().get("employee_no"));
        assertEquals("MOCK006", argsCaptor.getValue().get("operator_no"));
    }

    @Test
    void retriesReadOnlyMcpAndBuiltinSearchOnTransientErrorsButNeverRetriesWriteOrUnknown()
            throws Exception {
        retryExecutor.setSleeperForTest(ms -> {});
        retryExecutor.setRetryPolicyForTest(new ToolRetryPolicy(2, 10L, 50L, 10_000L, 2, 3));

        McpServerEntity srv = new McpServerEntity();
        srv.setId("srv_ro");
        srv.setTransport(McpTransport.STREAMABLE_HTTP);
        srv.setVisibilityScope(VisibilityScope.COMPANY);
        srv.setEnabled(true);
        srv.setConfig(new StreamableHttpConfig("https://mcp.corp.internal/rpc"));
        when(mcpService.decryptServerSecrets(srv)).thenReturn(Map.of());

        McpToolEntity readOnlyTool = new McpToolEntity();
        readOnlyTool.setId("tool_ro");
        readOnlyTool.setServerId("srv_ro");
        readOnlyTool.setRemoteName("ro_query");
        readOnlyTool.setFunctionName("mcp__ro_query");
        readOnlyTool.setSideEffectLevel(ToolSideEffectLevel.READ_ONLY);
        allowMcpLookup(srv, readOnlyTool);

        JsonNode okNode =
                new ObjectMapper()
                        .readTree("{\"content\":[{\"type\":\"text\",\"text\":\"ok_after_retry\"}]}");
        when(mcpTransportClient.callTool(any(), any(), eq("ro_query"), any(), any()))
                .thenThrow(new DomainException(org.springframework.http.HttpStatus.GATEWAY_TIMEOUT, "mcp_tool_timeout"))
                .thenThrow(new DomainException(org.springframework.http.HttpStatus.BAD_GATEWAY, "mcp_tool_transient_failed"))
                .thenReturn(okNode);

        ToolExecutionResult roRes =
                bridge.executeToolCall(null, 
                        new ToolExecutionContext("r1", "s1", "usr_1", "c1", "mcp__ro_query", "{}", null, ToolOptions.DEFAULT));
        assertTrue(roRes.success());
        assertEquals("ok_after_retry", roRes.outputText());
        assertEquals(3, roRes.outcome().get("attempts"));
        assertEquals(true, roRes.outcome().get("retried"));
        assertEquals(false, roRes.outcome().get("circuit_broken"));
        verify(mcpTransportClient, org.mockito.Mockito.times(3))
                .callTool(any(), any(), eq("ro_query"), any(), any());

        // WRITE / UNKNOWN MCP 工具遇瞬态超时绝不自动重试
        McpToolEntity writeTool = new McpToolEntity();
        writeTool.setId("tool_wr");
        writeTool.setServerId("srv_ro");
        writeTool.setRemoteName("wr_create");
        writeTool.setFunctionName("mcp__wr_create");
        writeTool.setSideEffectLevel(ToolSideEffectLevel.WRITE);
        allowMcpLookup(srv, writeTool);
        when(mcpTransportClient.callTool(any(), any(), eq("wr_create"), any(), any()))
                .thenThrow(new DomainException(org.springframework.http.HttpStatus.GATEWAY_TIMEOUT, "mcp_tool_timeout"));

        ToolExecutionResult wrRes =
                bridge.executeToolCall(null, 
                        new ToolExecutionContext("r1", "s1", "usr_1", "c2", "mcp__wr_create", "{}", null, ToolOptions.DEFAULT));
        assertFalse(wrRes.success());
        assertEquals("mcp_tool_timeout", wrRes.errorCode());
        assertEquals(1, wrRes.outcome().get("attempts"));
        assertEquals(false, wrRes.outcome().get("retried"));
        verify(mcpTransportClient, org.mockito.Mockito.times(1))
                .callTool(any(), any(), eq("wr_create"), any(), any());

        // READ_ONLY MCP 遇业务错误 (isError=true) 或权限错误不重试
        JsonNode bizErrNode =
                new ObjectMapper()
                        .readTree("{\"isError\":true,\"content\":[{\"type\":\"text\",\"text\":\"订单不存在\"}]}");
        when(mcpTransportClient.callTool(any(), any(), eq("ro_query"), any(), any()))
                .thenReturn(bizErrNode);
        ToolExecutionResult bizRes =
                bridge.executeToolCall(null, 
                        new ToolExecutionContext("r1", "s1", "usr_1", "c3", "mcp__ro_query", "{}", null, ToolOptions.DEFAULT));
        assertFalse(bizRes.success());
        assertEquals("mcp_tool_error", bizRes.errorCode());
        assertEquals(1, bizRes.outcome().get("attempts"));
        assertEquals(false, bizRes.outcome().get("retried"));

        // 内置只读检索工具 knowledge_search 瞬态异常自动重试成功
        when(builtinToolExecutor.execute(eq("knowledge_search"), any(), any()))
                .thenReturn(ToolExecutionResult.error("knowledge_search_unavailable", "暂时不可用"))
                .thenReturn(BuiltinToolExecutor.okResult("ok", "命中结果", Map.of("summary", "命中结果")));
        ToolExecutionResult kbRes =
                bridge.executeToolCall(null, 
                        new ToolExecutionContext(
                                "r1", "s1", "usr_1", "c4", "knowledge_search", "{\"query\":\"年假\"}", null, ToolOptions.DEFAULT));
        assertTrue(kbRes.success());
        assertEquals(2, kbRes.outcome().get("attempts"));
        assertEquals(true, kbRes.outcome().get("retried"));

        // 写记忆工具 memory_save 不自动重试
        when(builtinToolExecutor.execute(eq("memory_save"), any(), any()))
                .thenReturn(ToolExecutionResult.error("memory_service_unavailable", "不可用"));
        ToolExecutionResult memRes =
                bridge.executeToolCall(null, 
                        new ToolExecutionContext(
                                "r1", "s1", "usr_1", "c5", "memory_save", "{\"content\":\"偏好\"}", null, ToolOptions.DEFAULT));
        assertFalse(memRes.success());
        assertEquals(1, memRes.outcome().get("attempts"));
        verify(builtinToolExecutor, org.mockito.Mockito.times(1))
                .execute(eq("memory_save"), any(), any());
    }

    @Test
    void prepareAndExecutePreparedAvoidsDuplicateLookupWhileExecuteToolCallRevalidates() throws Exception {
        McpServerEntity srv = new McpServerEntity();
        srv.setId("srv_once");
        srv.setEnabled(true);
        srv.setVisibilityScope(VisibilityScope.COMPANY);
        srv.setTransport(McpTransport.STREAMABLE_HTTP);
        srv.setConfig(new StreamableHttpConfig("https://mcp.example.com/rpc"));

        McpToolEntity tool = new McpToolEntity();
        tool.setId("mt_once");
        tool.setServerId("srv_once");
        tool.setFunctionName("mcp__crm_lookup");
        tool.setRemoteName("lookup");
        tool.setRequiresApproval(false);
        tool.setSideEffectLevel(ToolSideEffectLevel.READ_ONLY);

        allowMcpLookup(srv, tool);
        when(mcpService.decryptServerSecrets(srv)).thenReturn(Map.of());
        when(mcpTransportClient.callTool(any(), any(), eq("lookup"), any(), any()))
                .thenReturn(new ObjectMapper().readTree("{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}]}"));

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
        PreparedToolCall prepared = bridge.prepareToolCall(null, ctx);
        assertTrue(prepared.isValid());
        ToolExecutionResult res = bridge.executePreparedToolCall(prepared, ctx);
        assertTrue(res.success());
        verify(mcpToolMapper, org.mockito.Mockito.times(1)).selectByFunctionName("mcp__crm_lookup");

        // 审批恢复路径走 executeToolCall 会重新 prepare：权限撤销后立即拒绝执行
        when(accessPolicyService.canReadTarget("usr_1", srv.toAccessTarget())).thenReturn(false);
        ToolExecutionResult revoked = bridge.executeToolCall(null, ctx);
        assertFalse(revoked.success());
        assertEquals("tool_unavailable", revoked.errorCode());
    }

    @Test
    void unknownNonMcpToolNameDoesNotQueryMcpDatabase() {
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
        PreparedToolCall prepared = bridge.prepareToolCall(null, ctx);
        assertFalse(prepared.isValid());
        assertEquals("tool_unavailable", prepared.validationError().errorCode());
        verifyNoInteractions(mcpToolMapper);
    }
}
