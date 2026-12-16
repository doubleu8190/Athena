package com.athena.run.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.athena.config.JacksonConfig;
import com.athena.message.model.MessagePart;
import com.athena.message.model.MessagePart.OpenAiToolCall;
import com.athena.run.RunIntegrationTestSupport;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.ToolKind;
import com.athena.sandbox.SandboxModels;
import com.athena.security.enums.UserRole;
import com.athena.tool.model.ToolModels.ApprovalCardProjection;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ToolCallProjectionHelperTest {

    @Test
    void buildsReadableApprovalCardForSandboxExecuteWithAndWithoutPurpose() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_tc_proj",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_long",
                            "ses_1",
                            "usr_1",
                            RunStatus.RUNNING,
                            now);

                    String parts1 =
                            RunIntegrationTestSupport.toPartsJson(List.of(
                                                    MessagePart.toolCalls(
                                                            List.of(
                                                                    OpenAiToolCall.function(
                                                                            "tc_1",
                                                                            "sandbox_execute",
                                                                            "{\"runtime\":\"python\",\"purpose\":\"计算部门绩效汇总\",\"script\":\"print(1)\"}")))));
                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(), "msg_1", "ses_1", "run_long", 1L, "assistant", parts1, now);

                    RunToolCallEntity call1 = new RunToolCallEntity();
                    call1.setToolId("builtin_sandbox_execute");
                    call1.setToolKind(ToolKind.BUILTIN);
                    call1.setFunctionName("sandbox_execute");
                    call1.setProtocolToolCallId("tc_1");
                    call1.setCallMessageId("msg_1");

                    ApprovalCardProjection card1 =
                            ctx.toolCallProjectionHelper().buildToolCardProjection(call1, null);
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
                            JacksonConfig.sharedSnakeCaseMapper()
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
                    String partsLong =
                            RunIntegrationTestSupport.toPartsJson(List.of(
                                                    MessagePart.toolCalls(
                                                            List.of(
                                                                    OpenAiToolCall.function(
                                                                            "tc_long",
                                                                            "sandbox_execute",
                                                                            longArgsJson)))));
                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(),
                            "msg_long",
                            "ses_1",
                            "run_long",
                            2L,
                            "assistant",
                            partsLong,
                            now);

                    RunEntity runWithFiles = new RunEntity();
                    runWithFiles.setId("run_long");
                    runWithFiles.setInputFileIds(List.of("file_1"));
                    RunToolCallEntity callLong = new RunToolCallEntity();
                    callLong.setToolId("builtin_sandbox_execute");
                    callLong.setToolKind(ToolKind.BUILTIN);
                    callLong.setFunctionName("sandbox_execute");
                    callLong.setProtocolToolCallId("tc_long");
                    callLong.setCallMessageId("msg_long");

                    ApprovalCardProjection cardLong =
                            ctx.toolCallProjectionHelper()
                                    .buildToolCardProjection(runWithFiles, callLong, null);
                    assertEquals(0, cardLong.hiddenArgumentCount());
                    assertEquals(longIndentedScript, cardLong.safeSandboxProjection().get("script"));
                    assertEquals(
                            longIndentedScript.length(),
                            cardLong.safeSandboxProjection().get("char_count"));
                    assertEquals(
                            SandboxModels.computeSandboxApprovalHash(
                                    "python", longIndentedScript, List.of("file_1"), 45),
                            cardLong.safeSandboxProjection().get("script_sha256"));

                    String parts2 =
                            RunIntegrationTestSupport.toPartsJson(List.of(
                                                    MessagePart.toolCalls(
                                                            List.of(
                                                                    OpenAiToolCall.function(
                                                                            "tc_2",
                                                                            "sandbox_execute",
                                                                            "{\"runtime\":\"bash\",\"script\":\"ls inputs\"}")))));
                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(), "msg_2", "ses_1", "run_long", 3L, "assistant", parts2, now);

                    RunToolCallEntity call2 = new RunToolCallEntity();
                    call2.setToolId("builtin_sandbox_execute");
                    call2.setToolKind(ToolKind.BUILTIN);
                    call2.setFunctionName("sandbox_execute");
                    call2.setProtocolToolCallId("tc_2");
                    call2.setCallMessageId("msg_2");

                    ApprovalCardProjection card2 =
                            ctx.toolCallProjectionHelper().buildToolCardProjection(call2, null);
                    assertEquals("沙盒执行脚本", card2.displayName());
                    assertEquals("在隔离沙盒中运行 bash 脚本", card2.approvalSummary());
                });
    }
}
