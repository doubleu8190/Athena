package com.athena.run.worker;



import com.athena.access.enums.VisibilityScope;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.message.enums.ExecutionMessageRole;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunToolCallStatus;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.access.service.AccessPolicyService;
import com.athena.common.TestTransactionTemplates;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.llm.service.ModelProfileService;
import com.athena.message.entity.ExecutionMessageEntity;
import com.athena.message.mapper.ExecutionMessageMapper;
import com.athena.message.model.MessagePart;
import com.athena.message.service.ExecutionMessageWriter;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.mapper.RunInputRequestMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels;
import com.athena.run.service.RunContextSnapshotStore;
import com.athena.run.service.RunEventPublisher;
import com.athena.run.worker.SubagentRunCoordinator.DispatchOutcome;
import com.athena.run.worker.SubagentRunCoordinator.DispatchStatus;
import com.athena.run.worker.SubagentRunCoordinator.PendingSubagentDispatch;
import com.athena.run.worker.SubagentRunCoordinator.PreparedSubagentDispatch;
import com.athena.run.worker.SubagentRunCoordinator.RejectedDispatchMessage;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.mapper.SubagentMapper;
import com.athena.subagent.model.SubagentModels;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionTemplate;

class SubagentRunCoordinatorTest {

    private RunMapper runMapper;
    private RunToolCallMapper runToolCallMapper;
    private RunInputRequestMapper runInputRequestMapper;
    private ExecutionMessageMapper executionMessageMapper;
    private SubagentMapper subagentMapper;
    private AccessPolicyService accessPolicyService;
    private ModelProfileService modelProfileService;
    private RunEventPublisher eventPublisher;
    private SubagentRunCoordinator coordinator;
    private final Instant now = Instant.parse("2026-01-01T00:00:00Z");

    @BeforeEach
    void setUp() {
        runMapper = mock(RunMapper.class);
        runToolCallMapper = mock(RunToolCallMapper.class);
        runInputRequestMapper = mock(RunInputRequestMapper.class);
        executionMessageMapper = mock(ExecutionMessageMapper.class);
        subagentMapper = mock(SubagentMapper.class);
        accessPolicyService = mock(AccessPolicyService.class);
        modelProfileService = mock(ModelProfileService.class);
        eventPublisher = mock(RunEventPublisher.class);

        TransactionTemplate txTemplate = TestTransactionTemplates.passthrough();
        coordinator =
                new SubagentRunCoordinator(
                        runMapper,
                        runToolCallMapper,
                        runInputRequestMapper,
                        executionMessageMapper,
                        new ExecutionMessageWriter(executionMessageMapper, txTemplate),
                        subagentMapper,
                        accessPolicyService,
                        modelProfileService,
                        eventPublisher,
                        Clock.fixed(now, ZoneOffset.UTC),
                        txTemplate,
                        mock(com.athena.run.service.RunSnapshotService.class));
    }

    private RunEntity sampleParentRun() {
        RunEntity parent = new RunEntity();
        parent.setId("run_parent");
        parent.setRootRunId("run_parent");
        parent.setSessionId("ses_1");
        parent.setOwnerId("usr_1");
        parent.setStatus(RunModels.STATUS_RUNNING);
        parent.setWorkerId("wrk_1");
        parent.setExecutionEpoch(1L);
        parent.setTriggerMessageId("msg_1");
        parent.setContextCutoffSequence(1L);
        parent.setModelProfileId("llmprof_parent");
        parent.setMainPromptVersionId("sysp_main");
        parent.setCompressionPromptVersionId("sysp_comp");
        parent.setDepth(0);
        return parent;
    }

    private ModelSnapshot sampleSnapshot(String id) {
        return new ModelSnapshot(
                id,
                "Model " + id,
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
                0.2);
    }

