package com.athena.run.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.llm.service.ModelProfileService;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.entity.ExecutionMessageEntity;
import com.athena.message.mapper.ExecutionMessageMapper;
import com.athena.run.model.RunModels.RunPendingToolApprovalResponse;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunModels.RunSubmitRequest;
import com.athena.run.model.RunModels.RunToolApprovalRequest;
import com.athena.run.model.RunModels.RunToolCallDetailResponse;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.systemprompt.entity.SystemPromptSettingEntity;
import com.athena.systemprompt.mapper.SystemPromptSettingMapper;
import com.athena.tool.service.ToolApprovalFormatter;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunRequestEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.mapper.RunEventMapper;
import com.athena.run.mapper.RunInputRequestMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunRequestMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels;

class RunServiceTest {

    private SessionMapper sessionMapper;
    private RunMapper runMapper;
    private RunRequestMapper runRequestMapper;
    private RunEventMapper runEventMapper;
    private RunInputRequestMapper runInputRequestMapper;
    private RunToolCallMapper runToolCallMapper;
    private ConversationMessageMapper conversationMessageMapper;
    private ExecutionMessageMapper executionMessageMapper;
    private SystemPromptSettingMapper systemPromptSettingMapper;
    private ModelProfileService modelProfileService;
    private RunEventPublisher eventPublisher;
    private RunService service;
    private final Instant now = Instant.parse("2026-01-01T00:00:00Z");

    @BeforeEach
    void setUp() {
        sessionMapper = mock(SessionMapper.class);
        runMapper = mock(RunMapper.class);
        runRequestMapper = mock(RunRequestMapper.class);
        runEventMapper = mock(RunEventMapper.class);
        runInputRequestMapper = mock(RunInputRequestMapper.class);
        runToolCallMapper = mock(RunToolCallMapper.class);
        conversationMessageMapper = mock(ConversationMessageMapper.class);
        executionMessageMapper = mock(ExecutionMessageMapper.class);
        systemPromptSettingMapper = mock(SystemPromptSettingMapper.class);
        modelProfileService = mock(ModelProfileService.class);
        eventPublisher = mock(RunEventPublisher.class);

        service =
                new RunService(
                        sessionMapper,
                        runMapper,
                        runRequestMapper,
                        runEventMapper,
                        runInputRequestMapper,
                        runToolCallMapper,
                        conversationMessageMapper,
                        executionMessageMapper,
                        systemPromptSettingMapper,
                        modelProfileService,
                        eventPublisher,
                        new ObjectMapper(),
                        Clock.fixed(now, ZoneOffset.UTC),
                        new ToolApprovalFormatter(),
                        null);
    }

    private SessionEntity activeSession() {
        SessionEntity s = new SessionEntity();
        s.setId("ses_1");
        s.setOwnerId("usr_1");
        s.setLastMessageSequence(0L);
        return s;
    }

    @Test
    void createRunIdempotencyReplayAndConflict() {
        when(sessionMapper.selectActiveByIdAndOwnerForUpdate("ses_1", "usr_1"))
                .thenReturn(activeSession());

        RunSubmitRequest req = new RunSubmitRequest("req_1", "你好 Athena", null, null, null, null);
        String fp = RunModels.sha256Hex("submit|你好 Athena||[]");

        RunRequestEntity existingReq = new RunRequestEntity();
        existingReq.setFingerprint(fp);
        existingReq.setResult(Map.of("run_id", "run_old"));

        RunEntity existingRun = new RunEntity();
        existingRun.setId("run_old");
        existingRun.setSessionId("ses_1");
        existingRun.setOwnerId("usr_1");
        existingRun.setStatus(RunModels.STATUS_QUEUED);
        existingRun.setTriggerMessageId("msg_1");
        existingRun.setModelConfigVersionId("llmprof_1");
        existingRun.setQueuedAt(now);
        existingRun.setCreatedAt(now);
        existingRun.setUpdatedAt(now);

        when(runRequestMapper.selectByScopeKey("usr_1", "ses_1", "submit", "req_1"))
                .thenReturn(existingReq);
        when(runMapper.selectByIdSessionOwner("run_old", "ses_1", "usr_1"))
                .thenReturn(existingRun);

        RunResponse replayed = service.createRun("ses_1", "usr_1", "auth_1", req);
        assertTrue(replayed.replayed());
        assertEquals("run_old", replayed.id());

        // 同幂等键但内容不同 -> 409 Conflict
        RunSubmitRequest diffReq =
                new RunSubmitRequest("req_1", "篡改后的内容", null, null, null, null);
        DomainException conflict =
                assertThrows(
                        DomainException.class,
                        () -> service.createRun("ses_1", "usr_1", "auth_1", diffReq));
        assertEquals(HttpStatus.CONFLICT, conflict.getStatus());
        assertEquals("run_request_conflict", conflict.getCode());
    }

