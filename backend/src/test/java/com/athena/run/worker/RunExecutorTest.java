package com.athena.run.worker;




import com.athena.message.enums.ConversationMessageRole;
import com.athena.message.enums.ExecutionMessageRole;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.enums.ToolKind;
import com.athena.systemprompt.enums.SystemPromptKind;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.security.enums.UserStatus;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.athena.org.model.OrgModels.UserDepartmentItem;
import com.athena.org.model.OrgModels.UserOrgMembership;
import com.athena.common.TestTransactionTemplates;
import com.athena.config.AthenaProperties;
import com.athena.llm.entity.LlmCompressionPolicyVersionEntity;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.service.ModelProfileService;
import com.athena.llm.client.OpenAiStreamingClient;
import com.athena.llm.client.OpenAiStreamingClient.ChatCompletionRequest;
import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.llm.client.OpenAiStreamingClient.LlmClientException;
import com.athena.llm.client.OpenAiStreamingClient.StreamListener;
import com.athena.llm.client.OpenAiStreamingClient.StreamResult;
import com.athena.llm.client.OpenAiStreamingClient.UsageInfo;
import com.athena.llm.client.TokenCounter;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.entity.ExecutionMessageEntity;
import com.athena.message.mapper.ExecutionMessageMapper;
import com.athena.message.model.MessagePart;
import com.athena.message.model.MessagePart.OpenAiToolCall;
import com.athena.message.service.ExecutionMessageWriter;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.org.service.OrgService;
import com.athena.preference.service.PreferenceService;
import com.athena.project.entity.ProjectEntity;
import com.athena.project.mapper.ProjectMapper;
import com.athena.tool.runtime.RetrievalOptions;
import com.athena.tool.runtime.ToolExecutionBridge;
import com.athena.tool.runtime.ToolExecutionBridge.PreparedToolCall;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionContext;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.tool.runtime.ToolExecutionBridge.ToolInterceptTarget;
import com.athena.tool.runtime.ToolOptions;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.skill.service.SkillService;
import com.athena.systemprompt.entity.SystemPromptVersionEntity;
import com.athena.systemprompt.mapper.SystemPromptVersionMapper;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.mapper.SessionContextSummaryMapper;
import com.athena.run.model.RunModels;
import com.athena.run.model.RunSnapshotModels.RunSkillSnapshot;
import com.athena.run.model.RunSnapshotModels.RunUsage;
import com.athena.run.model.RunSnapshotModels.SkillSnapshotItem;
import com.athena.run.service.AutoTitleService;
import com.athena.run.service.RunContextSnapshotStore;
import com.athena.run.service.RunContextSnapshotStore.RunContextSnapshot;
import com.athena.run.service.RunEventPublisher;
import com.athena.run.service.RunReasoningService;
import com.athena.run.worker.SubagentRunCoordinator.FinalizeDispatchOutcome;
import com.athena.run.worker.SubagentRunCoordinator.PendingSubagentDispatch;
import com.athena.run.worker.SubagentRunCoordinator.PreDispatchOutcome;
import com.athena.run.worker.SubagentRunCoordinator.PreparedSubagentDispatch;
import com.athena.run.worker.SubagentRunCoordinator.RejectedDispatchMessage;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.model.SubagentModels;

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
    private RunReasoningService reasoningService;
    private AutoTitleService autoTitleService;
    private SubagentRunCoordinator coordinator;
    private RunContextAssembler contextAssembler;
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
        reasoningService = mock(RunReasoningService.class);
        autoTitleService = mock(AutoTitleService.class);
        coordinator = mock(SubagentRunCoordinator.class);

        AthenaProperties props = new AthenaProperties();
        props.getWorkers().getRun().setCancelPollSeconds(0.25);

        com.athena.memory.service.MemoryService memoryService = mock(com.athena.memory.service.MemoryService.class);
        when(memoryService.buildMemoryPromptSections(any(), any(), any(), any()))
                .thenReturn(com.athena.memory.service.MemoryService.MemoryPromptSections.empty());
        contextAssembler =
                new RunContextAssembler(
                        projectMapper,
                        conversationMessageMapper,
                        executionMessageMapper,
                        runToolCallMapper,
                        summaryMapper,
                        systemPromptVersionMapper,
                        preferenceService,
                        modelProfileService,
                        new TokenCounter(),
                        llmClient,
                        Clock.fixed(now, ZoneOffset.UTC),
                        mock(com.athena.org.mapper.UserMapper.class),
                        mock(com.athena.org.service.OrgService.class),
                        mock(com.athena.skill.service.SkillService.class),
                        memoryService);

        executor = buildExecutorWithToolConcurrency(4);

        when(modelProfileService.resolveRuntimeCredentials("llmprof_1"))
                .thenReturn(
                        new RuntimeModelProfile(
                                "llmprof_1",
                                "GPT-4o",
                                "https://api.openai.com/v1",
                                "gpt-4o",
                                "sk-test",
                                128_000,
                                TokenizerEncoding.O200K_BASE,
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
        when(systemPromptVersionMapper.selectByIdAndKind("sysp_main_1", SystemPromptKind.MAIN))
                .thenReturn(mainPrompt);

        SessionEntity session = new SessionEntity();
        session.setId("ses_1");
        session.setOwnerId("usr_1");
        session.setTitle("测试会话");
        session.setLastMessageSequence(1L);
        when(sessionMapper.selectById("ses_1")).thenReturn(session);
        when(sessionMapper.selectActiveByIdAndOwnerForUpdate("ses_1", "usr_1")).thenReturn(session);
        when(runMapper.lockActiveLeaseOwner(any(), any(), anyLong()))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(runMapper.updateUsageIfOwner(any(), any(), anyLong(), any(), any())).thenReturn(1);
    }

    private RunExecutor buildExecutorWithSnapshotStore(RunContextSnapshotStore snapshotStore) {
        AthenaProperties props = new AthenaProperties();
        props.getWorkers().getRun().setCancelPollSeconds(0.25);
        props.getWorkers().getRun().setToolConcurrency(4);
        ExecutionMessageWriter execWriter =
                new ExecutionMessageWriter(
                        executionMessageMapper, TestTransactionTemplates.passthrough());
        Clock fixedClock = Clock.fixed(now, ZoneOffset.UTC);
        com.athena.memory.service.MemoryService memSvc =
                mock(com.athena.memory.service.MemoryService.class);
        when(memSvc.buildMemoryPromptSections(any(), any(), any(), any()))
                .thenReturn(com.athena.memory.service.MemoryService.MemoryPromptSections.empty());
        RunContextAssembler cachedAssembler =
                new RunContextAssembler(
                        projectMapper,
                        conversationMessageMapper,
                        executionMessageMapper,
                        runToolCallMapper,
                        summaryMapper,
                        systemPromptVersionMapper,
                        preferenceService,
                        modelProfileService,
                        new TokenCounter(),
                        llmClient,
                        fixedClock,
                        mock(com.athena.org.mapper.UserMapper.class),
                        mock(com.athena.org.service.OrgService.class),
                        mock(com.athena.skill.service.SkillService.class),
                        memSvc,
                        snapshotStore);
        ToolRoundCoordinator toolRoundCoordinator =
                new ToolRoundCoordinator(
                        runMapper,
                        runToolCallMapper,
                        execWriter,
                        toolBridge,
                        eventPublisher,
                        coordinator,
                        cachedAssembler,
                        snapshotStore,
                        fixedClock,
                        props,
                        TestTransactionTemplates.passthrough());
        return new RunExecutor(
                runMapper,
                runToolCallMapper,
                sessionMapper,
                conversationMessageMapper,
                execWriter,
                modelProfileService,
                llmClient,
                toolBridge,
                toolRoundCoordinator,
                eventPublisher,
                autoTitleService,
                fixedClock,
                props,
                coordinator,
                cachedAssembler,
                reasoningService,
                TestTransactionTemplates.passthrough());
    }

    private RunExecutor buildExecutorWithToolConcurrency(int toolConcurrency) {
        AthenaProperties props = new AthenaProperties();
        props.getWorkers().getRun().setCancelPollSeconds(0.25);
        props.getWorkers().getRun().setToolConcurrency(toolConcurrency);
        ExecutionMessageWriter execWriter =
                new ExecutionMessageWriter(
                        executionMessageMapper, TestTransactionTemplates.passthrough());
        Clock fixedClock = Clock.fixed(now, ZoneOffset.UTC);
        ToolRoundCoordinator toolRoundCoordinator =
                new ToolRoundCoordinator(
                        runMapper,
                        runToolCallMapper,
                        execWriter,
                        toolBridge,
                        eventPublisher,
                        coordinator,
                        contextAssembler,
                        fixedClock,
                        props,
                        TestTransactionTemplates.passthrough());
        return new RunExecutor(
                runMapper,
                runToolCallMapper,
                sessionMapper,
                conversationMessageMapper,
                execWriter,
                modelProfileService,
                llmClient,
                toolBridge,
                toolRoundCoordinator,
                eventPublisher,
                autoTitleService,
                fixedClock,
                props,
                coordinator,
                contextAssembler,
                reasoningService,
                TestTransactionTemplates.passthrough());
    }


    private static PreparedToolCall preparedOk(String toolId, String toolKind, boolean requiresApproval) {
        return preparedOk(toolId, toolKind, requiresApproval, null);
    }

    private static PreparedToolCall preparedOk(
            String toolId,
            String toolKind,
            boolean requiresApproval,
            Map<String, Object> safeSkillProjection) {
        return PreparedToolCall.ready(
                toolId,
                toolId,
                toolKind,
                requiresApproval,
                false,
                ToolInterceptTarget.BUILTIN,
                Map.of(),
                safeSkillProjection,
                (ctx, timeout) -> null);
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
        run.setModelProfileId("llmprof_1");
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
        approvedCall.setProtocolToolCallId("call_abc");
        approvedCall.setFunctionName("kb_search");
        approvedCall.setCallMessageId("emsg_call");
        approvedCall.setStatus(RunToolCallStatus.APPROVED);
        when(runToolCallMapper.selectApprovedCalls("run_1")).thenReturn(List.of(approvedCall));

        List<MessagePart> callParts =
                List.of(
                        MessagePart.toolCalls(
                                List.of(
                                        OpenAiToolCall.function(
                                                "call_abc",
                                                "kb_search",
                                                "{\"query\":\"athena\"}"))));

        ExecutionMessageEntity callMsg = new ExecutionMessageEntity();
        callMsg.setId("emsg_call");
        callMsg.setRunId("run_1");
        callMsg.setSequence(2L);
        callMsg.setRole(ExecutionMessageRole.ASSISTANT);
        callMsg.setParts(callParts);
        when(executionMessageMapper.selectById("emsg_call")).thenReturn(callMsg);

        when(toolBridge.executeToolCall(any(), any()))
                .thenReturn(
                        ToolExecutionResult.ok(
                                "检索到 3 条结果", Map.of("status", "completed", "truncated", false)));

        // 2. 模拟历史 conversation_messages 与 execution_messages 查询
        ConversationMessageEntity userMsg = new ConversationMessageEntity();
        userMsg.setId("msg_1");
        userMsg.setRole(ConversationMessageRole.USER);
        userMsg.setSequence(1L);
        userMsg.setParts(MessagePart.textParts("帮我查一下 Athena"));
        when(conversationMessageMapper.selectList(any())).thenReturn(List.of(userMsg));

        ExecutionMessageEntity toolResultMsg = new ExecutionMessageEntity();
        toolResultMsg.setId("emsg_res");
        toolResultMsg.setRunId("run_1");
        toolResultMsg.setSequence(3L);
        toolResultMsg.setRole(ExecutionMessageRole.TOOL);
        toolResultMsg.setProtocolToolCallId("call_abc");
        toolResultMsg.setParts(MessagePart.textParts("检索到 3 条结果"));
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

        RunExecutor serialExecutor = buildExecutorWithToolConcurrency(1);
        serialExecutor.execute(run);

        // 验证真实 argumentsJson 被传递给 toolBridge
        ArgumentCaptor<ToolExecutionContext> toolCtxCaptor =
                ArgumentCaptor.forClass(ToolExecutionContext.class);
        verify(toolBridge).executeToolCall(any(), toolCtxCaptor.capture());
        assertEquals("{\"query\":\"athena\"}", toolCtxCaptor.getValue().argumentsJson());
        assertEquals("call_abc", toolCtxCaptor.getValue().protocolToolCallId());
        assertEquals("rtc_1", toolCtxCaptor.getValue().toolCallRecordId());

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

        verify(eventPublisher).publish(eq("run_1"), eq("ses_1"), eq(RunEventType.RUN_COMPLETED), any());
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

        RunExecutor serialExecutor = buildExecutorWithToolConcurrency(1);
        serialExecutor.execute(run);

        verify(llmClient, never()).stream(any(), any(), any(), any(), any());
        verify(runMapper, never()).markCompletedIfOwner(any(), any(), anyLong(), any(), any(), any());
        verify(runMapper, never()).updateById(any(RunEntity.class));
        verify(eventPublisher, never()).publish(eq("run_1"), eq("ses_1"), eq(RunEventType.RUN_COMPLETED), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void streamRegistrationControlsDeltasAndKeepsTheExecutionEpoch(boolean streamAllowed) {
        RunEntity run = sampleRun();
        if (streamAllowed) {
            when(eventPublisher.publishEphemeral(eq("run_1"), eq(2L), eq(1), anyLong(), any(), any()))
                    .thenReturn(true);
        }
        when(runMapper.selectStatusById("run_1")).thenReturn(RunModels.STATUS_RUNNING);
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenAnswer(invocation -> {
                    StreamListener listener = invocation.getArgument(2);
                    listener.onContentDelta("正文");
                    listener.onReasoningDelta("推理");
                    return new StreamResult("正文", "推理", List.of(), "stop", new UsageInfo(5, 5, 10));
                });

        executor.execute(run, streamAllowed);

        verify(llmClient).stream(any(), any(), any(), any(), any());
        if (streamAllowed) {
            verify(eventPublisher)
                    .publishEphemeral("run_1", 2L, 1, 1L, "text_delta", "正文");
            verify(eventPublisher)
                    .publishEphemeral("run_1", 2L, 1, 2L, "reasoning_delta", "推理");
        } else {
            verify(eventPublisher, never())
                    .publishEphemeral(any(), anyLong(), anyInt(), anyLong(), any(), any());
        }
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

        RunExecutor serialExecutor = buildExecutorWithToolConcurrency(1);
        serialExecutor.execute(run);

        assertNotNull(run);
        verify(eventPublisher, never()).publish(eq("run_1"), eq("ses_1"), eq(RunEventType.RUN_COMPLETED), any());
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

        when(runMapper.markWaitingForApprovalIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);

        when(toolBridge.prepareToolCall(eq(RunEntityToolRunResolver.from(run)), any()))
                .thenReturn(
                        preparedOk(
                                "mcp_tool_99", "mcp", true, Map.of("can_approve", true)));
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

        RunExecutor serialExecutor = buildExecutorWithToolConcurrency(1);
        serialExecutor.execute(run);

        ArgumentCaptor<RunToolCallEntity> captor = ArgumentCaptor.forClass(RunToolCallEntity.class);
        verify(runToolCallMapper).insert(captor.capture());
        RunToolCallEntity saved = captor.getValue();
        assertEquals("mcp_tool_99", saved.getToolId());
        assertEquals(ToolKind.MCP, saved.getToolKind());
        assertEquals(RunToolCallStatus.PENDING_APPROVAL, saved.getStatus());
        assertEquals(Map.of("can_approve", true), saved.getSafeSkillProjection());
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

        RunExecutor serialExecutor = buildExecutorWithToolConcurrency(1);
        serialExecutor.execute(run);

        verify(runMapper).markCancelledIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any());
        verify(runMapper, never()).markFailedIfOwner(any(), any(), anyLong(), any(), any());
        verify(eventPublisher).publish(eq("run_1"), eq("ses_1"), eq(RunEventType.RUN_CANCELLED), any());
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

        RunExecutor serialExecutor = buildExecutorWithToolConcurrency(1);
        serialExecutor.execute(run);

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
            RunExecutor serialExecutor = buildExecutorWithToolConcurrency(1);
        serialExecutor.execute(run);
            assertFalse(Thread.currentThread().isInterrupted());
            verify(runMapper).markCancelledIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any());
            verify(runMapper, never()).markFailedIfOwner(any(), any(), anyLong(), any(), any());
            verify(eventPublisher).publish(eq("run_1"), eq("ses_1"), eq(RunEventType.RUN_CANCELLED), any());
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
            msg.setRole(seq % 2 == 1 ? ConversationMessageRole.USER : ConversationMessageRole.ASSISTANT);
            msg.setSequence(seq);
            msg.setParts(MessagePart.textParts("这是一段用于触发压缩的历史文本消息 " + seq));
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
            RunExecutor serialExecutor = buildExecutorWithToolConcurrency(1);
        serialExecutor.execute(run);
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

        when(toolBridge.prepareToolCall(eq(RunEntityToolRunResolver.from(run)), any()))
                .thenReturn(
                        PreparedToolCall.failed(
                                "mcp_tool_99",
                                "mcp",
                                true,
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

        RunExecutor serialExecutor = buildExecutorWithToolConcurrency(1);
        serialExecutor.execute(run);

        // 不得进入 pending_approval 或调用实际工具执行
        verify(runMapper, never()).markWaitingForApprovalIfOwner(any(), any(), anyLong(), any());
        verify(toolBridge, never()).executePreparedToolCall(any(), any());
        verify(eventPublisher, never())
                .publish(eq("run_1"), eq("ses_1"), eq(RunEventType.RUN_WAITING_FOR_APPROVAL), any());

        ArgumentCaptor<RunToolCallEntity> callCaptor =
                ArgumentCaptor.forClass(RunToolCallEntity.class);
        verify(runToolCallMapper).insert(callCaptor.capture());
        RunToolCallEntity saved = callCaptor.getValue();
        assertEquals(RunToolCallStatus.FAILED, saved.getStatus());
        assertEquals("tool_arguments_invalid", saved.getErrorCode());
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
        verify(eventPublisher).publish(eq("run_1"), eq("ses_1"), eq(RunEventType.RUN_COMPLETED), any());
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

        when(toolBridge.prepareToolCall(
                        eq(RunEntityToolRunResolver.from(run)),
                        eq(
                                new ToolExecutionContext(
                                        "run_1",
                                        "ses_1",
                                        "usr_1",
                                        "tc_bad",
                                        "crm__create_ticket",
                                        "{}", null, ToolOptions.DEFAULT))))
                .thenReturn(
                        PreparedToolCall.failed(
                                "mcp_tool_99",
                                "mcp",
                                true,
                                ToolExecutionResult.error(
                                        "tool_arguments_invalid", "缺少必填参数 \"title\"")));
        when(toolBridge.prepareToolCall(
                        eq(RunEntityToolRunResolver.from(run)),
                        eq(
                                new ToolExecutionContext(
                                        "run_1",
                                        "ses_1",
                                        "usr_1",
                                        "tc_good",
                                        "crm__create_ticket",
                                        "{\"title\":\"网络故障\"}", null, ToolOptions.DEFAULT))))
                .thenReturn(preparedOk("mcp_tool_99", "mcp", true));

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

        RunExecutor serialExecutor = buildExecutorWithToolConcurrency(1);
        serialExecutor.execute(run);

        ArgumentCaptor<RunToolCallEntity> callCaptor =
                ArgumentCaptor.forClass(RunToolCallEntity.class);
        verify(runToolCallMapper, org.mockito.Mockito.times(2)).insert(callCaptor.capture());
        List<RunToolCallEntity> savedCalls = callCaptor.getAllValues();
        assertEquals("tc_bad", savedCalls.get(0).getProtocolToolCallId());
        assertEquals(RunToolCallStatus.FAILED, savedCalls.get(0).getStatus());
        assertEquals("tool_arguments_invalid", savedCalls.get(0).getErrorCode());

        assertEquals("tc_good", savedCalls.get(1).getProtocolToolCallId());
        assertEquals(RunToolCallStatus.PENDING_APPROVAL, savedCalls.get(1).getStatus());

        // 验证为失败的 tc_bad 写入了 role=tool 消息
        ArgumentCaptor<ExecutionMessageEntity> msgCaptor =
                ArgumentCaptor.forClass(ExecutionMessageEntity.class);
        verify(executionMessageMapper, org.mockito.Mockito.times(2)).insert(msgCaptor.capture());
        assertTrue(
                msgCaptor.getAllValues().stream()
                        .anyMatch(
                                m ->
                                        ExecutionMessageRole.TOOL == m.getRole()
                                                && "tc_bad".equals(m.getProtocolToolCallId())));

        verify(runMapper).markWaitingForApprovalIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any());
        verify(eventPublisher)
                .publish(eq("run_1"), eq("ses_1"), eq(RunEventType.RUN_WAITING_FOR_APPROVAL), any());
    }

    @Test
    void skipsRemainingToolsInRoundAndMarksCancelledWhenCancelledBetweenTools() {
        RunEntity run = sampleRun();
        AtomicBoolean cancelled = new AtomicBoolean(false);
        when(runMapper.selectStatusById("run_1"))
                .thenAnswer(
                        inv ->
                                cancelled.get()
                                        ? RunModels.STATUS_CANCELLING
                                        : RunModels.STATUS_RUNNING);
        when(runToolCallMapper.selectApprovedCalls("run_1")).thenReturn(List.of());
        when(conversationMessageMapper.selectList(any())).thenReturn(List.of());
        when(executionMessageMapper.selectList(any())).thenReturn(List.of());
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(runMapper.markCancelledIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);

        when(toolBridge.prepareToolCall(eq(RunEntityToolRunResolver.from(run)), any()))
                .thenReturn(preparedOk("builtin_knowledge_search", "builtin", false));
        when(toolBridge.executePreparedToolCall(any(), any()))
                .thenAnswer(
                        inv -> {
                            cancelled.set(true);
                            return ToolExecutionResult.ok(
                                    "命中1", Map.of("status", "ok", "truncated", false));
                        });

        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenReturn(
                        new StreamResult(
                                "",
                                "",
                                List.of(
                                        new OpenAiStreamingClient.MergedToolCall(
                                                "tc_1", "knowledge_search", "{\"query\":\"q1\"}"),
                                        new OpenAiStreamingClient.MergedToolCall(
                                                "tc_2", "knowledge_search", "{\"query\":\"q2\"}")),
                                "tool_calls",
                                new UsageInfo(10, 5, 15)));

        RunExecutor serialExecutor = buildExecutorWithToolConcurrency(1);
        serialExecutor.execute(run);

        ArgumentCaptor<ToolExecutionContext> ctxCaptor =
                ArgumentCaptor.forClass(ToolExecutionContext.class);
        verify(toolBridge, org.mockito.Mockito.times(1)).executePreparedToolCall(any(), ctxCaptor.capture());
        assertEquals("tc_1", ctxCaptor.getValue().protocolToolCallId());
        verify(llmClient, org.mockito.Mockito.times(1))
                .stream(any(), any(), any(), any(), any());
        verify(runMapper).markCancelledIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any());
        verify(eventPublisher).publish(eq("run_1"), eq("ses_1"), eq(RunEventType.RUN_CANCELLED), any());
    }

    @Test
    void stopsApprovedToolLoopWhenCancelledMidway() {
        RunEntity run = sampleRun();
        AtomicBoolean cancelled = new AtomicBoolean(false);
        when(runMapper.selectStatusById("run_1"))
                .thenAnswer(
                        inv ->
                                cancelled.get()
                                        ? RunModels.STATUS_CANCELLING
                                        : RunModels.STATUS_RUNNING);

        RunToolCallEntity call1 = new RunToolCallEntity();
        call1.setId("rtc_1");
        call1.setRunId("run_1");
        call1.setSessionId("ses_1");
        call1.setProtocolToolCallId("call_1");
        call1.setFunctionName("crm__step1");
        call1.setStatus(RunToolCallStatus.APPROVED);

        RunToolCallEntity call2 = new RunToolCallEntity();
        call2.setId("rtc_2");
        call2.setRunId("run_1");
        call2.setSessionId("ses_1");
        call2.setProtocolToolCallId("call_2");
        call2.setFunctionName("crm__step2");
        call2.setStatus(RunToolCallStatus.APPROVED);

        when(runToolCallMapper.selectApprovedCalls("run_1")).thenReturn(List.of(call1, call2));
        when(toolBridge.executeToolCall(any(), any()))
                .thenAnswer(
                        inv -> {
                            cancelled.set(true);
                            return ToolExecutionResult.ok(
                                    "done1", Map.of("status", "ok", "truncated", false));
                        });
        when(runMapper.markCancelledIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);

        RunExecutor serialExecutor = buildExecutorWithToolConcurrency(1);
        serialExecutor.execute(run);

        ArgumentCaptor<ToolExecutionContext> ctxCaptor =
                ArgumentCaptor.forClass(ToolExecutionContext.class);
        verify(toolBridge, org.mockito.Mockito.times(1)).executeToolCall(any(), ctxCaptor.capture());
        assertTrue(
                List.of("call_1", "call_2").contains(ctxCaptor.getValue().protocolToolCallId()));
        verify(llmClient, never()).stream(any(), any(), any(), any(), any());
        verify(runMapper).markCancelledIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any());
        verify(eventPublisher).publish(eq("run_1"), eq("ses_1"), eq(RunEventType.RUN_CANCELLED), any());
    }

    private PreparedSubagentDispatch validPreparedSubagent(String slug, String task) {
        SubagentEntity sa = new SubagentEntity();
        sa.setId("sa_" + slug);
        sa.setSlug(slug);
        sa.setName("助手-" + slug);
        sa.setSystemPrompt("prompt-" + slug);
        return PreparedSubagentDispatch.ok(
                sa,
                new ModelSnapshot(
                        "llmprof_1",
                        "GPT-4o",
                        "gpt-4o",
                        "通用",
                        false,
                        1,
                        128_000,
                        TokenizerEncoding.O200K_BASE,
                        true,
                        true,
                        false,
                        4096,
                        60,
                        300,
                        4,
                        0.2),
                List.of("builtin_knowledge_search"),
                task,
                task);
    }

    @Test
    void mainRunDispatchesMultipleSubagentsAsynchronouslyAndSuspendsImmediately() {
        RunEntity run = sampleRun();
        when(runMapper.selectStatusById("run_1")).thenReturn(RunModels.STATUS_RUNNING);
        when(runToolCallMapper.selectApprovedCalls("run_1")).thenReturn(List.of());
        when(conversationMessageMapper.selectList(any())).thenReturn(List.of());
        when(executionMessageMapper.selectList(any())).thenReturn(List.of());
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);

        when(toolBridge.prepareToolCall(eq(RunEntityToolRunResolver.from(run)), any()))
                .thenReturn(
                        preparedOk(
                                "builtin_dispatch_subagents", "builtin", false));
        when(coordinator.prepareSubagentDispatch(
                        eq(run), eq("{\"subagent_slug\":\"analyst\",\"task\":\"查 2024\"}")))
                .thenReturn(validPreparedSubagent("analyst", "查 2024"));
        when(coordinator.prepareSubagentDispatch(
                        eq(run), eq("{\"subagent_slug\":\"reviewer\",\"task\":\"查 2025\"}")))
                .thenReturn(validPreparedSubagent("reviewer", "查 2025"));
        when(coordinator.dispatchSubRuns(eq(run), eq(2L), any(), any()))
                .thenReturn(
                        PreDispatchOutcome.dispatched(
                                List.of("sub_1", "sub_2"), List.of("c1", "c2"), List.of()));
        when(coordinator.suspendParentOrCollectCompleted(
                        eq(run), eq(2L), eq(List.of("c1", "c2")), eq(List.of("sub_1", "sub_2"))))
                .thenReturn(FinalizeDispatchOutcome.suspended());

        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenReturn(
                        new StreamResult(
                                "",
                                "",
                                List.of(
                                        new OpenAiStreamingClient.MergedToolCall(
                                                "c1",
                                                "dispatch_subagents",
                                                "{\"subagent_slug\":\"analyst\",\"task\":\"查 2024\"}"),
                                        new OpenAiStreamingClient.MergedToolCall(
                                                "c2",
                                                "dispatch_subagents",
                                                "{\"subagent_slug\":\"reviewer\",\"task\":\"查 2025\"}")),
                                "tool_calls",
                                new UsageInfo(10, 5, 15)));

        RunExecutor serialExecutor = buildExecutorWithToolConcurrency(1);
        serialExecutor.execute(run);

        verify(llmClient, org.mockito.Mockito.times(1))
                .stream(any(), any(), any(), any(), any());
        verify(toolBridge, never()).executePreparedToolCall(any(), any());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<PendingSubagentDispatch>> dispatchesCaptor =
                ArgumentCaptor.forClass(List.class);
        verify(coordinator)
                .dispatchSubRuns(eq(run), eq(2L), dispatchesCaptor.capture(), any());
        assertEquals(2, dispatchesCaptor.getValue().size());
        verify(coordinator)
                .suspendParentOrCollectCompleted(
                        eq(run), eq(2L), eq(List.of("c1", "c2")), eq(List.of("sub_1", "sub_2")));
        verify(runMapper, never()).markCompletedIfOwner(any(), any(), anyLong(), any(), any(), any());
    }

    @Test
    void mixedRoundWithApprovalDefersSubagentDispatchUntilApprovalResume() {
        RunEntity run = sampleRun();
        when(runMapper.selectStatusById("run_1")).thenReturn(RunModels.STATUS_RUNNING);
        when(runToolCallMapper.selectApprovedCalls("run_1")).thenReturn(List.of());
        when(conversationMessageMapper.selectList(any())).thenReturn(List.of());
        when(executionMessageMapper.selectList(any())).thenReturn(List.of());
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(runMapper.markWaitingForApprovalIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);

        when(toolBridge.prepareToolCall(
                        eq(RunEntityToolRunResolver.from(run)),
                        argThat(ctx -> ctx != null && "crm__create_ticket".equals(ctx.toolName()))))
                .thenReturn(preparedOk("mcp_1", "mcp", true));
        when(toolBridge.prepareToolCall(
                        eq(RunEntityToolRunResolver.from(run)),
                        argThat(ctx -> ctx != null && "dispatch_subagents".equals(ctx.toolName()))))
                .thenReturn(
                        preparedOk(
                                "builtin_dispatch_subagents", "builtin", false));
        when(coordinator.prepareSubagentDispatch(eq(run), any()))
                .thenReturn(validPreparedSubagent("analyst", "分析"));

        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenReturn(
                        new StreamResult(
                                "",
                                "",
                                List.of(
                                        new OpenAiStreamingClient.MergedToolCall(
                                                "c_mcp",
                                                "crm__create_ticket",
                                                "{\"title\":\"工单\"}"),
                                        new OpenAiStreamingClient.MergedToolCall(
                                                "c_sub",
                                                "dispatch_subagents",
                                                "{\"subagent_slug\":\"analyst\",\"task\":\"分析\"}")),
                                "tool_calls",
                                new UsageInfo(10, 5, 15)));

        RunExecutor serialExecutor = buildExecutorWithToolConcurrency(1);
        serialExecutor.execute(run);

        verify(coordinator, never()).dispatchSubRuns(any(), anyLong(), any(), any());
        verify(runMapper).markWaitingForApprovalIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any());
        ArgumentCaptor<RunToolCallEntity> insertedCaptor =
                ArgumentCaptor.forClass(RunToolCallEntity.class);
        verify(runToolCallMapper, org.mockito.Mockito.times(2)).insert(insertedCaptor.capture());
        verify(runToolCallMapper, never()).updateById(any(RunToolCallEntity.class));
        RunToolCallEntity deferredSub = insertedCaptor.getAllValues().get(1);
        assertEquals("c_sub", deferredSub.getProtocolToolCallId());
        assertEquals(RunToolCallStatus.APPROVED, deferredSub.getStatus());
    }

    @Test
    void subagentRunIsolatesConversationMessagesAndNotifiesTerminalOnCompletion() {
        RunEntity subRun = sampleRun();
        subRun.setId("sub_1");
        subRun.setParentRunId("run_parent");
        subRun.setParentProtocolToolCallId("call_sub_1");
        subRun.setDepth(1);
        subRun.setSubagentSlug("analyst");
        subRun.setSubagentName("分析助手");
        subRun.setSubagentSystemPrompt("你是专业分析助手");

        ExecutionMessageEntity taskMsg = new ExecutionMessageEntity();
        taskMsg.setRole(ExecutionMessageRole.USER);
        taskMsg.setParts(MessagePart.textParts("请分析利润率"));

        when(runMapper.selectStatusById("sub_1")).thenReturn(RunModels.STATUS_RUNNING);
        when(runMapper.selectStatusById("run_parent")).thenReturn(RunModels.STATUS_WAITING_FOR_SUBAGENTS);
        when(runToolCallMapper.selectApprovedCalls("sub_1")).thenReturn(List.of());
        when(executionMessageMapper.selectList(any())).thenReturn(List.of(taskMsg));
        when(runMapper.incrementLlmRequestCountIfOwner(eq("sub_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(runMapper.markCompletedIfOwner(
                        eq("sub_1"), eq("wrk_1"), eq(2L), eq(null), any(), any()))
                .thenReturn(1);

        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenAnswer(
                        inv -> {
                            StreamListener listener = inv.getArgument(2);
                            listener.onContentDelta("内部增量");
                            return new StreamResult(
                                    "利润率结论", "", List.of(), "stop", new UsageInfo(12, 6, 18));
                        });

        executor.execute(subRun);

        // 子 Run 通知开始执行 & 完成终态汇聚
        verify(coordinator).notifyParentSubagentStatusChanged(subRun, RunModels.STATUS_RUNNING);
        verify(coordinator)
                .onSubRunTerminal(subRun, RunModels.STATUS_COMPLETED, "利润率结论", null);

        // 严格隔离主会话公开消息、自动标题与 text_delta
        verify(conversationMessageMapper, never()).selectList(any());
        verify(conversationMessageMapper, never()).insert(any(ConversationMessageEntity.class));
        verify(autoTitleService, never()).scheduleAutoTitleIfEmpty(any(), any(), any(), any());
        verify(eventPublisher, never())
                .publishEphemeral(any(), anyLong(), anyInt(), anyLong(), any(), any());

        // 验证发送给子 Run LLM 的消息仅包含子系统提示词 + 子任务提示词
        ArgumentCaptor<ChatCompletionRequest> reqCaptor =
                ArgumentCaptor.forClass(ChatCompletionRequest.class);
        verify(llmClient).stream(any(), reqCaptor.capture(), any(), any(), any());
        List<ChatMessage> sent = reqCaptor.getValue().messages();
        assertEquals(2, sent.size());
        assertEquals("system", sent.get(0).role());
        assertEquals("你是专业分析助手", sent.get(0).content());
        assertEquals("user", sent.get(1).role());
        assertEquals("请分析利润率", sent.get(1).content());
    }

    @Test
    void subagentRunNotifiesParentWhenWaitingForApprovalAndCancelsImmediatelyIfParentCancelled() {
        // 1. 子 Run 需要人工审批 -> 通知父 Run waiting_for_approval
        RunEntity subRun = sampleRun();
        subRun.setId("sub_app");
        subRun.setParentRunId("run_parent");
        subRun.setParentProtocolToolCallId("call_sub_app");
        subRun.setDepth(1);
        subRun.setSubagentSystemPrompt("sys");

        when(runMapper.selectStatusById("sub_app")).thenReturn(RunModels.STATUS_RUNNING);
        when(runMapper.selectStatusById("run_parent"))
                .thenReturn(RunModels.STATUS_WAITING_FOR_SUBAGENTS);
        when(runToolCallMapper.selectApprovedCalls("sub_app")).thenReturn(List.of());
        when(executionMessageMapper.selectList(any())).thenReturn(List.of());
        when(runMapper.incrementLlmRequestCountIfOwner(eq("sub_app"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(toolBridge.prepareToolCall(eq(RunEntityToolRunResolver.from(subRun)), any()))
                .thenReturn(preparedOk("mcp_danger", "mcp", true));
        when(runMapper.markWaitingForApprovalIfOwner(eq("sub_app"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenReturn(
                        new StreamResult(
                                "",
                                "",
                                List.of(
                                        new OpenAiStreamingClient.MergedToolCall(
                                                "tc_d", "mcp_danger", "{}")),
                                "tool_calls",
                                new UsageInfo(5, 2, 7)));

        executor.execute(subRun);
        verify(coordinator)
                .notifyParentSubagentStatusChanged(subRun, RunModels.STATUS_WAITING_FOR_APPROVAL);

        // 2. 子 Run 启动时发现父 Run 已取消 -> 立刻自取消，不调 LLM
        RunEntity cancelledChild = sampleRun();
        cancelledChild.setId("sub_can");
        cancelledChild.setParentRunId("run_cancelled_parent");
        cancelledChild.setParentProtocolToolCallId("call_sub_can");
        cancelledChild.setDepth(1);
        when(runMapper.selectStatusById("sub_can")).thenReturn(RunModels.STATUS_RUNNING);
        when(runMapper.selectStatusById("run_cancelled_parent"))
                .thenReturn(RunModels.STATUS_CANCELLED);
        when(runMapper.markCancelledIfOwner(eq("sub_can"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);

        executor.execute(cancelledChild);
        verify(runMapper).markCancelledIfOwner(eq("sub_can"), eq("wrk_1"), eq(2L), any());
        verify(llmClient, org.mockito.Mockito.times(1))
                .stream(any(), any(), any(), any(), any());
    }

    @Test
    void approvalResumeDispatchesDeferredSubagentAndSuspendsParentIntoWaitingForSubagents() {
        RunEntity run = sampleRun();
        when(runMapper.selectStatusById("run_1")).thenReturn(RunModels.STATUS_RUNNING);

        RunToolCallEntity approvedMcp = new RunToolCallEntity();
        approvedMcp.setId("rtc_mcp");
        approvedMcp.setRunId("run_1");
        approvedMcp.setSessionId("ses_1");
        approvedMcp.setProtocolToolCallId("c_mcp");
        approvedMcp.setFunctionName("crm__create_ticket");
        approvedMcp.setCallMessageId("emsg_call");
        approvedMcp.setStatus(RunToolCallStatus.APPROVED);

        RunToolCallEntity approvedSub = new RunToolCallEntity();
        approvedSub.setId("rtc_sub");
        approvedSub.setRunId("run_1");
        approvedSub.setSessionId("ses_1");
        approvedSub.setProtocolToolCallId("c_sub");
        approvedSub.setToolId("builtin_dispatch_subagents");
        approvedSub.setFunctionName("dispatch_subagents");
        approvedSub.setCallMessageId("emsg_call");
        approvedSub.setStatus(RunToolCallStatus.APPROVED);

        ExecutionMessageEntity callMsg = new ExecutionMessageEntity();
        callMsg.setId("emsg_call");
        callMsg.setParts(
                List.of(
                        MessagePart.toolCalls(
                                List.of(
                                        OpenAiToolCall.function(
                                                "c_mcp",
                                                "crm__create_ticket",
                                                "{\"title\":\"工单\"}"),
                                        OpenAiToolCall.function(
                                                "c_sub",
                                                "dispatch_subagents",
                                                "{\"subagent_slug\":\"analyst\",\"task\":\"后续分析\"}")))));

        when(runToolCallMapper.selectApprovedCalls("run_1"))
                .thenReturn(List.of(approvedMcp, approvedSub));
        when(executionMessageMapper.selectById("emsg_call")).thenReturn(callMsg);
        when(toolBridge.executeToolCall(any(), any()))
                .thenReturn(ToolExecutionResult.ok("工单已创建", Map.of("status", "ok")));
        when(coordinator.prepareSubagentDispatch(eq(run), any()))
                .thenReturn(validPreparedSubagent("analyst", "后续分析"));
        when(coordinator.dispatchSubRuns(eq(run), eq(2L), any(), any()))
                .thenReturn(
                        PreDispatchOutcome.dispatched(
                                List.of("sub_1"), List.of("c_sub"), List.of()));
        when(coordinator.suspendParentOrCollectCompleted(
                        eq(run), eq(2L), eq(List.of("c_sub")), eq(List.of("sub_1"))))
                .thenReturn(FinalizeDispatchOutcome.suspended());

        RunExecutor serialExecutor = buildExecutorWithToolConcurrency(1);
        serialExecutor.execute(run);

        verify(toolBridge, org.mockito.Mockito.times(1)).executeToolCall(any(), any());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<PendingSubagentDispatch>> approvedDispatches =
                ArgumentCaptor.forClass(List.class);
        verify(coordinator)
                .dispatchSubRuns(eq(run), eq(2L), approvedDispatches.capture(), any());
        assertTrue(approvedDispatches.getValue().get(0).persistedBeforeDispatch());
        verify(coordinator)
                .suspendParentOrCollectCompleted(
                        eq(run), eq(2L), eq(List.of("c_sub")), eq(List.of("sub_1")));
        verify(llmClient, never()).stream(any(), any(), any(), any(), any());
    }

    @Test
    void resumedRunCalculatesRemainingRoundsFromUsedCountAndContinuesRoundIndex() {
        RunEntity run = sampleRun();
        run.setMaxLlmRequests(5);
        run.setLlmRequestCount(3L);

        when(runMapper.selectStatusById("run_1")).thenReturn(RunModels.STATUS_RUNNING);
        when(runToolCallMapper.selectApprovedCalls("run_1")).thenReturn(List.of());
        when(conversationMessageMapper.selectList(any())).thenReturn(List.of());
        when(executionMessageMapper.selectList(any())).thenReturn(List.of());
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(runMapper.markCompletedIfOwner(
                        eq("run_1"), eq("wrk_1"), eq(2L), any(), any(), any()))
                .thenReturn(1);
        when(toolBridge.prepareToolCall(eq(RunEntityToolRunResolver.from(run)), any()))
                .thenReturn(preparedOk("builtin_knowledge_search", "builtin", false));
        when(toolBridge.executePreparedToolCall(any(), any()))
                .thenReturn(
                        ToolExecutionResult.ok(
                                "命中结果", Map.of("status", "ok", "truncated", false)));

        StreamResult round3 =
                new StreamResult(
                        "",
                        "",
                        List.of(
                                new OpenAiStreamingClient.MergedToolCall(
                                        "tc_r3", "knowledge_search", "{\"query\":\"athena\"}")),
                        "tool_calls",
                        new UsageInfo(10, 5, 15));
        StreamResult round4 =
                new StreamResult(
                        "最终答复", "", List.of(), "stop", new UsageInfo(15, 8, 23));
        when(llmClient.stream(any(), any(), any(), any(), any())).thenReturn(round3, round4);

        RunExecutor serialExecutor = buildExecutorWithToolConcurrency(1);
        serialExecutor.execute(run);

        assertEquals(5L, run.getLlmRequestCount());
        verify(runMapper, org.mockito.Mockito.times(2))
                .incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any());
        verify(llmClient, org.mockito.Mockito.times(2))
                .stream(any(), any(), any(), any(), any());

        ArgumentCaptor<RunToolCallEntity> callCaptor =
                ArgumentCaptor.forClass(RunToolCallEntity.class);
        verify(runToolCallMapper).insert(callCaptor.capture());
        assertEquals(3L, callCaptor.getValue().getRoundNo());

        verify(runMapper)
                .markCompletedIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any(), any(), any());
        verify(eventPublisher).publish(eq("run_1"), eq("ses_1"), eq(RunEventType.RUN_COMPLETED), any());
    }

    @Test
    void resumedRunWithExhaustedRoundsFailsImmediatelyWithoutCallingLlmOrApprovedTools() {
        RunEntity run = sampleRun();
        run.setMaxLlmRequests(3);
        run.setLlmRequestCount(3L);

        RunToolCallEntity approvedCall = new RunToolCallEntity();
        approvedCall.setId("rtc_1");
        approvedCall.setRunId("run_1");
        approvedCall.setSessionId("ses_1");
        approvedCall.setProtocolToolCallId("call_1");
        approvedCall.setFunctionName("crm__step1");
        approvedCall.setStatus(RunToolCallStatus.APPROVED);

        when(runMapper.selectStatusById("run_1")).thenReturn(RunModels.STATUS_RUNNING);
        when(runToolCallMapper.selectApprovedCalls("run_1")).thenReturn(List.of(approvedCall));
        when(runMapper.markFailedIfOwner(
                        eq("run_1"),
                        eq("wrk_1"),
                        eq(2L),
                        eq(RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED),
                        any()))
                .thenReturn(1);

        RunExecutor serialExecutor = buildExecutorWithToolConcurrency(1);
        serialExecutor.execute(run);

        verify(llmClient, never()).stream(any(), any(), any(), any(), any());
        verify(toolBridge, never()).executePreparedToolCall(any(), any());
        verify(coordinator, never()).dispatchSubRuns(any(), anyLong(), any(), any());
        verify(runMapper, never()).markCompletedIfOwner(any(), any(), anyLong(), any(), any(), any());
        verify(runMapper)
                .markFailedIfOwner(
                        eq("run_1"),
                        eq("wrk_1"),
                        eq(2L),
                        eq(RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED),
                        any());
        verify(eventPublisher)
                .publish(
                        eq("run_1"),
                        eq("ses_1"),
                        eq(RunEventType.RUN_FAILED),
                        argThat(
                                payload ->
                                        RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED.equals(
                                                payload.get("error_code"))));
    }

    @Test
    void finalRemainingRoundReturningToolCallsFailsInsteadOfSuspendingOrCompletingEmpty() {
        RunEntity subRun = sampleRun();
        subRun.setId("sub_1");
        subRun.setParentRunId("run_parent");
        subRun.setParentProtocolToolCallId("call_sub_1");
        subRun.setDepth(1);
        subRun.setSubagentSlug("analyst");
        subRun.setSubagentName("分析助手");
        subRun.setSubagentSystemPrompt("sys");
        subRun.setMaxLlmRequests(3);
        subRun.setLlmRequestCount(2L);

        when(runMapper.selectStatusById("sub_1")).thenReturn(RunModels.STATUS_RUNNING);
        when(runMapper.selectStatusById("run_parent"))
                .thenReturn(RunModels.STATUS_WAITING_FOR_SUBAGENTS);
        when(runToolCallMapper.selectApprovedCalls("sub_1")).thenReturn(List.of());
        when(executionMessageMapper.selectList(any())).thenReturn(List.of());
        when(runMapper.incrementLlmRequestCountIfOwner(eq("sub_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(runMapper.markFailedIfOwner(
                        eq("sub_1"),
                        eq("wrk_1"),
                        eq(2L),
                        eq(RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED),
                        any()))
                .thenReturn(1);

        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenReturn(
                        new StreamResult(
                                "",
                                "",
                                List.of(
                                        new OpenAiStreamingClient.MergedToolCall(
                                                "tc_last",
                                                "dispatch_subagents",
                                                "{\"subagent_slug\":\"analyst\",\"task\":\"分析\"}")),
                                "tool_calls",
                                new UsageInfo(10, 5, 15)));

        executor.execute(subRun);

        assertEquals(3L, subRun.getLlmRequestCount());
        verify(llmClient, org.mockito.Mockito.times(1))
                .stream(any(), any(), any(), any(), any());
        verify(runMapper, never()).markWaitingForApprovalIfOwner(any(), any(), anyLong(), any());
        verify(coordinator, never()).dispatchSubRuns(any(), anyLong(), any(), any());
        verify(runMapper, never()).markCompletedIfOwner(any(), any(), anyLong(), any(), any(), any());
        verify(toolBridge, never()).executePreparedToolCall(any(), any());
        verify(runMapper)
                .markFailedIfOwner(
                        eq("sub_1"),
                        eq("wrk_1"),
                        eq(2L),
                        eq(RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED),
                        any());
        verify(coordinator)
                .onSubRunTerminal(
                        subRun,
                        RunModels.STATUS_FAILED,
                        null,
                        RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED);
    }

    @Test
    void mainRunExhaustedAtDefaultCapFailsImmediately() {
        RunEntity run = sampleRun();
        run.setMaxLlmRequests(null);
        run.setLlmRequestCount((long) RunModels.MAX_LLM_REQUESTS_PER_RUN);

        when(runMapper.selectStatusById("run_1")).thenReturn(RunModels.STATUS_RUNNING);
        when(runMapper.markFailedIfOwner(
                        eq("run_1"),
                        eq("wrk_1"),
                        eq(2L),
                        eq(RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED),
                        any()))
                .thenReturn(1);

        RunExecutor serialExecutor = buildExecutorWithToolConcurrency(1);
        serialExecutor.execute(run);

        verify(llmClient, never()).stream(any(), any(), any(), any(), any());
        verify(runMapper, never()).markCompletedIfOwner(any(), any(), anyLong(), any(), any(), any());
        verify(runMapper)
                .markFailedIfOwner(
                        eq("run_1"),
                        eq("wrk_1"),
                        eq(2L),
                        eq(RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED),
                        any());
    }

    @Test
    void delegatesAllPreparedSubagentDispatchesToCoordinatorWithoutPreQueryingQuota() {
        RunEntity run = sampleRun();
        when(runMapper.selectStatusById("run_1")).thenReturn(RunModels.STATUS_RUNNING);
        when(runToolCallMapper.selectApprovedCalls("run_1")).thenReturn(List.of());
        when(conversationMessageMapper.selectList(any())).thenReturn(List.of());
        when(executionMessageMapper.selectList(any())).thenReturn(List.of());
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);

        when(toolBridge.prepareToolCall(eq(RunEntityToolRunResolver.from(run)), any()))
                .thenReturn(
                        preparedOk(
                                "builtin_dispatch_subagents", "builtin", false));
        when(coordinator.prepareSubagentDispatch(eq(run), any()))
                .thenReturn(validPreparedSubagent("analyst", "子任务"));
        when(coordinator.dispatchSubRuns(eq(run), eq(2L), any(), any()))
                .thenReturn(
                        PreDispatchOutcome.dispatched(
                                List.of("sub_1", "sub_2", "sub_3", "sub_4", "sub_5"),
                                List.of("c1", "c2", "c3", "c4", "c5"),
                                List.of(
                                        new RejectedDispatchMessage(
                                                "c6",
                                                SubagentRunCoordinator.roundDispatchLimitFailure()
                                                        .outputText()))));
        when(coordinator.suspendParentOrCollectCompleted(
                        eq(run),
                        eq(2L),
                        eq(List.of("c1", "c2", "c3", "c4", "c5")),
                        eq(List.of("sub_1", "sub_2", "sub_3", "sub_4", "sub_5"))))
                .thenReturn(FinalizeDispatchOutcome.suspended());

        List<OpenAiStreamingClient.MergedToolCall> calls = new java.util.ArrayList<>();
        for (int i = 1; i <= 6; i++) {
            calls.add(
                    new OpenAiStreamingClient.MergedToolCall(
                            "c" + i,
                            "dispatch_subagents",
                            "{\"subagent_slug\":\"analyst\",\"task\":\"任务" + i + "\"}"));
        }
        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenReturn(
                        new StreamResult(
                                "", "", calls, "tool_calls", new UsageInfo(10, 5, 15)));

        RunExecutor serialExecutor = buildExecutorWithToolConcurrency(1);
        serialExecutor.execute(run);

        verify(runMapper, never()).countByParentRunId(any());
        verify(runToolCallMapper, never()).insert(any(RunToolCallEntity.class));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<PendingSubagentDispatch>> dispatchesCaptor =
                ArgumentCaptor.forClass(List.class);
        verify(coordinator)
                .dispatchSubRuns(eq(run), eq(2L), dispatchesCaptor.capture(), any());
        assertEquals(6, dispatchesCaptor.getValue().size());
        assertTrue(dispatchesCaptor.getValue().stream().noneMatch(PendingSubagentDispatch::persistedBeforeDispatch));
        verify(runMapper, never()).markCompletedIfOwner(any(), any(), anyLong(), any(), any(), any());
    }

    @Test
    void continuesNextLlmRoundWhenCoordinatorRejectsAllDispatchesForExhaustedQuota() {
        RunEntity exhaustedRun = sampleRun();
        exhaustedRun.setId("run_exhausted");
        when(runMapper.selectStatusById("run_exhausted")).thenReturn(RunModels.STATUS_RUNNING);
        when(runToolCallMapper.selectApprovedCalls("run_exhausted")).thenReturn(List.of());
        when(conversationMessageMapper.selectList(any())).thenReturn(List.of());
        when(executionMessageMapper.selectList(any())).thenReturn(List.of());
        when(runMapper.incrementLlmRequestCountIfOwner(
                        eq("run_exhausted"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(runMapper.markCompletedIfOwner(
                        eq("run_exhausted"), eq("wrk_1"), eq(2L), any(), any(), any()))
                .thenReturn(1);
        when(toolBridge.prepareToolCall(eq(RunEntityToolRunResolver.from(exhaustedRun)), any()))
                .thenReturn(
                        preparedOk(
                                "builtin_dispatch_subagents", "builtin", false));
        when(coordinator.prepareSubagentDispatch(eq(exhaustedRun), any()))
                .thenReturn(validPreparedSubagent("analyst", "超出上限任务"));
        when(coordinator.dispatchSubRuns(eq(exhaustedRun), eq(2L), any(), any()))
                .thenReturn(
                        PreDispatchOutcome.allRejectedContinue(
                                List.of(
                                        new RejectedDispatchMessage(
                                                "c_over_10",
                                                SubagentRunCoordinator.totalDispatchLimitFailure()
                                                        .outputText()))));

        StreamResult toolRound =
                new StreamResult(
                        "",
                        "",
                        List.of(
                                new OpenAiStreamingClient.MergedToolCall(
                                        "c_over_10",
                                        "dispatch_subagents",
                                        "{\"subagent_slug\":\"analyst\",\"task\":\"第11个\"}")),
                        "tool_calls",
                        new UsageInfo(10, 5, 15));
        StreamResult finalRound =
                new StreamResult(
                        "基于已有子任务结果完成整合。",
                        "",
                        List.of(),
                        "stop",
                        new UsageInfo(20, 10, 30));
        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenReturn(toolRound, finalRound);

        executor.execute(exhaustedRun);

        verify(runMapper, never()).countByParentRunId(any());
        verify(runToolCallMapper, never()).insert(any(RunToolCallEntity.class));
        verify(coordinator)
                .dispatchSubRuns(eq(exhaustedRun), eq(2L), any(), any());
        verify(coordinator, never())
                .suspendParentOrCollectCompleted(any(), anyLong(), any(), any());
        ArgumentCaptor<ChatCompletionRequest> reqCaptor =
                ArgumentCaptor.forClass(ChatCompletionRequest.class);
        verify(llmClient, org.mockito.Mockito.times(2))
                .stream(any(), reqCaptor.capture(), any(), any(), any());
        ChatCompletionRequest exhaustedNextReq = reqCaptor.getAllValues().get(1);
        assertTrue(
                exhaustedNextReq.messages().stream()
                        .anyMatch(
                                m ->
                                        "tool".equals(m.role())
                                                && "c_over_10".equals(m.toolCallId())
                                                && m.content().toString().contains("上限")));
        verify(runMapper)
                .markCompletedIfOwner(
                        eq("run_exhausted"), eq("wrk_1"), eq(2L), any(), any(), any());
        verify(eventPublisher)
                .publish(eq("run_exhausted"), eq("ses_1"), eq(RunEventType.RUN_COMPLETED), any());
    }

    @Test
    void persistsUsageBeforeSubagentSuspendAndAccumulatesAfterResume() {
        // 第 1 段：主 Run 发起子智能体委派并挂起，先持久化累计用量
        RunEntity firstRun = sampleRun();
        when(runMapper.selectStatusById("run_1")).thenReturn(RunModels.STATUS_RUNNING);
        when(runToolCallMapper.selectApprovedCalls("run_1")).thenReturn(List.of());
        when(conversationMessageMapper.selectList(any())).thenReturn(List.of());
        when(executionMessageMapper.selectList(any())).thenReturn(List.of());
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(runMapper.countByParentRunId("run_1")).thenReturn(0L);
        when(toolBridge.prepareToolCall(eq(RunEntityToolRunResolver.from(firstRun)), any()))
                .thenReturn(
                        preparedOk(
                                "builtin_dispatch_subagents", "builtin", false));
        when(coordinator.prepareSubagentDispatch(eq(firstRun), any()))
                .thenReturn(validPreparedSubagent("analyst", "查财报"));
        when(coordinator.dispatchSubRuns(eq(firstRun), eq(2L), any(), any()))
                .thenReturn(
                        PreDispatchOutcome.dispatched(
                                List.of("sub_1"), List.of("c_sub"), List.of()));
        when(coordinator.suspendParentOrCollectCompleted(
                        eq(firstRun), eq(2L), eq(List.of("c_sub")), eq(List.of("sub_1"))))
                .thenReturn(FinalizeDispatchOutcome.suspended());
        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenReturn(
                        new StreamResult(
                                "",
                                "",
                                List.of(
                                        new OpenAiStreamingClient.MergedToolCall(
                                                "c_sub",
                                                "dispatch_subagents",
                                                "{\"subagent_slug\":\"analyst\",\"task\":\"查财报\"}")),
                                "tool_calls",
                                new UsageInfo(100, 40, 140)));

        executor.execute(firstRun);

        ArgumentCaptor<RunUsage> checkpointCaptor = ArgumentCaptor.forClass(RunUsage.class);
        verify(runMapper)
                .updateUsageIfOwner(
                        eq("run_1"), eq("wrk_1"), eq(2L), checkpointCaptor.capture(), any());
        RunUsage persistedUsage = checkpointCaptor.getValue();
        assertEquals(100L, persistedUsage.inputTokens());
        assertEquals(40L, persistedUsage.outputTokens());
        assertEquals(140L, persistedUsage.totalTokens());
        assertEquals(true, persistedUsage.complete());

        // 第 2 段：子智能体全部结束后恢复主 Run，携带 DB 中已持久化的 usage 与 llmRequestCount 继续累加
        RunEntity resumedRun = sampleRun();
        resumedRun.setExecutionEpoch(3L);
        resumedRun.setLlmRequestCount(1L);
        resumedRun.setUsage(persistedUsage);
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(3L), any()))
                .thenReturn(1);
        when(runMapper.markCompletedIfOwner(
                        eq("run_1"), eq("wrk_1"), eq(3L), any(), any(), any()))
                .thenReturn(1);
        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenReturn(
                        new StreamResult(
                                "最终汇总完成。",
                                "",
                                List.of(),
                                "stop",
                                new UsageInfo(200, 60, 260)));

        executor.execute(resumedRun);

        ArgumentCaptor<RunUsage> finalUsageCaptor = ArgumentCaptor.forClass(RunUsage.class);
        verify(runMapper)
                .markCompletedIfOwner(
                        eq("run_1"),
                        eq("wrk_1"),
                        eq(3L),
                        any(),
                        finalUsageCaptor.capture(),
                        any());
        RunUsage finalUsage = finalUsageCaptor.getValue();
        assertEquals(300L, finalUsage.inputTokens());
        assertEquals(100L, finalUsage.outputTokens());
        assertEquals(400L, finalUsage.totalTokens());
        assertEquals(true, finalUsage.complete());
    }

    @Test
    void preservesIncompleteFlagAcrossSubagentSuspendWhenFirstSegmentMissingUsage() {
        // 第 1 段缺失 usage 后挂起，恢复后即使第 2 段返回完整 usage，最终 complete 仍必须为 false
        RunEntity firstRun = sampleRun();
        when(runMapper.selectStatusById("run_1")).thenReturn(RunModels.STATUS_RUNNING);
        when(runToolCallMapper.selectApprovedCalls("run_1")).thenReturn(List.of());
        when(conversationMessageMapper.selectList(any())).thenReturn(List.of());
        when(executionMessageMapper.selectList(any())).thenReturn(List.of());
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(runMapper.countByParentRunId("run_1")).thenReturn(0L);
        when(toolBridge.prepareToolCall(eq(RunEntityToolRunResolver.from(firstRun)), any()))
                .thenReturn(
                        preparedOk(
                                "builtin_dispatch_subagents", "builtin", false));
        when(coordinator.prepareSubagentDispatch(eq(firstRun), any()))
                .thenReturn(validPreparedSubagent("analyst", "查财报"));
        when(coordinator.dispatchSubRuns(eq(firstRun), eq(2L), any(), any()))
                .thenReturn(
                        PreDispatchOutcome.dispatched(
                                List.of("sub_1"), List.of("c_sub"), List.of()));
        when(coordinator.suspendParentOrCollectCompleted(
                        eq(firstRun), eq(2L), eq(List.of("c_sub")), eq(List.of("sub_1"))))
                .thenReturn(FinalizeDispatchOutcome.suspended());
        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenReturn(
                        new StreamResult(
                                "",
                                "",
                                List.of(
                                        new OpenAiStreamingClient.MergedToolCall(
                                                "c_sub",
                                                "dispatch_subagents",
                                                "{\"subagent_slug\":\"analyst\",\"task\":\"查财报\"}")),
                                "tool_calls",
                                new UsageInfo(null, null, null)));

        executor.execute(firstRun);

        ArgumentCaptor<RunUsage> checkpointCaptor = ArgumentCaptor.forClass(RunUsage.class);
        verify(runMapper)
                .updateUsageIfOwner(
                        eq("run_1"), eq("wrk_1"), eq(2L), checkpointCaptor.capture(), any());
        RunUsage persistedUsage = checkpointCaptor.getValue();
        assertEquals(0L, persistedUsage.inputTokens());
        assertEquals(0L, persistedUsage.outputTokens());
        assertEquals(0L, persistedUsage.totalTokens());
        assertEquals(false, persistedUsage.complete());

        RunEntity resumedRun = sampleRun();
        resumedRun.setExecutionEpoch(3L);
        resumedRun.setLlmRequestCount(1L);
        resumedRun.setUsage(persistedUsage);
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(3L), any()))
                .thenReturn(1);
        when(runMapper.markCompletedIfOwner(
                        eq("run_1"), eq("wrk_1"), eq(3L), any(), any(), any()))
                .thenReturn(1);
        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenReturn(
                        new StreamResult(
                                "第二段回复",
                                "",
                                List.of(),
                                "stop",
                                new UsageInfo(200, 60, 260)));

        executor.execute(resumedRun);

        ArgumentCaptor<RunUsage> finalUsageCaptor = ArgumentCaptor.forClass(RunUsage.class);
        verify(runMapper)
                .markCompletedIfOwner(
                        eq("run_1"),
                        eq("wrk_1"),
                        eq(3L),
                        any(),
                        finalUsageCaptor.capture(),
                        any());
        RunUsage finalUsage = finalUsageCaptor.getValue();
        assertEquals(200L, finalUsage.inputTokens());
        assertEquals(60L, finalUsage.outputTokens());
        assertEquals(260L, finalUsage.totalTokens());
        assertEquals(false, finalUsage.complete());
    }

    @Test
    void preservesUsageAcrossApprovalSuspendAndDeferredSubagentSuspendAndFinalResume() {
        // 第 1 段：混合审批 + 委派挂起（waiting_for_approval），持久化首段用量
        RunEntity stage1 = sampleRun();
        when(runMapper.selectStatusById("run_1")).thenReturn(RunModels.STATUS_RUNNING);
        when(runToolCallMapper.selectApprovedCalls("run_1")).thenReturn(List.of());
        when(conversationMessageMapper.selectList(any())).thenReturn(List.of());
        when(executionMessageMapper.selectList(any())).thenReturn(List.of());
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(runMapper.markWaitingForApprovalIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(toolBridge.prepareToolCall(
                        eq(RunEntityToolRunResolver.from(stage1)),
                        argThat(ctx -> ctx != null && "crm__create_ticket".equals(ctx.toolName()))))
                .thenReturn(preparedOk("mcp_1", "mcp", true));
        when(toolBridge.prepareToolCall(
                        eq(RunEntityToolRunResolver.from(stage1)),
                        argThat(ctx -> ctx != null && "dispatch_subagents".equals(ctx.toolName()))))
                .thenReturn(
                        preparedOk(
                                "builtin_dispatch_subagents", "builtin", false));
        when(coordinator.prepareSubagentDispatch(eq(stage1), any()))
                .thenReturn(validPreparedSubagent("analyst", "后续分析"));
        when(reasoningService.saveRound("run_1", "wrk_1", 2L, 1, "首轮思考")).thenReturn(true);
        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenReturn(
                        new StreamResult(
                                "",
                                "首轮思考",
                                List.of(
                                        new OpenAiStreamingClient.MergedToolCall(
                                                "c_mcp",
                                                "crm__create_ticket",
                                                "{\"title\":\"工单\"}"),
                                        new OpenAiStreamingClient.MergedToolCall(
                                                "c_sub",
                                                "dispatch_subagents",
                                                "{\"subagent_slug\":\"analyst\",\"task\":\"后续分析\"}")),
                                "tool_calls",
                                new UsageInfo(100, 50, 150)));

        executor.execute(stage1);

        var executionOrder = org.mockito.Mockito.inOrder(reasoningService, runMapper);
        executionOrder.verify(reasoningService).saveRound("run_1", "wrk_1", 2L, 1, "首轮思考");
        executionOrder.verify(runMapper)
                .markWaitingForApprovalIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any());

        ArgumentCaptor<RunUsage> stage1Captor = ArgumentCaptor.forClass(RunUsage.class);
        verify(runMapper)
                .updateUsageIfOwner(
                        eq("run_1"), eq("wrk_1"), eq(2L), stage1Captor.capture(), any());
        RunUsage persistedUsage = stage1Captor.getValue();
        assertEquals(100L, persistedUsage.inputTokens());
        assertEquals(50L, persistedUsage.outputTokens());
        assertEquals(150L, persistedUsage.totalTokens());
        assertEquals(true, persistedUsage.complete());

        // 第 2 段：审批恢复后直接派发延迟子智能体并进入 waiting_for_subagents（本段未调 LLM，绝不能覆写已有 usage）
        RunEntity stage2 = sampleRun();
        stage2.setExecutionEpoch(3L);
        stage2.setLlmRequestCount(1L);
        stage2.setUsage(persistedUsage);

        RunToolCallEntity approvedMcp = new RunToolCallEntity();
        approvedMcp.setId("rtc_mcp");
        approvedMcp.setRunId("run_1");
        approvedMcp.setSessionId("ses_1");
        approvedMcp.setProtocolToolCallId("c_mcp");
        approvedMcp.setFunctionName("crm__create_ticket");
        approvedMcp.setCallMessageId("emsg_call");
        approvedMcp.setStatus(RunToolCallStatus.APPROVED);

        RunToolCallEntity approvedSub = new RunToolCallEntity();
        approvedSub.setId("rtc_sub");
        approvedSub.setRunId("run_1");
        approvedSub.setSessionId("ses_1");
        approvedSub.setProtocolToolCallId("c_sub");
        approvedSub.setToolId("builtin_dispatch_subagents");
        approvedSub.setFunctionName("dispatch_subagents");
        approvedSub.setCallMessageId("emsg_call");
        approvedSub.setStatus(RunToolCallStatus.APPROVED);

        ExecutionMessageEntity callMsg = new ExecutionMessageEntity();
        callMsg.setId("emsg_call");
        callMsg.setParts(
                List.of(
                        MessagePart.toolCalls(
                                List.of(
                                        OpenAiToolCall.function(
                                                "c_mcp",
                                                "crm__create_ticket",
                                                "{\"title\":\"工单\"}"),
                                        OpenAiToolCall.function(
                                                "c_sub",
                                                "dispatch_subagents",
                                                "{\"subagent_slug\":\"analyst\",\"task\":\"后续分析\"}")))));

        when(runToolCallMapper.selectApprovedCalls("run_1"))
                .thenReturn(List.of(approvedMcp, approvedSub));
        when(executionMessageMapper.selectById("emsg_call")).thenReturn(callMsg);
        when(toolBridge.executeToolCall(any(), any()))
                .thenReturn(ToolExecutionResult.ok("工单已创建", Map.of("status", "ok")));
        when(coordinator.prepareSubagentDispatch(eq(stage2), any()))
                .thenReturn(validPreparedSubagent("analyst", "后续分析"));
        when(coordinator.dispatchSubRuns(eq(stage2), eq(3L), any(), any()))
                .thenReturn(
                        PreDispatchOutcome.dispatched(
                                List.of("sub_1"), List.of("c_sub"), List.of()));
        when(coordinator.suspendParentOrCollectCompleted(
                        eq(stage2), eq(3L), eq(List.of("c_sub")), eq(List.of("sub_1"))))
                .thenReturn(FinalizeDispatchOutcome.suspended());

        executor.execute(stage2);

        verify(runMapper, never())
                .updateUsageIfOwner(eq("run_1"), eq("wrk_1"), eq(3L), any(), any());

        // 第 3 段：子智能体完成后恢复主 Run 生成最终答复，累加首段与末段总用量
        RunEntity stage3 = sampleRun();
        stage3.setExecutionEpoch(4L);
        stage3.setLlmRequestCount(1L);
        stage3.setUsage(persistedUsage);
        when(runToolCallMapper.selectApprovedCalls("run_1")).thenReturn(List.of());
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(4L), any()))
                .thenReturn(1);
        when(runMapper.markCompletedIfOwner(
                        eq("run_1"), eq("wrk_1"), eq(4L), any(), any(), any()))
                .thenReturn(1);
        when(reasoningService.saveRound("run_1", "wrk_1", 4L, 2, "末轮思考")).thenReturn(true);
        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenReturn(
                        new StreamResult(
                                "全部完成", "末轮思考", List.of(), "stop", new UsageInfo(80, 20, 100)));

        executor.execute(stage3);

        executionOrder.verify(reasoningService).saveRound("run_1", "wrk_1", 4L, 2, "末轮思考");
        executionOrder.verify(runMapper)
                .markCompletedIfOwner(eq("run_1"), eq("wrk_1"), eq(4L), any(), any(), any());

        ArgumentCaptor<RunUsage> finalCaptor = ArgumentCaptor.forClass(RunUsage.class);
        verify(runMapper)
                .markCompletedIfOwner(
                        eq("run_1"), eq("wrk_1"), eq(4L), any(), finalCaptor.capture(), any());
        RunUsage finalUsage = finalCaptor.getValue();
        assertEquals(180L, finalUsage.inputTokens());
        assertEquals(70L, finalUsage.outputTokens());
        assertEquals(250L, finalUsage.totalTokens());
        assertEquals(true, finalUsage.complete());
    }

    @Test
    void flushesIncompleteUsageWhenSecondRoundFailsMidStream() {
        RunEntity run = sampleRun();
        when(runMapper.selectStatusById("run_1")).thenReturn(RunModels.STATUS_RUNNING);
        when(runToolCallMapper.selectApprovedCalls("run_1")).thenReturn(List.of());
        when(conversationMessageMapper.selectList(any())).thenReturn(List.of());
        when(executionMessageMapper.selectList(any())).thenReturn(List.of());
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(runMapper.markFailedIfOwner(
                        eq("run_1"), eq("wrk_1"), eq(2L), eq("llm_timeout"), any()))
                .thenReturn(1);
        when(toolBridge.prepareToolCall(eq(RunEntityToolRunResolver.from(run)), any()))
                .thenReturn(preparedOk("builtin_knowledge_search", "builtin", false));
        when(toolBridge.executePreparedToolCall(any(), any()))
                .thenReturn(
                        ToolExecutionResult.ok(
                                "命中结果", Map.of("status", "ok", "truncated", false)));

        StreamResult round1 =
                new StreamResult(
                        "",
                        "",
                        List.of(
                                new OpenAiStreamingClient.MergedToolCall(
                                        "tc_1", "knowledge_search", "{\"query\":\"athena\"}")),
                        "tool_calls",
                        new UsageInfo(100, 40, 140));
        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenReturn(round1)
                .thenThrow(new LlmClientException("llm_timeout", "stream timeout"));

        RunExecutor serialExecutor = buildExecutorWithToolConcurrency(1);
        serialExecutor.execute(run);

        ArgumentCaptor<RunUsage> usageCaptor = ArgumentCaptor.forClass(RunUsage.class);
        org.mockito.InOrder inOrder = org.mockito.Mockito.inOrder(runMapper);
        inOrder.verify(runMapper, org.mockito.Mockito.times(2))
                .updateUsageIfOwner(
                        eq("run_1"), eq("wrk_1"), eq(2L), usageCaptor.capture(), any());
        inOrder.verify(runMapper)
                .markFailedIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), eq("llm_timeout"), any());

        RunUsage firstFlush = usageCaptor.getAllValues().get(0);
        assertEquals(100L, firstFlush.inputTokens());
        assertEquals(40L, firstFlush.outputTokens());
        assertEquals(140L, firstFlush.totalTokens());
        assertEquals(true, firstFlush.complete());

        RunUsage failureFlush = usageCaptor.getAllValues().get(1);
        assertEquals(100L, failureFlush.inputTokens());
        assertEquals(40L, failureFlush.outputTokens());
        assertEquals(140L, failureFlush.totalTokens());
        assertEquals(false, failureFlush.complete());
    }

    @Test
    void abortsToolExecutionAndSuspendWhenUpdateUsageIfOwnerDetectsLeaseLoss() {
        RunEntity run = sampleRun();
        when(runMapper.selectStatusById("run_1")).thenReturn(RunModels.STATUS_RUNNING);
        when(runToolCallMapper.selectApprovedCalls("run_1")).thenReturn(List.of());
        when(conversationMessageMapper.selectList(any())).thenReturn(List.of());
        when(executionMessageMapper.selectList(any())).thenReturn(List.of());
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(runMapper.updateUsageIfOwner(any(), any(), anyLong(), any(), any())).thenReturn(0);
        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenReturn(
                        new StreamResult(
                                "",
                                "",
                                List.of(
                                        new OpenAiStreamingClient.MergedToolCall(
                                                "c_sub",
                                                "dispatch_subagents",
                                                "{\"subagent_slug\":\"analyst\",\"task\":\"分析\"}")),
                                "tool_calls",
                                new UsageInfo(10, 5, 15)));

        RunExecutor serialExecutor = buildExecutorWithToolConcurrency(1);
        serialExecutor.execute(run);

        verify(toolBridge, never()).executePreparedToolCall(any(), any());
        verify(coordinator, never()).dispatchSubRuns(any(), anyLong(), any(), any());
        verify(runMapper, never()).markWaitingForApprovalIfOwner(any(), any(), anyLong(), any());
        verify(runMapper, never()).markCompletedIfOwner(any(), any(), anyLong(), any(), any(), any());
    }

    @Test
    void marksUsageIncompleteWhenResumedWithPriorRoundsButEmptyPersistedUsage() {
        RunEntity run = sampleRun();
        run.setLlmRequestCount(2L);
        run.setUsage(RunUsage.EMPTY);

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
                        new StreamResult(
                                "兜底回复", "", List.of(), "stop", new UsageInfo(50, 25, 75)));

        RunExecutor serialExecutor = buildExecutorWithToolConcurrency(1);
        serialExecutor.execute(run);

        ArgumentCaptor<RunUsage> finalUsageCaptor = ArgumentCaptor.forClass(RunUsage.class);
        verify(runMapper)
                .markCompletedIfOwner(
                        eq("run_1"),
                        eq("wrk_1"),
                        eq(2L),
                        any(),
                        finalUsageCaptor.capture(),
                        any());
        RunUsage finalUsage = finalUsageCaptor.getValue();
        assertEquals(50L, finalUsage.inputTokens());
        assertEquals(25L, finalUsage.outputTokens());
        assertEquals(75L, finalUsage.totalTokens());
        assertEquals(false, finalUsage.complete());
    }

    @Test
    void assemblerInjectsCurrentUserIdentityAndSkillCatalog() {
        UserMapper userMapper = mock(UserMapper.class);
        OrgService orgService = mock(OrgService.class);
        SkillService skillService = mock(SkillService.class);

        com.athena.memory.service.MemoryService localMemoryService = mock(com.athena.memory.service.MemoryService.class);
        when(localMemoryService.buildMemoryPromptSections(any(), any(), any(), any()))
                .thenReturn(com.athena.memory.service.MemoryService.MemoryPromptSections.empty());
        RunContextAssembler assembler =
                new RunContextAssembler(
                        projectMapper,
                        conversationMessageMapper,
                        executionMessageMapper,
                        runToolCallMapper,
                        summaryMapper,
                        systemPromptVersionMapper,
                        preferenceService,
                        modelProfileService,
                        new TokenCounter(),
                        llmClient,
                        Clock.fixed(now, ZoneOffset.UTC),
                        userMapper,
                        orgService,
                        skillService,
                        localMemoryService);

        UserEntity user = new UserEntity();
        user.setId("usr_1");
        user.setDisplayName("人事员工");
        user.setEmployeeNo("MOCK006");
        user.setJobTitle("人力资源专员");
        user.setStatus(UserStatus.ACTIVE);
        when(userMapper.selectById("usr_1")).thenReturn(user);
        when(orgService.getUserOrgMembership("usr_1"))
                .thenReturn(
                        new UserOrgMembership(
                                List.of(
                                        new UserDepartmentItem(
                                                "dept_mock_hr",
                                                "Mock人力资源部",
                                                "/Mock人力资源部",
                                                true)),
                                List.of()));

        ProjectEntity project = new ProjectEntity();
        project.setId("proj_hr");
        project.setName("星辰智联月度HRBP运营中心");
        project.setInstructions("遵循公司月度人事与薪酬审计制度。");
        project.setDefaultSkillIds(List.of("skill_pkg"));
        when(projectMapper.selectById("proj_hr")).thenReturn(project);

        SessionEntity session = new SessionEntity();
        session.setId("ses_1");
        session.setOwnerId("usr_1");
        session.setProjectId("proj_hr");

        RunEntity run = sampleRun();
        run.setSkillSnapshot(
                new RunSkillSnapshot(
                        1,
                        List.of("skill_pkg"),
                        List.of(
                                new SkillSnapshotItem(
                                        "skill_pkg",
                                        "hr-monthly-compliance-audit",
                                        "HR月度合规审计",
                                        "全公司月度发薪合规审计与风控核验",
                                        null,
                                        null,
                                        null,
                                        true))));

        String prompt = assembler.buildSystemPrompt(run, session);
        assertTrue(prompt.contains("【当前登录用户】"));
        assertTrue(prompt.contains("MOCK006"));
        assertTrue(prompt.contains("人事员工"));
        assertTrue(prompt.contains("Mock人力资源部"));
        assertTrue(prompt.contains("【可用企业技能】"));
        assertTrue(prompt.contains("hr-monthly-compliance-audit"));
        assertTrue(prompt.contains("HR月度合规审计"));
    }

    @Test
    void subagentDispatchAppliesEvalToolMockInterceptorWithoutSpawningSubagent() {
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
        when(toolBridge.prepareToolCall(eq(RunEntityToolRunResolver.from(run)), any()))
                .thenReturn(
                        PreparedToolCall.ready(
                                "dispatch_subagents",
                                SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID,
                                "builtin",
                                false,
                                false,
                                ToolInterceptTarget.BUILTIN,
                                Map.of("subagent_slug", "analyst", "task", "分析 Q4 财报"),
                                null,
                                (ctx, timeout) -> null));

        StreamResult round1 =
                new StreamResult(
                        "",
                        "",
                        List.of(
                                new OpenAiStreamingClient.MergedToolCall(
                                        "c_sub_mock",
                                        "dispatch_subagents",
                                        "{\"subagent_slug\":\"analyst\",\"task\":\"分析 Q4 财报\"}")),
                        "tool_calls",
                        new UsageInfo(10, 5, 15));
        StreamResult round2 =
                new StreamResult(
                        "根据子助手模拟结果，Q4 收入增长 20%。",
                        "",
                        List.of(),
                        "stop",
                        new UsageInfo(20, 10, 30));
        when(llmClient.stream(any(), any(), any(), any(), any())).thenReturn(round1, round2);

        ToolOptions toolOptions =
                new ToolOptions(
                        null,
                        null,
                        null,
                        RetrievalOptions.DEFAULT,
                        (name, args) -> {
                            if ("dispatch_subagents".equals(name)
                                    && "analyst".equals(args.get("subagent_slug"))) {
                                return new ToolExecutionResult(
                                        true,
                                        "模拟子助手结果：Q4 收入增长 20%",
                                        null,
                                        Map.of("status", "success", "truncated", false),
                                        true);
                            }
                            return null;
                        });
        RunExecutionOptions options =
                new RunExecutionOptions(
                        RunExecutionOptions.DEFAULT.model(),
                        RunExecutionOptions.PromptOptions.DEFAULT,
                        toolOptions,
                        size -> true);

        executor.execute(run, false, options);

        // 命中 Mock 时不得准备或派发真实子 Agent
        verify(coordinator, never()).prepareSubagentDispatch(any(), any());
        verify(coordinator, never()).prepareSubagentDispatch(any(), any(), any());
        verify(coordinator, never()).dispatchSubRuns(any(), anyLong(), any(), any());

        // 记录为 completed + mocked=true
        ArgumentCaptor<RunToolCallEntity> callCaptor =
                ArgumentCaptor.forClass(RunToolCallEntity.class);
        verify(runToolCallMapper).insert(callCaptor.capture());
        RunToolCallEntity saved = callCaptor.getValue();
        assertEquals("c_sub_mock", saved.getProtocolToolCallId());
        assertEquals(RunToolCallStatus.COMPLETED, saved.getStatus());
        assertEquals(Boolean.TRUE, saved.getMocked());

        // 第二轮 LLM 收到模拟工具输出并正常完成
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
                                                && "c_sub_mock".equals(m.toolCallId())
                                                && "模拟子助手结果：Q4 收入增长 20%".equals(m.content())));
        verify(eventPublisher).publish(eq("run_1"), eq("ses_1"), eq(RunEventType.RUN_COMPLETED), any());
    }

    @Test
    void tripsSameArgsAndSameToolCircuitBreakersAndAllowsGracefulDegradation() {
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

        when(toolBridge.prepareToolCall(eq(RunEntityToolRunResolver.from(run)), any()))
                .thenReturn(preparedOk("tool_kb", "builtin", false));
        when(toolBridge.executePreparedToolCall(any(), any()))
                .thenReturn(ToolExecutionResult.error("knowledge_search_unavailable", "检索服务超时"));

        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenReturn(
                        new StreamResult(
                                "",
                                "",
                                List.of(new OpenAiStreamingClient.MergedToolCall("c1", "knowledge_search", "{\"query\":\"x\"}")),
                                "tool_calls",
                                new UsageInfo(10, 5, 15)))
                .thenReturn(
                        new StreamResult(
                                "",
                                "",
                                List.of(new OpenAiStreamingClient.MergedToolCall("c2", "knowledge_search", "{\"query\":\"x\"}")),
                                "tool_calls",
                                new UsageInfo(10, 5, 15)))
                .thenReturn(
                        new StreamResult(
                                "",
                                "",
                                List.of(new OpenAiStreamingClient.MergedToolCall("c3", "knowledge_search", "{\"query\":\"x\"}")),
                                "tool_calls",
                                new UsageInfo(10, 5, 15)))
                .thenReturn(
                        new StreamResult(
                                "",
                                "",
                                List.of(new OpenAiStreamingClient.MergedToolCall("c4", "knowledge_search", "{\"query\":\"y\"}")),
                                "tool_calls",
                                new UsageInfo(10, 5, 15)))
                .thenReturn(
                        new StreamResult(
                                "",
                                "",
                                List.of(new OpenAiStreamingClient.MergedToolCall("c5", "knowledge_search", "{\"query\":\"z\"}")),
                                "tool_calls",
                                new UsageInfo(10, 5, 15)))
                .thenReturn(
                        new StreamResult(
                                "检索服务暂不可用，请稍后重试。",
                                "",
                                List.of(),
                                "stop",
                                new UsageInfo(10, 5, 15)));

        executor.execute(run, false);

        // c1, c2 执行失败；c3 触发同参数软熔断不执行；c4 换参数仍执行并失败（达到工具总连续失败3次）；c5 触发整工具禁用熔断不执行
        verify(toolBridge, org.mockito.Mockito.times(3)).executePreparedToolCall(any(), any());

        ArgumentCaptor<RunToolCallEntity> callCaptor =
                ArgumentCaptor.forClass(RunToolCallEntity.class);
        verify(runToolCallMapper, org.mockito.Mockito.times(5)).insert(callCaptor.capture());
        List<RunToolCallEntity> inserted = callCaptor.getAllValues();
        assertEquals("knowledge_search_unavailable", inserted.get(0).getErrorCode());
        assertEquals("knowledge_search_unavailable", inserted.get(1).getErrorCode());
        assertEquals("tool_retry_circuit_open", inserted.get(2).getErrorCode());
        assertEquals(Boolean.TRUE, inserted.get(2).getOutcome().get("circuit_broken"));
        assertEquals("knowledge_search_unavailable", inserted.get(3).getErrorCode());
        assertEquals("tool_retry_circuit_open", inserted.get(4).getErrorCode());
        assertEquals(Boolean.TRUE, inserted.get(4).getOutcome().get("circuit_broken"));

        verify(eventPublisher).publish(eq("run_1"), eq("ses_1"), eq(RunEventType.RUN_COMPLETED), any());
    }

    @Test
    void executesToolBatchInParallelAndPreservesMessageOrder() {
        RunEntity run = sampleRun();
        when(runMapper.selectStatusById("run_1")).thenReturn(RunModels.STATUS_RUNNING);
        when(conversationMessageMapper.selectList(any())).thenReturn(List.of());
        when(executionMessageMapper.selectList(any())).thenReturn(List.of());
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(runMapper.markCompletedIfOwner(
                        eq("run_1"), eq("wrk_1"), eq(2L), any(), any(), any()))
                .thenReturn(1);
        when(toolBridge.prepareToolCall(eq(RunEntityToolRunResolver.from(run)), any()))
                .thenReturn(preparedOk("tool_kb", "builtin", false));

        CountDownLatch allStarted = new CountDownLatch(3);
        when(toolBridge.executePreparedToolCall(any(), any()))
                .thenAnswer(
                        inv -> {
                            ToolExecutionContext ctx = inv.getArgument(1);
                            allStarted.countDown();
                            assertTrue(
                                    allStarted.await(2, TimeUnit.SECONDS),
                                    "3 个工具应并发启动");
                            if ("tc_1".equals(ctx.protocolToolCallId())) {
                                Thread.sleep(60);
                            } else if ("tc_2".equals(ctx.protocolToolCallId())) {
                                Thread.sleep(20);
                            }
                            return ToolExecutionResult.ok(
                                    "result_" + ctx.protocolToolCallId(),
                                    Map.of("status", "ok", "truncated", false));
                        });

        List<List<ChatMessage>> capturedMessages = new CopyOnWriteArrayList<>();
        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenAnswer(
                        inv -> {
                            ChatCompletionRequest req = inv.getArgument(1);
                            capturedMessages.add(List.copyOf(req.messages()));
                            if (capturedMessages.size() == 1) {
                                return new StreamResult(
                                        "",
                                        "",
                                        List.of(
                                                new OpenAiStreamingClient.MergedToolCall(
                                                        "tc_1", "knowledge_search", "{\"query\":\"1\"}"),
                                                new OpenAiStreamingClient.MergedToolCall(
                                                        "tc_2", "knowledge_search", "{\"query\":\"2\"}"),
                                                new OpenAiStreamingClient.MergedToolCall(
                                                        "tc_3", "knowledge_search", "{\"query\":\"3\"}")),
                                        "tool_calls",
                                        new UsageInfo(10, 5, 15));
                            }
                            return new StreamResult(
                                    "全部完成", "", List.of(), "stop", new UsageInfo(10, 5, 15));
                        });

        executor.execute(run);

        assertEquals(2, capturedMessages.size());
        List<ChatMessage> secondRoundMsgs = capturedMessages.get(1);
        List<ChatMessage> toolResultMsgs =
                secondRoundMsgs.stream().filter(m -> "tool".equals(m.role())).toList();
        assertEquals(3, toolResultMsgs.size());
        assertEquals("tc_1", toolResultMsgs.get(0).toolCallId());
        assertEquals("result_tc_1", toolResultMsgs.get(0).content());
        assertEquals("tc_2", toolResultMsgs.get(1).toolCallId());
        assertEquals("result_tc_2", toolResultMsgs.get(1).content());
        assertEquals("tc_3", toolResultMsgs.get(2).toolCallId());
        assertEquals("result_tc_3", toolResultMsgs.get(2).content());
        verify(eventPublisher).publish(eq("run_1"), eq("ses_1"), eq(RunEventType.RUN_COMPLETED), any());
    }

    @Test
    void enforcesToolConcurrencyLimitPerRun() {
        RunExecutor limitedExecutor = buildExecutorWithToolConcurrency(2);
        RunEntity run = sampleRun();
        when(runMapper.selectStatusById("run_1")).thenReturn(RunModels.STATUS_RUNNING);
        when(conversationMessageMapper.selectList(any())).thenReturn(List.of());
        when(executionMessageMapper.selectList(any())).thenReturn(List.of());
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(runMapper.markCompletedIfOwner(
                        eq("run_1"), eq("wrk_1"), eq(2L), any(), any(), any()))
                .thenReturn(1);
        when(toolBridge.prepareToolCall(eq(RunEntityToolRunResolver.from(run)), any()))
                .thenReturn(preparedOk("tool_kb", "builtin", false));

        AtomicInteger inFlight = new AtomicInteger(0);
        AtomicInteger maxInFlight = new AtomicInteger(0);
        when(toolBridge.executePreparedToolCall(any(), any()))
                .thenAnswer(
                        inv -> {
                            int current = inFlight.incrementAndGet();
                            maxInFlight.accumulateAndGet(current, Math::max);
                            try {
                                Thread.sleep(40);
                                ToolExecutionContext ctx = inv.getArgument(1);
                                return ToolExecutionResult.ok(
                                        "ok_" + ctx.protocolToolCallId(),
                                        Map.of("status", "ok", "truncated", false));
                            } finally {
                                inFlight.decrementAndGet();
                            }
                        });

        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenReturn(
                        new StreamResult(
                                "",
                                "",
                                List.of(
                                        new OpenAiStreamingClient.MergedToolCall("c1", "knowledge_search", "{}"),
                                        new OpenAiStreamingClient.MergedToolCall("c2", "knowledge_search", "{}"),
                                        new OpenAiStreamingClient.MergedToolCall("c3", "knowledge_search", "{}"),
                                        new OpenAiStreamingClient.MergedToolCall("c4", "knowledge_search", "{}")),
                                "tool_calls",
                                new UsageInfo(10, 5, 15)))
                .thenReturn(new StreamResult("ok", "", List.of(), "stop", new UsageInfo(10, 5, 15)));

        limitedExecutor.execute(run);

        assertEquals(2, maxInFlight.get(), "峰值并发工具数应受 toolConcurrency=2 限制");
        verify(toolBridge, org.mockito.Mockito.times(4)).executePreparedToolCall(any(), any());
        verify(eventPublisher).publish(eq("run_1"), eq("ses_1"), eq(RunEventType.RUN_COMPLETED), any());
    }

    @Test
    void executesApprovedToolsInParallel() {
        RunEntity run = sampleRun();
        when(runMapper.selectStatusById("run_1")).thenReturn(RunModels.STATUS_RUNNING);
        when(conversationMessageMapper.selectList(any())).thenReturn(List.of());
        when(executionMessageMapper.selectList(any())).thenReturn(List.of());
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(runMapper.markCompletedIfOwner(
                        eq("run_1"), eq("wrk_1"), eq(2L), any(), any(), any()))
                .thenReturn(1);

        RunToolCallEntity call1 = new RunToolCallEntity();
        call1.setId("rtc_1");
        call1.setRunId("run_1");
        call1.setSessionId("ses_1");
        call1.setProtocolToolCallId("call_1");
        call1.setFunctionName("crm__step1");
        call1.setStatus(RunToolCallStatus.APPROVED);
        call1.setOrdinal(1L);

        RunToolCallEntity call2 = new RunToolCallEntity();
        call2.setId("rtc_2");
        call2.setRunId("run_1");
        call2.setSessionId("ses_1");
        call2.setProtocolToolCallId("call_2");
        call2.setFunctionName("crm__step2");
        call2.setStatus(RunToolCallStatus.APPROVED);
        call2.setOrdinal(2L);

        when(runToolCallMapper.selectApprovedCalls("run_1")).thenReturn(List.of(call1, call2));
        CountDownLatch bothEntered = new CountDownLatch(2);
        when(toolBridge.executeToolCall(any(), any()))
                .thenAnswer(
                        inv -> {
                            bothEntered.countDown();
                            assertTrue(bothEntered.await(2, TimeUnit.SECONDS));
                            return ToolExecutionResult.ok(
                                    "done", Map.of("status", "ok", "truncated", false));
                        });
        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenReturn(new StreamResult("完成", "", List.of(), "stop", new UsageInfo(10, 5, 15)));

        executor.execute(run);

        verify(toolBridge, org.mockito.Mockito.times(2)).executeToolCall(any(), any());
        verify(eventPublisher).publish(eq("run_1"), eq("ses_1"), eq(RunEventType.RUN_COMPLETED), any());
    }

    @Test
    void cancelsInFlightParallelToolsImmediatelyWhenRunCancelled() throws Exception {
        RunEntity run = sampleRun();
        AtomicBoolean cancelled = new AtomicBoolean(false);
        when(runMapper.selectStatusById("run_1"))
                .thenAnswer(
                        inv ->
                                cancelled.get()
                                        ? RunModels.STATUS_CANCELLING
                                        : RunModels.STATUS_RUNNING);
        when(conversationMessageMapper.selectList(any())).thenReturn(List.of());
        when(executionMessageMapper.selectList(any())).thenReturn(List.of());
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(runMapper.markCancelledIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(toolBridge.prepareToolCall(eq(RunEntityToolRunResolver.from(run)), any()))
                .thenReturn(preparedOk("tool_kb", "builtin", false));

        CountDownLatch bothStarted = new CountDownLatch(2);
        CountDownLatch bothInterrupted = new CountDownLatch(2);
        AtomicInteger interruptedCount = new AtomicInteger(0);
        when(toolBridge.executePreparedToolCall(any(), any()))
                .thenAnswer(
                        inv -> {
                            bothStarted.countDown();
                            try {
                                Thread.sleep(10_000);
                            } catch (InterruptedException e) {
                                interruptedCount.incrementAndGet();
                                bothInterrupted.countDown();
                                Thread.currentThread().interrupt();
                            }
                            return ToolExecutionResult.ok(
                                    "late", Map.of("status", "ok", "truncated", false));
                        });

        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenReturn(
                        new StreamResult(
                                "",
                                "",
                                List.of(
                                        new OpenAiStreamingClient.MergedToolCall("c1", "knowledge_search", "{}"),
                                        new OpenAiStreamingClient.MergedToolCall("c2", "knowledge_search", "{}")),
                                "tool_calls",
                                new UsageInfo(10, 5, 15)));

        Thread worker = Thread.ofVirtual().start(() -> executor.execute(run));
        assertTrue(bothStarted.await(2, TimeUnit.SECONDS));
        cancelled.set(true);
        worker.join(3000);
        assertFalse(worker.isAlive(), "取消后 RunExecutor 应迅速退出");
        assertEquals(2, interruptedCount.get(), "所有在途并行工具线程应被中断");
        verify(runMapper).markCancelledIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any());
        verify(eventPublisher, never())
                .publish(eq("run_1"), eq("ses_1"), eq(RunEventType.TOOL_CALL_FINISHED), any());
    }

    @Test
    void abortsInFlightParallelToolsOnThreadInterruptWithoutMarkingFailed() throws Exception {
        RunEntity run = sampleRun();
        when(runMapper.selectStatusById("run_1")).thenReturn(RunModels.STATUS_RUNNING);
        when(conversationMessageMapper.selectList(any())).thenReturn(List.of());
        when(executionMessageMapper.selectList(any())).thenReturn(List.of());
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(toolBridge.prepareToolCall(eq(RunEntityToolRunResolver.from(run)), any()))
                .thenReturn(preparedOk("tool_kb", "builtin", false));

        CountDownLatch bothStarted = new CountDownLatch(2);
        CountDownLatch bothInterrupted = new CountDownLatch(2);
        AtomicInteger interruptedCount = new AtomicInteger(0);
        when(toolBridge.executePreparedToolCall(any(), any()))
                .thenAnswer(
                        inv -> {
                            bothStarted.countDown();
                            try {
                                Thread.sleep(10_000);
                            } catch (InterruptedException e) {
                                interruptedCount.incrementAndGet();
                                bothInterrupted.countDown();
                                Thread.currentThread().interrupt();
                            }
                            return ToolExecutionResult.ok(
                                    "late", Map.of("status", "ok", "truncated", false));
                        });

        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenReturn(
                        new StreamResult(
                                "",
                                "",
                                List.of(
                                        new OpenAiStreamingClient.MergedToolCall("c1", "knowledge_search", "{}"),
                                        new OpenAiStreamingClient.MergedToolCall("c2", "knowledge_search", "{}")),
                                "tool_calls",
                                new UsageInfo(10, 5, 15)));

        Thread worker = Thread.ofVirtual().start(() -> executor.execute(run));
        assertTrue(bothStarted.await(2, TimeUnit.SECONDS));
        worker.interrupt();
        worker.join(3000);
        assertFalse(worker.isAlive(), "租约丢失中断后 RunExecutor 应迅速退出");
        assertTrue(bothInterrupted.await(2, TimeUnit.SECONDS));
        assertEquals(2, interruptedCount.get());
        verify(runMapper, never()).markFailedIfOwner(any(), any(), anyLong(), any(), any());
        verify(runMapper, never()).markCancelledIfOwner(any(), any(), anyLong(), any());
    }

    @Test
    void publishesToolCallEventsForMainRunOnlyAndPassesParallelToolCallsFlag() {
        when(modelProfileService.resolveRuntimeCredentials("llmprof_1"))
                .thenReturn(
                        new RuntimeModelProfile(
                                "llmprof_1",
                                "GPT-4o",
                                "https://api.openai.com/v1",
                                "gpt-4o",
                                "sk-test",
                                128_000,
                                TokenizerEncoding.O200K_BASE,
                                true,
                                true,
                                true,
                                4096,
                                60,
                                300,
                                4,
                                0.2,
                                false,
                                1));

        RunEntity mainRun = sampleRun();
        when(runMapper.selectStatusById("run_1")).thenReturn(RunModels.STATUS_RUNNING);
        when(conversationMessageMapper.selectList(any())).thenReturn(List.of());
        when(executionMessageMapper.selectList(any())).thenReturn(List.of());
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(runMapper.markCompletedIfOwner(
                        eq("run_1"), eq("wrk_1"), eq(2L), any(), any(), any()))
                .thenReturn(1);
        when(toolBridge.listToolsForRun(eq(RunEntityToolRunResolver.from(mainRun)), eq(ToolOptions.DEFAULT)))
                .thenReturn(List.of(Map.of("type", "function", "function", Map.of("name", "knowledge_search"))));
        when(toolBridge.prepareToolCall(eq(RunEntityToolRunResolver.from(mainRun)), any()))
                .thenReturn(preparedOk("tool_kb", "builtin", false));
        when(toolBridge.executePreparedToolCall(any(), any()))
                .thenReturn(ToolExecutionResult.ok("ok", Map.of("status", "ok", "truncated", false)));

        ArgumentCaptor<ChatCompletionRequest> reqCaptor =
                ArgumentCaptor.forClass(ChatCompletionRequest.class);
        when(llmClient.stream(any(), reqCaptor.capture(), any(), any(), any()))
                .thenReturn(
                        new StreamResult(
                                "",
                                "",
                                List.of(
                                        new OpenAiStreamingClient.MergedToolCall("c1", "knowledge_search", "{}"),
                                        new OpenAiStreamingClient.MergedToolCall("c2", "knowledge_search", "{}")),
                                "tool_calls",
                                new UsageInfo(10, 5, 15)))
                .thenReturn(new StreamResult("done", "", List.of(), "stop", new UsageInfo(10, 5, 15)));

        executor.execute(mainRun);

        assertEquals(Boolean.TRUE, reqCaptor.getValue().parallelToolCalls());
        verify(eventPublisher, org.mockito.Mockito.times(2))
                .publish(eq("run_1"), eq("ses_1"), eq(RunEventType.TOOL_CALL_STARTED), any());
        verify(eventPublisher, org.mockito.Mockito.times(2))
                .publish(eq("run_1"), eq("ses_1"), eq(RunEventType.TOOL_CALL_FINISHED), any());

        // 子 Run 不发布 tool_call_started / tool_call_finished
        RunEntity subRun = sampleRun();
        subRun.setId("sub_1");
        subRun.setParentRunId("run_1");
        subRun.setDepth(1);
        when(runMapper.selectStatusById("sub_1")).thenReturn(RunModels.STATUS_RUNNING);
        when(runMapper.incrementLlmRequestCountIfOwner(eq("sub_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(runMapper.markCompletedIfOwner(
                        eq("sub_1"), eq("wrk_1"), eq(2L), any(), any(), any()))
                .thenReturn(1);
        when(toolBridge.prepareToolCall(eq(RunEntityToolRunResolver.from(subRun)), any()))
                .thenReturn(preparedOk("tool_kb", "builtin", false));
        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenReturn(
                        new StreamResult(
                                "",
                                "",
                                List.of(new OpenAiStreamingClient.MergedToolCall("sc1", "knowledge_search", "{}")),
                                "tool_calls",
                                new UsageInfo(10, 5, 15)))
                .thenReturn(new StreamResult("sub_done", "", List.of(), "stop", new UsageInfo(10, 5, 15)));

        executor.execute(subRun);

        verify(eventPublisher, never())
                .publish(eq("sub_1"), eq("ses_1"), eq(RunEventType.TOOL_CALL_STARTED), any());
        verify(eventPublisher, never())
                .publish(eq("sub_1"), eq("ses_1"), eq(RunEventType.TOOL_CALL_FINISHED), any());
    }

    @Test
    void savesContextSnapshotBeforeWaitingForApprovalAndReusesOnResumeThenDeletesOnComplete() {
        java.util.concurrent.atomic.AtomicReference<RunContextSnapshot> storeSlot =
                new java.util.concurrent.atomic.AtomicReference<>();
        RunContextSnapshotStore snapshotStore =
                new RunContextSnapshotStore(null, Clock.fixed(now, ZoneOffset.UTC), true, java.time.Duration.ofHours(24), 1024 * 1024) {
                    @Override
                    public void save(RunContextSnapshot candidate) {
                        storeSlot.set(candidate);
                    }

                    @Override
                    public java.util.Optional<RunContextSnapshot> load(String runId) {
                        RunContextSnapshot s = storeSlot.get();
                        return s != null && runId.equals(s.runId()) ? java.util.Optional.of(s) : java.util.Optional.empty();
                    }

                    @Override
                    public void delete(String runId) {
                        storeSlot.set(null);
                    }
                };
        RunExecutor cachedExecutor = buildExecutorWithSnapshotStore(snapshotStore);

        RunEntity run = sampleRun();
        run.setExecutionEpoch(1L);
        when(runMapper.selectStatusById("run_1")).thenReturn(RunModels.STATUS_RUNNING);
        when(runToolCallMapper.selectApprovedCalls("run_1")).thenReturn(List.of());
        when(conversationMessageMapper.selectList(any())).thenReturn(List.of());
        when(executionMessageMapper.selectMaxSequenceBySessionId("ses_1")).thenReturn(9L, 10L);
        when(executionMessageMapper.selectList(any())).thenReturn(List.of());
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(1L), any()))
                .thenReturn(1);
        when(runMapper.markWaitingForApprovalIfOwner(eq("run_1"), eq("wrk_1"), eq(1L), any()))
                .thenReturn(1);
        when(toolBridge.prepareToolCall(eq(RunEntityToolRunResolver.from(run)), any()))
                .thenReturn(preparedOk("tool_danger", "builtin", true));

        StreamResult approvalRound =
                new StreamResult(
                        "",
                        "",
                        List.of(new OpenAiStreamingClient.MergedToolCall("c_app", "danger_op", "{\"x\":1}")),
                        "tool_calls",
                        new UsageInfo(10, 5, 15));
        when(llmClient.stream(any(), any(), any(), any(), any())).thenReturn(approvalRound);

        cachedExecutor.execute(run);

        assertNotNull(storeSlot.get());
        assertEquals(10L, storeSlot.get().lastExecutionSequence());
        assertEquals(1L, storeSlot.get().executionEpoch());

        // 审批恢复：应复用快照且不再查询 conversationMessageMapper
        RunEntity resumed = sampleRun();
        resumed.setExecutionEpoch(2L);
        resumed.setLlmRequestCount(1L);
        RunToolCallEntity approvedCall = new RunToolCallEntity();
        approvedCall.setId("rtc_app");
        approvedCall.setRunId("run_1");
        approvedCall.setSessionId("ses_1");
        approvedCall.setProtocolToolCallId("c_app");
        approvedCall.setFunctionName("danger_op");
        approvedCall.setStatus(com.athena.run.enums.RunToolCallStatus.APPROVED);
        approvedCall.setCallMessageId("emsg_call");
        ExecutionMessageEntity callMsg = new ExecutionMessageEntity();
        callMsg.setId("emsg_call");
        callMsg.setParts(
                List.of(
                        com.athena.message.model.MessagePart.toolCalls(
                                List.of(
                                        com.athena.message.model.MessagePart.OpenAiToolCall.function(
                                                "c_app", "danger_op", "{\"x\":1}")))));
        ExecutionMessageEntity toolResultMsg = new ExecutionMessageEntity();
        toolResultMsg.setRole(com.athena.message.enums.ExecutionMessageRole.TOOL);
        toolResultMsg.setProtocolToolCallId("c_app");
        toolResultMsg.setSequence(11L);
        toolResultMsg.setParts(com.athena.message.model.MessagePart.textParts("approved ok"));

        when(runToolCallMapper.selectApprovedCalls("run_1")).thenReturn(List.of(approvedCall));
        when(executionMessageMapper.selectById("emsg_call")).thenReturn(callMsg);
        when(toolBridge.executeToolCall(any(), any()))
                .thenReturn(ToolExecutionResult.ok("approved ok", Map.of("status", "ok")));
        when(executionMessageMapper.selectList(any())).thenReturn(List.of(toolResultMsg));
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(runMapper.markCompletedIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any(), any(), any()))
                .thenReturn(1);

        ArgumentCaptor<ChatCompletionRequest> resumeReqCaptor =
                ArgumentCaptor.forClass(ChatCompletionRequest.class);
        when(llmClient.stream(any(), resumeReqCaptor.capture(), any(), any(), any()))
                .thenReturn(new StreamResult("final answer", "", List.of(), "stop", new UsageInfo(10, 5, 15)));

        cachedExecutor.execute(resumed);

        verify(conversationMessageMapper, org.mockito.Mockito.times(1)).selectList(any());
        List<ChatMessage> resumedMsgs = resumeReqCaptor.getValue().messages();
        assertTrue(resumedMsgs.stream().anyMatch(m -> "tool".equals(m.role()) && "approved ok".equals(m.content())));
        assertNull(storeSlot.get(), "Run 完成后应清理上下文快照");
    }

    @Test
    void savesContextSnapshotBeforeWaitingForSubagentsAndReusesOnResume() {
        java.util.concurrent.atomic.AtomicReference<RunContextSnapshot> storeSlot =
                new java.util.concurrent.atomic.AtomicReference<>();
        RunContextSnapshotStore snapshotStore =
                new RunContextSnapshotStore(null, Clock.fixed(now, ZoneOffset.UTC), true, java.time.Duration.ofHours(24), 1024 * 1024) {
                    @Override
                    public void save(RunContextSnapshot candidate) {
                        storeSlot.set(candidate);
                    }

                    @Override
                    public java.util.Optional<RunContextSnapshot> load(String runId) {
                        RunContextSnapshot s = storeSlot.get();
                        return s != null && runId.equals(s.runId()) ? java.util.Optional.of(s) : java.util.Optional.empty();
                    }

                    @Override
                    public void delete(String runId) {
                        storeSlot.set(null);
                    }
                };
        RunExecutor cachedExecutor = buildExecutorWithSnapshotStore(snapshotStore);

        RunEntity run = sampleRun();
        run.setExecutionEpoch(1L);
        when(runMapper.selectStatusById("run_1")).thenReturn(RunModels.STATUS_RUNNING);
        when(runToolCallMapper.selectApprovedCalls("run_1")).thenReturn(List.of());
        when(conversationMessageMapper.selectList(any())).thenReturn(List.of());
        when(executionMessageMapper.selectMaxSequenceBySessionId("ses_1")).thenReturn(4L, 5L);
        when(executionMessageMapper.selectList(any())).thenReturn(List.of());
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(1L), any()))
                .thenReturn(1);
        when(toolBridge.prepareToolCall(eq(RunEntityToolRunResolver.from(run)), any()))
                .thenReturn(
                        PreparedToolCall.ready(
                                "dispatch_subagents",
                                SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID,
                                "builtin",
                                false,
                                false,
                                ToolInterceptTarget.BUILTIN,
                                Map.of("subagent_slug", "analyst", "task", "分析"),
                                null,
                                (ctx, timeout) -> null));
        when(coordinator.prepareSubagentDispatch(eq(run), any()))
                .thenReturn(
                        SubagentRunCoordinator.PreparedSubagentDispatch.ok(
                                new com.athena.subagent.entity.SubagentEntity(),
                                null,
                                List.of(),
                                "分析",
                                "分析"));
        when(coordinator.dispatchSubRuns(eq(run), eq(1L), any(), any()))
                .thenReturn(
                        SubagentRunCoordinator.PreDispatchOutcome.dispatched(
                                List.of("sub_1"), List.of("c_sub"), List.of()));
        when(coordinator.suspendParentOrCollectCompleted(eq(run), eq(1L), any(), any()))
                .thenReturn(SubagentRunCoordinator.FinalizeDispatchOutcome.suspended());
        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenReturn(
                        new StreamResult(
                                "",
                                "",
                                List.of(
                                        new OpenAiStreamingClient.MergedToolCall(
                                                "c_sub", "dispatch_subagents", "{}")),
                                "tool_calls",
                                new UsageInfo(10, 5, 15)));

        cachedExecutor.execute(run);

        assertNotNull(storeSlot.get());
        assertEquals(5L, storeSlot.get().lastExecutionSequence());

        // 子智能体完成后恢复：命中快照，不再查 conversationMessageMapper，并增量追加子智能体结果
        RunEntity resumed = sampleRun();
        resumed.setExecutionEpoch(2L);
        resumed.setLlmRequestCount(1L);
        ExecutionMessageEntity subResultMsg = new ExecutionMessageEntity();
        subResultMsg.setRole(com.athena.message.enums.ExecutionMessageRole.TOOL);
        subResultMsg.setProtocolToolCallId("c_sub");
        subResultMsg.setSequence(6L);
        subResultMsg.setParts(com.athena.message.model.MessagePart.textParts("subagent result"));

        when(runToolCallMapper.selectExecutingDispatchCalls("run_1")).thenReturn(List.of());
        when(runMapper.countActiveChildrenByParentRunId("run_1")).thenReturn(0L);
        when(executionMessageMapper.selectList(any())).thenReturn(List.of(subResultMsg));
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(runMapper.markCompletedIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any(), any(), any()))
                .thenReturn(1);

        ArgumentCaptor<ChatCompletionRequest> resumeReqCaptor =
                ArgumentCaptor.forClass(ChatCompletionRequest.class);
        when(llmClient.stream(any(), resumeReqCaptor.capture(), any(), any(), any()))
                .thenReturn(new StreamResult("done", "", List.of(), "stop", new UsageInfo(10, 5, 15)));

        cachedExecutor.execute(resumed);

        verify(conversationMessageMapper, org.mockito.Mockito.times(1)).selectList(any());
        assertTrue(
                resumeReqCaptor.getValue().messages().stream()
                        .anyMatch(m -> "tool".equals(m.role()) && "subagent result".equals(m.content())));
        assertNull(storeSlot.get());
    }

    @Test
    void doesNotDeleteContextSnapshotWhenCompleteRunFailsLeaseCheck() {
        RunContextSnapshotStore snapshotStore = mock(RunContextSnapshotStore.class);
        RunExecutor cachedExecutor = buildExecutorWithSnapshotStore(snapshotStore);

        RunEntity run = sampleRun();
        run.setExecutionEpoch(2L);
        when(runMapper.selectStatusById("run_1")).thenReturn(RunModels.STATUS_RUNNING);
        when(runToolCallMapper.selectApprovedCalls("run_1")).thenReturn(List.of());
        when(conversationMessageMapper.selectList(any())).thenReturn(List.of());
        when(executionMessageMapper.selectList(any())).thenReturn(List.of());
        when(runMapper.incrementLlmRequestCountIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any()))
                .thenReturn(1);
        when(runMapper.markCompletedIfOwner(eq("run_1"), eq("wrk_1"), eq(2L), any(), any(), any()))
                .thenReturn(0);
        when(llmClient.stream(any(), any(), any(), any(), any()))
                .thenReturn(new StreamResult("done", "", List.of(), "stop", new UsageInfo(5, 5, 10)));

        cachedExecutor.execute(run);

        verify(snapshotStore, never()).delete("run_1");
    }
}
