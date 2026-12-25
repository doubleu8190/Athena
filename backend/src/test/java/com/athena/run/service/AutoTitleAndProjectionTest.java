package com.athena.run.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.run.RunIntegrationTestSupport;
import com.athena.run.enums.RunStatus;
import com.athena.run.model.RunModels.RunInputInteractionResponse;
import com.athena.security.enums.UserRole;
import com.athena.session.entity.SessionEntity;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class AutoTitleAndProjectionTest {

    @Test
    void autoTitleService_fallbackAndAsyncSchedule() throws Exception {
        assertThat(AutoTitleService.fallbackTitleFromMessage(null)).isEmpty();
        assertThat(AutoTitleService.fallbackTitleFromMessage("  ")).isEmpty();
        assertThat(AutoTitleService.fallbackTitleFromMessage("Hello\n\tworld\u0000!"))
                .isEqualTo("Hello world!");
        assertThat(AutoTitleService.fallbackTitleFromMessage("一".repeat(30)))
                .hasSize(AutoTitleService.AUTO_TITLE_FALLBACK_MAX_CHARS);

        RunIntegrationTestSupport.withIsolatedPg(
                "run_autotitle_async",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "u1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "s1", "u1", null, now);

                    // 空白输入直接忽略，不写入标题
                    ctx.autoTitleService().scheduleAutoTitleIfEmpty("u1", "s1", "p_missing", "  ");
                    assertThat(ctx.sessionMapper().selectById("s1").getTitle()).isNull();

                    // 模型配置不存在时，异步任务降级为从用户消息截取的 fallback 标题
                    ctx.autoTitleService()
                            .scheduleAutoTitleIfEmpty("u1", "s1", "p_missing", "帮我分析季度财报");

                    long deadline = System.currentTimeMillis() + 5_000L;
                    SessionEntity saved = null;
                    while (System.currentTimeMillis() < deadline) {
                        saved = ctx.sessionMapper().selectById("s1");
                        if (saved != null && saved.getTitle() != null) {
                            break;
                        }
                        Thread.sleep(50L);
                    }
                    assertThat(saved).isNotNull();
                    assertThat(saved.getTitle()).isEqualTo("帮我分析季度财报");
                });
    }

    @Test
    void subagentProjectionService_projectsInputInteractions() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_subagent_proj",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "u1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "s1", "u1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_empty",
                            "s1",
                            "u1",
                            RunStatus.COMPLETED,
                            now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_1",
                            "s1",
                            "u1",
                            RunStatus.RUNNING,
                            now);

                    assertThat(ctx.subagentProjectionService().projectInputInteractions(null))
                            .isEmpty();
                    assertThat(ctx.subagentProjectionService().projectInputInteractions("run_empty"))
                            .isEmpty();

                    ctx.jdbc()
                            .update(
                                    "INSERT INTO conversation_messages (id, session_id, run_id,"
                                            + " sequence, role, status, context_turn_id, parts,"
                                            + " created_at, metadata)"
                                            + " VALUES (?, 's1', 'run_1', 10, 'assistant',"
                                            + " 'completed', 'turn_q',"
                                            + " '[{\"type\":\"text\",\"text\":\"Which region?\"}]'::jsonb,"
                                            + " ?, '{}'::jsonb)",
                                    "msg_q",
                                    Timestamp.from(now));
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO conversation_messages (id, session_id, run_id,"
                                            + " sequence, role, status, context_turn_id, parts,"
                                            + " created_at, metadata)"
                                            + " VALUES (?, 's1', 'run_1', 11, 'user', 'completed',"
                                            + " 'turn_a',"
                                            + " '[{\"type\":\"text\",\"text\":\"APAC\"}]'::jsonb,"
                                            + " ?, '{}'::jsonb)",
                                    "msg_a",
                                    Timestamp.from(now.plusSeconds(60)));
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO run_input_requests (id, run_id, session_id,"
                                            + " status, question_message_id, answer_message_id,"
                                            + " created_at, answered_at)"
                                            + " VALUES ('req_1', 'run_1', 's1', 'answered',"
                                            + " 'msg_q', 'msg_a', ?, ?)",
                                    Timestamp.from(now),
                                    Timestamp.from(now.plusSeconds(60)));

                    List<RunInputInteractionResponse> interactions =
                            ctx.subagentProjectionService().projectInputInteractions("run_1");
                    assertThat(interactions).hasSize(1);
                    assertThat(interactions.get(0).questionText()).isEqualTo("Which region?");
                    assertThat(interactions.get(0).answerText()).isEqualTo("APAC");
                });
    }

    @Test
    void subagentProjectionService_projectsProgressCountsSafeActiveNameReasoningAndFinalOutput()
            throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_subagent_progress",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "u1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "s1", "u1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_parent",
                            "s1",
                            "u1",
                            RunStatus.WAITING_FOR_SUBAGENTS,
                            0,
                            null,
                            "wrk_1",
                            1L,
                            now.plusSeconds(60),
                            now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_sub_active",
                            "s1",
                            "u1",
                            RunStatus.RUNNING,
                            1,
                            "run_parent",
                            "wrk_1",
                            1L,
                            now.plusSeconds(60),
                            now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_sub_done",
                            "s1",
                            "u1",
                            RunStatus.COMPLETED,
                            1,
                            "run_parent",
                            "wrk_1",
                            1L,
                            now.plusSeconds(60),
                            now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_sub_mcp_fallback",
                            "s1",
                            "u1",
                            RunStatus.RUNNING,
                            1,
                            "run_parent",
                            "wrk_1",
                            1L,
                            now.plusSeconds(60),
                            now);
                    ctx.jdbc().update(
                            "INSERT INTO run_snapshots (run_id, model_snapshot, tool_snapshot)"
                                    + " VALUES (?, '{}'::jsonb, ?::jsonb)"
                                    + " ON CONFLICT (run_id) DO UPDATE SET tool_snapshot = EXCLUDED.tool_snapshot",
                            "run_sub_active",
                            "{\"task_index\":2,\"task_summary\":\"分析活跃任务\"}");
                    ctx.jdbc().update(
                            "INSERT INTO run_snapshots (run_id, model_snapshot, tool_snapshot)"
                                    + " VALUES (?, '{}'::jsonb, ?::jsonb)"
                                    + " ON CONFLICT (run_id) DO UPDATE SET tool_snapshot = EXCLUDED.tool_snapshot",
                            "run_sub_done",
                            "{\"task_index\":3,\"task_summary\":\"已完成任务\"}");
                    ctx.jdbc().update(
                            "INSERT INTO run_snapshots (run_id, model_snapshot, tool_snapshot)"
                                    + " VALUES (?, '{}'::jsonb, ?::jsonb)"
                                    + " ON CONFLICT (run_id) DO UPDATE SET tool_snapshot = EXCLUDED.tool_snapshot",
                            "run_sub_mcp_fallback",
                            "{\"task_index\":1,\"task_summary\":\"兼容元数据任务\"}");

                    // 为 run_sub_active 写入 1 条已完成工具、2 条活跃工具及 1 轮思考记录
                    RunIntegrationTestSupport.seedToolCall(
                            ctx.jdbc(),
                            "tc_1",
                            "run_sub_active",
                            "s1",
                            "call_1",
                            1L,
                            0L,
                            "builtin_knowledge_search",
                            "builtin",
                            "knowledge_search",
                            "completed",
                            null,
                            null,
                            null,
                            "{\"status\":\"ok\"}",
                            now);
                    RunIntegrationTestSupport.seedToolCall(
                            ctx.jdbc(),
                            "tc_2",
                            "run_sub_active",
                            "s1",
                            "call_2",
                            2L,
                            1L,
                            "builtin_session_file_read",
                            "builtin",
                            "read_session_file",
                            "executing",
                            null,
                            null,
                            null,
                            null,
                            now);
                    RunIntegrationTestSupport.seedToolCall(
                            ctx.jdbc(),
                            "tc_3",
                            "run_sub_active",
                            "s1",
                            "call_3",
                            3L,
                            1L,
                            "builtin_memory_search",
                            "builtin",
                            "memory_search",
                            "approved",
                            null,
                            null,
                            null,
                            null,
                            now);
                    ctx.reasoningService().saveRound("run_sub_active", "wrk_1", 1L, 1, "分析线索中");

                    // 为 run_sub_mcp_fallback 写入缺失元数据的 MCP 活跃工具，验证绝不泄露 mcp__* 原始函数名
                    RunIntegrationTestSupport.seedToolCall(
                            ctx.jdbc(),
                            "tc_mcp",
                            "run_sub_mcp_fallback",
                            "s1",
                            "call_mcp",
                            1L,
                            0L,
                            "mcptool_deleted",
                            "mcp",
                            "mcp__crm__query_secret_orders",
                            "executing",
                            null,
                            null,
                            null,
                            null,
                            now);

                    // 为 run_sub_done 写入 execution_messages 最终助手输出
                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(),
                            "emsg_sub_done_ans",
                            "s1",
                            "run_sub_done",
                            10L,
                            "assistant",
                            "[{\"type\":\"text\",\"text\":\"子任务最终分析结论\"}]",
                            now);

                    var parentRun = ctx.runMapper().selectByIdSessionOwner("run_parent", "s1", "u1");
                    var bundle = ctx.subagentProjectionService().projectForParentRun(parentRun);
                    assertThat(bundle.subagentTasks()).hasSize(3);
                    assertThat(bundle.subagentTasks())
                            .extracting(task -> task.subRunId())
                            .containsExactly("run_sub_mcp_fallback", "run_sub_active", "run_sub_done");
                    assertThat(bundle.subagentTasks())
                            .extracting(task -> task.taskIndex())
                            .containsExactly(1, 2, 3);

                    var activeTask = bundle.subagentTasks().stream()
                            .filter(t -> "run_sub_active".equals(t.subRunId()))
                            .findFirst()
                            .orElseThrow();
                    assertThat(activeTask.completedToolCount()).isEqualTo(1);
                    assertThat(activeTask.totalToolCount()).isEqualTo(3);
                    assertThat(activeTask.activeToolDisplayName()).isEqualTo("读取会话文件");
                    assertThat(activeTask.activeToolCount()).isEqualTo(2);
                    assertThat(activeTask.hasReasoning()).isTrue();

                    var mcpTask = bundle.subagentTasks().stream()
                            .filter(t -> "run_sub_mcp_fallback".equals(t.subRunId()))
                            .findFirst()
                            .orElseThrow();
                    assertThat(mcpTask.activeToolDisplayName()).isEqualTo("外部工具");
                    assertThat(mcpTask.activeToolDisplayName()).doesNotContain("mcp__");
                    assertThat(mcpTask.hasReasoning()).isFalse();

                    // RunService.getRun：仅已完成子 Run 返回 finalOutputText，主 Run 与运行中子 Run 均为 null
                    var parentResp = ctx.runService().getRun("s1", "u1", "run_parent");
                    assertThat(parentResp.finalOutputText()).isNull();

                    var runningSubResp = ctx.runService().getRun("s1", "u1", "run_sub_active");
                    assertThat(runningSubResp.finalOutputText()).isNull();
                    assertThat(runningSubResp.hasReasoning()).isTrue();

                    var doneSubResp = ctx.runService().getRun("s1", "u1", "run_sub_done");
                    assertThat(doneSubResp.finalOutputText()).isEqualTo("子任务最终分析结论");
                });
    }
}
