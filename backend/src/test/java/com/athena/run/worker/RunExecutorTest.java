package com.athena.run.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.config.AthenaProperties;
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.service.ModelProfileService;
import com.athena.llm.client.OpenAiStreamingClient;
import com.athena.llm.client.OpenAiStreamingClient.ChatCompletionRequest;
import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.llm.client.OpenAiStreamingClient.LlmClientException;
import com.athena.llm.client.OpenAiStreamingClient.StreamResult;
import com.athena.llm.client.OpenAiStreamingClient.UsageInfo;
import com.athena.llm.client.TokenCounter;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.entity.ExecutionMessageEntity;
import com.athena.message.mapper.ExecutionMessageMapper;
import com.athena.preference.service.PreferenceService;
import com.athena.project.mapper.ProjectMapper;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionContext;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionResult;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.systemprompt.entity.SystemPromptVersionEntity;
import com.athena.systemprompt.mapper.SystemPromptVersionMapper;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.mapper.SessionContextSummaryMapper;
import com.athena.run.model.RunModels;
import com.athena.run.service.AutoTitleService;
import com.athena.run.service.RunEventPublisher;

class RunExecutorTest {

    private RunMapper runMapper;
    private RunToolCallMapper runToolCallMapper;
    private SessionMapper sessionMapper;
    private ProjectMapper projectMapper;
    private ConversationMessageMapper conversationMessageMapper;
    private ExecutionMessageMapper executionMessageMapper;
    private SessionContextSummaryMapper summaryMapper;
    private SystemPromptVersionMapper systemPromptVersionMapper;
    private PreferenceService preferenceService;
    private ModelProfileService modelProfileService;
    private OpenAiStreamingClient llmClient;
    private ToolExecutionBridge toolBridge;
    private RunEventPublisher eventPublisher;
    private AutoTitleService autoTitleService;
    private RunExecutor executor;
    private final Instant now = Instant.parse("2026-01-01T00:00:00Z");

    @BeforeEach
    void setUp() {
        runMapper = mock(RunMapper.class);
        runToolCallMapper = mock(RunToolCallMapper.class);
        sessionMapper = mock(SessionMapper.class);
        projectMapper = mock(ProjectMapper.class);
        conversationMessageMapper = mock(ConversationMessageMapper.class);
        executionMessageMapper = mock(ExecutionMessageMapper.class);
        summaryMapper = mock(SessionContextSummaryMapper.class);
        systemPromptVersionMapper = mock(SystemPromptVersionMapper.class);
        preferenceService = mock(PreferenceService.class);
        modelProfileService = mock(ModelProfileService.class);
        llmClient = mock(OpenAiStreamingClient.class);
        toolBridge = mock(ToolExecutionBridge.class);
        eventPublisher = mock(RunEventPublisher.class);
        autoTitleService = mock(AutoTitleService.class);

        AthenaProperties props = new AthenaProperties();
        props.getWorkers().getRun().setCancelPollSeconds(0.25);

        executor =
                new RunExecutor(
                        runMapper,
                        runToolCallMapper,
                        sessionMapper,
                        projectMapper,
                        conversationMessageMapper,
                        executionMessageMapper,
                        summaryMapper,
                        systemPromptVersionMapper,
                        preferenceService,
                        modelProfileService,
                        new TokenCounter(),
                        llmClient,
                        toolBridge,
                        eventPublisher,
                        autoTitleService,
                        Clock.fixed(now, ZoneOffset.UTC),
                        props);

        when(modelProfileService.resolveRuntimeCredentials("llmprof_1"))
                .thenReturn(
                        new RuntimeModelProfile(
                                "llmprof_1",
                                "GPT-4o",
                                "https://api.openai.com/v1",
                                "gpt-4o",
                                "sk-test",
                                128_000,
                                "o200k_base",
                                true,
                                true,
                                false,
                                4096,
                                60,
                                300,
                                4,
                                0.2,
                                false,
                                1));

        SystemPromptVersionEntity mainPrompt = new SystemPromptVersionEntity();
        mainPrompt.setId("sysp_main_1");
        mainPrompt.setContent("你是 Athena。");
        when(systemPromptVersionMapper.selectByIdAndKind("sysp_main_1", "main"))
                .thenReturn(mainPrompt);

        SessionEntity session = new SessionEntity();
        session.setId("ses_1");
        session.setOwnerId("usr_1");
        session.setTitle("测试会话");
        session.setLastMessageSequence(1L);
        when(sessionMapper.selectById("ses_1")).thenReturn(session);
        when(sessionMapper.selectActiveByIdAndOwnerForUpdate("ses_1", "usr_1")).thenReturn(session);
    }

