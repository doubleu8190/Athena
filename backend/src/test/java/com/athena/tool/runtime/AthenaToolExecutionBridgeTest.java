package com.athena.tool.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import com.athena.access.model.ResourceType;
import com.athena.access.model.VisibilityScope;
import com.athena.mcp.entity.McpServerEntity;
import com.athena.mcp.mapper.McpServerMapper;
import com.athena.mcp.service.McpService;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.mcp.client.McpTransportClient;
import com.athena.run.entity.RunEntity;
import com.athena.run.mapper.RunMapper;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionContext;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionResult;
import com.athena.skill.entity.SkillEntity;
import com.athena.skill.runtime.SkillScriptExecutor;
import com.athena.skill.service.SkillService;
import com.athena.skill.entity.SkillVersionEntity;
import com.athena.subagent.runtime.SubagentDispatcher;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.service.SubagentService;
import com.athena.tool.runtime.BuiltinToolExecutor.BuiltinToolOutcome;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
    private SubagentDispatcher subagentDispatcher;
    private AccessPolicyService accessPolicyService;
    private ToolApprovalFormatter approvalFormatter;
    private RunMapper runMapper;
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
        subagentDispatcher = mock(SubagentDispatcher.class);
        accessPolicyService = mock(AccessPolicyService.class);
        approvalFormatter = new ToolApprovalFormatter();
        runMapper = mock(RunMapper.class);

        bridge =
                new AthenaToolExecutionBridge(
                        builtinToolExecutor,
                        mcpServerMapper,
                        mcpToolMapper,
                        mcpService,
                        mcpTransportClient,
                        skillService,
                        skillScriptExecutor,
                        subagentService,
                        subagentDispatcher,
                        accessPolicyService,
                        approvalFormatter,
                        runMapper);
    }

    @Test
    void listsBuiltinMcpSkillsAndSubagentsFilteredByPermissions() {
        RunEntity run = new RunEntity();
        run.setId("run_1");
        run.setOwnerId("usr_1");
        run.setDepth(0);

        McpServerEntity srv = new McpServerEntity();
        srv.setId("srv_1");
        srv.setVisibilityScope("company");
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
        mcpTool.setModelName("crm__query_customer");
        mcpTool.setDescription("查询客户");
        mcpTool.setRequiresApproval(true);
        mcpTool.setInputSchemaJson(Map.of("type", "object", "properties", Map.of()));
        when(mcpToolMapper.selectList(any())).thenReturn(List.of(mcpTool));

        SkillEntity skill = new SkillEntity();
        skill.setId("skill_1");
        skill.setSlug("weekly-report");
        skill.setFormat("markdown");
        skill.setCurrentVersionId("ver_1");
        when(skillService.listEnabledSkillsForUser("usr_1")).thenReturn(List.of(skill));

        SubagentEntity sub = new SubagentEntity();
        sub.setId("sub_1");
        sub.setSlug("reviewer");
        sub.setName("代码审查");
        when(subagentService.listEnabledSubagentsForUser("usr_1")).thenReturn(List.of(sub));

        List<Map<String, Object>> tools = bridge.listToolsForRun(run);
        List<String> names =
                tools.stream()
                        .map(t -> (String) ((Map<?, ?>) t.get("function")).get("name"))
                        .toList();

        assertTrue(names.contains("save_user_memory"));
        assertTrue(names.contains("crm__query_customer"));
        assertTrue(names.contains("skill_load"));
        assertTrue(names.contains("dispatch_subagents"));

        assertFalse(bridge.requiresApproval(run, "save_user_memory"));
        assertTrue(bridge.requiresApproval(run, "crm__query_customer"));

        com.athena.run.worker.ToolExecutionBridge.ToolMetadata builtinMeta =
                bridge.resolveToolMetadata(run, "save_user_memory");
        assertEquals("builtin_save_user_memory", builtinMeta.toolId());
        assertEquals("builtin", builtinMeta.toolKind());

        com.athena.run.worker.ToolExecutionBridge.ToolMetadata mcpMeta =
                bridge.resolveToolMetadata(run, "crm__query_customer");
        assertEquals("tool_1", mcpMeta.toolId());
        assertEquals("mcp", mcpMeta.toolKind());
    }

    @Test
    void routesBuiltinAndMcpToolCallsCorrectly() throws Exception {
        when(builtinToolExecutor.execute(eq("save_user_memory"), any(), any()))
                .thenReturn(BuiltinToolOutcome.ok("saved", "已保存", Map.of("id", "mem_1")));
        ToolExecutionResult builtinRes =
                bridge.executeToolCall(
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "call_1",
                                "save_user_memory",
                                "{\"content\":\"使用简洁中文\"}"));
        assertTrue(builtinRes.success());
        verify(builtinToolExecutor).execute(eq("save_user_memory"), any(), any());

        // 验证 MCP 工具调用与结果白名单投影
        McpServerEntity srv = new McpServerEntity();
        srv.setId("srv_1");
        srv.setTransport("streamable_http");
        srv.setVisibilityScope("company");
        srv.setEnabled(true);
        srv.setConfigJson(Map.of("url", "https://mcp.corp.internal/rpc"));
        when(mcpServerMapper.selectList(any())).thenReturn(List.of(srv));
        when(mcpServerMapper.selectById("srv_1")).thenReturn(srv);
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
        mcpTool.setRemoteName("query_crm");
        mcpTool.setModelName("crm__query_crm");
        mcpTool.setResultLabelsJson(Map.of("customer_name", "客户名称"));
        when(mcpToolMapper.selectList(any())).thenReturn(List.of(mcpTool));
        when(mcpService.decryptServerSecrets(srv)).thenReturn(Map.of("Authorization", "Bearer t"));
        when(mcpTransportClient.callTool(any(), any(), eq("query_crm"), any(), any()))
                .thenReturn(
                        new ObjectMapper()
                                .readTree(
                                        "{\"content\":[{\"type\":\"text\",\"text\":\"{\\\"customer_name\\\":\\\"字节\\\"}\"}]}"));

        ToolExecutionResult mcpRes =
                bridge.executeToolCall(
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "call_2",
                                "crm__query_crm",
                                "{\"id\":\"123\"}"));
        assertTrue(mcpRes.success());
        assertEquals("{\"customer_name\":\"字节\"}", mcpRes.outputText());
        assertEquals("ok", mcpRes.outcome().get("status"));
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
                bridge.executeToolCall(
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "call_3",
                                "skill_load",
                                "{\"slug\":\"weekly-report\"}"));
        assertTrue(res.success());
        assertEquals("# 周报规范", res.outputText());
        assertEquals("ok", res.outcome().get("status"));
    }

    @Test
    void returnsErrorOutcomeStatusWhenSkillMissing() {
        when(skillService.listEnabledSkillsForUser("usr_1")).thenReturn(List.of());

        ToolExecutionResult res =
                bridge.executeToolCall(
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "call_4",
                                "skill_load",
                                "{\"slug\":\"not-exists\"}"));
        assertFalse(res.success());
        assertEquals("skill_not_found", res.errorCode());
        assertEquals("error", res.outcome().get("status"));
    }

    @Test
    void rejectsMalformedTrailingAndNonObjectJsonWithoutInvokingHandlers() {
        ToolExecutionResult syntaxErr =
                bridge.executeToolCall(
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "call_bad_1",
                                "save_user_memory",
                                "{\"content\":"));
        assertFalse(syntaxErr.success());
        assertEquals("tool_arguments_invalid", syntaxErr.errorCode());
        assertTrue(syntaxErr.outputText().contains("合法的 JSON 对象"));

        ToolExecutionResult trailingErr =
                bridge.executeToolCall(
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "call_bad_2",
                                "save_user_memory",
                                "{\"content\":\"hi\"}{\"extra\":1}"));
        assertFalse(trailingErr.success());
        assertEquals("tool_arguments_invalid", trailingErr.errorCode());

        ToolExecutionResult arrayErr =
                bridge.executeToolCall(
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "call_bad_3",
                                "list_session_files",
                                "[1,2]"));
        assertFalse(arrayErr.success());
        assertEquals("tool_arguments_invalid", arrayErr.errorCode());

        verifyNoInteractions(builtinToolExecutor);
    }

    @Test
    void validatesMcpInputSchemaBeforeExecutionAndPreApproval() throws Exception {
        McpServerEntity srv = new McpServerEntity();
        srv.setId("srv_1");
        srv.setTransport("streamable_http");
        srv.setVisibilityScope("company");
        srv.setEnabled(true);
        srv.setConfigJson(Map.of("url", "https://mcp.corp.internal/rpc"));
        when(mcpServerMapper.selectList(any())).thenReturn(List.of(srv));
        when(mcpServerMapper.selectById("srv_1")).thenReturn(srv);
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
        mcpTool.setRemoteName("submit_leave");
        mcpTool.setModelName("hroa__submit_leave");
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
        when(mcpToolMapper.selectList(any())).thenReturn(List.of(mcpTool));

        // 审批前置校验拦截缺少必填参数
        Optional<ToolExecutionResult> missingRes =
                bridge.validateToolCallArguments(
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "call_m1",
                                "hroa__submit_leave",
                                "{\"leave_type\":\"annual\"}"));
        assertTrue(missingRes.isPresent());
        assertEquals("tool_arguments_invalid", missingRes.get().errorCode());
        assertTrue(missingRes.get().outputText().contains("days"));

        // 枚举非法 / 整数接收浮点 / 未声明额外参数 -> 拦截且不调用远端 MCP
        ToolExecutionResult invalidEnum =
                bridge.executeToolCall(
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "call_m2",
                                "hroa__submit_leave",
                                "{\"leave_type\":\"other\",\"days\":1.5,\"extra\":1}"));
        assertFalse(invalidEnum.success());
        assertEquals("tool_arguments_invalid", invalidEnum.errorCode());
        verify(mcpTransportClient, never()).callTool(any(), any(), any(), any(), any());

        // 合法参数（含 anyOf null）通过审批预校验并成功调用远端 MCP
        String validArgs = "{\"employee_no\":null,\"leave_type\":\"annual\",\"days\":2}";
        assertTrue(
                bridge.validateToolCallArguments(
                                new ToolExecutionContext(
                                        "run_1",
                                        "sess_1",
                                        "usr_1",
                                        "call_m3",
                                        "hroa__submit_leave",
                                        validArgs))
                        .isEmpty());
        when(mcpService.decryptServerSecrets(srv)).thenReturn(Map.of());
        when(mcpTransportClient.callTool(any(), any(), eq("submit_leave"), any(), any()))
                .thenReturn(
                        new ObjectMapper()
                                .readTree("{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}]}"));
        ToolExecutionResult okRes =
                bridge.executeToolCall(
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "call_m3",
                                "hroa__submit_leave",
                                validArgs));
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

        List<Map<String, Object>> tools = bridge.listToolsForRun(run);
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

        when(builtinToolExecutor.execute(any(), any(), any()))
                .thenReturn(BuiltinToolOutcome.ok("ok", "ok", Map.of()));

        assertTrue(
                bridge.executeToolCall(
                                new ToolExecutionContext(
                                        "run_1",
                                        "sess_1",
                                        "usr_1",
                                        "c1",
                                        "list_session_files",
                                        "{\"limit\":10,\"after_file_id\":\"file_0\"}"))
                        .success());
        assertFalse(
                bridge.executeToolCall(
                                new ToolExecutionContext(
                                        "run_1",
                                        "sess_1",
                                        "usr_1",
                                        "c2",
                                        "list_session_files",
                                        "{\"limit\":101}"))
                        .success());
        assertFalse(
                bridge.executeToolCall(
                                new ToolExecutionContext(
                                        "run_1",
                                        "sess_1",
                                        "usr_1",
                                        "c3",
                                        "list_session_files",
                                        "{\"unknown\":1}"))
                        .success());

        assertTrue(
                bridge.executeToolCall(
                                new ToolExecutionContext(
                                        "run_1",
                                        "sess_1",
                                        "usr_1",
                                        "c4",
                                        "read_session_file",
                                        "{\"file_id\":\"f1\",\"offset\":0,\"limit_bytes\":1024}"))
                        .success());
        assertFalse(
                bridge.executeToolCall(
                                new ToolExecutionContext(
                                        "run_1",
                                        "sess_1",
                                        "usr_1",
                                        "c5",
                                        "read_session_file",
                                        "{\"file_id\":\"f1\",\"offset\":-1}"))
                        .success());

        assertFalse(
                bridge.executeToolCall(
                                new ToolExecutionContext(
                                        "run_1",
                                        "sess_1",
                                        "usr_1",
                                        "c6",
                                        "knowledge_search",
                                        "{\"query\":\"差旅\",\"limit\":9}"))
                        .success());
        assertFalse(
                bridge.executeToolCall(
                                new ToolExecutionContext(
                                        "run_1",
                                        "sess_1",
                                        "usr_1",
                                        "c7",
                                        "knowledge_search",
                                        "{\"query\":\"差旅\",\"limit\":1.5}"))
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
                bridge.executeToolCall(
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "c_s1",
                                "skill_execute",
                                "{\"slug\":\"payroll-calc\",\"script_path\":\"scripts/calc.py\",\"parameters\":\"bad\"}"));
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
                        "{\"slug\":\"payroll-calc\",\"script_path\":\"scripts/calc.py\",\"parameters\":{\"month\":\"invalid\"}}");
        Optional<ToolExecutionResult> preCheckErr = bridge.validateToolCallArguments(badInnerCtx);
        assertTrue(preCheckErr.isPresent());
        assertEquals("tool_arguments_invalid", preCheckErr.get().errorCode());
        assertTrue(preCheckErr.get().outputText().contains("parameters.month"));

        ToolExecutionResult execErr = bridge.executeToolCall(badInnerCtx);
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
                        "{\"slug\":\"payroll-calc\",\"script_path\":\"scripts/calc.py\",\"parameters\":{\"month\":\"2026-11\"}}");
        assertTrue(bridge.validateToolCallArguments(validSkillCtx).isEmpty());

        // dispatch_subagents 缺少 task 或类型错误 -> 拦截且不调用 subagentDispatcher
        ToolExecutionResult badDispatch =
                bridge.executeToolCall(
                        new ToolExecutionContext(
                                "run_1",
                                "sess_1",
                                "usr_1",
                                "c_d1",
                                "dispatch_subagents",
                                "{\"subagent_slug\":123}"));
        assertFalse(badDispatch.success());
        assertEquals("tool_arguments_invalid", badDispatch.errorCode());
        verifyNoInteractions(subagentDispatcher);
    }
}
