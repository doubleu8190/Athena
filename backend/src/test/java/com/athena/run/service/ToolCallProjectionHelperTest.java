package com.athena.run.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.athena.config.JacksonConfig;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.message.entity.ExecutionMessageEntity;
import com.athena.message.mapper.ExecutionMessageMapper;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.tool.model.ToolModels.ApprovalCardProjection;
import com.athena.tool.service.ToolApprovalFormatter;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ToolCallProjectionHelperTest {

    @Test
    void buildsReadableApprovalCardForSandboxExecuteWithAndWithoutPurpose() throws Exception {
        ExecutionMessageMapper msgMapper = mock(ExecutionMessageMapper.class);
        McpToolMapper mcpToolMapper = mock(McpToolMapper.class);
        ToolCallProjectionHelper helper =
                new ToolCallProjectionHelper(
                        msgMapper,
                        mcpToolMapper,
                        new ToolApprovalFormatter(),
                        JacksonConfig.sharedJsonMapper());

        ExecutionMessageEntity msgWithPurpose = new ExecutionMessageEntity();
        msgWithPurpose.setParts(
                List.of(
                        Map.of(
                                "type",
                                "tool_calls",
                                "tool_calls",
                                List.of(
                                        Map.of(
                                                "id",
                                                "tc_1",
                                                "type",
                                                "function",
                                                "function",
                                                Map.of(
                                                        "name",
                                                        "sandbox_execute",
                                                        "arguments",
                                                        "{\"runtime\":\"python\",\"purpose\":\"计算部门绩效汇总\",\"script\":\"print(1)\"}"))))));
        when(msgMapper.selectById("msg_1")).thenReturn(msgWithPurpose);

        RunToolCallEntity call1 = new RunToolCallEntity();
        call1.setToolId("builtin_sandbox_execute");
        call1.setToolKind("builtin");
        call1.setModelName("sandbox_execute");
        call1.setToolCallId("tc_1");
        call1.setCallMessageId("msg_1");

        ApprovalCardProjection card1 = helper.buildToolCardProjection(call1, null);
        assertEquals("沙盒执行脚本", card1.displayName());
        assertEquals("在隔离沙盒中运行 python 脚本：计算部门绩效汇总", card1.approvalSummary());
        assertEquals(2, card1.formattedArguments().size());
        assertEquals(0, card1.hiddenArgumentCount());
        assertEquals("运行环境", card1.formattedArguments().get(0).label());
        assertEquals("python", card1.formattedArguments().get(0).value());
        assertEquals("执行目的", card1.formattedArguments().get(1).label());
        assertEquals(Boolean.TRUE, card1.safeSandboxProjection().get("can_approve"));
        assertEquals("print(1)", card1.safeSandboxProjection().get("script"));

        String longIndentedScript =
                "def summarize(rows):\n"
                        + "    total = 0\n"
                        + "    for row in rows:\n"
                        + "        total += row['amount']\n"
                        + "    # "
                        + "x".repeat(700)
                        + "\n"
                        + "    return total\n"
                        + "print(summarize([{'amount': 123}]))\n";
        String longArgsJson =
                JacksonConfig.sharedJsonMapper()
                        .writeValueAsString(
                                Map.of(
                                        "runtime",
                                        "python",
                                        "purpose",
                                        "长脚本审阅",
                                        "script",
                                        longIndentedScript,
                                        "timeout_seconds",
                                        45));
        ExecutionMessageEntity msgLong = new ExecutionMessageEntity();
        msgLong.setParts(
                List.of(
                        Map.of(
                                "type",
                                "tool_calls",
                                "tool_calls",
                                List.of(
                                        Map.of(
                                                "id",
                                                "tc_long",
                                                "type",
                                                "function",
                                                "function",
                                                Map.of(
                                                        "name",
                                                        "sandbox_execute",
                                                        "arguments",
                                                        longArgsJson))))));
        when(msgMapper.selectById("msg_long")).thenReturn(msgLong);
        com.athena.run.entity.RunEntity runWithFiles = new com.athena.run.entity.RunEntity();
        runWithFiles.setId("run_long");
        runWithFiles.setInputFileIds(List.of("file_1"));
        RunToolCallEntity callLong = new RunToolCallEntity();
        callLong.setToolId("builtin_sandbox_execute");
        callLong.setToolKind("builtin");
        callLong.setModelName("sandbox_execute");
        callLong.setToolCallId("tc_long");
        callLong.setCallMessageId("msg_long");

        ApprovalCardProjection cardLong =
                helper.buildToolCardProjection(runWithFiles, callLong, null);
        assertEquals(0, cardLong.hiddenArgumentCount());
        assertEquals(longIndentedScript, cardLong.safeSandboxProjection().get("script"));
        assertEquals(
                longIndentedScript.length(), cardLong.safeSandboxProjection().get("char_count"));
        assertEquals(
                com.athena.sandbox.SandboxModels.computeSandboxApprovalHash(
                        "python", longIndentedScript, List.of("file_1"), 45),
                cardLong.safeSandboxProjection().get("script_sha256"));

        ExecutionMessageEntity msgWithoutPurpose = new ExecutionMessageEntity();
        msgWithoutPurpose.setParts(
                List.of(
                        Map.of(
                                "type",
                                "tool_calls",
                                "tool_calls",
                                List.of(
                                        Map.of(
                                                "id",
                                                "tc_2",
                                                "type",
                                                "function",
                                                "function",
                                                Map.of(
                                                        "name",
                                                        "sandbox_execute",
                                                        "arguments",
                                                        "{\"runtime\":\"bash\",\"script\":\"ls inputs\"}"))))));
        when(msgMapper.selectById("msg_2")).thenReturn(msgWithoutPurpose);

        RunToolCallEntity call2 = new RunToolCallEntity();
        call2.setToolId("builtin_sandbox_execute");
        call2.setToolKind("builtin");
        call2.setModelName("sandbox_execute");
        call2.setToolCallId("tc_2");
        call2.setCallMessageId("msg_2");

        ApprovalCardProjection card2 = helper.buildToolCardProjection(call2, null);
        assertEquals("沙盒执行脚本", card2.displayName());
        assertEquals("在隔离沙盒中运行 bash 脚本", card2.approvalSummary());
    }
}