    private RunEntity sampleRun() {
        RunEntity run = new RunEntity();
        run.setId("run_1");
        run.setSessionId("ses_1");
        run.setOwnerId("usr_1");
        run.setStatus(RunModels.STATUS_RUNNING);
        run.setWorkerId("wrk_1");
        run.setExecutionEpoch(2L);
        run.setTriggerMessageId("msg_1");
        run.setContextCutoffSequence(1L);
        run.setModelConfigVersionId("llmprof_1");
        run.setMainPromptVersionId("sysp_main_1");
        run.setCompressionPromptVersionId("sysp_comp_1");
        run.setLlmRequestCount(0L);
        run.setDepth(0);
        return run;
    }

    @Test
    void approvalResumeExtractsRealArgumentsAndLoadsExecutionMessages() {
        RunEntity run = sampleRun();
        when(runMapper.selectStatusById("run_1")).thenReturn(RunModels.STATUS_RUNNING);

        // 1. 存在一条已批准的工具调用，参数保存在 emsg_call 中
        RunToolCallEntity approvedCall = new RunToolCallEntity();
        approvedCall.setId("rtc_1");
        approvedCall.setRunId("run_1");
        approvedCall.setSessionId("ses_1");
        approvedCall.setToolCallId("call_abc");
        approvedCall.setModelName("kb_search");
        approvedCall.setCallMessageId("emsg_call");
        approvedCall.setStatus("approved");
        when(runToolCallMapper.selectApprovedCalls("run_1")).thenReturn(List.of(approvedCall));

        List<Object> callParts =
                List.of(
                        Map.of(
                                "type",
                                "tool_calls",
                                "tool_calls",
                                List.of(
                                        Map.of(
                                                "id",
                                                "call_abc",
                                                "type",
                                                "function",
                                                "function",
                                                Map.of(
                                                        "name",
                                                        "kb_search",
                                                        "arguments",
                                                        "{\"query\":\"athena\"}")))));

        ExecutionMessageEntity callMsg = new ExecutionMessageEntity();
        callMsg.setId("emsg_call");
        callMsg.setRunId("run_1");
        callMsg.setSequence(2L);
        callMsg.setRole("assistant");
        callMsg.setParts(callParts);
        when(executionMessageMapper.selectById("emsg_call")).thenReturn(callMsg);

        when(toolBridge.executeToolCall(any()))
                .thenReturn(
                        ToolExecutionResult.ok(
                                "检索到 3 条结果", Map.of("status", "completed", "truncated", false)));

        // 2. 模拟历史 conversation_messages 与 execution_messages 查询
        ConversationMessageEntity userMsg = new ConversationMessageEntity();
        userMsg.setId("msg_1");
        userMsg.setRole("user");
        userMsg.setSequence(1L);
        userMsg.setParts(List.of(Map.of("type", "text", "text", "帮我查一下 Athena")));
        when(conversationMessageMapper.selectList(any())).thenReturn(List.of(userMsg));

        ExecutionMessageEntity toolResultMsg = new ExecutionMessageEntity();
        toolResultMsg.setId("emsg_res");
        toolResultMsg.setRunId("run_1");
        toolResultMsg.setSequence(3L);
        toolResultMsg.setRole("tool");
        toolResultMsg.setToolCallId("call_abc");
        toolResultMsg.setParts(List.of(Map.of("type", "text", "text", "检索到 3 条结果")));
        when(executionMessageMapper.selectList(any())).thenReturn(List.of(callMsg, toolResultMsg));

        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenReturn(
                        new StreamResult(
                                "根据检索结果，Athena 是企业级智能体平台。",
                                "",
                                List.of(),
                                "stop",
                                new UsageInfo(20, 15, 35)));
        when(runMapper.markCompletedIfOwner(
                        eq("run_1"), eq("wrk_1"), eq(2L), any(), any(), any()))
                .thenReturn(1);

        executor.execute(run);

        // 验证真实 argumentsJson 被传递给 toolBridge
        ArgumentCaptor<ToolExecutionContext> toolCtxCaptor =
                ArgumentCaptor.forClass(ToolExecutionContext.class);
        verify(toolBridge).executeToolCall(toolCtxCaptor.capture());
        assertEquals("{\"query\":\"athena\"}", toolCtxCaptor.getValue().argumentsJson());
        assertEquals("call_abc", toolCtxCaptor.getValue().callId());

        // 验证 LLM 请求包含已落库的 assistant(tool_calls) 与 tool 消息
        ArgumentCaptor<ChatCompletionRequest> llmReqCaptor =
                ArgumentCaptor.forClass(ChatCompletionRequest.class);
        verify(llmClient).stream(any(), llmReqCaptor.capture(), any(), any(), any());
        List<ChatMessage> sentMessages = llmReqCaptor.getValue().messages();
        assertTrue(
                sentMessages.stream()
                        .anyMatch(
                                m ->
                                        "assistant".equals(m.role())
                                                && m.toolCalls() != null
                                                && !m.toolCalls().isEmpty()));
        assertTrue(
                sentMessages.stream()
                        .anyMatch(
                                m ->
                                        "tool".equals(m.role())
                                                && "call_abc".equals(m.toolCallId())
                                                && "检索到 3 条结果".equals(m.content())));

        verify(eventPublisher).publish(eq("run_1"), eq("ses_1"), eq("run_completed"), any());
    }

