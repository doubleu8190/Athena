package com.athena.tool.runtime;




import com.athena.skill.enums.SkillFormat;
import com.athena.mcp.enums.McpTransport;
import com.athena.access.enums.VisibilityScope;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.athena.access.service.AccessPolicyService;
import com.athena.config.AthenaProperties;
import com.athena.file.entity.SessionFileEntity;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.mcp.client.McpTransportClient;
import com.athena.mcp.entity.McpServerEntity;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.mapper.McpServerMapper;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.mcp.model.McpModels.StreamableHttpConfig;
import com.athena.mcp.service.McpService;
import com.athena.run.entity.RunEntity;
import com.athena.run.mapper.RunMapper;
import com.athena.run.service.RunSnapshotService;
import com.athena.run.worker.RunExecutionOptions.ToolOptions;
import com.athena.run.worker.ToolExecutionBridge.PreparedToolCall;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionContext;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionResult;
import com.athena.sandbox.SandboxModels.SavedArtifactInfo;
import com.athena.sandbox.SandboxToolExecutor;
import com.athena.session.mapper.SessionMapper;
import com.athena.skill.entity.SkillEntity;
import com.athena.skill.entity.SkillVersionEntity;
import com.athena.skill.model.SkillModels.SkillManifest;
import com.athena.skill.model.SkillModels.SkillPackageResourceResponse;
import com.athena.skill.model.SkillModels.SkillScriptResponse;
import com.athena.skill.runtime.SkillScriptExecutor;
import com.athena.skill.runtime.SkillScriptExecutor.ScriptExecutionOutcome;
import com.athena.skill.service.SkillService;
import com.athena.subagent.service.SubagentService;
import com.athena.tool.service.ToolApprovalFormatter;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class AthenaToolExecutionBridgeExtendedTest {

    static ToolExecutionContext ctx(
            String runId,
            String sessionId,
            String ownerId,
            String callId,
            String toolName,
            String argsJson,
            String recordId) {
        return new ToolExecutionContext(
                runId,
                sessionId,
                ownerId,
                callId,
                toolName,
                argsJson,
                recordId,
                ToolOptions.DEFAULT);
    }

    static AthenaToolExecutionBridge createBridge(
            BuiltinToolExecutor builtinExec,
            McpServerMapper mcpServerMapper,
            McpToolMapper mcpToolMapper,
            McpService mcpService,
            McpTransportClient mcpClient,
            SkillService skillService,
            SkillScriptExecutor skillExec,
            SubagentService subagentService,
            AccessPolicyService accessPolicy,
            ToolApprovalFormatter approvalFormatter,
            RunMapper runMapper,
            SessionMapper sessionMapper,
            SessionFileMapper fileMapper,
            ToolArgumentsValidator validator,
            SandboxToolExecutor sandboxExec,
            AthenaProperties properties,
            McpIdentityArgumentBinder identityBinder,
            RunSnapshotService snapshotService,
            ToolRetryExecutor retryExecutor) {
        return new AthenaToolExecutionBridge(
                List.of(
                        new BuiltinCoreToolProvider(builtinExec, sessionMapper, validator, retryExecutor),
                        new SandboxToolProvider(sandboxExec, properties, validator),
                        new McpToolProvider(
                                mcpServerMapper,
                                mcpToolMapper,
                                mcpService,
                                mcpClient,
                                accessPolicy,
                                approvalFormatter,
                                validator,
                                identityBinder,
                                retryExecutor),
                        new SkillToolProvider(
                                skillService, skillExec, fileMapper, approvalFormatter, validator),
                        new SubagentToolProvider(subagentService, validator)),
                runMapper,
                snapshotService);
    }

    @Test
    void skillAndMcpPaths_coverPrepareExecuteAndErrors() throws Exception {
        BuiltinToolExecutor builtinExec = mock(BuiltinToolExecutor.class);
        McpServerMapper mcpServerMapper = mock(McpServerMapper.class);
        McpToolMapper mcpToolMapper = mock(McpToolMapper.class);
        McpService mcpService = mock(McpService.class);
        McpTransportClient mcpClient = mock(McpTransportClient.class);
        SkillService skillService = mock(SkillService.class);
        SkillScriptExecutor skillExec = mock(SkillScriptExecutor.class);
        SubagentService subagentService = mock(SubagentService.class);
        AccessPolicyService accessPolicy = mock(AccessPolicyService.class);
        RunMapper runMapper = mock(RunMapper.class);
        SessionMapper sessionMapper = mock(SessionMapper.class);
        SessionFileMapper fileMapper = mock(SessionFileMapper.class);
        SandboxToolExecutor sandboxExec = mock(SandboxToolExecutor.class);

        AthenaProperties noBindProps = new AthenaProperties();
        noBindProps.getSecurity().setIdentityBoundParams(Map.of());
        McpIdentityArgumentBinder identityBinder =
                new McpIdentityArgumentBinder(mock(com.athena.org.mapper.UserMapper.class), noBindProps);
        ToolRetryExecutor retryExecutor = new ToolRetryExecutor(new AthenaProperties());
        AthenaToolExecutionBridge bridge =
                createBridge(
                        builtinExec,
                        mcpServerMapper,
                        mcpToolMapper,
                        mcpService,
                        mcpClient,
                        skillService,
                        skillExec,
                        subagentService,
                        accessPolicy,
                        new ToolApprovalFormatter(),
                        runMapper,
                        sessionMapper,
                        fileMapper,
                        new ToolArgumentsValidator(),
                        sandboxExec,
                        new AthenaProperties(),
                        identityBinder,
                        mock(RunSnapshotService.class),
                        retryExecutor);

        assertThat(bridge.executeToolCall(null, ctx("r1", "s1", "u1", "c1", " ", "{}", null)).errorCode())
                .isEqualTo("tool_unavailable");

        SkillEntity skill = new SkillEntity();
        skill.setId("sk_1");
        skill.setSlug("finance-calc");
        skill.setFormat(SkillFormat.PACKAGE);
        skill.setEnabled(true);
        skill.setScriptRequiresApproval(true);
        skill.setCurrentVersionId("sv_1");

        SkillVersionEntity ver = new SkillVersionEntity();
        ver.setId("sv_1");
        ver.setOrdinal(1);
        ver.setManifest(new SkillManifest(
                1,
                "finance-calc",
                "Finance Calc",
                "",
                List.of(),
                "",
                List.of(new SkillScriptResponse(
                        "scripts/calc.py", "Calc", "Run calc",
                        Map.of(
                                "type", "object",
                                "properties", Map.of(
                                        "items", Map.of("title", "Items", "type", "array"),
                                        "meta", Map.of("description", "Meta info", "type", "object"))))),
                List.of(
                        new SkillPackageResourceResponse("SKILL.md", 0L, "", true),
                        new SkillPackageResourceResponse("refs/rules.md", 0L, "", true),
                        new SkillPackageResourceResponse("refs/bin.dat", 0L, "", false))));
        when(skillService.listEnabledSkillsForUser("u1")).thenReturn(List.of(skill));
        when(skillService.getVersionEntity("sv_1")).thenReturn(ver);

        RunEntity run = new RunEntity();
        run.setId("r1");
        run.setSessionId("s1");
        run.setOwnerId("u1");
        run.setInputFileIds(List.of("f1", "f_missing"));
        when(runMapper.selectById("r1")).thenReturn(run);

        SessionFileEntity f1 = new SessionFileEntity();
        f1.setId("f1"); f1.setSessionId("s1"); f1.setFilename("data.csv"); f1.setMimeType("text/csv"); f1.setSizeBytes(10L);
        when(fileMapper.selectById("f1")).thenReturn(f1);

        when(skillExec.loadSkillGuide(skill, ver)).thenReturn("# Guide");
        ToolExecutionResult loadRes = bridge.executeToolCall(
                run, ctx("r1", "s1", "u1", "c1", "skill_load", "{\"slug\":\"finance-calc\"}", null));
        assertThat(loadRes.success()).isTrue();
        assertThat(loadRes.outputText()).contains("refs/rules.md").contains("scripts/calc.py");

        when(skillExec.readSkillResource(skill, ver, "refs/rules.md")).thenReturn("rule 1");
        assertThat(bridge.executeToolCall(
                run, ctx("r1", "s1", "u1", "c2", "skill_read_resource",
                        "{\"slug\":\"finance-calc\",\"path\":\"refs/rules.md\"}", null)).success()).isTrue();
        when(skillExec.readSkillResource(skill, ver, "refs/bad.md"))
                .thenThrow(new DomainException(HttpStatus.NOT_FOUND, "skill_resource_not_found"));
        assertThat(bridge.executeToolCall(
                run, ctx("r1", "s1", "u1", "c3", "skill_read_resource",
                        "{\"slug\":\"finance-calc\",\"path\":\"refs/bad.md\"}", null)).errorCode())
                .isEqualTo("skill_resource_not_found");

        assertThat(bridge.prepareToolCall(run, ctx("r1", "s1", "u1", "c4", "skill_execute",
                "{\"slug\":\"finance-calc\",\"script_path\":\"bad.txt\"}", null)).isValid()).isFalse();
        assertThat(bridge.prepareToolCall(run, ctx("r1", "s1", "u1", "c5", "skill_execute",
                "{\"slug\":\"finance-calc\",\"script_path\":\"scripts/other.py\"}", null)).isValid()).isFalse();
        PreparedToolCall validPrepared = bridge.prepareToolCall(run, ctx("r1", "s1", "u1", "c6", "skill_execute",
                "{\"slug\":\"finance-calc\",\"script_path\":\"scripts/calc.py\",\"parameters\":{\"items\":[1,2],\"meta\":{\"a\":1},\"extra\":true}}", null));
        assertThat(validPrepared.isValid()).isTrue();
        assertThat(validPrepared.requiresApproval()).isTrue();
        assertThat(validPrepared.safeSkillProjection()).containsEntry("hidden_parameter_count", 1);

        when(skillExec.executeScript(eq("r1"), eq("s1"), eq("rtc_1"), eq(skill), eq(ver), eq("scripts/calc.py"), any(), any(), eq("u1")))
                .thenReturn(new ScriptExecutionOutcome(true, "exec_1", "42", null,
                        List.of(new SavedArtifactInfo("f_out", "out.xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", 100L, 0))));
        ToolExecutionResult execOk = bridge.executeToolCall(
                run, ctx("r1", "s1", "u1", "c7", "skill_execute",
                        "{\"slug\":\"finance-calc\",\"script_path\":\"scripts/calc.py\"}", "rtc_1"));
        assertThat(execOk.success()).isTrue();
        assertThat(execOk.outputText()).contains("out.xlsx");

        when(skillExec.executeScript(eq("r1"), eq("s1"), eq("rtc_2"), eq(skill), eq(ver), eq("scripts/calc.py"), any(), any(), eq("u1")))
                .thenReturn(new ScriptExecutionOutcome(false, "exec_2", "", "skill_execution_failed"));
        assertThat(bridge.executeToolCall(
                run, ctx("r1", "s1", "u1", "c8", "skill_execute",
                        "{\"slug\":\"finance-calc\",\"script_path\":\"scripts/calc.py\"}", "rtc_2")).errorCode())
                .isEqualTo("skill_execution_failed");

        assertThat(bridge.executeToolCall(
                run, ctx("r1", "s1", "u1", "c9", "dispatch_subagents",
                        "{\"subagent_slug\":\"a\",\"task\":\"b\"}", null)).errorCode())
                .isEqualTo("subagent_async_dispatch_required");

        McpServerEntity srv = new McpServerEntity();
        srv.setId("srv_1"); srv.setEnabled(true); srv.setVisibilityScope(VisibilityScope.COMPANY); srv.setTransport(McpTransport.STREAMABLE_HTTP);
        srv.setConfig(new StreamableHttpConfig("https://mcp.example.com/rpc"));
        McpToolEntity mcpTool = new McpToolEntity();
        mcpTool.setId("mt_1"); mcpTool.setServerId("srv_1"); mcpTool.setFunctionName("mcp__crm_get"); mcpTool.setRemoteName("get");
        when(mcpToolMapper.selectByFunctionName("mcp__crm_get")).thenReturn(mcpTool);
        when(mcpServerMapper.selectById("srv_1")).thenReturn(srv);
        when(accessPolicy.canReadTarget(eq("u1"), any())).thenReturn(true);
        when(mcpService.decryptServerSecrets(srv)).thenReturn(Map.of());

        ObjectMapper om = new ObjectMapper();
        when(mcpClient.callTool(any(), any(), eq("get"), any(), any()))
                .thenReturn(om.readTree("{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],\"structuredContent\":{\"k\":1}}"));
        ToolExecutionResult mcpOk = bridge.executeToolCall(
                run, ctx("r1", "s1", "u1", "c10", "mcp__crm_get", "{}", null));
        assertThat(mcpOk.success()).isTrue();
        assertThat(mcpOk.outcome()).containsKey("structured");

        when(mcpClient.callTool(any(), any(), eq("get"), any(), any()))
                .thenReturn(om.readTree("{\"isError\":true,\"content\":[{\"type\":\"text\",\"text\":\"bad req\"}]}"));
        assertThat(bridge.executeToolCall(
                run, ctx("r1", "s1", "u1", "c11", "mcp__crm_get", "{}", null)).errorCode())
                .isEqualTo("mcp_tool_error");

        when(mcpClient.callTool(any(), any(), eq("get"), any(), any())).thenThrow(new RuntimeException("net"));
        assertThat(bridge.executeToolCall(
                run, ctx("r1", "s1", "u1", "c12", "mcp__crm_get", "{}", null)).errorCode())
                .isEqualTo("mcp_call_failed");
    }
}