    @Test
    void dispatchesMultipleSubRunsAtomicallyAndSuspendsParent() {
        RunEntity parent = sampleParentRun();

        SubagentEntity sub1 = new SubagentEntity();
        sub1.setId("sa_1");
        sub1.setSlug("researcher");
        sub1.setName("调研助手");
        sub1.setSystemPrompt("你是调研助手");
        sub1.setAllowedToolIds(List.of("builtin_knowledge_search", "dispatch_subagents"));
        sub1.setVisibilityScope(VisibilityScope.COMPANY);
        sub1.setEnabled(true);
        sub1.setMaxLlmRequests(6);
        sub1.setTimeoutSeconds(90);

        SubagentEntity sub2 = new SubagentEntity();
        sub2.setId("sa_2");
        sub2.setSlug("reviewer");
        sub2.setName("代码助手");
        sub2.setSystemPrompt("你是代码助手");
        sub2.setModelProfileId("llmprof_sub");
        sub2.setAllowedToolIds(List.of("builtin_session_file_read"));
        sub2.setVisibilityScope(VisibilityScope.COMPANY);
        sub2.setEnabled(true);

        when(subagentMapper.selectOne(any())).thenReturn(sub1, sub2);
        when(accessPolicyService.canReadTarget(eq("usr_1"), any())).thenReturn(true);
        when(modelProfileService.buildModelSnapshot("llmprof_parent"))
                .thenReturn(sampleSnapshot("llmprof_parent"));
        when(modelProfileService.buildModelSnapshot("llmprof_sub"))
                .thenReturn(sampleSnapshot("llmprof_sub"));

        PreparedSubagentDispatch prep1 =
                coordinator.prepareSubagentDispatch(
                        parent, "{\"subagent_slug\":\"researcher\",\"task\":\"查财报 2024\"}");
        PreparedSubagentDispatch prep2 =
                coordinator.prepareSubagentDispatch(
                        parent, "{\"subagent_slug\":\"reviewer\",\"task\":\"查构建脚本\"}");
        assertTrue(prep1.valid());
        assertTrue(prep2.valid());

        RunToolCallEntity tc1 = new RunToolCallEntity();
        tc1.setId("rtc_1");
        tc1.setProtocolToolCallId("call_1");
        RunToolCallEntity tc2 = new RunToolCallEntity();
        tc2.setId("rtc_2");
        tc2.setProtocolToolCallId("call_2");

        when(runMapper.selectByIdForUpdate("run_parent")).thenReturn(parent);
        when(runMapper.markWaitingForSubagentsIfOwner("run_parent", "wrk_1", 1L, now)).thenReturn(1);
        when(runMapper.countByParentRunId("run_parent")).thenReturn(0L);
        when(executionMessageMapper.selectMaxSequenceBySessionId("ses_1")).thenReturn(1L, 2L);

        DispatchOutcome outcome =
                coordinator.dispatchSubRunsAndSuspendParent(
                        parent,
                        1L,
                        List.of(
                                new PendingSubagentDispatch(tc1, prep1),
                                new PendingSubagentDispatch(tc2, prep2)));
        assertEquals(DispatchStatus.SUSPENDED, outcome.status());
        assertTrue(outcome.rejectedMessages().isEmpty());
        assertEquals(RunToolCallStatus.EXECUTING, tc1.getStatus());
        assertEquals(now, tc1.getStartedAt());
        assertEquals(RunToolCallStatus.EXECUTING, tc2.getStatus());
        verify(runToolCallMapper, times(2)).insert(any(RunToolCallEntity.class));
        verify(runToolCallMapper, never()).updateById(any(RunToolCallEntity.class));

        ArgumentCaptor<RunEntity> runCaptor = ArgumentCaptor.forClass(RunEntity.class);
        verify(runMapper, times(2)).insert(runCaptor.capture());
        List<RunEntity> inserted = runCaptor.getAllValues();

        RunEntity child1 = inserted.get(0);
        assertEquals(1, child1.getDepth());
        assertEquals("run_parent", child1.getParentRunId());
        assertEquals("run_parent", child1.getRootRunId());
        assertEquals("call_1", child1.getParentProtocolToolCallId());
        assertEquals(RunModels.STATUS_QUEUED, child1.getStatus());
        assertEquals("researcher", child1.getSubagentSlug());
        assertEquals(6, child1.getMaxLlmRequests());
        assertEquals(90, child1.getTimeoutSeconds());
        assertEquals(1, child1.getToolSnapshot().taskIndex());
        assertEquals("查财报 2024", child1.getToolSnapshot().taskSummary());
        assertEquals(
                List.of("builtin_knowledge_search", "builtin_tool_call_result_get"),
                child1.getToolSnapshot().allowedToolIds());

        RunEntity child2 = inserted.get(1);
        assertEquals("llmprof_sub", child2.getModelProfileId());
        assertEquals(2, child2.getToolSnapshot().taskIndex());
        assertEquals(SubagentRunCoordinator.DEFAULT_MAX_LLM_REQUESTS, child2.getMaxLlmRequests());
        assertEquals(SubagentRunCoordinator.DEFAULT_TIMEOUT_SECONDS, child2.getTimeoutSeconds());

        ArgumentCaptor<ExecutionMessageEntity> msgCaptor =
                ArgumentCaptor.forClass(ExecutionMessageEntity.class);
        verify(executionMessageMapper, times(2)).insert(msgCaptor.capture());
        assertEquals(2L, msgCaptor.getAllValues().get(0).getSequence());
        assertEquals(3L, msgCaptor.getAllValues().get(1).getSequence());
        assertEquals(ExecutionMessageRole.USER, msgCaptor.getAllValues().get(0).getRole());

        verify(eventPublisher).publish(eq("run_parent"), eq("ses_1"), eq(RunEventType.WAITING_FOR_SUBAGENTS), any());
    }