    @Test
    void abortsWithoutOverwritingStateWhenLeaseLostOrCancelled() {
        RunEntity run = sampleRun();
        when(runMapper.selectStatusById("run_1")).thenReturn(RunModels.STATUS_RUNNING);
        when(runToolCallMapper.selectApprovedCalls("run_1")).thenReturn(List.of());
        when(conversationMessageMapper.selectList(any())).thenReturn(List.of());
        when(executionMessageMapper.selectList(any())).thenReturn(List.of());

        // 模拟租约已丢失或并发取消导致条件 UPDATE 返回 0 行
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(0);

        executor.execute(run);

        verify(llmClient, never()).stream(any(), any(), any(), any(), any());
        verify(runMapper, never()).markCompletedIfOwner(any(), any(), anyLong(), any(), any(), any());
        verify(runMapper, never()).updateById(any(RunEntity.class));
        verify(eventPublisher, never()).publish(eq("run_1"), eq("ses_1"), eq("run_completed"), any());
    }

    @Test
    void doesNotPublishCompletedEventWhenMarkCompletedReturnsZeroRows() {
        RunEntity run = sampleRun();
        when(runMapper.selectStatusById("run_1")).thenReturn(RunModels.STATUS_RUNNING);
        when(runToolCallMapper.selectApprovedCalls("run_1")).thenReturn(List.of());
        when(conversationMessageMapper.selectList(any())).thenReturn(List.of());
        when(executionMessageMapper.selectList(any())).thenReturn(List.of());

        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenReturn(
                        new StreamResult("完成回复", "", List.of(), "stop", new UsageInfo(5, 5, 10)));
        // 模拟在 LLM 流结束后、落库完成前租约被回收
        when(runMapper.markCompletedIfOwner(
                        eq("run_1"), eq("wrk_1"), eq(2L), any(), any(), any()))
                .thenReturn(0);

        executor.execute(run);

        assertNotNull(run);
        verify(eventPublisher, never()).publish(eq("run_1"), eq("ses_1"), eq("run_completed"), any());
    }

