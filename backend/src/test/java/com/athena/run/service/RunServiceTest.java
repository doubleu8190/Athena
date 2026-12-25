package com.athena.run.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.config.JacksonConfig;
import com.athena.llm.model.LlmModels.ModelProfileResponse;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.message.model.MessagePart;
import com.athena.message.model.MessagePart.OpenAiToolCall;
import com.athena.run.RunIntegrationTestSupport;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunEventEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.ApprovalDecision;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.enums.ToolKind;
import com.athena.run.model.RunModels.RunInteractionsSubmitRequest;
import com.athena.run.model.RunModels.RunPendingToolApprovalResponse;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunModels.RunSubmitRequest;
import com.athena.run.model.RunModels.RunToolCallDetailResponse;
import com.athena.run.model.RunModels.ToolApprovalDecisionItem;
import com.athena.run.model.RunModels.UserInputAnswerItem;
import com.athena.run.model.RunSnapshotModels.RunToolSnapshot;
import com.athena.run.model.RunSnapshotModels.RunUsage;
import com.athena.run.model.RunSnapshotModels.SkillSnapshotItem;
import com.athena.sandbox.SandboxModels;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class RunServiceTest {

    @Test
    void createRunIdempotencyReplayAndConflictAndActiveSessionReject() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_svc_create",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_1", UserRole.SUPER_ADMIN, now);
                    RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "GPT-4o");
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);

                    RunSubmitRequest req =
                            new RunSubmitRequest("req_1", "你好 Athena", null, null, null, null);
                    RunResponse created =
                            ctx.runService().createRun("ses_1", "usr_1", admin.sessionId(), req);
                    assertFalse(created.replayed());
                    assertEquals(RunStatus.QUEUED, created.status());

                    // 幂等重放
                    RunResponse replayed =
                            ctx.runService().createRun("ses_1", "usr_1", admin.sessionId(), req);
                    assertTrue(replayed.replayed());
                    assertEquals(created.id(), replayed.id());

                    // 同幂等键但内容不同 -> 409 Conflict
                    RunSubmitRequest diffReq =
                            new RunSubmitRequest("req_1", "篡改后的内容", null, null, null, null);
                    DomainException conflict =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.runService()
                                                    .createRun(
                                                            "ses_1",
                                                            "usr_1",
                                                            admin.sessionId(),
                                                            diffReq));
                    assertEquals(HttpStatus.CONFLICT, conflict.getStatus());
                    assertEquals("run_request_conflict", conflict.getCode());

                    // 会话存在活跃 Run 时新提交 -> 409 session_has_active_run
                    RunSubmitRequest req2 =
                            new RunSubmitRequest("req_2", "hello", null, null, null, null);
                    DomainException activeEx =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.runService()
                                                    .createRun(
                                                            "ses_1",
                                                            "usr_1",
                                                            admin.sessionId(),
                                                            req2));
                    assertEquals(HttpStatus.CONFLICT, activeEx.getStatus());
                    assertEquals("session_has_active_run", activeEx.getCode());
                });
    }

    @Test
    void cancelAndToolApprovalStateTransitions() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_svc_trans",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_1", UserRole.SUPER_ADMIN, now);
                    ModelProfileResponse prof =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "GPT-4o");
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);

                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_1",
                            "ses_1",
                            "usr_1",
                            RunStatus.RUNNING,
                            now);
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET model_profile_id = ? WHERE id = 'run_1'",
                                    prof.id());

                    RunResponse cancelling = ctx.runService().cancelRun("ses_1", "usr_1", "run_1");
                    assertEquals(RunStatus.CANCELLING, cancelling.status());
                    assertNotNull(cancelling.cancelRequestedAt());

                    // 工具审批通过后重新入队
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_2", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_2",
                            "ses_2",
                            "usr_1",
                            RunStatus.WAITING_FOR_USER_ACTION,
                            now);
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET model_profile_id = ? WHERE id = 'run_2'",
                                    prof.id());
                    RunIntegrationTestSupport.seedToolCall(
                            ctx.jdbc(),
                            "rtc_1",
                            "run_2",
                            "ses_2",
                            "call_1",
                            1L,
                            0L,
                            "builtin_search",
                            ToolKind.BUILTIN.value(),
                            "search",
                            RunToolCallStatus.PENDING_APPROVAL.value(),
                            null,
                            null,
                            null,
                            null,
                            now);

                    RunResponse resumed =
                            ctx.runService()
                                    .submitInteractions(
                                            "ses_2",
                                            "usr_1",
                                            "run_2",
                                            new RunInteractionsSubmitRequest(
                                                    "req_app_1",
                                                    List.of(new ToolApprovalDecisionItem(
                                                            "call_1", ApprovalDecision.APPROVE, null)),
                                                    List.of()));
                    RunToolCallEntity updatedCall = ctx.runToolCallMapper().selectById("rtc_1");
                    assertEquals(RunToolCallStatus.APPROVED, updatedCall.getStatus());
                    assertEquals(ApprovalDecision.APPROVE, updatedCall.getApprovalDecision());
                    assertEquals(RunStatus.QUEUED, resumed.status());

                    List<RunEventEntity> events =
                            ctx.runEventMapper().listAfterSequence("run_2", "ses_2", 0L, 10);
                    assertTrue(
                            events.stream()
                                    .anyMatch(
                                            e ->
                                                    e.getType()
                                                            == RunEventType.TOOL_APPROVAL_DECIDED));
                    assertTrue(
                            events.stream().anyMatch(e -> e.getType() == RunEventType.RUN_QUEUED));
                });
    }

    @Test
    void approvalCardAndToolCallDetailAndRejectOutcome() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_svc_card",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_1", UserRole.SUPER_ADMIN, now);
                    ModelProfileResponse prof =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "GPT-4o");
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);

                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_mcp",
                            "ses_1",
                            "usr_1",
                            RunStatus.WAITING_FOR_USER_ACTION,
                            now);
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET model_profile_id = ? WHERE id = 'run_mcp'",
                                    prof.id());

                    // 创建真实 MCP server 与 tool 元数据
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO mcp_servers (id, name, transport, config,"
                                            + " enabled, created_at, updated_at)"
                                            + " VALUES ('mcpsrv_1', 'ops', 'streamable_http',"
                                            + " '{\"url\":\"https://ops.athena.test/mcp\"}'::jsonb,"
                                            + " true, ?, ?)",
                                    Timestamp.from(now),
                                    Timestamp.from(now));
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO mcp_tools (id, server_id, remote_name,"
                                            + " function_name, description, input_schema,"
                                            + " output_schema, requires_approval,"
                                            + " side_effect_level, display_name, approval_summary_template,"
                                            + " created_at)"
                                            + " VALUES ('mcptool_1', 'mcpsrv_1', 'restart_service',"
                                            + " 'restart_service', '重启服务', '{}'::jsonb,"
                                            + " '{\"type\":\"object\"}'::jsonb, true,"
                                            + " 'WRITE', '重启微服务',"
                                            + " '即将重启服务 [(${fmt(args[\"service_name\"])})]，原因：[(${fmt(args[\"reason\"])})]',"
                                            + " ?)",
                                    Timestamp.from(now));

                    String callParts =
                            RunIntegrationTestSupport.toPartsJson(
                                    List.of(
                                            MessagePart.toolCalls(
                                                    List.of(
                                                            OpenAiToolCall.function(
                                                                    "call_mcp_1",
                                                                    "restart_service",
                                                                    "{\"service_name\":\"payment-api\",\"reason\":\"内存溢出\"}")))));
                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(),
                            "emsg_1",
                            "ses_1",
                            "run_mcp",
                            1L,
                            "assistant",
                            callParts,
                            now);
                    RunIntegrationTestSupport.seedToolCall(
                            ctx.jdbc(),
                            "rtcall_1",
                            "run_mcp",
                            "ses_1",
                            "call_mcp_1",
                            1L,
                            0L,
                            "mcptool_1",
                            ToolKind.MCP.value(),
                            "restart_service",
                            RunToolCallStatus.PENDING_APPROVAL.value(),
                            "emsg_1",
                            null,
                            null,
                            "{\"status\":\"ok\",\"text\":\"{\\\"restarted\\\":true,\\\"duration_s\\\":3}\"}",
                            now);

                    RunResponse runResp = ctx.runService().getRun("ses_1", "usr_1", "run_mcp");
                    assertEquals(1, runResp.pendingApprovals().size());
                    RunPendingToolApprovalResponse card = runResp.pendingApprovals().get(0);
                    assertEquals("重启微服务", card.displayName());
                    assertEquals("即将重启服务 payment-api，原因：内存溢出", card.approvalSummary());
                    assertTrue(card.formattedArguments().isEmpty());
                    assertEquals(2, card.hiddenArgumentCount());

                    RunToolCallDetailResponse detail =
                            ctx.runService().getToolCall("ses_1", "usr_1", "run_mcp", "rtcall_1");
                    assertEquals("重启微服务", detail.displayName());
                    assertEquals("即将重启服务 payment-api，原因：内存溢出", detail.businessSummary());
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> formattedResults =
                            (List<Map<String, Object>>) detail.outcome().get("formatted_results");
                    assertNotNull(formattedResults);
                    assertTrue(formattedResults.isEmpty());
                    assertEquals("", detail.outcome().get("summary"));
                    assertEquals(0, detail.outcome().get("hidden_result_count"));
                    assertFalse(detail.outcome().containsKey("text"));
                    assertFalse(detail.outcome().containsKey("structured"));

                    // 配置结果摘要模板后，读时按模板动态渲染摘要且不透出未映射结果字段
                    McpToolEntity toolRow = ctx.mcpToolMapper().selectById("mcptool_1");
                    toolRow.setResultSummaryTemplate(
                            "服务重启[(${fmt(result['restarted'])})]，耗时 [(${fmt(result['duration_s'])})] 秒");
                    ctx.mcpToolMapper().updateById(toolRow);

                    RunToolCallDetailResponse withTemplate =
                            ctx.runService().getToolCall("ses_1", "usr_1", "run_mcp", "rtcall_1");
                    assertEquals("服务重启是，耗时 3 秒", withTemplate.outcome().get("summary"));
                    assertEquals(0, withTemplate.outcome().get("hidden_result_count"));
                    assertFalse(withTemplate.outcome().containsKey("text"));
                    assertFalse(withTemplate.outcome().containsKey("structured"));

                    // 拒绝审批后 outcome.status 写入 cancelled
                    ctx.runService()
                            .submitInteractions(
                                    "ses_1",
                                    "usr_1",
                                    "run_mcp",
                                    new RunInteractionsSubmitRequest(
                                            "req_rej",
                                            List.of(new ToolApprovalDecisionItem(
                                                    "call_mcp_1", ApprovalDecision.REJECT, null)),
                                            List.of()));
                    RunToolCallDetailResponse afterReject =
                            ctx.runService().getToolCall("ses_1", "usr_1", "run_mcp", "rtcall_1");
                    assertEquals(RunToolCallStatus.CANCELLED, afterReject.status());
                    assertEquals("cancelled", afterReject.outcome().get("status"));
                });
    }

    @Test
    void projectsSubagentTasksApprovalsInputsAndHandlesCascadeCancelAndSubRunHitl()
            throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_svc_sub",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_1", UserRole.SUPER_ADMIN, now);
                    ModelProfileResponse prof =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "GPT-4o");
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);

                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_parent",
                            "ses_1",
                            "usr_1",
                            RunStatus.WAITING_FOR_SUBAGENTS,
                            now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "sub_1",
                            "ses_1",
                            "usr_1",
                            RunStatus.WAITING_FOR_USER_ACTION,
                            1,
                            "run_parent",
                            null,
                            1L,
                            null,
                            now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "sub_2",
                            "ses_1",
                            "usr_1",
                            RunStatus.WAITING_FOR_USER_ACTION,
                            1,
                            "run_parent",
                            null,
                            1L,
                            null,
                            now);
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET model_profile_id = ? WHERE id IN"
                                            + " ('run_parent','sub_1','sub_2')",
                                    prof.id());
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET parent_protocol_tool_call_id = 'call_p1',"
                                            + " subagent_slug = 'researcher',"
                                            + " subagent_name = '调研助手' WHERE id = 'sub_1'");
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET parent_protocol_tool_call_id = 'call_p2',"
                                            + " subagent_slug = 'reviewer',"
                                            + " subagent_name = '代码助手' WHERE id = 'sub_2'");

                    com.athena.llm.model.LlmModels.ModelSnapshot ms =
                            new com.athena.llm.model.LlmModels.ModelSnapshot(
                                    prof.id(),
                                    "llmprov_seed",
                                    "openai_compatible",
                                    com.athena.llm.enums.LlmProtocol.CHAT_COMPLETIONS,
                                    "GPT-4o",
                                    "gpt-4o-mini",
                                    "General",
                                    true,
                                    1,
                                    128000,
                                    com.athena.llm.enums.TokenizerEncoding.O200K_BASE,
                                    true,
                                    true,
                                    false,
                                    4096,
                                    120,
                                    300,
                                    4,
                                    null);
                    RunEntity sub1 = ctx.runMapper().selectById("sub_1");
                    sub1.setModelSnapshot(ms);
                    sub1.setToolSnapshot(new RunToolSnapshot(null, 1, "分析 2024 年财报"));
                    ctx.snapshotService().saveSnapshot(sub1);
                    RunEntity sub2 = ctx.runMapper().selectById("sub_2");
                    sub2.setModelSnapshot(ms);
                    sub2.setToolSnapshot(new RunToolSnapshot(null, 2, "检查构建脚本"));
                    ctx.snapshotService().saveSnapshot(sub2);

                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(), "emsg_sub_1", "ses_1", "sub_1", 1L, "assistant", "[]", now);
                    RunIntegrationTestSupport.seedToolCall(
                            ctx.jdbc(),
                            "rtc_sub_1",
                            "sub_1",
                            "ses_1",
                            "call_mcp_sub",
                            1L,
                            0L,
                            "mcp_crm",
                            ToolKind.MCP.value(),
                            "crm__query",
                            RunToolCallStatus.PENDING_APPROVAL.value(),
                            "emsg_sub_1",
                            null,
                            null,
                            null,
                            now);

                    ctx.jdbc()
                            .update(
                                    "INSERT INTO conversation_messages (id, session_id, run_id,"
                                            + " sequence, role, status, context_turn_id, parts,"
                                            + " created_at, metadata)"
                                            + " VALUES ('msg_q_2', 'ses_1', 'sub_2', 50,"
                                            + " 'assistant', 'completed', 'turn_q_2',"
                                            + " '[{\"type\":\"text\",\"text\":\"请问要检查哪个分支？\"}]'::jsonb,"
                                            + " ?, '{}'::jsonb)",
                                    Timestamp.from(now));
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO run_input_requests (id, run_id, session_id,"
                                            + " status, question_message_id, created_at)"
                                            + " VALUES ('ireq_sub_2', 'sub_2', 'ses_1', 'pending',"
                                            + " 'msg_q_2', ?)",
                                    Timestamp.from(now));
                    ctx.jdbc()
                            .update(
                                    "UPDATE sessions SET last_message_sequence = 100 WHERE id ="
                                            + " 'ses_1'");

                    RunResponse parentResp =
                            ctx.runService().getRun("ses_1", "usr_1", "run_parent");
                    assertEquals(2, parentResp.subagentTasks().size());
                    assertEquals("sub_1", parentResp.subagentTasks().get(0).subRunId());
                    assertEquals(1, parentResp.subagentTasks().get(0).taskIndex());
                    assertEquals(1, parentResp.pendingSubagentApprovals().size());
                    assertEquals(
                            "call_mcp_sub", parentResp.pendingSubagentApprovals().get(0).callId());
                    assertEquals(1, parentResp.pendingSubagentInputs().size());
                    assertEquals(
                            "请问要检查哪个分支？",
                            parentResp.pendingSubagentInputs().get(0).questionText());

                    // 1. 子 Run 审批放行 -> 子 Run 入队并通知父 Run
                    ctx.runService()
                            .submitInteractions(
                                    "ses_1",
                                    "usr_1",
                                    "sub_1",
                                    new RunInteractionsSubmitRequest(
                                            "req_sub_app",
                                            List.of(new ToolApprovalDecisionItem(
                                                    "call_mcp_sub", ApprovalDecision.APPROVE, null)),
                                            List.of()));
                    assertEquals(RunStatus.QUEUED, ctx.runMapper().selectById("sub_1").getStatus());

                    // 2. 子 Run 回答提问 -> 写入 execution_messages 并重新入队
                    ctx.runService()
                            .submitInteractions(
                                    "ses_1",
                                    "usr_1",
                                    "sub_2",
                                    new RunInteractionsSubmitRequest(
                                            "req_sub_ans",
                                            List.of(),
                                            List.of(new UserInputAnswerItem("ireq_sub_2", "main 分支"))));
                    assertEquals(RunStatus.QUEUED, ctx.runMapper().selectById("sub_2").getStatus());

                    // 3. 取消 waiting_for_subagents 父 Run -> 级联取消所有子 Run
                    ctx.runService().cancelRun("ses_1", "usr_1", "run_parent");
                    assertEquals(
                            RunStatus.CANCELLED,
                            ctx.runMapper().selectById("run_parent").getStatus());
                    assertEquals(
                            RunStatus.CANCELLED, ctx.runMapper().selectById("sub_1").getStatus());
                    assertEquals(
                            RunStatus.CANCELLED, ctx.runMapper().selectById("sub_2").getStatus());
                });
    }

    @Test
    void projectsActiveRunUsageCompleteAsFalseAndPersistsSkillSnapshotAndSandboxHash()
            throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_svc_usage_sbx",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_1", UserRole.SUPER_ADMIN, now);
                    ModelProfileResponse prof =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "GPT-4o");
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);

                    // 1. usage.complete 投影验证
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_wait_sub",
                            "ses_1",
                            "usr_1",
                            RunStatus.WAITING_FOR_SUBAGENTS,
                            now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_done_ok",
                            "ses_1",
                            "usr_1",
                            RunStatus.COMPLETED,
                            now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_done_partial",
                            "ses_1",
                            "usr_1",
                            RunStatus.COMPLETED,
                            now);

                    String usageFullJson =
                            ctx.objectMapper().writeValueAsString(RunUsage.of(100L, 40L, true));
                    String usageDoneOkJson =
                            ctx.objectMapper().writeValueAsString(RunUsage.of(300L, 100L, true));
                    String usagePartialJson =
                            ctx.objectMapper().writeValueAsString(RunUsage.of(200L, 60L, false));
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET usage = ?::jsonb WHERE id = 'run_wait_sub'",
                                    usageFullJson);
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET usage = ?::jsonb WHERE id = 'run_done_ok'",
                                    usageDoneOkJson);
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET usage = ?::jsonb WHERE id = 'run_done_partial'",
                                    usagePartialJson);

                    RunResponse waitResp =
                            ctx.runService().getRun("ses_1", "usr_1", "run_wait_sub");
                    assertEquals(140, waitResp.usage().totalTokens());
                    assertFalse(waitResp.usage().complete());

                    RunResponse doneOkResp =
                            ctx.runService().getRun("ses_1", "usr_1", "run_done_ok");
                    assertEquals(400, doneOkResp.usage().totalTokens());
                    assertTrue(doneOkResp.usage().complete());

                    RunResponse donePartialResp =
                            ctx.runService().getRun("ses_1", "usr_1", "run_done_partial");
                    assertEquals(260, donePartialResp.usage().totalTokens());
                    assertFalse(donePartialResp.usage().complete());

                    // 2. 沙盒审批校验 expectedScriptSha256
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_sbx", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_sbx",
                            "ses_sbx",
                            "usr_1",
                            RunStatus.WAITING_FOR_USER_ACTION,
                            now);
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET model_profile_id = ? WHERE id = 'run_sbx'",
                                    prof.id());
                    RunEntity sbxRun = ctx.runMapper().selectById("run_sbx");
                    sbxRun.setModelSnapshot(
                            new com.athena.llm.model.LlmModels.ModelSnapshot(
                                    prof.id(),
                                    "llmprov_seed",
                                    "openai_compatible",
                                    com.athena.llm.enums.LlmProtocol.CHAT_COMPLETIONS,
                                    "GPT-4o",
                                    "gpt-4o-mini",
                                    "General",
                                    true,
                                    1,
                                    128000,
                                    com.athena.llm.enums.TokenizerEncoding.O200K_BASE,
                                    true,
                                    true,
                                    false,
                                    4096,
                                    120,
                                    300,
                                    4,
                                    null));
                    sbxRun.setInputFileIds(List.of("file_1"));
                    ctx.snapshotService().saveSnapshot(sbxRun);

                    String fullScript = "def calc():\n    return 1 + 2\nprint(calc())\n";
                    String sbxArgs =
                            ctx.objectMapper()
                                    .writeValueAsString(
                                            Map.of(
                                                    "runtime",
                                                    "python",
                                                    "purpose",
                                                    "计算指标",
                                                    "script",
                                                    fullScript));
                    String sbxParts =
                            RunIntegrationTestSupport.toPartsJson(
                                    List.of(
                                            MessagePart.toolCalls(
                                                    List.of(
                                                            OpenAiToolCall.function(
                                                                    "call_sbx_1",
                                                                    "sandbox_execute",
                                                                    sbxArgs)))));
                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(),
                            "emsg_sbx",
                            "ses_sbx",
                            "run_sbx",
                            1L,
                            "assistant",
                            sbxParts,
                            now);
                    RunIntegrationTestSupport.seedToolCall(
                            ctx.jdbc(),
                            "rtc_sbx_1",
                            "run_sbx",
                            "ses_sbx",
                            "call_sbx_1",
                            1L,
                            0L,
                            "builtin_sandbox_execute",
                            ToolKind.BUILTIN.value(),
                            "sandbox_execute",
                            RunToolCallStatus.PENDING_APPROVAL.value(),
                            "emsg_sbx",
                            null,
                            null,
                            null,
                            now);

                    DomainException missingHashEx =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.runService()
                                                    .submitInteractions(
                                                            "ses_sbx",
                                                            "usr_1",
                                                            "run_sbx",
                                                            new RunInteractionsSubmitRequest(
                                                                    "req_sbx_missing",
                                                                    List.of(new ToolApprovalDecisionItem(
                                                                            "call_sbx_1",
                                                                            ApprovalDecision.APPROVE,
                                                                            null)),
                                                                    List.of())));
                    assertEquals(HttpStatus.CONFLICT, missingHashEx.getStatus());
                    assertEquals("sandbox_approval_hash_mismatch", missingHashEx.getCode());

                    String expectedSha =
                            SandboxModels.computeSandboxApprovalHash(
                                    "python", fullScript, List.of("file_1"), null);
                    RunResponse approvedSbx =
                            ctx.runService()
                                    .submitInteractions(
                                            "ses_sbx",
                                            "usr_1",
                                            "run_sbx",
                                            new RunInteractionsSubmitRequest(
                                                    "req_sbx_ok",
                                                    List.of(new ToolApprovalDecisionItem(
                                                            "call_sbx_1",
                                                            ApprovalDecision.APPROVE,
                                                            expectedSha)),
                                                    List.of()));
                    assertEquals(RunStatus.QUEUED, approvedSbx.status());

                    // 3. 非法 skillIds 返回 422 run_skill_ids_invalid
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_2", "usr_1", null, now);
                    DomainException badSkillEx =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.runService()
                                                    .createRun(
                                                            "ses_2",
                                                            "usr_1",
                                                            admin.sessionId(),
                                                            new RunSubmitRequest(
                                                                    "req_bad_sk",
                                                                    "审计",
                                                                    List.of("skill_missing"),
                                                                    null,
                                                                    null,
                                                                    null)));
                    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, badSkillEx.getStatus());
                    assertEquals("run_skill_ids_invalid", badSkillEx.getCode());
                });
    }

    @Test
    void cancelUsesDatabaseClockForGraceWindow() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_svc_cancel_db_clock",
                ctx -> {
                    Instant skewedNow = ctx.clock().instant().minusSeconds(3600);
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_1", UserRole.SUPER_ADMIN, skewedNow);
                    ModelProfileResponse prof =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "GPT-4o");
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, skewedNow);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_1",
                            "ses_1",
                            "usr_1",
                            RunStatus.RUNNING,
                            skewedNow);
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET model_profile_id = ?, worker_id = 'wrk_1', "
                                            + "execution_epoch = 1, "
                                            + "lease_expires_at = clock_timestamp() + interval '30 seconds', "
                                            + "execution_deadline_at = clock_timestamp() + interval '300 seconds' "
                                            + "WHERE id = 'run_1'",
                                    prof.id());

                    RunResponse cancelling = ctx.runService().cancelRun("ses_1", "usr_1", "run_1");
                    assertEquals(RunStatus.CANCELLING, cancelling.status());
                    assertNotNull(cancelling.cancelRequestedAt());

                    // 即使应用节点时钟滞后 1 小时，cancel_requested_at 仍由数据库时钟写入，宽限期内可继续续租
                    RunStatus withinGrace =
                            ctx.runMapper().renewLeaseAndGetStatus("run_1", "wrk_1", 1L, 30, 15);
                    assertEquals(RunStatus.CANCELLING, withinGrace);

                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET cancel_requested_at = clock_timestamp() - interval '20 seconds' "
                                            + "WHERE id = 'run_1'");
                    RunStatus afterGrace =
                            ctx.runMapper().renewLeaseAndGetStatus("run_1", "wrk_1", 1L, 30, 15);
                    assertNull(afterGrace);
                });
    }
}