    @Test
    void createRunRejectsActiveSessionWith409AndPersistsSnapshot() {
        when(sessionMapper.selectActiveByIdAndOwnerForUpdate("ses_1", "usr_1"))
                .thenReturn(activeSession());
        when(sessionMapper.countActiveRuns("ses_1")).thenReturn(1L);

        RunSubmitRequest req = new RunSubmitRequest("req_2", "hello", null, null, null, null);
        DomainException ex =
                assertThrows(
                        DomainException.class,
                        () -> service.createRun("ses_1", "usr_1", "auth_1", req));
        assertEquals(HttpStatus.CONFLICT, ex.getStatus());
        assertEquals("session_has_active_run", ex.getCode());

        // 无活跃 Run 时正常入队并固化脱敏模型快照
        when(sessionMapper.countActiveRuns("ses_1")).thenReturn(0L);
        when(modelProfileService.buildModelSnapshot(null))
                .thenReturn(
                        new ModelSnapshot(
                                "llmprof_1",
                                "GPT-4o",
                                "gpt-4o",
                                "通用",
                                true,
                                1,
                                128000,
                                "o200k_base",
                                true,
                                true,
                                false,
                                4096,
                                120,
                                300,
                                4,
                                0.2));
        SystemPromptSettingEntity mainSetting = new SystemPromptSettingEntity();
        mainSetting.setCurrentVersionId("sysp_main_1");
        SystemPromptSettingEntity compSetting = new SystemPromptSettingEntity();
        compSetting.setCurrentVersionId("sysp_comp_1");
        when(systemPromptSettingMapper.selectById("main")).thenReturn(mainSetting);
        when(systemPromptSettingMapper.selectById("compression")).thenReturn(compSetting);
        when(runMapper.selectByIdSessionOwner(any(), any(), any()))
                .thenAnswer(
                        inv -> {
                            RunEntity r = new RunEntity();
                            r.setId(inv.getArgument(0));
                            r.setSessionId("ses_1");
                            r.setOwnerId("usr_1");
                            r.setStatus(RunModels.STATUS_QUEUED);
                            r.setTriggerMessageId("msg_1");
                            r.setModelConfigVersionId("llmprof_1");
                            r.setQueuedAt(now);
                            r.setCreatedAt(now);
                            r.setUpdatedAt(now);
                            return r;
                        });

        RunResponse created = service.createRun("ses_1", "usr_1", "auth_1", req);
        assertFalse(created.replayed());
        assertEquals(RunModels.STATUS_QUEUED, created.status());
        verify(runMapper).insert(any(RunEntity.class));
        verify(eventPublisher).publish(any(), any(), any(), any());
    }

    @Test
    void cancelAndToolApprovalStateTransitions() {
        RunEntity running = new RunEntity();
        running.setId("run_1");
        running.setSessionId("ses_1");
        running.setOwnerId("usr_1");
        running.setStatus(RunModels.STATUS_RUNNING);
        running.setTriggerMessageId("msg_1");
        running.setModelConfigVersionId("llmprof_1");
        running.setQueuedAt(now);
        running.setCreatedAt(now);
        running.setUpdatedAt(now);

        when(runMapper.selectByIdSessionOwnerForUpdate("run_1", "ses_1", "usr_1"))
                .thenReturn(running);
        when(runMapper.selectByIdSessionOwner("run_1", "ses_1", "usr_1")).thenReturn(running);

        RunResponse cancelling = service.cancelRun("ses_1", "usr_1", "run_1");
        assertEquals(RunModels.STATUS_CANCELLING, cancelling.status());
        assertNotNull(cancelling.cancelRequestedAt());

        // 工具审批通过后重新入队
        RunEntity waiting = new RunEntity();
        waiting.setId("run_2");
        waiting.setSessionId("ses_1");
        waiting.setOwnerId("usr_1");
        waiting.setStatus(RunModels.STATUS_WAITING_FOR_APPROVAL);
        waiting.setTriggerMessageId("msg_2");
        waiting.setModelConfigVersionId("llmprof_1");
        waiting.setQueuedAt(now);
        waiting.setCreatedAt(now);
        waiting.setUpdatedAt(now);

        RunToolCallEntity call = new RunToolCallEntity();
        call.setId("rtc_1");
        call.setRunId("run_2");
        call.setSessionId("ses_1");
        call.setToolCallId("call_1");
        call.setStatus("pending_approval");

        when(runMapper.selectByIdSessionOwnerForUpdate("run_2", "ses_1", "usr_1"))
                .thenReturn(waiting);
        when(runMapper.selectByIdSessionOwner("run_2", "ses_1", "usr_1")).thenReturn(waiting);
        when(runToolCallMapper.selectByRunAndCallIdForUpdate("run_2", "ses_1", "call_1"))
                .thenReturn(call);
        when(runToolCallMapper.selectPendingApprovals("run_2")).thenReturn(List.of());

        RunResponse resumed =
                service.approveOrRejectToolCall(
                        "ses_1",
                        "usr_1",
                        "run_2",
                        "call_1",
                        new RunToolApprovalRequest("req_app_1", "approve"));
        assertEquals("approved", call.getStatus());
        assertEquals("approve", call.getApprovalDecision());
        assertEquals(RunModels.STATUS_QUEUED, resumed.status());
        // 严禁调用 updateById(waiting) 回写旧 event_sequence
        verify(runMapper, never()).updateById(any(RunEntity.class));
        verify(runMapper, org.mockito.Mockito.times(2)).update(isNull(), any());
        verify(eventPublisher).publish(eq("run_2"), eq("ses_1"), eq("tool_approval_decided"), any());
        verify(eventPublisher).publish(eq("run_2"), eq("ses_1"), eq("run_queued"), any());
    }