    @Test
    void persistsResolvedMcpToolIdAndKindWhenApprovalRequired() {
        RunEntity run = sampleRun();
        when(runMapper.selectStatusById("run_1")).thenReturn(RunModels.STATUS_RUNNING);
        when(runToolCallMapper.selectApprovedCalls("run_1")).thenReturn(List.of());
        when(conversationMessageMapper.selectList(any())).thenReturn(List.of());
        when(executionMessageMapper.selectList(any())).thenReturn(List.of());
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);

        when(toolBridge.requiresApproval(run, "crm__create_ticket")).thenReturn(true);
        when(toolBridge.resolveToolMetadata(run, "crm__create_ticket"))
                .thenReturn(new ToolExecutionBridge.ToolMetadata("mcp_tool_99", "mcp"));
        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenReturn(
                        new StreamResult(
                                "",
                                "",
                                List.of(
                                        new OpenAiStreamingClient.MergedToolCall(
                                                "call_mcp_1",
                                                "crm__create_ticket",
                                                "{\"title\":\"工单\"}")),
                                "tool_calls",
                                new UsageInfo(10, 5, 15)));

        executor.execute(run);

        ArgumentCaptor<RunToolCallEntity> captor = ArgumentCaptor.forClass(RunToolCallEntity.class);
        verify(runToolCallMapper).insert(captor.capture());
        RunToolCallEntity saved = captor.getValue();
        assertEquals("mcp_tool_99", saved.getToolId());
        assertEquals("mcp", saved.getToolKind());
        assertEquals("pending_approval", saved.getStatus());
    }

    @Test
    void passesSeparatedTimeoutsAndCapsTotalTimeoutByExecutionDeadline() {
        when(runMapper.selectStatusById("run_1")).thenReturn(RunModels.STATUS_RUNNING);
        when(runToolCallMapper.selectApprovedCalls("run_1")).thenReturn(List.of());
        when(conversationMessageMapper.selectList(any())).thenReturn(List.of());
        when(executionMessageMapper.selectList(any())).thenReturn(List.of());
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(runMapper.markCompletedIfOwner(
                        eq("run_1"), eq("wrk_1"), eq(2L), any(), any(), any()))
                .thenReturn(1);
        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenReturn(
                        new StreamResult("完成", "", List.of(), "stop", new UsageInfo(5, 5, 10)));

        // 1. 未设置 executionDeadlineAt 时，totalTimeout 使用 executionTimeoutSeconds=300
        RunEntity unboundedRun = sampleRun();
        executor.execute(unboundedRun);

        // 2. 设置 executionDeadlineAt 为 45s 后时，totalTimeout 被封顶为 45s，而 readTimeout 仍为 60s
        RunEntity cappedRun = sampleRun();
        cappedRun.setExecutionDeadlineAt(now.plusSeconds(45));
        executor.execute(cappedRun);

        ArgumentCaptor<ChatCompletionRequest> reqCaptor =
                ArgumentCaptor.forClass(ChatCompletionRequest.class);
        ArgumentCaptor<Duration> pollCaptor = ArgumentCaptor.forClass(Duration.class);
        verify(llmClient, org.mockito.Mockito.times(2))
                .stream(any(), reqCaptor.capture(), any(), any(), pollCaptor.capture());

        ChatCompletionRequest firstReq = reqCaptor.getAllValues().get(0);
        assertEquals(60, firstReq.timeoutSeconds());
        assertEquals(300, firstReq.totalTimeoutSeconds());

        ChatCompletionRequest secondReq = reqCaptor.getAllValues().get(1);
        assertEquals(60, secondReq.timeoutSeconds());
        assertEquals(45, secondReq.totalTimeoutSeconds());
        assertEquals(Duration.ofMillis(250), pollCaptor.getAllValues().get(0));
    }

    @Test
    void marksRunCancelledInsteadOfFailedWhenStreamThrowsLlmCancelled() {
        RunEntity run = sampleRun();
        when(runMapper.selectStatusById("run_1"))
                .thenReturn(RunModels.STATUS_RUNNING, RunModels.STATUS_CANCELLING);
        when(runToolCallMapper.selectApprovedCalls("run_1")).thenReturn(List.of());
        when(conversationMessageMapper.selectList(any())).thenReturn(List.of());
        when(executionMessageMapper.selectList(any())).thenReturn(List.of());
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenThrow(new LlmClientException("llm_cancelled", "LLM stream cancelled"));
        when(runMapper.markCancelledIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);

        executor.execute(run);

        verify(runMapper).markCancelledIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any());
        verify(runMapper, never()).markFailedIfOwner(any(), any(), anyLong(), any(), any());
        verify(eventPublisher).publish(eq("run_1"), eq("ses_1"), eq("run_cancelled"), any());
    }

    @Test
    void abortsWithoutOverwritingStateWhenLeaseLossInterruptsStream() {
        RunEntity run = sampleRun();
        when(runMapper.selectStatusById("run_1")).thenReturn(RunModels.STATUS_RUNNING);
        when(runToolCallMapper.selectApprovedCalls("run_1")).thenReturn(List.of());
        when(conversationMessageMapper.selectList(any())).thenReturn(List.of());
        when(executionMessageMapper.selectList(any())).thenReturn(List.of());
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenThrow(new LlmClientException("llm_interrupted", "LLM stream interrupted"));

        executor.execute(run);

        verify(runMapper, never()).markCancelledIfOwner(any(), any(), anyLong(), any());
        verify(runMapper, never()).markFailedIfOwner(any(), any(), anyLong(), any(), any());
    }

    @Test
    void clearsInterruptFlagAndMarksCancelledWhenInterruptedDuringCancellingRun() {
        RunEntity run = sampleRun();
        when(runMapper.selectStatusById("run_1"))
                .thenReturn(RunModels.STATUS_RUNNING, RunModels.STATUS_CANCELLING);
        when(runToolCallMapper.selectApprovedCalls("run_1")).thenReturn(List.of());
        when(conversationMessageMapper.selectList(any())).thenReturn(List.of());
        when(executionMessageMapper.selectList(any())).thenReturn(List.of());
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenAnswer(
                        inv -> {
                            Thread.currentThread().interrupt();
                            throw new LlmClientException("llm_interrupted", "LLM stream interrupted");
                        });
        when(runMapper.markCancelledIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenAnswer(
                        inv -> {
                            assertFalse(
                                    Thread.currentThread().isInterrupted(),
                                    "进入取消落库前必须已清除线程中断标志");
                            return 1;
                        });

        try {
            executor.execute(run);
            assertFalse(Thread.currentThread().isInterrupted());
            verify(runMapper).markCancelledIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any());
            verify(runMapper, never()).markFailedIfOwner(any(), any(), anyLong(), any(), any());
            verify(eventPublisher).publish(eq("run_1"), eq("ses_1"), eq("run_cancelled"), any());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void abortsWithoutStreamingOrMarkingFailedWhenCompressionInterrupted() {
        RunEntity run = sampleRun();
        run.setCompressionPolicyVersionId("cmppol_1");
        run.setContextCutoffSequence(3L);

        when(runMapper.selectStatusById("run_1")).thenReturn(RunModels.STATUS_RUNNING);
        when(runToolCallMapper.selectApprovedCalls("run_1")).thenReturn(List.of());

        List<ConversationMessageEntity> history = new java.util.ArrayList<>();
        for (long seq = 1; seq <= 3; seq++) {
            ConversationMessageEntity msg = new ConversationMessageEntity();
            msg.setId("msg_" + seq);
            msg.setRole(seq % 2 == 1 ? "user" : "assistant");
            msg.setSequence(seq);
            msg.setParts(List.of(Map.of("type", "text", "text", "这是一段用于触发压缩的历史文本消息 " + seq)));
            history.add(msg);
        }
        when(conversationMessageMapper.selectList(any())).thenReturn(history);

        LlmCompressionPolicyVersionEntity policy = new LlmCompressionPolicyVersionEntity();
        policy.setId("cmppol_1");
        policy.setCompressionModelProfileId("llmprof_1");
        policy.setTriggerTokens(1L);
        policy.setSummaryTokenCap(200L);
        when(modelProfileService.getCompressionPolicyEntity("cmppol_1")).thenReturn(policy);

        when(llmClient.complete(any(), any()))
                .thenAnswer(
                        inv -> {
                            Thread.currentThread().interrupt();
                            throw new LlmClientException(
                                    "llm_interrupted", "Compression interrupted");
                        });

        try {
            executor.execute(run);
            assertFalse(Thread.currentThread().isInterrupted());
            verify(llmClient, never()).stream(any(), any(), any(), any(), any());
            verify(runMapper, never()).markFailedIfOwner(any(), any(), anyLong(), any(), any());
            verify(runMapper, never()).markCancelledIfOwner(any(), any(), anyLong(), any());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void preApprovalValidationFailureMarksFailedAndFeedsErrorToLlmWithoutWaitingApproval() {
        RunEntity run = sampleRun();
        when(runMapper.selectStatusById("run_1")).thenReturn(RunModels.STATUS_RUNNING);
        when(runToolCallMapper.selectApprovedCalls("run_1")).thenReturn(List.of());
        when(conversationMessageMapper.selectList(any())).thenReturn(List.of());
        when(executionMessageMapper.selectList(any())).thenReturn(List.of());
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(runMapper.markCompletedIfOwner(
                        eq("run_1"), eq("wrk_1"), eq(2L), any(), any(), any()))
                .thenReturn(1);

        when(toolBridge.requiresApproval(run, "crm__create_ticket")).thenReturn(true);
        when(toolBridge.resolveToolMetadata(run, "crm__create_ticket"))
                .thenReturn(new ToolExecutionBridge.ToolMetadata("mcp_tool_99", "mcp"));
        when(toolBridge.validateToolCallArguments(any()))
                .thenReturn(
                        Optional.of(
                                ToolExecutionResult.error(
                                        "tool_arguments_invalid",
                                        "工具参数校验失败：缺少必填参数 \"title\"。请修正参数后重试。")));

        StreamResult round1 =
                new StreamResult(
                        "",
                        "",
                        List.of(
                                new OpenAiStreamingClient.MergedToolCall(
                                        "call_bad_1", "crm__create_ticket", "{}")),
                        "tool_calls",
                        new UsageInfo(10, 5, 15));
        StreamResult round2 =
                new StreamResult(
                        "因缺少参数 title，请补充工单标题。",
                        "",
                        List.of(),
                        "stop",
                        new UsageInfo(20, 10, 30));
        when(llmClient.stream(any(), any(), any(), any(), any())).thenReturn(round1, round2);

        executor.execute(run);

        // 不得进入 pending_approval 或调用实际工具执行
        verify(runMapper, never()).markWaitingForApprovalIfOwner(any(), any(), anyLong(), any());
        verify(toolBridge, never()).executeToolCall(any());
        verify(eventPublisher, never())
                .publish(eq("run_1"), eq("ses_1"), eq("run_waiting_for_approval"), any());

        ArgumentCaptor<RunToolCallEntity> callCaptor =
                ArgumentCaptor.forClass(RunToolCallEntity.class);
        verify(runToolCallMapper).insert(callCaptor.capture());
        RunToolCallEntity saved = callCaptor.getValue();
        assertEquals("failed", saved.getStatus());
        assertEquals("tool_arguments_invalid", saved.getSafeErrorCode());
        assertTrue(Boolean.TRUE.equals(saved.getRequiresApproval()));
        assertNotNull(saved.getResultMessageId());

        // 第二轮应收到 role=tool 错误提示消息并正常完成 Run
        ArgumentCaptor<ChatCompletionRequest> reqCaptor =
                ArgumentCaptor.forClass(ChatCompletionRequest.class);
        verify(llmClient, org.mockito.Mockito.times(2))
                .stream(any(), reqCaptor.capture(), any(), any(), any());
        ChatCompletionRequest secondReq = reqCaptor.getAllValues().get(1);
        assertTrue(
                secondReq.messages().stream()
                        .anyMatch(
                                m ->
                                        "tool".equals(m.role())
                                                && "call_bad_1".equals(m.toolCallId())
                                                && m.content().toString().contains("缺少必填参数 \"title\"")));
        verify(eventPublisher).publish(eq("run_1"), eq("ses_1"), eq("run_completed"), any());
    }

    @Test
    void mixedApprovalRoundFailsInvalidToolAndPausesValidToolForApproval() {
        RunEntity run = sampleRun();
        when(runMapper.selectStatusById("run_1")).thenReturn(RunModels.STATUS_RUNNING);
        when(runToolCallMapper.selectApprovedCalls("run_1")).thenReturn(List.of());
        when(conversationMessageMapper.selectList(any())).thenReturn(List.of());
        when(executionMessageMapper.selectList(any())).thenReturn(List.of());
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(runMapper.markWaitingForApprovalIfOwner(
                        eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);

        when(toolBridge.requiresApproval(run, "crm__create_ticket")).thenReturn(true);
        when(toolBridge.resolveToolMetadata(run, "crm__create_ticket"))
                .thenReturn(new ToolExecutionBridge.ToolMetadata("mcp_tool_99", "mcp"));
        when(toolBridge.validateToolCallArguments(
                        eq(
                                new ToolExecutionContext(
                                        "run_1",
                                        "ses_1",
                                        "usr_1",
                                        "tc_bad",
                                        "crm__create_ticket",
                                        "{}"))))
                .thenReturn(
                        Optional.of(
                                ToolExecutionResult.error(
                                        "tool_arguments_invalid", "缺少必填参数 \"title\"")));
        when(toolBridge.validateToolCallArguments(
                        eq(
                                new ToolExecutionContext(
                                        "run_1",
                                        "ses_1",
                                        "usr_1",
                                        "tc_good",
                                        "crm__create_ticket",
                                        "{\"title\":\"网络故障\"}"))))
                .thenReturn(Optional.empty());

        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenReturn(
                        new StreamResult(
                                "",
                                "",
                                List.of(
                                        new OpenAiStreamingClient.MergedToolCall(
                                                "tc_bad", "crm__create_ticket", "{}"),
                                        new OpenAiStreamingClient.MergedToolCall(
                                                "tc_good",
                                                "crm__create_ticket",
                                                "{\"title\":\"网络故障\"}")),
                                "tool_calls",
                                new UsageInfo(10, 5, 15)));

        executor.execute(run);

        ArgumentCaptor<RunToolCallEntity> callCaptor =
                ArgumentCaptor.forClass(RunToolCallEntity.class);
        verify(runToolCallMapper, org.mockito.Mockito.times(2)).insert(callCaptor.capture());
        List<RunToolCallEntity> savedCalls = callCaptor.getAllValues();
        assertEquals("tc_bad", savedCalls.get(0).getToolCallId());
        assertEquals("failed", savedCalls.get(0).getStatus());
        assertEquals("tool_arguments_invalid", savedCalls.get(0).getSafeErrorCode());

        assertEquals("tc_good", savedCalls.get(1).getToolCallId());
        assertEquals("pending_approval", savedCalls.get(1).getStatus());

        // 验证为失败的 tc_bad 写入了 role=tool 消息
        ArgumentCaptor<ExecutionMessageEntity> msgCaptor =
                ArgumentCaptor.forClass(ExecutionMessageEntity.class);
        verify(executionMessageMapper, org.mockito.Mockito.times(2)).insert(msgCaptor.capture());
        assertTrue(
                msgCaptor.getAllValues().stream()
                        .anyMatch(
                                m ->
                                        "tool".equals(m.getRole())
                                                && "tc_bad".equals(m.getToolCallId())));

        verify(runMapper).markWaitingForApprovalIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any());
        verify(eventPublisher)
                .publish(eq("run_1"), eq("ses_1"), eq("run_waiting_for_approval"), any());
    }
}
