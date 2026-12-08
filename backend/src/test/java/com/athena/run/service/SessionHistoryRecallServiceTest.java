package com.athena.run.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.entity.ExecutionMessageEntity;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.mapper.ExecutionMessageMapper;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.web.DomainException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SessionHistoryRecallServiceTest {

    private SessionMapper sessionMapper;
    private RunMapper runMapper;
    private ConversationMessageMapper conversationMessageMapper;
    private ExecutionMessageMapper executionMessageMapper;
    private RunToolCallMapper runToolCallMapper;
    private SessionHistoryRecallService service;

    @BeforeEach
    void setUp() {
        sessionMapper = mock(SessionMapper.class);
        runMapper = mock(RunMapper.class);
        conversationMessageMapper = mock(ConversationMessageMapper.class);
        executionMessageMapper = mock(ExecutionMessageMapper.class);
        runToolCallMapper = mock(RunToolCallMapper.class);
        service =
                new SessionHistoryRecallService(
                        sessionMapper,
                        runMapper,
                        conversationMessageMapper,
                        executionMessageMapper,
                        runToolCallMapper);
    }

    @Test
    @SuppressWarnings("unchecked")
    void searchWithoutQueryListsRecentToolCallsIncludingSubagentAndExcludingRecallTools() {
        when(sessionMapper.selectById("ses_1")).thenReturn(ownedSession("ses_1", "usr_1"));

        RunEntity mainRun = new RunEntity();
        mainRun.setId("run_main");
        mainRun.setDepth(0);
        RunEntity subRun = new RunEntity();
        subRun.setId("run_sub");
        subRun.setDepth(1);
        when(runMapper.selectList(any())).thenReturn(List.of(mainRun, subRun));

        RunToolCallEntity recallCall = new RunToolCallEntity();
        recallCall.setToolCallId("tc_recall");
        recallCall.setRunId("run_main");
        recallCall.setModelName("search_session_history");
        recallCall.setStatus("succeeded");

        RunToolCallEntity subCall = new RunToolCallEntity();
        subCall.setToolCallId("tc_sub_1");
        subCall.setRunId("run_sub");
        subCall.setModelName("payroll__calc_tax");
        subCall.setStatus("failed");
        subCall.setSafeErrorCode("TAX_BATCH_LOCKED");
        subCall.setRequestedAt(Instant.parse("2026-12-08T10:00:00Z"));

        RunToolCallEntity mainCall = new RunToolCallEntity();
        mainCall.setToolCallId("tc_main_1");
        mainCall.setRunId("run_main");
        mainCall.setModelName("hroa__query_employee");
        mainCall.setStatus("succeeded");
        mainCall.setRequestedAt(Instant.parse("2026-12-08T09:50:00Z"));

        when(runToolCallMapper.selectList(any()))
                .thenReturn(List.of(recallCall, subCall, mainCall));

        Map<String, Object> result = service.search("ses_1", "usr_1", null, "all", 10);
        List<Map<String, Object>> items = (List<Map<String, Object>>) result.get("items");

        assertThat(items).hasSize(2);
        assertThat(items.get(0).get("tool_call_id")).isEqualTo("tc_sub_1");
        assertThat(items.get(0).get("subagent")).isEqualTo(true);
        assertThat(items.get(0).get("safe_error_code")).isEqualTo("TAX_BATCH_LOCKED");
        assertThat(items.get(1).get("tool_call_id")).isEqualTo("tc_main_1");
        assertThat(items.get(1).get("subagent")).isEqualTo(false);
    }

    @Test
    @SuppressWarnings("unchecked")
    void searchWithQueryMatchesToolResultArgumentsAndConversationMessages() {
        when(sessionMapper.selectById("ses_1")).thenReturn(ownedSession("ses_1", "usr_1"));

        RunEntity mainRun = new RunEntity();
        mainRun.setId("run_1");
        mainRun.setDepth(0);
        when(runMapper.selectList(any())).thenReturn(List.of(mainRun));

        RunToolCallEntity call = new RunToolCallEntity();
        call.setToolCallId("tc_pay_1");
        call.setRunId("run_1");
        call.setModelName("payroll__calc");
        call.setStatus("succeeded");
        call.setCallMessageId("emsg_call_1");
        call.setResultMessageId("emsg_res_1");
        when(runToolCallMapper.selectList(any())).thenReturn(List.of(call));

        ExecutionMessageEntity resMsg = new ExecutionMessageEntity();
        resMsg.setId("emsg_res_1");
        resMsg.setParts(
                List.of(
                        Map.of(
                                "type",
                                "text",
                                "text",
                                "{\"batch_no\":\"PAY-202612-008\",\"net_total\":128450.50}")));
        when(executionMessageMapper.selectList(any())).thenReturn(List.of(resMsg));

        ConversationMessageEntity msg = new ConversationMessageEntity();
        msg.setId("cmsg_1");
        msg.setRunId("run_1");
        msg.setSequence(3L);
        msg.setRole("assistant");
        msg.setParts(List.of(Map.of("type", "text", "text", "批次 PAY-202612-008 已核算完成")));
        when(conversationMessageMapper.selectList(any())).thenReturn(List.of(msg));

        Map<String, Object> result = service.search("ses_1", "usr_1", "PAY-202612-008", "all", 10);
        List<Map<String, Object>> items = (List<Map<String, Object>>) result.get("items");

        assertThat(items).hasSize(2);
        assertThat(items.get(0).get("kind")).isEqualTo("tool_call");
        assertThat(items.get(0).get("matched_in")).isEqualTo("result");
        assertThat(String.valueOf(items.get(0).get("snippet"))).contains("PAY-202612-008");
        assertThat(items.get(1).get("kind")).isEqualTo("message");
        assertThat(items.get(1).get("sequence")).isEqualTo(3L);
    }

    @Test
    void getToolCallResultSupportsSubagentCallsAndSlicing() {
        when(sessionMapper.selectById("ses_1")).thenReturn(ownedSession("ses_1", "usr_1"));

        RunToolCallEntity call = new RunToolCallEntity();
        call.setId("rtc_1");
        call.setSessionId("ses_1");
        call.setRunId("run_sub_2");
        call.setToolCallId("tc_sub_2");
        call.setModelName("skill_execute");
        call.setStatus("succeeded");
        call.setCallMessageId("emsg_c2");
        call.setResultMessageId("emsg_r2");
        when(runToolCallMapper.selectList(any())).thenReturn(List.of(call));

        RunEntity subRun = new RunEntity();
        subRun.setId("run_sub_2");
        subRun.setDepth(1);
        when(runMapper.selectById("run_sub_2")).thenReturn(subRun);

        ExecutionMessageEntity callMsg = new ExecutionMessageEntity();
        callMsg.setId("emsg_c2");
        callMsg.setParts(
                List.of(
                        Map.of(
                                "type",
                                "tool_calls",
                                "tool_calls",
                                List.of(
                                        Map.of(
                                                "id",
                                                "tc_sub_2",
                                                "type",
                                                "function",
                                                "function",
                                                Map.of(
                                                        "name",
                                                        "skill_execute",
                                                        "arguments",
                                                        "{\"batch\":\"B09\"}"))))));
        when(executionMessageMapper.selectById("emsg_c2")).thenReturn(callMsg);

        ExecutionMessageEntity resMsg = new ExecutionMessageEntity();
        resMsg.setId("emsg_r2");
        resMsg.setParts(List.of(Map.of("type", "text", "text", "0123456789ABCDEF")));
        when(executionMessageMapper.selectById("emsg_r2")).thenReturn(resMsg);

        Map<String, Object> page1 =
                service.getToolCallResult("ses_1", "usr_1", "tc_sub_2", true, 0, 10);
        assertThat(page1.get("subagent")).isEqualTo(true);
        assertThat(page1.get("arguments")).isEqualTo("{\"batch\":\"B09\"}");
        assertThat(page1.get("result")).isEqualTo("0123456789");
        assertThat(page1.get("total_chars")).isEqualTo(16);
        assertThat(page1.get("has_more")).isEqualTo(true);
        assertThat(page1.get("next_offset")).isEqualTo(10);

        Map<String, Object> page2 =
                service.getToolCallResult("ses_1", "usr_1", "tc_sub_2", false, 10, 10);
        assertThat(page2.containsKey("arguments")).isFalse();
        assertThat(page2.get("result")).isEqualTo("ABCDEF");
        assertThat(page2.get("has_more")).isEqualTo(false);
        assertThat(page2.get("next_offset")).isNull();
    }

    @Test
    void rejectsUnauthorizedSessionMissingToolCallAndOutOfRangeOffset() {
        when(sessionMapper.selectById("ses_other")).thenReturn(ownedSession("ses_other", "usr_2"));
        assertThatThrownBy(() -> service.search("ses_other", "usr_1", null, "all", 10))
                .isInstanceOf(DomainException.class)
                .extracting("code")
                .isEqualTo("session_history_not_found");

        when(sessionMapper.selectById("ses_1")).thenReturn(ownedSession("ses_1", "usr_1"));
        when(runToolCallMapper.selectList(any())).thenReturn(List.of());
        assertThatThrownBy(() -> service.getToolCallResult("ses_1", "usr_1", "tc_missing", true, 0, 100))
                .isInstanceOf(DomainException.class)
                .extracting("code")
                .isEqualTo("tool_call_not_found");

        RunToolCallEntity call = new RunToolCallEntity();
        call.setToolCallId("tc_1");
        call.setRunId("run_1");
        call.setResultMessageId("emsg_r1");
        when(runToolCallMapper.selectList(any())).thenReturn(List.of(call));
        ExecutionMessageEntity resMsg = new ExecutionMessageEntity();
        resMsg.setParts(List.of(Map.of("type", "text", "text", "abc")));
        when(executionMessageMapper.selectById("emsg_r1")).thenReturn(resMsg);

        assertThatThrownBy(() -> service.getToolCallResult("ses_1", "usr_1", "tc_1", false, 99, 10))
                .isInstanceOf(DomainException.class)
                .extracting("code")
                .isEqualTo("tool_call_offset_invalid");

        assertThatThrownBy(
                        () ->
                                service.getToolCallResult(
                                        "ses_1", "usr_1", "tc_1", "invalid_part", false, 0, 10))
                .isInstanceOf(DomainException.class)
                .extracting("code")
                .isEqualTo("tool_call_part_invalid");
    }

    @Test
    @SuppressWarnings("unchecked")
    void searchFindsEarlyHistoryBeyond200EntriesViaBatchedExecutionMessageLookup() {
        when(sessionMapper.selectById("ses_1")).thenReturn(ownedSession("ses_1", "usr_1"));
        RunEntity mainRun = new RunEntity();
        mainRun.setId("run_1");
        mainRun.setDepth(0);
        when(runMapper.selectList(any())).thenReturn(List.of(mainRun));

        List<RunToolCallEntity> calls = new ArrayList<>();
        for (int i = 0; i < 250; i++) {
            RunToolCallEntity call = new RunToolCallEntity();
            call.setToolCallId("tc_" + i);
            call.setRunId("run_1");
            call.setModelName("sandbox_execute");
            call.setStatus("succeeded");
            call.setResultMessageId("emsg_" + i);
            calls.add(call);
        }
        when(runToolCallMapper.selectList(any())).thenReturn(calls);

        ExecutionMessageEntity earlyRes = new ExecutionMessageEntity();
        earlyRes.setId("emsg_249");
        earlyRes.setParts(List.of(Map.of("type", "text", "text", "EARLY_TOKEN_EMP_249")));
        when(executionMessageMapper.selectList(any()))
                .thenReturn(List.of())
                .thenReturn(List.of())
                .thenReturn(List.of(earlyRes));

        List<ConversationMessageEntity> msgs = new ArrayList<>();
        for (int i = 0; i < 250; i++) {
            ConversationMessageEntity msg = new ConversationMessageEntity();
            msg.setId("cmsg_" + i);
            msg.setRunId("run_1");
            msg.setSequence((long) (250 - i));
            msg.setRole("assistant");
            msg.setParts(
                    List.of(
                            Map.of(
                                    "type",
                                    "text",
                                    "text",
                                    i == 249 ? "最早轮次记录 EARLY_TOKEN_EMP_249" : "普通记录 " + i)));
            msgs.add(msg);
        }
        when(conversationMessageMapper.selectList(any())).thenReturn(msgs);

        Map<String, Object> result =
                service.search("ses_1", "usr_1", "EARLY_TOKEN_EMP_249", "all", 10);
        List<Map<String, Object>> items = (List<Map<String, Object>>) result.get("items");

        assertThat(result.get("total_matched")).isEqualTo(2);
        assertThat(result.get("truncated")).isEqualTo(false);
        assertThat(items).hasSize(2);
        assertThat(items.get(0).get("tool_call_id")).isEqualTo("tc_249");
        assertThat(items.get(1).get("message_id")).isEqualTo("cmsg_249");
    }

    @Test
    void getToolCallResultSupportsPagedArgumentsForOversizedInputs() {
        when(sessionMapper.selectById("ses_1")).thenReturn(ownedSession("ses_1", "usr_1"));

        RunToolCallEntity call = new RunToolCallEntity();
        call.setId("rtc_big");
        call.setSessionId("ses_1");
        call.setRunId("run_1");
        call.setToolCallId("tc_big_args");
        call.setModelName("sandbox_execute");
        call.setStatus("succeeded");
        call.setCallMessageId("emsg_big_c");
        call.setResultMessageId("emsg_big_r");
        when(runToolCallMapper.selectList(any())).thenReturn(List.of(call));

        String tailMarker = "EMP-998877";
        String bigArgs = "x".repeat(8600 - tailMarker.length()) + tailMarker;
        ExecutionMessageEntity callMsg = new ExecutionMessageEntity();
        callMsg.setId("emsg_big_c");
        callMsg.setParts(
                List.of(
                        Map.of(
                                "type",
                                "tool_calls",
                                "tool_calls",
                                List.of(
                                        Map.of(
                                                "id",
                                                "tc_big_args",
                                                "type",
                                                "function",
                                                "function",
                                                Map.of(
                                                        "name",
                                                        "sandbox_execute",
                                                        "arguments",
                                                        bigArgs))))));
        when(executionMessageMapper.selectById("emsg_big_c")).thenReturn(callMsg);

        ExecutionMessageEntity resMsg = new ExecutionMessageEntity();
        resMsg.setId("emsg_big_r");
        resMsg.setParts(List.of(Map.of("type", "text", "text", "done")));
        when(executionMessageMapper.selectById("emsg_big_r")).thenReturn(resMsg);

        Map<String, Object> defaultRes =
                service.getToolCallResult("ses_1", "usr_1", "tc_big_args", true, 0, 4000);
        assertThat(defaultRes.get("part")).isEqualTo("result");
        assertThat(defaultRes.get("arguments_truncated")).isEqualTo(true);
        assertThat(defaultRes.get("arguments_total_chars")).isEqualTo(8600);
        assertThat(defaultRes.get("has_more")).isEqualTo(false);

        Map<String, Object> argsTail =
                service.getToolCallResult(
                        "ses_1", "usr_1", "tc_big_args", "arguments", true, 8000, 4000);
        assertThat(argsTail.get("part")).isEqualTo("arguments");
        assertThat(argsTail.get("total_chars")).isEqualTo(8600);
        assertThat(argsTail.get("arguments_total_chars")).isEqualTo(8600);
        assertThat(argsTail.get("has_more")).isEqualTo(false);
        assertThat(argsTail.get("next_offset")).isNull();
        assertThat(String.valueOf(argsTail.get("arguments"))).endsWith(tailMarker);
        assertThat(argsTail.containsKey("result")).isFalse();
    }

    private static SessionEntity ownedSession(String id, String ownerId) {
        SessionEntity session = new SessionEntity();
        session.setId(id);
        session.setOwnerId(ownerId);
        return session;
    }
}