    @Test
    void approvalCardAndToolCallDetailExtractArgumentsFromToolCallsParts() {
        McpToolMapper mcpToolMapper = mock(McpToolMapper.class);
        RunService svc =
                new RunService(
                        sessionMapper,
                        runMapper,
                        runRequestMapper,
                        runEventMapper,
                        runInputRequestMapper,
                        runToolCallMapper,
                        conversationMessageMapper,
                        executionMessageMapper,
                        systemPromptSettingMapper,
                        modelProfileService,
                        eventPublisher,
                        new ObjectMapper(),
                        Clock.fixed(now, ZoneOffset.UTC),
                        new ToolApprovalFormatter(),
                        mcpToolMapper);

        RunEntity waiting = new RunEntity();
        waiting.setId("run_mcp");
        waiting.setSessionId("ses_1");
        waiting.setOwnerId("usr_1");
        waiting.setStatus(RunModels.STATUS_WAITING_FOR_APPROVAL);
        waiting.setTriggerMessageId("msg_1");
        waiting.setModelConfigVersionId("llmprof_1");
        waiting.setQueuedAt(now);
        waiting.setCreatedAt(now);
        waiting.setUpdatedAt(now);

        RunToolCallEntity call = new RunToolCallEntity();
        call.setId("rtcall_1");
        call.setRunId("run_mcp");
        call.setSessionId("ses_1");
        call.setToolCallId("call_mcp_1");
        call.setToolId("mcptool_1");
        call.setToolKind("mcp");
        call.setModelName("restart_service");
        call.setCallMessageId("emsg_1");
        call.setStatus("pending_approval");
        call.setOutcome(
                Map.of(
                        "status",
                        "succeeded",
                        "text",
                        "{\"restarted\":true,\"duration_s\":3}"));

        ExecutionMessageEntity callMsg = new ExecutionMessageEntity();
        callMsg.setId("emsg_1");
        callMsg.setParts(
                List.of(
                        Map.of(
                                "type",
                                "tool_calls",
                                "tool_calls",
                                List.of(
                                        Map.of(
                                                "id",
                                                "call_mcp_1",
                                                "type",
                                                "function",
                                                "function",
                                                Map.of(
                                                        "name",
                                                        "restart_service",
                                                        "arguments",
                                                        "{\"service_name\":\"payment-api\",\"reason\":\"内存溢出\"}"))))));

        McpToolEntity mcpTool = new McpToolEntity();
        mcpTool.setId("mcptool_1");
        mcpTool.setDisplayName("重启微服务");
        mcpTool.setApprovalSummaryTemplate("即将重启服务 {service_name}，原因：{reason}");
        mcpTool.setParameterLabelsJson(
                Map.of("service_name", "服务名称", "reason", "重启原因"));
        mcpTool.setResultLabelsJson(Map.of("restarted", "重启结果", "duration_s", "耗时(秒)"));

        when(runMapper.selectByIdSessionOwner("run_mcp", "ses_1", "usr_1")).thenReturn(waiting);
        when(runToolCallMapper.selectPendingApprovals("run_mcp")).thenReturn(List.of(call));
        when(runToolCallMapper.selectByRunAndCallId("run_mcp", "ses_1", "rtcall_1"))
                .thenReturn(call);
        when(executionMessageMapper.selectById("emsg_1")).thenReturn(callMsg);
        when(mcpToolMapper.selectById("mcptool_1")).thenReturn(mcpTool);

        RunResponse runResp = svc.getRun("ses_1", "usr_1", "run_mcp");
        assertEquals(1, runResp.pendingApprovals().size());
        RunPendingToolApprovalResponse card = runResp.pendingApprovals().get(0);
        assertEquals("重启微服务", card.displayName());
        assertEquals("即将重启服务 payment-api，原因：内存溢出", card.approvalSummary());
        assertEquals(2, card.formattedArguments().size());
        assertTrue(
                card.formattedArguments().stream()
                        .anyMatch(
                                a ->
                                        "服务名称".equals(a.get("label"))
                                                && "payment-api".equals(a.get("value"))));

        RunToolCallDetailResponse detail = svc.getToolCall("ses_1", "usr_1", "run_mcp", "rtcall_1");
        assertEquals("重启微服务", detail.displayName());
        assertEquals("即将重启服务 payment-api，原因：内存溢出", detail.businessSummary());
        assertEquals(2, detail.formattedArguments().size());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> formattedResults =
                (List<Map<String, Object>>) detail.outcome().get("formatted_results");
        assertNotNull(formattedResults);
        assertEquals(2, formattedResults.size());
        assertTrue(
                formattedResults.stream()
                        .anyMatch(
                                r ->
                                        "重启结果".equals(r.get("label"))
                                                && "是".equals(r.get("value"))));
    }

