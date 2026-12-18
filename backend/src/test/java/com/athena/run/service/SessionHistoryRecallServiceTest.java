package com.athena.run.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.config.JacksonConfig;
import com.athena.config.properties.ToolProperties;
import com.athena.message.model.MessagePart;
import com.athena.message.model.MessagePart.OpenAiToolCall;
import com.athena.run.RunIntegrationTestSupport;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.enums.ToolKind;
import com.athena.security.enums.UserRole;
import com.athena.web.DomainException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class SessionHistoryRecallServiceTest {

    @Test
    @SuppressWarnings("unchecked")
    void searchWithoutQueryListsRecentToolCallsIncludingSubagentAndExcludingRecallTools()
            throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_recall_list",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_main",
                            "ses_1",
                            "usr_1",
                            RunStatus.COMPLETED,
                            0,
                            null,
                            null,
                            1L,
                            null,
                            now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_sub",
                            "ses_1",
                            "usr_1",
                            RunStatus.COMPLETED,
                            1,
                            "run_main",
                            null,
                            1L,
                            null,
                            now);

                    seedToolCall(
                            ctx.jdbc(),
                            "rtc_recall",
                            "run_main",
                            "ses_1",
                            "tc_recall",
                            1L,
                            "search_session_history",
                            RunToolCallStatus.COMPLETED,
                            null,
                            null,
                            null,
                            now.minusSeconds(120));
                    seedToolCall(
                            ctx.jdbc(),
                            "rtc_main_1",
                            "run_main",
                            "ses_1",
                            "tc_main_1",
                            2L,
                            "hroa__query_employee",
                            RunToolCallStatus.COMPLETED,
                            null,
                            null,
                            null,
                            now.minusSeconds(60));
                    seedToolCall(
                            ctx.jdbc(),
                            "rtc_sub_1",
                            "run_sub",
                            "ses_1",
                            "tc_sub_1",
                            1L,
                            "payroll__calc_tax",
                            RunToolCallStatus.FAILED,
                            "TAX_BATCH_LOCKED",
                            null,
                            null,
                            now);

                    Map<String, Object> result =
                            ctx.historyRecallService().search("ses_1", "usr_1", null, "all", 10);
                    List<Map<String, Object>> items =
                            (List<Map<String, Object>>) result.get("items");

                    assertThat(items).hasSize(2);
                    assertThat(items.get(0).get("protocol_tool_call_id")).isEqualTo("tc_sub_1");
                    assertThat(items.get(0).get("subagent")).isEqualTo(true);
                    assertThat(items.get(0).get("error_code")).isEqualTo("TAX_BATCH_LOCKED");
                    assertThat(items.get(1).get("protocol_tool_call_id")).isEqualTo("tc_main_1");
                    assertThat(items.get(1).get("subagent")).isEqualTo(false);
                });
    }

    @Test
    @SuppressWarnings("unchecked")
    void searchWithQueryMatchesToolResultArgumentsAndConversationMessages() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_recall_query",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_1",
                            "ses_1",
                            "usr_1",
                            RunStatus.COMPLETED,
                            now);

                    String callParts =
                            RunIntegrationTestSupport.toPartsJson(List.of(
                                                    MessagePart.toolCalls(
                                                            List.of(
                                                                    OpenAiToolCall.function(
                                                                            "tc_pay_1",
                                                                            "payroll__calc",
                                                                            "{\"month\":\"2026-12\"}")))));
                    String resParts =
                            RunIntegrationTestSupport.toPartsJson(
                                    MessagePart.textParts(
                                            "{\"batch_no\":\"PAY-202612-008\",\"net_total\":128450.50}"));
                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(),
                            "emsg_call_1",
                            "ses_1",
                            "run_1",
                            1L,
                            "assistant",
                            callParts,
                            now);
                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(), "emsg_res_1", "ses_1", "run_1", 2L, "tool", "tc_pay_1", resParts, now);
                    seedToolCall(
                            ctx.jdbc(),
                            "rtc_pay_1",
                            "run_1",
                            "ses_1",
                            "tc_pay_1",
                            1L,
                            "payroll__calc",
                            RunToolCallStatus.COMPLETED,
                            null,
                            "emsg_call_1",
                            "emsg_res_1",
                            now);

                    ctx.jdbc()
                            .update(
                                    "INSERT INTO conversation_messages (id, session_id, run_id,"
                                            + " sequence, role, status, context_turn_id, parts,"
                                            + " created_at, metadata)"
                                            + " VALUES ('cmsg_1', 'ses_1', 'run_1', 3, 'assistant',"
                                            + " 'completed', 'turn_cmsg_1',"
                                            + " '[{\"type\":\"text\",\"text\":\"批次 PAY-202612-008 已核算完成\"}]'::jsonb,"
                                            + " ?, '{}'::jsonb)",
                                    Timestamp.from(now));

                    Map<String, Object> result =
                            ctx.historyRecallService()
                                    .search("ses_1", "usr_1", "PAY-202612-008", "all", 10);
                    List<Map<String, Object>> items =
                            (List<Map<String, Object>>) result.get("items");

                    assertThat(items).hasSize(2);
                    assertThat(items.get(0).get("kind")).isEqualTo("tool_call");
                    assertThat(items.get(0).get("matched_in")).isEqualTo("result");
                    assertThat(String.valueOf(items.get(0).get("snippet")))
                            .contains("PAY-202612-008");
                    assertThat(items.get(1).get("kind")).isEqualTo("message");
                    assertThat(items.get(1).get("sequence")).isEqualTo(3L);
                });
    }

    @Test
    void getToolCallResultSupportsSubagentCallsAndSlicing() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_recall_slice",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_main",
                            "ses_1",
                            "usr_1",
                            RunStatus.COMPLETED,
                            now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_sub_2",
                            "ses_1",
                            "usr_1",
                            RunStatus.COMPLETED,
                            1,
                            "run_main",
                            null,
                            1L,
                            null,
                            now);

                    String callParts =
                            RunIntegrationTestSupport.toPartsJson(List.of(
                                                    MessagePart.toolCalls(
                                                            List.of(
                                                                    OpenAiToolCall.function(
                                                                            "tc_sub_2",
                                                                            "skill_execute",
                                                                            "{\"batch\":\"B09\"}")))));
                    String resParts =
                            RunIntegrationTestSupport.toPartsJson(
                                    MessagePart.textParts("0123456789ABCDEF"));
                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(),
                            "emsg_c2",
                            "ses_1",
                            "run_sub_2",
                            1L,
                            "assistant",
                            callParts,
                            now);
                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(),
                            "emsg_r2",
                            "ses_1",
                            "run_sub_2",
                            2L,
                            "tool",
                            "tc_sub_2",
                            resParts,
                            now);
                    seedToolCall(
                            ctx.jdbc(),
                            "rtc_1",
                            "run_sub_2",
                            "ses_1",
                            "tc_sub_2",
                            1L,
                            "skill_execute",
                            RunToolCallStatus.COMPLETED,
                            null,
                            "emsg_c2",
                            "emsg_r2",
                            now);

                    Map<String, Object> page1 =
                            ctx.historyRecallService()
                                    .getToolCallResult("ses_1", "usr_1", "tc_sub_2", true, 0, 10);
                    assertThat(page1.get("subagent")).isEqualTo(true);
                    assertThat(page1.get("arguments")).isEqualTo("{\"batch\":\"B09\"}");
                    assertThat(page1.get("result")).isEqualTo("0123456789");
                    assertThat(page1.get("total_chars")).isEqualTo(16);
                    assertThat(page1.get("has_more")).isEqualTo(true);
                    assertThat(page1.get("next_offset")).isEqualTo(10);

                    Map<String, Object> page2 =
                            ctx.historyRecallService()
                                    .getToolCallResult("ses_1", "usr_1", "tc_sub_2", false, 10, 10);
                    assertThat(page2.containsKey("arguments")).isFalse();
                    assertThat(page2.get("result")).isEqualTo("ABCDEF");
                    assertThat(page2.get("has_more")).isEqualTo(false);
                    assertThat(page2.get("next_offset")).isNull();
                });
    }

    @Test
    void rejectsUnauthorizedSessionMissingToolCallAndOutOfRangeOffset() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_recall_err",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_2", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_other", "usr_2", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_1",
                            "ses_1",
                            "usr_1",
                            RunStatus.COMPLETED,
                            now);

                    assertThatThrownBy(
                                    () ->
                                            ctx.historyRecallService()
                                                    .search("ses_other", "usr_1", null, "all", 10))
                            .isInstanceOf(DomainException.class)
                            .extracting("code")
                            .isEqualTo("session_history_not_found");

                    assertThatThrownBy(
                                    () ->
                                            ctx.historyRecallService()
                                                    .getToolCallResult(
                                                            "ses_1",
                                                            "usr_1",
                                                            "tc_missing",
                                                            true,
                                                            0,
                                                            100))
                            .isInstanceOf(DomainException.class)
                            .extracting("code")
                            .isEqualTo("tool_call_not_found");

                    String resParts =
                            RunIntegrationTestSupport.toPartsJson(MessagePart.textParts("abc"));
                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(), "emsg_r1", "ses_1", "run_1", 1L, "tool", "tc_1", resParts, now);
                    seedToolCall(
                            ctx.jdbc(),
                            "rtc_1",
                            "run_1",
                            "ses_1",
                            "tc_1",
                            1L,
                            "sandbox_execute",
                            RunToolCallStatus.COMPLETED,
                            null,
                            null,
                            "emsg_r1",
                            now);

                    assertThatThrownBy(
                                    () ->
                                            ctx.historyRecallService()
                                                    .getToolCallResult(
                                                            "ses_1", "usr_1", "tc_1", false, 99, 10))
                            .isInstanceOf(DomainException.class)
                            .extracting("code")
                            .isEqualTo("tool_call_offset_invalid");

                    assertThatThrownBy(
                                    () ->
                                            ctx.historyRecallService()
                                                    .getToolCallResult(
                                                            "ses_1",
                                                            "usr_1",
                                                            "tc_1",
                                                            "invalid_part",
                                                            false,
                                                            0,
                                                            10))
                            .isInstanceOf(DomainException.class)
                            .extracting("code")
                            .isEqualTo("tool_call_part_invalid");
                });
    }

    @Test
    @SuppressWarnings("unchecked")
    void searchFindsEarlyHistoryBeyond200EntriesViaBatchedExecutionMessageLookup() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_recall_batch",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_1",
                            "ses_1",
                            "usr_1",
                            RunStatus.COMPLETED,
                            now);

                    ctx.transactionTemplate()
                            .executeWithoutResult(
                                    s -> {
                                        for (int i = 0; i < 250; i++) {
                                            String emsgId = "emsg_" + i;
                                            String text =
                                                    i == 249
                                                            ? "EARLY_TOKEN_EMP_249"
                                                            : "普通结果 " + i;
                                            ctx.jdbc()
                                                    .update(
                                                            "INSERT INTO execution_messages (id,"
                                                                    + " session_id, run_id,"
                                                                    + " thread_id, sequence, role,"
                                                                    + " protocol_tool_call_id,"
                                                                    + " parts, created_at, metadata)"
                                                                    + " VALUES (?, 'ses_1', 'run_1',"
                                                                    + " 'run_1', ?, 'tool', ?,"
                                                                    + " ('[{\"type\":\"text\",\"text\":\"'"
                                                                    + " || ? || '\"}]')::jsonb, ?,"
                                                                    + " '{}'::jsonb)",
                                                            emsgId,
                                                            (long) (i * 2 + 1),
                                                            "tc_" + i,
                                                            text,
                                                            Timestamp.from(now.minusSeconds(i)));
                                            seedToolCall(
                                                    ctx.jdbc(),
                                                    "rtc_" + i,
                                                    "run_1",
                                                    "ses_1",
                                                    "tc_" + i,
                                                    (long) (i + 1),
                                                    "sandbox_execute",
                                                    RunToolCallStatus.COMPLETED,
                                                    null,
                                                    null,
                                                    emsgId,
                                                    now.minusSeconds(i));
                                            String msgText =
                                                    i == 249
                                                            ? "最早轮次记录 EARLY_TOKEN_EMP_249"
                                                            : "普通记录 " + i;
                                            ctx.jdbc()
                                                    .update(
                                                            "INSERT INTO conversation_messages (id,"
                                                                    + " session_id, run_id,"
                                                                    + " sequence, role, status,"
                                                                    + " context_turn_id, parts,"
                                                                    + " created_at, metadata)"
                                                                    + " VALUES (?, 'ses_1', 'run_1',"
                                                                    + " ?, 'assistant', 'completed', ?,"
                                                                    + " ('[{\"type\":\"text\",\"text\":\"'"
                                                                    + " || ? || '\"}]')::jsonb, ?,"
                                                                    + " '{}'::jsonb)",
                                                            "cmsg_" + i,
                                                            (long) (260 - i),
                                                            "turn_" + i,
                                                            msgText,
                                                            Timestamp.from(now.minusSeconds(i)));
                                        }
                                    });

                    ctx.resetQueryCounts();
                    Map<String, Object> result =
                            ctx.historyRecallService()
                                    .search("ses_1", "usr_1", "EARLY_TOKEN_EMP_249", "all", 10);
                    List<Map<String, Object>> items =
                            (List<Map<String, Object>>) result.get("items");

                    assertThat(result.get("total_matched")).isEqualTo(2);
                    assertThat(result.get("truncated")).isEqualTo(false);
                    assertThat(result.containsKey("scan_truncated")).isFalse();
                    assertThat(items).hasSize(2);
                    assertThat(items.get(0).get("protocol_tool_call_id")).isEqualTo("tc_249");
                    assertThat(items.get(1).get("message_id")).isEqualTo("cmsg_249");
                    assertThat(ctx.queryCount(
                                    "com.athena.message.mapper.ExecutionMessageMapper.selectById"))
                            .isZero();
                    assertThat(ctx.queryCount(
                                    "com.athena.message.mapper.ExecutionMessageMapper.selectByIds"))
                            .isEqualTo(3L);
                    assertThat(ctx.queryCount(
                                    "com.athena.run.mapper.RunToolCallMapper.listSessionCallsForRecall"))
                            .isEqualTo(3L);
                });
    }

    @Test
    @SuppressWarnings("unchecked")
    void keywordSearchBatchLoadsCallAndResultMessagesPerPage() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_recall_batch_ids",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_1",
                            "ses_1",
                            "usr_1",
                            RunStatus.COMPLETED,
                            now);

                    String sharedCallParts = RunIntegrationTestSupport.toPartsJson(List.of(
                            MessagePart.toolCalls(List.of(
                                    OpenAiToolCall.function(
                                            "tc_batch_1", "payroll__calc", "{\"token\":\"ARGS_TOKEN\"}"),
                                    OpenAiToolCall.function(
                                            "tc_batch_2", "payroll__calc", "{\"token\":\"ARGS_TOKEN\"}")))));
                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(),
                            "emsg_shared_call",
                            "ses_1",
                            "run_1",
                            1L,
                            "assistant",
                            sharedCallParts,
                            now);
                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(),
                            "emsg_shared_result",
                            "ses_1",
                            "run_1",
                            2L,
                            "tool",
                            "tc_batch_1",
                            RunIntegrationTestSupport.toPartsJson(
                                    MessagePart.textParts("普通工具结果")),
                            now);
                    String otherCallParts = RunIntegrationTestSupport.toPartsJson(List.of(
                            MessagePart.toolCalls(List.of(
                                    OpenAiToolCall.function(
                                            "tc_batch_3", "payroll__calc", "{\"token\":\"OTHER\"}")))));
                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(),
                            "emsg_other_call",
                            "ses_1",
                            "run_1",
                            3L,
                            "assistant",
                            otherCallParts,
                            now);
                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(),
                            "emsg_other_result",
                            "ses_1",
                            "run_1",
                            4L,
                            "tool",
                            "tc_batch_3",
                            RunIntegrationTestSupport.toPartsJson(
                                    MessagePart.textParts("普通工具结果")),
                            now);

                    seedToolCall(
                            ctx.jdbc(),
                            "rtc_batch_1",
                            "run_1",
                            "ses_1",
                            "tc_batch_1",
                            4L,
                            "payroll__calc",
                            RunToolCallStatus.COMPLETED,
                            null,
                            "emsg_shared_call",
                            "emsg_shared_result",
                            now);
                    seedToolCall(
                            ctx.jdbc(),
                            "rtc_batch_2",
                            "run_1",
                            "ses_1",
                            "tc_batch_2",
                            3L,
                            "payroll__calc",
                            RunToolCallStatus.COMPLETED,
                            null,
                            "emsg_shared_call",
                            null,
                            now);
                    seedToolCall(
                            ctx.jdbc(),
                            "rtc_batch_3",
                            "run_1",
                            "ses_1",
                            "tc_batch_3",
                            2L,
                            "payroll__calc",
                            RunToolCallStatus.COMPLETED,
                            null,
                            "emsg_other_call",
                            "emsg_other_result",
                            now);
                    seedToolCall(
                            ctx.jdbc(),
                            "rtc_batch_4",
                            "run_1",
                            "ses_1",
                            "tc_batch_4",
                            1L,
                            "payroll__calc",
                            RunToolCallStatus.COMPLETED,
                            null,
                            "emsg_shared_call",
                            null,
                            now);

                    ctx.resetQueryCounts();
                    Map<String, Object> result = ctx.historyRecallService()
                            .search("ses_1", "usr_1", "ARGS_TOKEN", "tool_calls", 10);
                    List<Map<String, Object>> items =
                            (List<Map<String, Object>>) result.get("items");

                    assertThat(result.get("total_matched")).isEqualTo(2);
                    assertThat(result.get("truncated")).isEqualTo(false);
                    assertThat(result.containsKey("scan_truncated")).isFalse();
                    assertThat(items).hasSize(2);
                    assertThat(items.get(0).get("protocol_tool_call_id")).isEqualTo("tc_batch_1");
                    assertThat(items.get(0).get("matched_in")).isEqualTo("arguments");
                    assertThat(items.get(1).get("protocol_tool_call_id")).isEqualTo("tc_batch_2");
                    assertThat(items.get(1).get("matched_in")).isEqualTo("arguments");
                    assertThat(ctx.queryCount(
                                    "com.athena.message.mapper.ExecutionMessageMapper.selectById"))
                            .isZero();
                    assertThat(ctx.queryCount(
                                    "com.athena.message.mapper.ExecutionMessageMapper.selectByIds"))
                            .isEqualTo(1L);
                    assertThat(ctx.queryCount(
                                    "com.athena.run.mapper.RunToolCallMapper.listSessionCallsForRecall"))
                            .isEqualTo(1L);
                });
    }

    @Test
    @SuppressWarnings("unchecked")
    void keywordSearchStopsAtConfiguredMaxScanPagesAndMarksScanTruncated() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_recall_scan_cap",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_1",
                            "ses_1",
                            "usr_1",
                            RunStatus.COMPLETED,
                            now);
                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(), "emsg_cap_call", "ses_1", "run_1", 1L, "assistant", "[]", now);

                    for (int i = 0; i < 250; i++) {
                        ctx.jdbc()
                                .update(
                                        "INSERT INTO run_tool_calls (id, run_id, session_id,"
                                                + " protocol_tool_call_id, ordinal, tool_id,"
                                                + " tool_kind, function_name, execution_epoch,"
                                                + " status, call_message_id, result_message_id,"
                                                + " requires_approval, approval_requested_at,"
                                                + " round_no)"
                                                + " VALUES (?, 'run_1', 'ses_1', ?, ?, 'tool_q',"
                                                + " 'builtin', 'query_history', 1, 'completed',"
                                                + " 'emsg_cap_call', NULL, false, NULL, 0)",
                                        "rtc_cap_" + i,
                                        "tc_cap_" + i,
                                        (long) (i + 1));
                        ctx.jdbc()
                                .update(
                                        "INSERT INTO conversation_messages (id, session_id, run_id,"
                                                + " sequence, role, status, context_turn_id, parts,"
                                                + " created_at, metadata)"
                                                + " VALUES (?, 'ses_1', 'run_1', ?, 'assistant',"
                                                + " 'completed', ?, ('[{\"type\":\"text\",\"text\":\"普通记录 '"
                                                + " || ? || '\"}]')::jsonb, ?, '{}'::jsonb)",
                                        "cmsg_cap_" + i,
                                        (long) (i + 2),
                                        "turn_cap_" + i,
                                        String.valueOf(i),
                                        Timestamp.from(now.minusSeconds(i)));
                    }

                    SessionHistoryRecallService limitedService = new SessionHistoryRecallService(
                            ctx.sessionMapper(),
                            ctx.runMapper(),
                            ctx.conversationMessageMapper(),
                            ctx.executionMessageMapper(),
                            ctx.runToolCallMapper(),
                            ctx.sessionContextEpisodeMapper(),
                            ToolProperties.defaults(),
                            2);
                    ctx.resetQueryCounts();
                    Map<String, Object> result = limitedService.search(
                            "ses_1", "usr_1", "NO_SUCH_TOKEN", "all", 10);
                    List<Map<String, Object>> items =
                            (List<Map<String, Object>>) result.get("items");

                    assertThat(items).isEmpty();
                    assertThat(result.get("total_matched")).isEqualTo(0);
                    assertThat(result.get("truncated")).isEqualTo(true);
                    assertThat(result.get("scan_truncated")).isEqualTo(true);
                    assertThat(ctx.queryCount(
                                    "com.athena.run.mapper.RunToolCallMapper.listSessionCallsForRecall"))
                            .isEqualTo(2L);
                    assertThat(ctx.queryCount(
                                    "com.athena.message.mapper.ConversationMessageMapper.listCompletedDesc"))
                            .isEqualTo(2L);
                    assertThat(ctx.queryCount(
                                    "com.athena.message.mapper.ExecutionMessageMapper.selectById"))
                            .isZero();
                    assertThat(ctx.queryCount(
                                    "com.athena.message.mapper.ExecutionMessageMapper.selectByIds"))
                            .isEqualTo(2L);
                });
    }

    @Test
    void getToolCallResultSupportsPagedArgumentsForOversizedInputs() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_recall_bigargs",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_1",
                            "ses_1",
                            "usr_1",
                            RunStatus.COMPLETED,
                            now);

                    String tailMarker = "EMP-998877";
                    String bigArgs = "x".repeat(8600 - tailMarker.length()) + tailMarker;
                    String callParts =
                            RunIntegrationTestSupport.toPartsJson(List.of(
                                                    MessagePart.toolCalls(
                                                            List.of(
                                                                    OpenAiToolCall.function(
                                                                            "tc_big_args",
                                                                            "sandbox_execute",
                                                                            bigArgs)))));
                    String resParts =
                            RunIntegrationTestSupport.toPartsJson(MessagePart.textParts("done"));
                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(),
                            "emsg_big_c",
                            "ses_1",
                            "run_1",
                            1L,
                            "assistant",
                            callParts,
                            now);
                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(), "emsg_big_r", "ses_1", "run_1", 2L, "tool", "tc_big_args", resParts, now);
                    seedToolCall(
                            ctx.jdbc(),
                            "rtc_big",
                            "run_1",
                            "ses_1",
                            "tc_big_args",
                            1L,
                            "sandbox_execute",
                            RunToolCallStatus.COMPLETED,
                            null,
                            "emsg_big_c",
                            "emsg_big_r",
                            now);

                    Map<String, Object> defaultRes =
                            ctx.historyRecallService()
                                    .getToolCallResult(
                                            "ses_1", "usr_1", "tc_big_args", true, 0, 4000);
                    assertThat(defaultRes.get("part")).isEqualTo("result");
                    assertThat(defaultRes.get("arguments_truncated")).isEqualTo(true);
                    assertThat(defaultRes.get("arguments_total_chars")).isEqualTo(8600);
                    assertThat(defaultRes.get("has_more")).isEqualTo(false);

                    Map<String, Object> argsTail =
                            ctx.historyRecallService()
                                    .getToolCallResult(
                                            "ses_1",
                                            "usr_1",
                                            "tc_big_args",
                                            "arguments",
                                            true,
                                            8000,
                                            4000);
                    assertThat(argsTail.get("part")).isEqualTo("arguments");
                    assertThat(argsTail.get("total_chars")).isEqualTo(8600);
                    assertThat(argsTail.get("arguments_total_chars")).isEqualTo(8600);
                    assertThat(argsTail.get("has_more")).isEqualTo(false);
                    assertThat(argsTail.get("next_offset")).isNull();
                    assertThat(String.valueOf(argsTail.get("arguments"))).endsWith(tailMarker);
                    assertThat(argsTail.containsKey("result")).isFalse();
                });
    }

    @Test
    @SuppressWarnings("unchecked")
    void v2RecallSupportsSeqRangeExpansionEpisodeSearchAndToolResultQuery() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_recall_v2",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    var admin = RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.SUPER_ADMIN, now);
                    var prof = RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "Comp");
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_1",
                            "ses_1",
                            "usr_1",
                            RunStatus.COMPLETED,
                            now);

                    for (int seq = 2; seq <= 5; seq++) {
                        ctx.jdbc()
                                .update(
                                        "INSERT INTO conversation_messages (id, session_id, run_id,"
                                                + " sequence, role, status, context_turn_id, parts,"
                                                + " created_at, metadata)"
                                                + " VALUES (?, 'ses_1', 'run_1', ?, 'assistant',"
                                                + " 'completed', ?, ('[{\"type\":\"text\",\"text\":\"第' || ? || '轮消息\"}]')::jsonb,"
                                                + " ?, '{}'::jsonb)",
                                        "cmsg_seq_" + seq,
                                        (long) seq,
                                        "turn_" + seq,
                                        String.valueOf(seq),
                                        Timestamp.from(now.plusSeconds(seq)));
                    }

                    ctx.jdbc()
                            .update(
                                    "INSERT INTO llm_compression_policy_versions (id,"
                                            + " compression_model_profile_id, trigger_tokens,"
                                            + " trigger_ratio, recent_ratio, recent_token_cap,"
                                            + " summary_ratio, summary_token_cap, created_at)"
                                            + " VALUES ('cmp_recall_v2', ?, 1000, 0.75, 0.25, 200,"
                                            + " 0.15, 200, ?)",
                                    prof.id(),
                                    Timestamp.from(now));
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO session_context_episodes (id, session_id,"
                                            + " owner_id, level, start_seq, end_seq, payload_json,"
                                            + " token_count, verification_status, run_id, created_at)"
                                            + " VALUES ('ep_v2_1', 'ses_1', 'usr_1', 0, 1, 3,"
                                            + " '{\"summary\":\"归档 Offer OFF-2026-889 审批记录\",\"facts\":[],\"tool_index\":[],\"evidence_refs\":[\"seq:2\"]}'::jsonb,"
                                            + " 32, 'verified', 'run_1', ?)",
                                    Timestamp.from(now));

                    // 1. start_seq / end_seq 精确展开原始消息
                    Map<String, Object> seqRes =
                            ctx.historyRecallService().search("ses_1", "usr_1", null, "all", 10, 2L, 4L);
                    List<Map<String, Object>> seqItems = (List<Map<String, Object>>) seqRes.get("items");
                    assertThat(seqItems).hasSize(3);
                    assertThat(seqItems.get(0).get("sequence")).isEqualTo(2L);
                    assertThat(seqItems.get(2).get("sequence")).isEqualTo(4L);

                    // 2. 联合检索 session_context_episodes.payload_json
                    Map<String, Object> epRes =
                            ctx.historyRecallService().search("ses_1", "usr_1", "OFF-2026-889", "messages", 10);
                    List<Map<String, Object>> epItems = (List<Map<String, Object>>) epRes.get("items");
                    assertThat(epItems).anyMatch(item -> "episode".equals(item.get("kind"))
                            && "ep_v2_1".equals(item.get("episode_id")));

                    // 3. getToolCallResult 支持 query 关键词命中与前后 2 行上下文
                    String multiLine = "line1: header\nline2: CAND-006\nline3: CAND-007 终面通过 42k\nline4: CAND-008\nline5: footer";
                    String resParts = RunIntegrationTestSupport.toPartsJson(MessagePart.textParts(multiLine));
                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(), "emsg_lines", "ses_1", "run_1", 10L, "tool", "tc_lines", resParts, now);
                    seedToolCall(
                            ctx.jdbc(), "rtc_lines", "run_1", "ses_1", "tc_lines", 10L,
                            "ats_search", RunToolCallStatus.COMPLETED, null, null, "emsg_lines", now);

                    Map<String, Object> queryRes =
                            ctx.historyRecallService().getToolCallResult(
                                    "ses_1", "usr_1", "tc_lines", "result", false, 0, 4000, "CAND-007");
                    List<Map<String, Object>> matches = (List<Map<String, Object>>) queryRes.get("matches");
                    assertThat(matches).hasSize(1);
                    assertThat(matches.get(0).get("line_number")).isEqualTo(3);
                    assertThat(matches.get(0).get("start_line")).isEqualTo(1);
                    assertThat(matches.get(0).get("end_line")).isEqualTo(5);
                    assertThat(String.valueOf(matches.get(0).get("snippet")))
                            .contains("line1: header")
                            .contains("CAND-007")
                            .contains("line5: footer");
                });
    }

    @Test
    @SuppressWarnings("unchecked")
    void keywordSearchStopsAtLimitAndScansPagedToolCallsWithNullApprovalTimes() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_recall_paging",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_1",
                            "ses_1",
                            "usr_1",
                            RunStatus.COMPLETED,
                            now);

                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(), "emsg_call_shared", "ses_1", "run_1", 1L, "assistant", "[]", now);
                    for (int i = 1; i <= 8; i++) {
                        String text = i == 1 ? "MATCH_TOKEN DEEP_TOKEN" : "MATCH_TOKEN";
                        RunIntegrationTestSupport.seedExecutionMessage(
                                ctx.jdbc(),
                                "emsg_match_" + i,
                                "ses_1",
                                "run_1",
                                (long) (i + 1),
                                "tool",
                                "tc_" + i,
                                RunIntegrationTestSupport.toPartsJson(MessagePart.textParts(text)),
                                now);
                    }
                    for (int i = 1; i <= 120; i++) {
                        String resultMessageId = i <= 8 ? "emsg_match_" + i : null;
                        ctx.jdbc()
                                .update(
                                        "INSERT INTO run_tool_calls (id, run_id, session_id,"
                                                + " protocol_tool_call_id, ordinal, tool_id,"
                                                + " tool_kind, function_name, execution_epoch,"
                                                + " status, call_message_id, result_message_id,"
                                                + " requires_approval, approval_requested_at,"
                                                + " round_no)"
                                                + " VALUES (?, 'run_1', 'ses_1', ?, ?, 'tool_q',"
                                                + " 'builtin', 'query_history', 1, 'completed',"
                                                + " 'emsg_call_shared', ?, false, NULL, 0)",
                                        "rtc_" + i,
                                        "tc_" + i,
                                        (long) i,
                                        resultMessageId);
                    }

                    Map<String, Object> limited = ctx.historyRecallService()
                            .search("ses_1", "usr_1", "MATCH_TOKEN", "tool_calls", 3);
                    List<Map<String, Object>> limitedItems =
                            (List<Map<String, Object>>) limited.get("items");
                    assertThat(limitedItems).hasSize(3);
                    assertThat(limitedItems.get(0).get("protocol_tool_call_id")).isEqualTo("tc_8");
                    assertThat(limitedItems.get(1).get("protocol_tool_call_id")).isEqualTo("tc_7");
                    assertThat(limitedItems.get(2).get("protocol_tool_call_id")).isEqualTo("tc_6");
                    assertThat(limited.get("truncated")).isEqualTo(true);
                    assertThat(limited.get("total_matched")).isEqualTo(4);

                    Map<String, Object> deepest = ctx.historyRecallService()
                            .search("ses_1", "usr_1", "DEEP_TOKEN", "tool_calls", 10);
                    List<Map<String, Object>> deepestItems =
                            (List<Map<String, Object>>) deepest.get("items");
                    assertThat(deepestItems).hasSize(1);
                    assertThat(deepestItems.get(0).get("protocol_tool_call_id")).isEqualTo("tc_1");
                    assertThat(deepestItems.get(0).get("matched_in")).isEqualTo("result");
                    assertThat(deepest.get("truncated")).isEqualTo(false);
                });
    }

    @Test
    @SuppressWarnings("unchecked")
    void emptyQueryMessageSearchAppliesDatabaseLimitAndReportsTotal() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_recall_recent_messages",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, now);
                    RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", null, now);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_1",
                            "ses_1",
                            "usr_1",
                            RunStatus.COMPLETED,
                            now);
                    for (int i = 1; i <= 5; i++) {
                        ctx.jdbc()
                                .update(
                                        "INSERT INTO conversation_messages (id, session_id, run_id,"
                                                + " sequence, role, status, context_turn_id, parts,"
                                                + " created_at, metadata)"
                                                + " VALUES (?, 'ses_1', 'run_1', ?, 'assistant',"
                                                + " 'completed', ?, ('[{\"type\":\"text\",\"text\":\""
                                                + "消息 " + i + "\"}]')::jsonb, ?, '{}'::jsonb)",
                                        "cmsg_" + i,
                                        (long) (i + 1),
                                        "turn_" + i,
                                        Timestamp.from(now.plusSeconds(i)));
                    }
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO conversation_messages (id, session_id, run_id,"
                                            + " sequence, role, status, context_turn_id, parts,"
                                            + " created_at, metadata)"
                                            + " VALUES ('cmsg_failed', 'ses_1', 'run_1', 99,"
                                            + " 'assistant', 'failed', 'turn_failed',"
                                            + " '[{\"type\":\"text\",\"text\":\"失败消息\"}]'::jsonb,"
                                            + " ?, '{}'::jsonb)",
                                    Timestamp.from(now.plusSeconds(99)));

                    Map<String, Object> result =
                            ctx.historyRecallService().search("ses_1", "usr_1", null, "messages", 2);
                    List<Map<String, Object>> items = (List<Map<String, Object>>) result.get("items");
                    assertThat(items).hasSize(2);
                    assertThat(items.get(0).get("sequence")).isEqualTo(6L);
                    assertThat(items.get(1).get("sequence")).isEqualTo(5L);
                    assertThat(result.get("truncated")).isEqualTo(true);
                    assertThat(result.get("total_matched")).isEqualTo(6);
                });
    }

    private static void seedToolCall(
            JdbcTemplate jdbc,
            String id,
            String runId,
            String sessionId,
            String protocolToolCallId,
            long sequence,
            String functionName,
            RunToolCallStatus status,
            String errorCode,
            String callMessageId,
            String resultMessageId,
            Instant ts) {
        RunIntegrationTestSupport.seedToolCall(
                jdbc,
                id,
                runId,
                sessionId,
                protocolToolCallId,
                sequence,
                0L,
                "tool_" + functionName,
                ToolKind.BUILTIN.value(),
                functionName,
                status.value(),
                callMessageId,
                resultMessageId,
                errorCode,
                null,
                ts);
    }
}