    @Test
    void doesNotInsertChildrenWhenParentLeaseLostBeforeSuspend() {
        RunEntity parent = sampleParentRun();
        SubagentEntity sub = new SubagentEntity();
        sub.setId("sa_1");
        sub.setSlug("researcher");
        sub.setName("调研助手");
        sub.setSystemPrompt("prompt");
        sub.setVisibilityScope(VisibilityScope.COMPANY);
        sub.setEnabled(true);

        when(subagentMapper.selectOne(any())).thenReturn(sub);
        when(accessPolicyService.canReadTarget(eq("usr_1"), any())).thenReturn(true);
        when(modelProfileService.buildModelSnapshot("llmprof_parent"))
                .thenReturn(sampleSnapshot("llmprof_parent"));

        PreparedSubagentDispatch prep =
                coordinator.prepareSubagentDispatch(
                        parent, "{\"subagent_slug\":\"researcher\",\"task\":\"任务\"}");
        RunToolCallEntity tc = new RunToolCallEntity();
        tc.setProtocolToolCallId("call_1");

        when(runMapper.selectByIdForUpdate("run_parent")).thenReturn(parent);
        when(runMapper.countByParentRunId("run_parent")).thenReturn(0L);
        when(runMapper.markWaitingForSubagentsIfOwner("run_parent", "wrk_1", 1L, now)).thenReturn(0);

        DispatchOutcome outcome =
                coordinator.dispatchSubRunsAndSuspendParent(
                        parent, 1L, List.of(new PendingSubagentDispatch(tc, prep)));
        assertEquals(DispatchStatus.LEASE_LOST_OR_CANCELLED, outcome.status());
        verify(runMapper, never()).insert(any(RunEntity.class));
        verify(runToolCallMapper, never()).insert(any(RunToolCallEntity.class));
        verify(runToolCallMapper, never()).updateById(any(RunToolCallEntity.class));
        verify(executionMessageMapper, never()).insert(any(ExecutionMessageEntity.class));
        verify(eventPublisher, never()).publish(any(), any(), any(), any());

        // 若锁行发现租约已属其他 worker 或状态非 running，直接拒绝且不再尝试 CAS
        RunEntity stolenParent = sampleParentRun();
        stolenParent.setWorkerId("wrk_other");
        when(runMapper.selectByIdForUpdate("run_parent")).thenReturn(stolenParent);
        DispatchOutcome stolenOutcome =
                coordinator.dispatchSubRunsAndSuspendParent(
                        parent, 1L, List.of(new PendingSubagentDispatch(tc, prep)));
        assertEquals(DispatchStatus.LEASE_LOST_OR_CANCELLED, stolenOutcome.status());
        verify(runMapper, times(1)).markWaitingForSubagentsIfOwner(any(), any(), eq(1L), any());
    }

    @Test
    void convergesConcurrentChildrenSequentiallyAndResumesParentOnlyWhenAllTerminal() {
        RunEntity parent = sampleParentRun();
        parent.setStatus(RunModels.STATUS_WAITING_FOR_SUBAGENTS);

        RunEntity sub1 = new RunEntity();
        sub1.setId("sub_1");
        sub1.setSessionId("ses_1");
        sub1.setParentRunId("run_parent");
        sub1.setParentProtocolToolCallId("call_1");
        sub1.setSubagentSlug("researcher");
        sub1.setSubagentName("调研助手");
        sub1.setStatus(RunModels.STATUS_COMPLETED);

        RunEntity sub2 = new RunEntity();
        sub2.setId("sub_2");
        sub2.setSessionId("ses_1");
        sub2.setParentRunId("run_parent");
        sub2.setParentProtocolToolCallId("call_2");
        sub2.setSubagentSlug("reviewer");
        sub2.setSubagentName("代码助手");
        sub2.setStatus(RunModels.STATUS_FAILED);
        sub2.setErrorCode("run_execution_timeout");

        RunToolCallEntity tc1 = new RunToolCallEntity();
        tc1.setId("rtc_1");
        tc1.setRunId("run_parent");
        tc1.setSessionId("ses_1");
        tc1.setProtocolToolCallId("call_1");
        tc1.setStatus(RunToolCallStatus.EXECUTING);

        RunToolCallEntity tc2 = new RunToolCallEntity();
        tc2.setId("rtc_2");
        tc2.setRunId("run_parent");
        tc2.setSessionId("ses_1");
        tc2.setProtocolToolCallId("call_2");
        tc2.setStatus(RunToolCallStatus.EXECUTING);

        when(runMapper.selectByIdForUpdate("run_parent")).thenReturn(parent);
        when(runToolCallMapper.selectByRunAndCallIdForUpdate("run_parent", "ses_1", "call_1"))
                .thenReturn(tc1);
        when(runToolCallMapper.selectByRunAndCallIdForUpdate("run_parent", "ses_1", "call_2"))
                .thenReturn(tc2);
        when(executionMessageMapper.selectMaxSequenceBySessionId("ses_1")).thenReturn(10L, 11L);
        when(runMapper.countActiveChildrenByParentRunId("run_parent")).thenReturn(1L, 1L, 0L);
        when(runMapper.resumeFromWaitingForSubagents("run_parent", now)).thenReturn(1);

        // 第 1 个子 Run 完成：只回填结果，不唤醒父 Run
        coordinator.onSubRunTerminal(sub1, RunModels.STATUS_COMPLETED, "结果1", null);
        assertEquals(RunToolCallStatus.COMPLETED, tc1.getStatus());
        assertNotNull(tc1.getResultMessageId());
        verify(runMapper, never()).resumeFromWaitingForSubagents(any(), any());
        verify(eventPublisher)
                .publish(eq("run_parent"), eq("ses_1"), eq(RunEventType.SUBAGENT_STATUS_CHANGED), any());

        // 幂等重放第 1 个子 Run 终态（此时 tc1 已 completed）：绝不重复写入 tool 消息
        coordinator.onSubRunTerminal(sub1, RunModels.STATUS_COMPLETED, "结果1", null);
        verify(executionMessageMapper, times(1)).insert(any(ExecutionMessageEntity.class));

        // 第 2 个子 Run 超时失败：全部终态，回填超时说明并唤醒父 Run
        coordinator.onSubRunTerminal(
                sub2, RunModels.STATUS_FAILED, null, "run_execution_timeout");
        assertEquals(RunToolCallStatus.FAILED, tc2.getStatus());
        assertEquals("run_execution_timeout", tc2.getErrorCode());
        assertEquals("error", tc2.getOutcome().get("status"));
        verify(executionMessageMapper, times(2)).insert(any(ExecutionMessageEntity.class));
        verify(runMapper).resumeFromWaitingForSubagents("run_parent", now);
        verify(eventPublisher)
                .publish(eq("run_parent"), eq("ses_1"), eq(RunEventType.SUBAGENTS_RESUMED), any());
    }