    @Test
    void rejectToolApprovalWritesCancelledOutcomeStatusAndNormalizesLegacyStatuses() {
        RunEntity waiting = new RunEntity();
        waiting.setId("run_rej");
        waiting.setSessionId("ses_1");
        waiting.setOwnerId("usr_1");
        waiting.setStatus(RunModels.STATUS_WAITING_FOR_APPROVAL);
        waiting.setExecutionEpoch(1L);
        waiting.setQueuedAt(now);
        waiting.setCreatedAt(now);
        waiting.setUpdatedAt(now);

        RunToolCallEntity call = new RunToolCallEntity();
        call.setId("rtcall_rej");
        call.setRunId("run_rej");
        call.setSessionId("ses_1");
        call.setToolCallId("call_rej");
        call.setToolId("builtin_web_search");
        call.setToolKind("builtin");
        call.setModelName("web_search");
        call.setStatus("pending_approval");
        call.setOrdinal(1L);

        when(runMapper.selectByIdSessionOwnerForUpdate("run_rej", "ses_1", "usr_1"))
                .thenReturn(waiting);
        when(runMapper.selectByIdSessionOwner("run_rej", "ses_1", "usr_1")).thenReturn(waiting);
        when(runToolCallMapper.selectByRunAndCallIdForUpdate("run_rej", "ses_1", "call_rej"))
                .thenReturn(call);
        when(runToolCallMapper.selectByRunAndCallId("run_rej", "ses_1", "rtcall_rej"))
                .thenReturn(call);
        when(runToolCallMapper.selectPendingApprovals("run_rej")).thenReturn(List.of());
        when(runMapper.update(isNull(), any())).thenReturn(1);

        service.approveOrRejectToolCall(
                "ses_1",
                "usr_1",
                "run_rej",
                "call_rej",
                new RunToolApprovalRequest("req_rej", "reject"));

        assertEquals("cancelled", call.getStatus());
        assertNotNull(call.getOutcome());
        assertEquals("cancelled", call.getOutcome().get("status"));

        // 验证历史库中不同旧状态枚举在 getToolCall 投影时能正确归一化
        call.setOutcome(Map.of("status", "succeeded", "summary", "done"));
        assertEquals(
                "ok",
                service.getToolCall("ses_1", "usr_1", "run_rej", "rtcall_rej").outcome().get("status"));

        call.setOutcome(Map.of("status", "failed", "summary", "boom"));
        assertEquals(
                "error",
                service.getToolCall("ses_1", "usr_1", "run_rej", "rtcall_rej").outcome().get("status"));

        call.setOutcome(Map.of("status", "rejected", "summary", "no"));
        assertEquals(
                "cancelled",
                service.getToolCall("ses_1", "usr_1", "run_rej", "rtcall_rej").outcome().get("status"));

        call.setOutcome(Map.of("status", "legacy_weird_state", "summary", "?"));
        assertEquals(
                "unknown",
                service.getToolCall("ses_1", "usr_1", "run_rej", "rtcall_rej").outcome().get("status"));
    }
}
