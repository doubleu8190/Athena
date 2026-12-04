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
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.common.TestTransactionTemplates;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.llm.service.ModelProfileService;
import com.athena.mcp.entity.McpToolEntity;
import com.athena.mcp.mapper.McpToolMapper;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.entity.ExecutionMessageEntity;
import com.athena.message.mapper.ExecutionMessageMapper;
import com.athena.message.service.ExecutionMessageWriter;
import com.athena.project.entity.ProjectEntity;
import com.athena.project.mapper.ProjectMapper;
import com.athena.run.entity.RunInputRequestEntity;
import com.athena.run.model.RunModels.RunAnswerRequest;
import com.athena.run.model.RunModels.RunPendingToolApprovalResponse;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunModels.RunSubmitRequest;
import com.athena.run.model.RunModels.RunToolApprovalRequest;
import com.athena.run.model.RunModels.RunToolCallDetailResponse;
import com.athena.run.worker.SubagentRunCoordinator;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.skill.entity.SkillEntity;
import com.athena.skill.entity.SkillVersionEntity;
import com.athena.skill.service.SkillService;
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
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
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
    private McpToolMapper mcpToolMapper;
    private SubagentRunCoordinator coordinator;
    private ExecutionMessageWriter executionMessageWriter;
    private ToolCallProjectionHelper projectionHelper;
    private SubagentProjectionService projectionService;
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
        mcpToolMapper = mock(McpToolMapper.class);
        coordinator = mock(SubagentRunCoordinator.class);
        executionMessageWriter =
                new ExecutionMessageWriter(
                        executionMessageMapper, TestTransactionTemplates.passthrough());
        ObjectMapper objectMapper = new ObjectMapper();
        projectionHelper =
                new ToolCallProjectionHelper(
                        executionMessageMapper,
                        mcpToolMapper,
                        new ToolApprovalFormatter(),
                        objectMapper);
        projectionService =
                new SubagentProjectionService(
                        runMapper,
                        runToolCallMapper,
                        runInputRequestMapper,
                        conversationMessageMapper,
                        projectionHelper);

        service =
                new RunService(
                        sessionMapper,
                        runMapper,
                        runRequestMapper,
                        runEventMapper,
                        runInputRequestMapper,
                        runToolCallMapper,
                        conversationMessageMapper,
                        executionMessageWriter,
                        systemPromptSettingMapper,
                        modelProfileService,
                        eventPublisher,
                        Clock.fixed(now, ZoneOffset.UTC),
                        projectionHelper,
                        projectionService,
                        coordinator);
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
        RunService svc = service;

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
                        "ok",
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
    void rejectToolApprovalWritesCancelledOutcomeStatus() {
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
        assertEquals(
                "cancelled",
                service.getToolCall("ses_1", "usr_1", "run_rej", "rtcall_rej")
                        .outcome()
                        .get("status"));
    }

    @Test
    void projectsSubagentTasksApprovalsInputsAndHandlesCascadeCancelAndSubRunHitl() {
        RunService svc = service;

        RunEntity parent = new RunEntity();
        parent.setId("run_parent");
        parent.setSessionId("ses_1");
        parent.setOwnerId("usr_1");
        parent.setStatus(RunModels.STATUS_WAITING_FOR_SUBAGENTS);
        parent.setDepth(0);
        parent.setTriggerMessageId("msg_1");
        parent.setModelConfigVersionId("llmprof_1");
        parent.setQueuedAt(now);
        parent.setCreatedAt(now);
        parent.setUpdatedAt(now);

        RunEntity childApproval = new RunEntity();
        childApproval.setId("sub_1");
        childApproval.setSessionId("ses_1");
        childApproval.setOwnerId("usr_1");
        childApproval.setParentRunId("run_parent");
        childApproval.setParentToolCallId("call_p1");
        childApproval.setDepth(1);
        childApproval.setStatus(RunModels.STATUS_WAITING_FOR_APPROVAL);
        childApproval.setSubagentProfileId("sa_1");
        childApproval.setSubagentSlug("researcher");
        childApproval.setSubagentName("调研助手");
        childApproval.setToolSnapshot(
                Map.of("task_index", 1, "task_summary", "分析 2024 年财报"));
        childApproval.setTriggerMessageId("msg_1");
        childApproval.setModelConfigVersionId("llmprof_1");
        childApproval.setQueuedAt(now);
        childApproval.setCreatedAt(now);
        childApproval.setUpdatedAt(now);

        RunEntity childInput = new RunEntity();
        childInput.setId("sub_2");
        childInput.setSessionId("ses_1");
        childInput.setOwnerId("usr_1");
        childInput.setParentRunId("run_parent");
        childInput.setParentToolCallId("call_p2");
        childInput.setDepth(1);
        childInput.setStatus(RunModels.STATUS_WAITING_FOR_INPUT);
        childInput.setSubagentProfileId("sa_2");
        childInput.setSubagentSlug("reviewer");
        childInput.setSubagentName("代码助手");
        childInput.setToolSnapshot(
                Map.of("task_index", 2, "task_summary", "检查构建脚本"));
        childInput.setTriggerMessageId("msg_1");
        childInput.setModelConfigVersionId("llmprof_1");
        childInput.setQueuedAt(now);
        childInput.setCreatedAt(now);
        childInput.setUpdatedAt(now);

        RunToolCallEntity subApprovalCall = new RunToolCallEntity();
        subApprovalCall.setId("rtc_sub_1");
        subApprovalCall.setRunId("sub_1");
        subApprovalCall.setSessionId("ses_1");
        subApprovalCall.setToolCallId("call_mcp_sub");
        subApprovalCall.setCallMessageId("emsg_sub_1");
        subApprovalCall.setOrdinal(1L);
        subApprovalCall.setToolKind("mcp");
        subApprovalCall.setModelName("crm__query");
        subApprovalCall.setStatus("pending_approval");
        subApprovalCall.setRequestedAt(now);

        RunInputRequestEntity subInputReq = new RunInputRequestEntity();
        subInputReq.setId("ireq_sub_2");
        subInputReq.setRunId("sub_2");
        subInputReq.setSessionId("ses_1");
        subInputReq.setQuestionMessageId("msg_q_2");
        subInputReq.setStatus("pending");
        subInputReq.setCreatedAt(now);

        ConversationMessageEntity qMsg = new ConversationMessageEntity();
        qMsg.setId("msg_q_2");
        qMsg.setParts(List.of(Map.of("type", "text", "text", "请问要检查哪个分支？")));

        when(runMapper.selectByIdSessionOwner("run_parent", "ses_1", "usr_1")).thenReturn(parent);
        when(runMapper.listByParentRunId("run_parent"))
                .thenReturn(List.of(childApproval, childInput));
        when(runToolCallMapper.selectPendingApprovals("sub_1"))
                .thenReturn(List.of(subApprovalCall));
        when(runInputRequestMapper.selectPendingByRunId("sub_2")).thenReturn(subInputReq);
        when(conversationMessageMapper.selectById("msg_q_2")).thenReturn(qMsg);

        RunResponse parentResp = svc.getRun("ses_1", "usr_1", "run_parent");
        assertEquals(2, parentResp.subagentTasks().size());
        assertEquals("sub_1", parentResp.subagentTasks().get(0).subRunId());
        assertEquals(1, parentResp.subagentTasks().get(0).taskIndex());
        assertEquals(1, parentResp.pendingSubagentApprovals().size());
        assertEquals("call_mcp_sub", parentResp.pendingSubagentApprovals().get(0).callId());
        assertEquals(1, parentResp.pendingSubagentInputs().size());
        assertEquals("请问要检查哪个分支？", parentResp.pendingSubagentInputs().get(0).questionText());

        // 1. 取消 waiting_for_subagents 父 Run -> 级联取消子 Run
        when(runMapper.selectByIdSessionOwnerForUpdate("run_parent", "ses_1", "usr_1"))
                .thenReturn(parent);
        svc.cancelRun("ses_1", "usr_1", "run_parent");
        verify(coordinator).cascadeCancelChildren(eq(parent), eq(now));

        // 2. 子 Run 审批放行 -> 通知父 Run subagent_status_changed
        when(runMapper.selectByIdSessionOwnerForUpdate("sub_1", "ses_1", "usr_1"))
                .thenReturn(childApproval);
        when(runMapper.selectByIdSessionOwner("sub_1", "ses_1", "usr_1"))
                .thenReturn(childApproval);
        when(runToolCallMapper.selectByRunAndCallIdForUpdate("sub_1", "ses_1", "call_mcp_sub"))
                .thenReturn(subApprovalCall);
        when(runToolCallMapper.selectPendingApprovals("sub_1")).thenReturn(List.of());
        svc.approveOrRejectToolCall(
                "ses_1",
                "usr_1",
                "sub_1",
                "call_mcp_sub",
                new RunToolApprovalRequest("req_sub_app", "approve"));
        verify(coordinator).notifyParentSubagentStatusChanged(childApproval, RunModels.STATUS_QUEUED);

        // 3. 子 Run 回答提问 -> 写入子 Run execution_messages 并通知父 Run
        when(sessionMapper.selectActiveByIdAndOwnerForUpdate("ses_1", "usr_1"))
                .thenReturn(activeSession());
        when(runMapper.selectByIdSessionOwnerForUpdate("sub_2", "ses_1", "usr_1"))
                .thenReturn(childInput);
        when(runMapper.selectByIdSessionOwner("sub_2", "ses_1", "usr_1")).thenReturn(childInput);
        when(runInputRequestMapper.selectByIdAndRunForUpdate("ireq_sub_2", "sub_2", "ses_1"))
                .thenReturn(subInputReq);
        svc.answerInputRequest(
                "ses_1",
                "usr_1",
                "sub_2",
                "ireq_sub_2",
                new RunAnswerRequest("req_sub_ans", "main 分支", null));
        verify(executionMessageMapper).insert(any(ExecutionMessageEntity.class));
        verify(coordinator).notifyParentSubagentStatusChanged(childInput, RunModels.STATUS_QUEUED);
    }

    @Test
    void projectsActiveRunUsageCompleteAsFalseWhilePreservingAccumulatedCounts() {
        Map<String, Object> checkpointUsage =
                Map.of(
                        "input_tokens", 100,
                        "output_tokens", 40,
                        "total_tokens", 140,
                        "complete", true,
                        "attempts", List.of());

        RunEntity waitingSubagents = new RunEntity();
        waitingSubagents.setId("run_wait_sub");
        waitingSubagents.setSessionId("ses_1");
        waitingSubagents.setOwnerId("usr_1");
        waitingSubagents.setStatus(RunModels.STATUS_WAITING_FOR_SUBAGENTS);
        waitingSubagents.setDepth(0);
        waitingSubagents.setUsage(checkpointUsage);

        RunEntity waitingApproval = new RunEntity();
        waitingApproval.setId("run_wait_app");
        waitingApproval.setSessionId("ses_1");
        waitingApproval.setOwnerId("usr_1");
        waitingApproval.setStatus(RunModels.STATUS_WAITING_FOR_APPROVAL);
        waitingApproval.setDepth(0);
        waitingApproval.setUsage(checkpointUsage);

        RunEntity completedComplete = new RunEntity();
        completedComplete.setId("run_done_ok");
        completedComplete.setSessionId("ses_1");
        completedComplete.setOwnerId("usr_1");
        completedComplete.setStatus(RunModels.STATUS_COMPLETED);
        completedComplete.setDepth(0);
        completedComplete.setUsage(
                Map.of(
                        "input_tokens", 300,
                        "output_tokens", 100,
                        "total_tokens", 400,
                        "complete", true,
                        "attempts", List.of()));

        RunEntity completedIncomplete = new RunEntity();
        completedIncomplete.setId("run_done_partial");
        completedIncomplete.setSessionId("ses_1");
        completedIncomplete.setOwnerId("usr_1");
        completedIncomplete.setStatus(RunModels.STATUS_COMPLETED);
        completedIncomplete.setDepth(0);
        completedIncomplete.setUsage(
                Map.of(
                        "input_tokens", 200,
                        "output_tokens", 60,
                        "total_tokens", 260,
                        "complete", false,
                        "attempts", List.of()));

        when(runMapper.selectByIdSessionOwner("run_wait_sub", "ses_1", "usr_1"))
                .thenReturn(waitingSubagents);
        when(runMapper.selectByIdSessionOwner("run_wait_app", "ses_1", "usr_1"))
                .thenReturn(waitingApproval);
        when(runMapper.selectByIdSessionOwner("run_done_ok", "ses_1", "usr_1"))
                .thenReturn(completedComplete);
        when(runMapper.selectByIdSessionOwner("run_done_partial", "ses_1", "usr_1"))
                .thenReturn(completedIncomplete);
        when(runToolCallMapper.selectPendingApprovals(any())).thenReturn(List.of());

        RunResponse waitSubResp = service.getRun("ses_1", "usr_1", "run_wait_sub");
        assertEquals(100, waitSubResp.usage().inputTokens());
        assertEquals(40, waitSubResp.usage().outputTokens());
        assertEquals(140, waitSubResp.usage().totalTokens());
        assertFalse(waitSubResp.usage().complete());

        RunResponse waitAppResp = service.getRun("ses_1", "usr_1", "run_wait_app");
        assertEquals(100, waitAppResp.usage().inputTokens());
        assertEquals(40, waitAppResp.usage().outputTokens());
        assertEquals(140, waitAppResp.usage().totalTokens());
        assertFalse(waitAppResp.usage().complete());

        RunResponse doneOkResp = service.getRun("ses_1", "usr_1", "run_done_ok");
        assertEquals(300, doneOkResp.usage().inputTokens());
        assertEquals(100, doneOkResp.usage().outputTokens());
        assertEquals(400, doneOkResp.usage().totalTokens());
        assertTrue(doneOkResp.usage().complete());

        RunResponse donePartialResp = service.getRun("ses_1", "usr_1", "run_done_partial");
        assertEquals(200, donePartialResp.usage().inputTokens());
        assertEquals(60, donePartialResp.usage().outputTokens());
        assertEquals(260, donePartialResp.usage().totalTokens());
        assertFalse(donePartialResp.usage().complete());
    }

    @Test
    @SuppressWarnings("unchecked")
    void createRunPersistsExplicitAndProjectInheritedSkillSnapshots() {
        SkillService skillService = mock(SkillService.class);
        ProjectMapper projectMapper = mock(ProjectMapper.class);
        RunMapper localRunMapper = mock(RunMapper.class);
        RunEventPublisher localPublisher = mock(RunEventPublisher.class);
        RunService svc =
                new RunService(
                        sessionMapper,
                        localRunMapper,
                        runRequestMapper,
                        runEventMapper,
                        runInputRequestMapper,
                        runToolCallMapper,
                        conversationMessageMapper,
                        executionMessageWriter,
                        systemPromptSettingMapper,
                        modelProfileService,
                        localPublisher,
                        Clock.fixed(now, ZoneOffset.UTC),
                        projectionHelper,
                        projectionService,
                        coordinator,
                        Optional.of(skillService),
                        Optional.of(projectMapper));

        SkillEntity visibleSkill = new SkillEntity();
        visibleSkill.setId("skill_1");
        visibleSkill.setSlug("hr-audit");
        visibleSkill.setFormat("package");
        visibleSkill.setEnabled(true);
        visibleSkill.setScriptRequiresApproval(true);
        visibleSkill.setCurrentVersionId("ver_1");

        SkillVersionEntity ver = new SkillVersionEntity();
        ver.setId("ver_1");
        ver.setSkillId("skill_1");
        ver.setOrdinal(1);
        ver.setManifest(Map.of("name", "HR合规审计", "description", "发薪前异常扫描"));

        when(skillService.listEnabledSkillsForUser("usr_1")).thenReturn(List.of(visibleSkill));
        when(skillService.getVersionEntity("ver_1")).thenReturn(ver);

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
        when(sessionMapper.countActiveRuns("ses_1")).thenReturn(0L);
        when(localRunMapper.selectByIdSessionOwner(any(), any(), any()))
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

        // 1. 显式传入 skillIds
        when(sessionMapper.selectActiveByIdAndOwnerForUpdate("ses_1", "usr_1"))
                .thenReturn(activeSession());
        RunSubmitRequest explicitReq =
                new RunSubmitRequest("req_skill_1", "审计本月薪酬", List.of("skill_1"), null, null, null);
        svc.createRun("ses_1", "usr_1", "auth_1", explicitReq);

        // 2. 未传 skillIds 时自动继承项目 defaultSkillIds 中的可见子集
        SessionEntity projectSession = activeSession();
        projectSession.setProjectId("proj_1");
        when(sessionMapper.selectActiveByIdAndOwnerForUpdate("ses_1", "usr_1"))
                .thenReturn(projectSession);
        ProjectEntity project = new ProjectEntity();
        project.setId("proj_1");
        project.setDefaultSkillIds(List.of("skill_1", "skill_disabled"));
        when(projectMapper.selectById("proj_1")).thenReturn(project);

        RunSubmitRequest inheritedReq =
                new RunSubmitRequest("req_skill_2", "帮我完成发薪检查", null, null, null, null);
        svc.createRun("ses_1", "usr_1", "auth_1", inheritedReq);

        ArgumentCaptor<RunEntity> runCaptor = ArgumentCaptor.forClass(RunEntity.class);
        verify(localRunMapper, times(2)).insert(runCaptor.capture());

        for (RunEntity inserted : runCaptor.getAllValues()) {
            assertNotNull(inserted.getSkillSnapshot());
            assertEquals(1, inserted.getSkillSnapshot().get("version"));
            assertEquals(List.of("skill_1"), inserted.getSkillSnapshot().get("selected_skill_ids"));
            List<Map<String, Object>> skills =
                    (List<Map<String, Object>>) inserted.getSkillSnapshot().get("skills");
            assertEquals(1, skills.size());
            assertEquals("hr-audit", skills.get(0).get("slug"));
        }

        // 3. 非法 skillIds 返回 422 run_skill_ids_invalid
        when(sessionMapper.selectActiveByIdAndOwnerForUpdate("ses_1", "usr_1"))
                .thenReturn(activeSession());
        RunSubmitRequest badReq =
                new RunSubmitRequest(
                        "req_skill_bad", "审计", List.of("skill_missing"), null, null, null);
        DomainException badEx =
                assertThrows(
                        DomainException.class,
                        () -> svc.createRun("ses_1", "usr_1", "auth_1", badReq));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, badEx.getStatus());
        assertEquals("run_skill_ids_invalid", badEx.getCode());
    }

    @Test
    void sandboxApprovalEnforcesExpectedScriptSha256AndPersistsApprovalHash() {
        RunEntity waiting = new RunEntity();
        waiting.setId("run_sbx");
        waiting.setSessionId("ses_1");
        waiting.setOwnerId("usr_1");
        waiting.setStatus(RunModels.STATUS_WAITING_FOR_APPROVAL);
        waiting.setTriggerMessageId("msg_t1");
        waiting.setModelConfigVersionId("llmprof_1");
        waiting.setInputFileIds(List.of("file_1"));
        waiting.setQueuedAt(now);
        waiting.setCreatedAt(now);
        waiting.setUpdatedAt(now);

        String fullScript = "def calc():\n    return 1 + 2\nprint(calc())\n";
        ExecutionMessageEntity callMsg = new ExecutionMessageEntity();
        callMsg.setId("emsg_sbx");
        callMsg.setParts(
                List.of(
                        Map.of(
                                "type",
                                "tool_calls",
                                "tool_calls",
                                List.of(
                                        Map.of(
                                                "id",
                                                "call_sbx_1",
                                                "type",
                                                "function",
                                                "function",
                                                Map.of(
                                                        "name",
                                                        "sandbox_execute",
                                                        "arguments",
                                                        "{\"runtime\":\"python\",\"purpose\":\"计算指标\",\"script\":\"def calc():\\n    return 1 + 2\\nprint(calc())\\n\"}"))))));
        when(executionMessageMapper.selectById("emsg_sbx")).thenReturn(callMsg);

        RunToolCallEntity call = new RunToolCallEntity();
        call.setId("rtc_sbx_1");
        call.setRunId("run_sbx");
        call.setSessionId("ses_1");
        call.setToolCallId("call_sbx_1");
        call.setToolId("builtin_sandbox_execute");
        call.setToolKind("builtin");
        call.setModelName("sandbox_execute");
        call.setCallMessageId("emsg_sbx");
        call.setStatus("pending_approval");

        when(runMapper.selectByIdSessionOwnerForUpdate("run_sbx", "ses_1", "usr_1"))
                .thenReturn(waiting);
        when(runMapper.selectByIdSessionOwner("run_sbx", "ses_1", "usr_1")).thenReturn(waiting);
        when(runToolCallMapper.selectByRunAndCallIdForUpdate("run_sbx", "ses_1", "call_sbx_1"))
                .thenReturn(call);
        when(runToolCallMapper.selectPendingApprovals("run_sbx")).thenReturn(List.of());

        // Missing or wrong expectedScriptSha256 must fail with 409 sandbox_approval_hash_mismatch
        DomainException missingHashEx =
                assertThrows(
                        DomainException.class,
                        () ->
                                service.approveOrRejectToolCall(
                                        "ses_1",
                                        "usr_1",
                                        "run_sbx",
                                        "call_sbx_1",
                                        new RunToolApprovalRequest("req_sbx_missing", "approve")));
        assertEquals(HttpStatus.CONFLICT, missingHashEx.getStatus());
        assertEquals("sandbox_approval_hash_mismatch", missingHashEx.getCode());

        DomainException wrongHashEx =
                assertThrows(
                        DomainException.class,
                        () ->
                                service.approveOrRejectToolCall(
                                        "ses_1",
                                        "usr_1",
                                        "run_sbx",
                                        "call_sbx_1",
                                        new RunToolApprovalRequest(
                                                "req_sbx_wrong", "approve", "0".repeat(64))));
        assertEquals(HttpStatus.CONFLICT, wrongHashEx.getStatus());
        assertEquals("sandbox_approval_hash_mismatch", wrongHashEx.getCode());

        // Exact matching SHA-256 succeeds and persists approvedPayloadSha256 on the entity
        String expectedSha =
                com.athena.sandbox.SandboxModels.computeSandboxApprovalHash(
                        "python", fullScript, List.of("file_1"), null);
        RunResponse resumed =
                service.approveOrRejectToolCall(
                        "ses_1",
                        "usr_1",
                        "run_sbx",
                        "call_sbx_1",
                        new RunToolApprovalRequest("req_sbx_ok", "approve", expectedSha));
        assertEquals("approved", call.getStatus());
        assertEquals(expectedSha, call.getApprovedPayloadSha256());
        assertEquals(RunModels.STATUS_QUEUED, resumed.status());
    }
}