    @Test
    void doesNotResumeCancelledParentWhenChildFinishesLater() {
        RunEntity cancelledParent = sampleParentRun();
        cancelledParent.setStatus(RunModels.STATUS_CANCELLED);

        RunEntity sub1 = new RunEntity();
        sub1.setId("sub_1");
        sub1.setSessionId("ses_1");
        sub1.setParentRunId("run_parent");
        sub1.setParentProtocolToolCallId("call_1");

        RunToolCallEntity tc = new RunToolCallEntity();
        tc.setId("rtc_1");
        tc.setRunId("run_parent");
        tc.setSessionId("ses_1");
        tc.setProtocolToolCallId("call_1");
        tc.setStatus(RunToolCallStatus.CANCELLED);

        when(runMapper.selectByIdForUpdate("run_parent")).thenReturn(cancelledParent);
        when(runToolCallMapper.selectByRunAndCallIdForUpdate("run_parent", "ses_1", "call_1"))
                .thenReturn(tc);

        coordinator.onSubRunTerminal(sub1, RunModels.STATUS_CANCELLED, null, "run_cancelled");

        verify(runMapper, never()).resumeFromWaitingForSubagents(any(), any());
        verify(executionMessageMapper, never()).insert(any(ExecutionMessageEntity.class));
        verify(eventPublisher, never()).publish(any(), any(), eq(RunEventType.SUBAGENTS_RESUMED), any());
    }

    @Test
    void cascadeCancelChildrenHandlesRunningQueuedAndWaitingApprovals() {
        RunEntity parent = sampleParentRun();
        parent.setStatus(RunModels.STATUS_WAITING_FOR_SUBAGENTS);

        RunEntity runningChild = new RunEntity();
        runningChild.setId("sub_run");
        runningChild.setSessionId("ses_1");
        runningChild.setStatus(RunModels.STATUS_RUNNING);

        RunEntity approvalChild = new RunEntity();
        approvalChild.setId("sub_app");
        approvalChild.setSessionId("ses_1");
        approvalChild.setStatus(RunModels.STATUS_WAITING_FOR_APPROVAL);

        RunToolCallEntity pendingApprovalCall = new RunToolCallEntity();
        pendingApprovalCall.setId("rtc_sub_app");
        pendingApprovalCall.setStatus(RunToolCallStatus.PENDING_APPROVAL);

        RunToolCallEntity parentExecutingCall = new RunToolCallEntity();
        parentExecutingCall.setId("rtc_parent_exec");
        parentExecutingCall.setStatus(RunToolCallStatus.EXECUTING);

        when(runMapper.listByParentRunIdForUpdate("run_parent"))
                .thenReturn(List.of(runningChild, approvalChild));
        when(runToolCallMapper.selectPendingApprovals("sub_app"))
                .thenReturn(List.of(pendingApprovalCall));
        when(runToolCallMapper.selectExecutingDispatchCalls("run_parent"))
                .thenReturn(List.of(parentExecutingCall));

        coordinator.cascadeCancelChildren(parent, now);

        verify(eventPublisher)
                .publish(eq("sub_run"), eq("ses_1"), eq(RunEventType.RUN_CANCELLING), any());
        verify(eventPublisher)
                .publish(eq("sub_app"), eq("ses_1"), eq(RunEventType.RUN_CANCELLED), any());
        verify(runInputRequestMapper).closePendingByRunId("sub_app", now);
        assertEquals(RunToolCallStatus.CANCELLED, pendingApprovalCall.getStatus());
        assertEquals(RunToolCallStatus.CANCELLED, parentExecutingCall.getStatus());
    }

