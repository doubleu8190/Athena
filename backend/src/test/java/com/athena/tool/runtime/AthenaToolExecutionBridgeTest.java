package com.athena.tool.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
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
}
