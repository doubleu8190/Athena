package com.athena.tool.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.access.enums.VisibilityScope;
import com.athena.common.enums.ToolSideEffectLevel;
import com.athena.file.model.FileModels.SessionFileResponse;
import com.athena.mcp.entity.McpServerEntity;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.enums.McpTransport;
import com.athena.mcp.model.McpModels.StdioConfig;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.skill.model.SkillModels.SkillAdminDetailsResponse;
import com.athena.skill.model.SkillModels.SkillConfigurationRequest;
import com.athena.tool.ToolIntegrationTestSupport;
import com.athena.tool.runtime.ToolExecutionBridge.PreparedToolCall;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionContext;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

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

    @Test
    void skillAndMcpPaths_coverPrepareExecuteAndErrors() throws Exception {
        ToolIntegrationTestSupport.withIsolatedPgAndMinio(
                "tool_br_ext",
                props -> props.security().identityBoundParams(Map.of()),
                env -> {
                    Instant now = env.clock().instant();
                    AuthContext admin =
                            ToolIntegrationTestSupport.seedUserWithSession(
                                    env.jdbc(), "u1", "ses_u1", UserRole.SUPER_ADMIN, "E001", now);
                    ToolIntegrationTestSupport.seedRunAndToolCall(
                            env.jdbc(), "u1", "s1", "r1", "rtc_1", now);
                    ToolIntegrationTestSupport.seedRunAndToolCall(
                            env.jdbc(), "u1", "s1", "r1", "rtc_2", now);

                    assertThat(
                                    env.bridge()
                                            .executeToolCall(
                                                    null, ctx("r1", "s1", "u1", "c1", " ", "{}", null))
                                            .errorCode())
                            .isEqualTo("tool_unavailable");

                    SessionFileResponse f1 =
                            env.sessionFileService()
                                    .upload(
                                            "s1",
                                            "u1",
                                            "idem_ext_data",
                                            new MockMultipartFile(
                                                    "file",
                                                    "data.csv",
                                                    "text/csv",
                                                    "a,b\n1,2\n".getBytes(StandardCharsets.UTF_8)));

                    String skillMd =
                            """
                            ---
                            name: Finance Calc
                            slug: finance-calc
                            description: 财务核算脚本
                            scripts:
                              - path: scripts/calc.sh
                                label: Calc
                                purpose: Run calc
                                parameters:
                                  type: object
                                  properties:
                                    items:
                                      title: Items
                                      type: array
                                    meta:
                                      description: Meta info
                                      type: object
                              - path: scripts/fail.sh
                                label: Fail
                                purpose: Always fails
                            ---
                            # Guide
                            """;
                    byte[] zip =
                            ToolIntegrationTestSupport.buildZip(
                                    Map.of(
                                            "SKILL.md",
                                            skillMd,
                                            "references/rules.md",
                                            "rule 1",
                                            "scripts/calc.sh",
                                            "#!/bin/sh\necho 42\necho 'result' > \"$ATHENA_SANDBOX_OUTPUT_DIR/out.txt\"\n",
                                            "scripts/fail.sh",
                                            "#!/bin/sh\necho 'boom' >&2\nexit 1\n"));
                    SkillAdminDetailsResponse imported =
                            env.skillService()
                                    .importPackage(
                                            admin, zip, "idem_ext_calc", "v1", "company", null, List.of());
                    env.skillService()
                            .configureSkill(
                                    admin,
                                    imported.id(),
                                    new SkillConfigurationRequest(
                                            imported.version(),
                                            imported.currentVersionId(),
                                            true,
                                            true,
                                            null,
                                            false,
                                            null));

                    ToolRunView runView =
                            new ToolRunView(
                                    "u1",
                                    "s1",
                                    1,
                                    Set.of(
                                            "builtin_skill_load",
                                            "builtin_skill_read_resource",
                                            "builtin_skill_execute",
                                            "mt_1",
                                            "mt_2",
                                            "mt_3"),
                                    Set.of(),
                                    List.of(f1.id(), "f_missing"),
                                    null,
                                    null);
                    ToolRunView mainRunView =
                            new ToolRunView(
                                    "u1",
                                    "s1",
                                    0,
                                    Set.of(),
                                    Set.of(),
                                    List.of(f1.id(), "f_missing"),
                                    null,
                                    null);

                    ToolExecutionResult loadRes =
                            env.bridge()
                                    .executeToolCall(
                                            runView,
                                            ctx(
                                                    "r1",
                                                    "s1",
                                                    "u1",
                                                    "c1",
                                                    "skill_load",
                                                    "{\"slug\":\"finance-calc\"}",
                                                    null));
                    assertThat(loadRes.success()).isTrue();
                    assertThat(loadRes.outputText())
                            .contains("references/rules.md")
                            .contains("scripts/calc.sh");

                    assertThat(
                                    env.bridge()
                                            .executeToolCall(
                                                    runView,
                                                    ctx(
                                                            "r1",
                                                            "s1",
                                                            "u1",
                                                            "c2",
                                                            "skill_read_resource",
                                                            "{\"slug\":\"finance-calc\",\"path\":\"references/rules.md\"}",
                                                            null))
                                            .success())
                            .isTrue();
                    assertThat(
                                    env.bridge()
                                            .executeToolCall(
                                                    runView,
                                                    ctx(
                                                            "r1",
                                                            "s1",
                                                            "u1",
                                                            "c3",
                                                            "skill_read_resource",
                                                            "{\"slug\":\"finance-calc\",\"path\":\"references/bad.md\"}",
                                                            null))
                                            .errorCode())
                            .isEqualTo("skill_resource_not_found");

                    assertThat(
                                    env.bridge()
                                            .prepareToolCall(
                                                    runView,
                                                    ctx(
                                                            "r1",
                                                            "s1",
                                                            "u1",
                                                            "c4",
                                                            "skill_execute",
                                                            "{\"slug\":\"finance-calc\",\"script_path\":\"bad.txt\"}",
                                                            null))
                                            .isValid())
                            .isFalse();
                    assertThat(
                                    env.bridge()
                                            .prepareToolCall(
                                                    runView,
                                                    ctx(
                                                            "r1",
                                                            "s1",
                                                            "u1",
                                                            "c5",
                                                            "skill_execute",
                                                            "{\"slug\":\"finance-calc\",\"script_path\":\"scripts/other.py\"}",
                                                            null))
                                            .isValid())
                            .isFalse();

                    PreparedToolCall validPrepared =
                            env.bridge()
                                    .prepareToolCall(
                                            runView,
                                            ctx(
                                                    "r1",
                                                    "s1",
                                                    "u1",
                                                    "c6",
                                                    "skill_execute",
                                                    "{\"slug\":\"finance-calc\",\"script_path\":\"scripts/calc.sh\",\"parameters\":{\"items\":[1,2],\"meta\":{\"a\":1},\"extra\":true}}",
                                                    null));
                    assertThat(validPrepared.isValid()).isTrue();
                    assertThat(validPrepared.requiresApproval()).isTrue();
                    assertThat(validPrepared.safeSkillProjection())
                            .containsEntry("hidden_parameter_count", 1);

                    ToolRunView execRunView =
                            new ToolRunView(
                                    "u1",
                                    "s1",
                                    1,
                                    Set.of(
                                            "builtin_skill_load",
                                            "builtin_skill_read_resource",
                                            "builtin_skill_execute",
                                            "mt_1",
                                            "mt_2",
                                            "mt_3"),
                                    Set.of(),
                                    List.of(f1.id()),
                                    null,
                                    null);
                    ToolExecutionResult execOk =
                            env.bridge()
                                    .executeToolCall(
                                            execRunView,
                                            ctx(
                                                    "r1",
                                                    "s1",
                                                    "u1",
                                                    "c7",
                                                    "skill_execute",
                                                    "{\"slug\":\"finance-calc\",\"script_path\":\"scripts/calc.sh\"}",
                                                    "rtc_1"));
                    assertThat(execOk.success()).isTrue();
                    assertThat(execOk.outputText()).contains("42").contains("out.txt");

                    assertThat(
                                    env.bridge()
                                            .executeToolCall(
                                                    execRunView,
                                                    ctx(
                                                            "r1",
                                                            "s1",
                                                            "u1",
                                                            "c8",
                                                            "skill_execute",
                                                            "{\"slug\":\"finance-calc\",\"script_path\":\"scripts/fail.sh\"}",
                                                            "rtc_2"))
                                            .errorCode())
                            .isEqualTo("skill_execution_failed");

                    assertThat(
                                    env.bridge()
                                            .executeToolCall(
                                                    mainRunView,
                                                    ctx(
                                                            "r1",
                                                            "s1",
                                                            "u1",
                                                            "c9",
                                                            "dispatch_subagents",
                                                            "{\"subagent_slug\":\"a\",\"task\":\"b\"}",
                                                            null))
                                            .errorCode())
                            .isEqualTo("subagent_async_dispatch_required");

                    // MCP 成功（含 structuredContent）、isError=true、以及底层异常路径
                    McpServerEntity srvOk = new McpServerEntity();
                    srvOk.setId("srv_1");
                    srvOk.setName("CRM OK");
                    srvOk.setEnabled(true);
                    srvOk.setVisibilityScope(VisibilityScope.COMPANY);
                    srvOk.setTransport(McpTransport.STDIO);
                    srvOk.setConfig(
                            new StdioConfig(
                                    "/bin/sh",
                                    ToolIntegrationTestSupport.stdioMcpCallArgs(
                                            "{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],\"structuredContent\":{\"k\":1}}"),
                                    null));
                    srvOk.setCreatedBy("u1");
                    srvOk.setCreatedAt(now);
                    srvOk.setUpdatedAt(now);
                    env.mcpServerMapper().insert(srvOk);

                    McpToolEntity mcpToolOk = new McpToolEntity();
                    mcpToolOk.setId("mt_1");
                    mcpToolOk.setServerId("srv_1");
                    mcpToolOk.setFunctionName("mcp__crm_get");
                    mcpToolOk.setRemoteName("get");
                    mcpToolOk.setDescription("CRM Get");
                    mcpToolOk.setInputSchema(Map.of("type", "object", "properties", Map.of()));
                    mcpToolOk.setOutputSchema(Map.of("type", "object", "properties", Map.of("k", Map.of("type", "integer"))));
                    mcpToolOk.setRequiresApproval(false);
                    mcpToolOk.setSideEffectLevel(ToolSideEffectLevel.READ_ONLY);
                    mcpToolOk.setApprovalSummaryTemplate("读取 CRM 数据");
                    mcpToolOk.setResultSummaryTemplate("CRM 数据已返回");
                    mcpToolOk.setCreatedAt(now);
                    env.mcpToolMapper().insert(mcpToolOk);

                    ToolExecutionResult mcpOk =
                            env.bridge()
                                    .executeToolCall(
                                            runView,
                                            ctx("r1", "s1", "u1", "c10", "mcp__crm_get", "{}", null));
                    assertThat(mcpOk.success()).isTrue();
                    assertThat(mcpOk.outcome()).containsKey("structured");

                    McpServerEntity srvErr = new McpServerEntity();
                    srvErr.setId("srv_2");
                    srvErr.setName("CRM BizErr");
                    srvErr.setEnabled(true);
                    srvErr.setVisibilityScope(VisibilityScope.COMPANY);
                    srvErr.setTransport(McpTransport.STDIO);
                    srvErr.setConfig(
                            new StdioConfig(
                                    "/bin/sh",
                                    ToolIntegrationTestSupport.stdioMcpCallArgs(
                                            "{\"isError\":true,\"content\":[{\"type\":\"text\",\"text\":\"bad req\"}]}"),
                                    null));
                    srvErr.setCreatedBy("u1");
                    srvErr.setCreatedAt(now);
                    srvErr.setUpdatedAt(now);
                    env.mcpServerMapper().insert(srvErr);

                    McpToolEntity mcpToolErr = new McpToolEntity();
                    mcpToolErr.setId("mt_2");
                    mcpToolErr.setServerId("srv_2");
                    mcpToolErr.setFunctionName("mcp__crm_bad");
                    mcpToolErr.setRemoteName("bad");
                    mcpToolErr.setDescription("CRM Bad");
                    mcpToolErr.setInputSchema(Map.of("type", "object", "properties", Map.of()));
                    mcpToolErr.setOutputSchema(Map.of("type", "object", "properties", Map.of()));
                    mcpToolErr.setRequiresApproval(false);
                    mcpToolErr.setApprovalSummaryTemplate("读取 CRM 数据");
                    mcpToolErr.setResultSummaryTemplate("CRM 数据已返回");
                    mcpToolErr.setSideEffectLevel(ToolSideEffectLevel.WRITE);
                    mcpToolErr.setCreatedAt(now);
                    env.mcpToolMapper().insert(mcpToolErr);

                    assertThat(
                                    env.bridge()
                                            .executeToolCall(
                                                    runView,
                                                    ctx("r1", "s1", "u1", "c11", "mcp__crm_bad", "{}", null))
                                            .errorCode())
                            .isEqualTo("mcp_tool_error");

                    // 子进程直接退出 -> 传输层失败
                    McpServerEntity srvBroken = new McpServerEntity();
                    srvBroken.setId("srv_3");
                    srvBroken.setName("CRM Broken");
                    srvBroken.setEnabled(true);
                    srvBroken.setVisibilityScope(VisibilityScope.COMPANY);
                    srvBroken.setTransport(McpTransport.STDIO);
                    srvBroken.setConfig(new StdioConfig("/bin/sh", List.of("-c", "exit 1"), null));
                    srvBroken.setCreatedBy("u1");
                    srvBroken.setCreatedAt(now);
                    srvBroken.setUpdatedAt(now);
                    env.mcpServerMapper().insert(srvBroken);

                    McpToolEntity mcpToolBroken = new McpToolEntity();
                    mcpToolBroken.setId("mt_3");
                    mcpToolBroken.setServerId("srv_3");
                    mcpToolBroken.setFunctionName("mcp__crm_broken");
                    mcpToolBroken.setRemoteName("broken");
                    mcpToolBroken.setDescription("CRM Broken");
                    mcpToolBroken.setInputSchema(Map.of("type", "object", "properties", Map.of()));
                    mcpToolBroken.setOutputSchema(Map.of("type", "object", "properties", Map.of()));
                    mcpToolBroken.setRequiresApproval(false);
                    mcpToolBroken.setApprovalSummaryTemplate("读取 CRM 数据");
                    mcpToolBroken.setResultSummaryTemplate("CRM 数据已返回");
                    mcpToolBroken.setSideEffectLevel(ToolSideEffectLevel.WRITE);
                    mcpToolBroken.setCreatedAt(now);
                    env.mcpToolMapper().insert(mcpToolBroken);

                    ToolExecutionResult brokenRes =
                            env.bridge()
                                    .executeToolCall(
                                            runView,
                                            ctx("r1", "s1", "u1", "c12", "mcp__crm_broken", "{}", null));
                    assertThat(brokenRes.success()).isFalse();
                    assertThat(brokenRes.errorCode()).isNotBlank();
                });
    }
}