    @Test
    void reconcileWaitingParentSweepsResidualCallsAndResumes() {
        RunEntity parent = sampleParentRun();
        parent.setStatus(RunModels.STATUS_WAITING_FOR_SUBAGENTS);

        RunEntity child = new RunEntity();
        child.setId("sub_1");
        child.setSessionId("ses_1");
        child.setParentProtocolToolCallId("call_1");
        child.setSubagentSlug("researcher");
        child.setSubagentName("调研助手");
        child.setStatus(RunModels.STATUS_COMPLETED);

        RunToolCallEntity residual = new RunToolCallEntity();
        residual.setId("rtc_1");
        residual.setRunId("run_parent");
        residual.setSessionId("ses_1");
        residual.setProtocolToolCallId("call_1");
        residual.setStatus(RunToolCallStatus.EXECUTING);

        ExecutionMessageEntity childAssistantMsg = new ExecutionMessageEntity();
        childAssistantMsg.setRole(ExecutionMessageRole.ASSISTANT);
        childAssistantMsg.setParts(MessagePart.textParts("汇总报告"));

        when(runMapper.selectByIdForUpdate("run_parent")).thenReturn(parent);
        when(runMapper.countActiveChildrenByParentRunId("run_parent")).thenReturn(0L);
        when(runToolCallMapper.selectExecutingDispatchCalls("run_parent"))
                .thenReturn(List.of(residual));
        when(runMapper.listByParentRunId("run_parent")).thenReturn(List.of(child));
        when(executionMessageMapper.selectOne(any())).thenReturn(childAssistantMsg);
        when(executionMessageMapper.selectMaxSequenceBySessionId("ses_1")).thenReturn(5L);
        when(runMapper.resumeFromWaitingForSubagents("run_parent", now)).thenReturn(1);

        coordinator.reconcileWaitingParent("run_parent");

        assertEquals(RunToolCallStatus.COMPLETED, residual.getStatus());
        verify(executionMessageMapper).insert(any(ExecutionMessageEntity.class));
        verify(runMapper).resumeFromWaitingForSubagents("run_parent", now);
        verify(eventPublisher)
                .publish(eq("run_parent"), eq("ses_1"), eq(RunEventType.SUBAGENTS_RESUMED), any());
    }

    @Test
    void onSubRunTerminalMapsMaxLlmRequestsExceededToFriendlySummary() {
        RunEntity parent = sampleParentRun();
        parent.setStatus(RunModels.STATUS_WAITING_FOR_SUBAGENTS);

        RunEntity child = new RunEntity();
        child.setId("sub_1");
        child.setSessionId("ses_1");
        child.setParentRunId("run_parent");
        child.setParentProtocolToolCallId("call_1");
        child.setSubagentSlug("researcher");
        child.setSubagentName("调研助手");
        child.setStatus(RunModels.STATUS_FAILED);
        child.setErrorCode(RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED);

        RunToolCallEntity tc = new RunToolCallEntity();
        tc.setId("rtc_1");
        tc.setRunId("run_parent");
        tc.setSessionId("ses_1");
        tc.setProtocolToolCallId("call_1");
        tc.setStatus(RunToolCallStatus.EXECUTING);

        when(runMapper.selectByIdForUpdate("run_parent")).thenReturn(parent);
        when(runToolCallMapper.selectByRunAndCallIdForUpdate("run_parent", "ses_1", "call_1"))
                .thenReturn(tc);
        when(executionMessageMapper.selectMaxSequenceBySessionId("ses_1")).thenReturn(4L);
        when(runMapper.countActiveChildrenByParentRunId("run_parent")).thenReturn(0L);
        when(runMapper.resumeFromWaitingForSubagents("run_parent", now)).thenReturn(1);

        coordinator.onSubRunTerminal(
                child,
                RunModels.STATUS_FAILED,
                null,
                RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED);

        assertEquals(RunToolCallStatus.FAILED, tc.getStatus());
        assertEquals(RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED, tc.getErrorCode());
        assertEquals("error", tc.getOutcome().get("status"));
        assertEquals("子智能体已达到最大推理轮次上限。", tc.getOutcome().get("summary"));

        ArgumentCaptor<ExecutionMessageEntity> msgCaptor =
                ArgumentCaptor.forClass(ExecutionMessageEntity.class);
        verify(executionMessageMapper).insert(msgCaptor.capture());
        assertTrue(msgCaptor.getValue().getParts().toString().contains("子智能体已达到最大推理轮次上限。"));
        verify(runMapper).resumeFromWaitingForSubagents("run_parent", now);
    }

    @Test
    void prepareSubagentDispatchValidatesWithoutQueryingCumulativeQuota() {
        RunEntity parent = sampleParentRun();
        SubagentEntity sub = new SubagentEntity();
        sub.setId("sa_1");
        sub.setSlug("researcher");
        sub.setName("调研助手");
        sub.setSystemPrompt("prompt");
        sub.setVisibilityScope(VisibilityScope.COMPANY);
        sub.setEnabled(true);

        when(subagentMapper.selectOne(any())).thenReturn(sub);
        when(accessPolicyService.canReadTarget(eq("usr_1"), any())).thenReturn(true);
        when(modelProfileService.buildModelSnapshot("llmprof_parent"))
                .thenReturn(sampleSnapshot("llmprof_parent"));

        PreparedSubagentDispatch prep =
                coordinator.prepareSubagentDispatch(
                        parent, "{\"subagent_slug\":\"researcher\",\"task\":\"任务\"}");

        assertTrue(prep.valid());
        verify(runMapper, never()).countByParentRunId(any());
    }

    @Test
    void dispatchSubRunsAndSuspendParentCapsPerRoundAndClampsPartialCumulativeQuota() {
        RunEntity parent = sampleParentRun();

        SubagentEntity sub = new SubagentEntity();
        sub.setId("sa_1");
        sub.setSlug("researcher");
        sub.setName("调研助手");
        sub.setSystemPrompt("prompt");
        sub.setVisibilityScope(VisibilityScope.COMPANY);
        sub.setEnabled(true);

        when(subagentMapper.selectOne(any())).thenReturn(sub);
        when(accessPolicyService.canReadTarget(eq("usr_1"), any())).thenReturn(true);
        when(modelProfileService.buildModelSnapshot("llmprof_parent"))
                .thenReturn(sampleSnapshot("llmprof_parent"));

        PreparedSubagentDispatch prep =
                coordinator.prepareSubagentDispatch(
                        parent, "{\"subagent_slug\":\"researcher\",\"task\":\"任务\"}");
        assertTrue(prep.valid());

        // 1. 单轮超过 5 个时，仅接受前 5 个并把第 6 个标为 round limit 失败 + 写入 tool 回执
        List<PendingSubagentDispatch> sixDispatches = new java.util.ArrayList<>();
        for (int i = 1; i <= 6; i++) {
            RunToolCallEntity tc = new RunToolCallEntity();
            tc.setId("rtc_r_" + i);
            tc.setProtocolToolCallId("call_r_" + i);
            sixDispatches.add(new PendingSubagentDispatch(tc, prep));
        }
        when(runMapper.selectByIdForUpdate("run_parent")).thenReturn(parent);
        when(runMapper.countByParentRunId("run_parent")).thenReturn(0L);
        when(runMapper.markWaitingForSubagentsIfOwner("run_parent", "wrk_1", 1L, now))
                .thenReturn(1);
        when(executionMessageMapper.selectMaxSequenceBySessionId("ses_1"))
                .thenReturn(1L, 2L, 3L, 4L, 5L, 6L);

        DispatchOutcome roundOutcome =
                coordinator.dispatchSubRunsAndSuspendParent(parent, 1L, sixDispatches);
        assertEquals(DispatchStatus.SUSPENDED, roundOutcome.status());
        assertEquals(1, roundOutcome.rejectedMessages().size());
        assertEquals("call_r_6", roundOutcome.rejectedMessages().get(0).toolCallId());

        verify(runMapper, times(SubagentModels.MAX_SUBAGENTS_PER_ROUND))
                .insert(any(RunEntity.class));
        verify(runToolCallMapper, times(6)).insert(any(RunToolCallEntity.class));
        RunToolCallEntity roundOverflowCall = sixDispatches.get(5).toolCall();
        assertEquals(RunToolCallStatus.FAILED, roundOverflowCall.getStatus());
        assertEquals(
                SubagentModels.ERROR_SUBAGENT_ROUND_LIMIT_EXCEEDED,
                roundOverflowCall.getErrorCode());
        assertNotNull(roundOverflowCall.getResultMessageId());

        // 2. 已有 9 个子 Run 且传入 2 个委派时，仅创建第 10 个子 Run，并将第 2 个标为 total limit 失败
        RunToolCallEntity tc1 = new RunToolCallEntity();
        tc1.setId("rtc_1");
        tc1.setProtocolToolCallId("call_1");
        RunToolCallEntity tc2 = new RunToolCallEntity();
        tc2.setId("rtc_2");
        tc2.setProtocolToolCallId("call_2");

        when(runMapper.countByParentRunId("run_parent")).thenReturn(9L);
        when(executionMessageMapper.selectMaxSequenceBySessionId("ses_1")).thenReturn(10L, 11L);

        DispatchOutcome partialOutcome =
                coordinator.dispatchSubRunsAndSuspendParent(
                        parent,
                        1L,
                        List.of(
                                new PendingSubagentDispatch(tc1, prep),
                                new PendingSubagentDispatch(tc2, prep)));
        assertEquals(DispatchStatus.SUSPENDED, partialOutcome.status());
        assertEquals(1, partialOutcome.rejectedMessages().size());
        assertEquals("call_2", partialOutcome.rejectedMessages().get(0).toolCallId());

        ArgumentCaptor<RunEntity> insertedChildCaptor = ArgumentCaptor.forClass(RunEntity.class);
        verify(runMapper, times(SubagentModels.MAX_SUBAGENTS_PER_ROUND + 1))
                .insert(insertedChildCaptor.capture());
        assertEquals(10, insertedChildCaptor.getValue().getToolSnapshot().taskIndex());

        assertEquals(RunToolCallStatus.EXECUTING, tc1.getStatus());
        assertEquals(RunToolCallStatus.FAILED, tc2.getStatus());
        assertEquals(
                SubagentModels.ERROR_SUBAGENT_TOTAL_LIMIT_EXCEEDED, tc2.getErrorCode());
        assertNotNull(tc2.getResultMessageId());

        ArgumentCaptor<ExecutionMessageEntity> msgCaptor =
                ArgumentCaptor.forClass(ExecutionMessageEntity.class);
        verify(executionMessageMapper, times(8)).insert(msgCaptor.capture());
        assertTrue(
                msgCaptor.getAllValues().stream()
                        .anyMatch(
                                m ->
                                        ExecutionMessageRole.TOOL == m.getRole()
                                                && "call_2".equals(m.getProtocolToolCallId())));
    }

    @Test
    void dispatchSubRunsAndSuspendParentRejectsAllWithoutSuspendingWhenQuotaExhausted() {
        RunEntity parent = sampleParentRun();

        SubagentEntity sub = new SubagentEntity();
        sub.setId("sa_1");
        sub.setSlug("researcher");
        sub.setName("调研助手");
        sub.setSystemPrompt("prompt");
        sub.setVisibilityScope(VisibilityScope.COMPANY);
        sub.setEnabled(true);

        when(subagentMapper.selectOne(any())).thenReturn(sub);
        when(accessPolicyService.canReadTarget(eq("usr_1"), any())).thenReturn(true);
        when(modelProfileService.buildModelSnapshot("llmprof_parent"))
                .thenReturn(sampleSnapshot("llmprof_parent"));

        PreparedSubagentDispatch prep =
                coordinator.prepareSubagentDispatch(
                        parent, "{\"subagent_slug\":\"researcher\",\"task\":\"任务\"}");

        RunToolCallEntity tc1 = new RunToolCallEntity();
        tc1.setId("rtc_ex_1");
        tc1.setProtocolToolCallId("call_ex_1");
        RunToolCallEntity tc2 = new RunToolCallEntity();
        tc2.setId("rtc_ex_2");
        tc2.setProtocolToolCallId("call_ex_2");

        when(runMapper.selectByIdForUpdate("run_parent")).thenReturn(parent);
        when(runMapper.countByParentRunId("run_parent"))
                .thenReturn((long) SubagentModels.MAX_SUBAGENTS_PER_RUN);
        when(executionMessageMapper.selectMaxSequenceBySessionId("ses_1")).thenReturn(20L, 21L);

        DispatchOutcome outcome =
                coordinator.dispatchSubRunsAndSuspendParent(
                        parent,
                        1L,
                        List.of(
                                new PendingSubagentDispatch(tc1, prep, false),
                                new PendingSubagentDispatch(tc2, prep, true)));

        assertEquals(DispatchStatus.ALL_REJECTED_CONTINUE, outcome.status());
        assertEquals(2, outcome.rejectedMessages().size());
        assertEquals("call_ex_1", outcome.rejectedMessages().get(0).toolCallId());
        assertEquals("call_ex_2", outcome.rejectedMessages().get(1).toolCallId());
        assertTrue(outcome.rejectedMessages().get(0).outputText().contains("上限"));

        verify(runMapper, never()).markWaitingForSubagentsIfOwner(any(), any(), eq(1L), any());
        verify(runMapper, never()).insert(any(RunEntity.class));
        verify(runToolCallMapper).insert(tc1);
        verify(runToolCallMapper).updateById(tc2);
        assertEquals(RunToolCallStatus.FAILED, tc1.getStatus());
        assertEquals(
                SubagentModels.ERROR_SUBAGENT_TOTAL_LIMIT_EXCEEDED, tc1.getErrorCode());
        assertEquals(RunToolCallStatus.FAILED, tc2.getStatus());
        assertEquals(
                SubagentModels.ERROR_SUBAGENT_TOTAL_LIMIT_EXCEEDED, tc2.getErrorCode());
        verify(executionMessageMapper, times(2)).insert(any(ExecutionMessageEntity.class));
        verify(eventPublisher, never()).publish(any(), any(), any(), any());
    }

    @Test
    void dispatchSubRunsAndSuspendParentUpdatesPrePersistedApprovalCallsWithoutReinserting() {
        RunEntity parent = sampleParentRun();

        SubagentEntity sub = new SubagentEntity();
        sub.setId("sa_1");
        sub.setSlug("researcher");
        sub.setName("调研助手");
        sub.setSystemPrompt("prompt");
        sub.setVisibilityScope(VisibilityScope.COMPANY);
        sub.setEnabled(true);

        when(subagentMapper.selectOne(any())).thenReturn(sub);
        when(accessPolicyService.canReadTarget(eq("usr_1"), any())).thenReturn(true);
        when(modelProfileService.buildModelSnapshot("llmprof_parent"))
                .thenReturn(sampleSnapshot("llmprof_parent"));
        PreparedSubagentDispatch prep =
                coordinator.prepareSubagentDispatch(
                        parent, "{\"subagent_slug\":\"researcher\",\"task\":\"审批任务\"}");

        RunToolCallEntity approvedCall1 = new RunToolCallEntity();
        approvedCall1.setId("rtc_app_1");
        approvedCall1.setProtocolToolCallId("call_app_1");
        approvedCall1.setStatus(RunToolCallStatus.APPROVED);
        RunToolCallEntity approvedCall2 = new RunToolCallEntity();
        approvedCall2.setId("rtc_app_2");
        approvedCall2.setProtocolToolCallId("call_app_2");
        approvedCall2.setStatus(RunToolCallStatus.APPROVED);

        when(runMapper.selectByIdForUpdate("run_parent")).thenReturn(parent);
        when(runMapper.countByParentRunId("run_parent")).thenReturn(9L);
        when(runMapper.markWaitingForSubagentsIfOwner("run_parent", "wrk_1", 1L, now))
                .thenReturn(1);
        when(executionMessageMapper.selectMaxSequenceBySessionId("ses_1")).thenReturn(30L, 31L);

        DispatchOutcome outcome =
                coordinator.dispatchSubRunsAndSuspendParent(
                        parent,
                        1L,
                        List.of(
                                new PendingSubagentDispatch(approvedCall1, prep, true),
                                new PendingSubagentDispatch(approvedCall2, prep, true)));

        assertEquals(DispatchStatus.SUSPENDED, outcome.status());
        assertEquals(1, outcome.rejectedMessages().size());
        verify(runToolCallMapper, never()).insert(any(RunToolCallEntity.class));
        verify(runToolCallMapper).updateById(approvedCall1);
        verify(runToolCallMapper).updateById(approvedCall2);
        assertEquals(RunToolCallStatus.EXECUTING, approvedCall1.getStatus());
        assertEquals(RunToolCallStatus.FAILED, approvedCall2.getStatus());
    }

    @Test
    void rejectsNullTransactionTemplateInConstructors() {
        assertThrows(
                NullPointerException.class,
                () -> new ExecutionMessageWriter(executionMessageMapper, null));
        assertThrows(
                NullPointerException.class,
                () ->
                        new SubagentRunCoordinator(
                                runMapper,
                                runToolCallMapper,
                                runInputRequestMapper,
                                executionMessageMapper,
                                new ExecutionMessageWriter(
                                        executionMessageMapper,
                                        TestTransactionTemplates.passthrough()),
                                subagentMapper,
                                accessPolicyService,
                                modelProfileService,
                                eventPublisher,
                                Clock.fixed(now, ZoneOffset.UTC),
                                null,
                                mock(com.athena.run.service.RunSnapshotService.class)));
    }

    @Test
    void cascadeCancelChildrenDeletesContextSnapshotForNonRunningSubRuns() {
        RunContextSnapshotStore snapshotStore = mock(RunContextSnapshotStore.class);
        TransactionTemplate txTemplate = TestTransactionTemplates.passthrough();
        SubagentRunCoordinator cachedCoordinator =
                new SubagentRunCoordinator(
                        runMapper,
                        runToolCallMapper,
                        runInputRequestMapper,
                        executionMessageMapper,
                        new ExecutionMessageWriter(executionMessageMapper, txTemplate),
                        subagentMapper,
                        accessPolicyService,
                        modelProfileService,
                        eventPublisher,
                        Clock.fixed(now, ZoneOffset.UTC),
                        txTemplate,
                        mock(com.athena.run.service.RunSnapshotService.class),
                        snapshotStore);

        RunEntity parent = sampleParentRun();
        RunEntity waitingChild = new RunEntity();
        waitingChild.setId("sub_waiting");
        waitingChild.setSessionId("ses_1");
        waitingChild.setParentRunId("run_parent");
        waitingChild.setStatus(com.athena.run.enums.RunStatus.WAITING_FOR_APPROVAL);

        when(runMapper.listByParentRunIdForUpdate("run_parent")).thenReturn(List.of(waitingChild));
        when(runToolCallMapper.selectPendingApprovals("sub_waiting")).thenReturn(List.of());
        when(runToolCallMapper.selectApprovedCalls("sub_waiting")).thenReturn(List.of());
        when(runToolCallMapper.selectExecutingDispatchCalls("run_parent")).thenReturn(List.of());
        when(runToolCallMapper.selectApprovedCalls("run_parent")).thenReturn(List.of());
        when(runToolCallMapper.selectPendingApprovals("run_parent")).thenReturn(List.of());

        cachedCoordinator.cascadeCancelChildren(parent, now);

        verify(snapshotStore).delete("sub_waiting");
    }
}
