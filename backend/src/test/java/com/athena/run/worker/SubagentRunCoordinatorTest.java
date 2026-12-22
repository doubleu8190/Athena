package com.athena.run.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.access.enums.VisibilityScope;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.llm.client.LlmMessage;
import com.athena.llm.client.LlmRole;
import com.athena.llm.model.LlmModels.ModelProfileResponse;
import com.athena.message.entity.ExecutionMessageEntity;
import com.athena.message.enums.ExecutionMessageRole;
import com.athena.message.service.ExecutionMessageWriter;
import com.athena.run.RunIntegrationTestSupport;
import com.athena.run.RunIntegrationTestSupport.RunContext;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunEventEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.enums.ToolKind;
import com.athena.run.model.RunModels;
import com.athena.run.service.RunContextSnapshotStore.RunContextSnapshot;
import com.athena.run.worker.SubagentRunCoordinator.FinalizeDispatchOutcome;
import com.athena.run.worker.SubagentRunCoordinator.FinalizeDispatchStatus;
import com.athena.run.worker.SubagentRunCoordinator.PendingSubagentDispatch;
import com.athena.run.worker.SubagentRunCoordinator.PreDispatchOutcome;
import com.athena.run.worker.SubagentRunCoordinator.PreDispatchStatus;
import com.athena.run.worker.SubagentRunCoordinator.PreparedSubagentDispatch;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.model.SubagentModels;
import com.athena.tool.runtime.ToolOptions;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SubagentRunCoordinatorTest {

    private static final Instant NOW = RunIntegrationTestSupport.DEFAULT_NOW;

    private static RunEntity seedRunningParent(
            RunContext ctx, String runId, String sessionId, String ownerId, String modelProfileId) {
        RunIntegrationTestSupport.seedRun(
                ctx.transactionTemplate(),
                ctx.jdbc(),
                runId,
                sessionId,
                ownerId,
                RunStatus.RUNNING,
                0,
                null,
                "wrk_1",
                1L,
                NOW.plusSeconds(60),
                NOW);
        ctx.jdbc()
                .update(
                        "UPDATE runs SET model_profile_id = ?, main_prompt_version_id = ?,"
                                + " context_cutoff_sequence = 1"
                                + " WHERE id = ?",
                        modelProfileId,
                        "sysprompt_main_initial",
                        runId);
        RunEntity parent = ctx.runMapper().selectById(runId);
        ctx.snapshotService().hydrate(parent);
        return parent;
    }

    private static void seedSubagent(
            RunContext ctx,
            String id,
            String slug,
            String name,
            String systemPrompt,
            String modelProfileId,
            List<String> allowedToolIds,
            Integer maxLlmRequests,
            Integer timeoutSeconds) {
        SubagentEntity sub = new SubagentEntity();
        sub.setId(id);
        sub.setSlug(slug);
        sub.setName(name);
        sub.setDescription("desc " + slug);
        sub.setSystemPrompt(systemPrompt);
        sub.setModelProfileId(modelProfileId);
        sub.setAllowedToolIds(allowedToolIds);
        sub.setVisibilityScope(VisibilityScope.COMPANY);
        sub.setEnabled(true);
        sub.setMaxLlmRequests(maxLlmRequests);
        sub.setTimeoutSeconds(timeoutSeconds);
        sub.setVersion(1);
        sub.setCreatedBy("usr_admin");
        sub.setCreatedAt(NOW);
        sub.setUpdatedAt(NOW);
        ctx.subagentMapper().insert(sub);
    }

    private static RunToolCallEntity newDispatchToolCall(
            RunContext ctx,
            String id,
            String runId,
            String sessionId,
            String callId,
            long ordinal) {
        String callMsgId = "emsg_call_" + runId;
        Integer exists =
                ctx.jdbc()
                        .queryForObject(
                                "SELECT COUNT(*) FROM execution_messages WHERE id = ?",
                                Integer.class,
                                callMsgId);
        if (exists == null || exists == 0) {
            Long nextSeq =
                    ctx.jdbc()
                            .queryForObject(
                                    "SELECT COALESCE(MAX(sequence), 0) + 1 FROM execution_messages"
                                            + " WHERE session_id = ?",
                                    Long.class,
                                    sessionId);
            RunIntegrationTestSupport.seedExecutionMessage(
                    ctx.jdbc(),
                    callMsgId,
                    sessionId,
                    runId,
                    nextSeq == null ? 1L : nextSeq,
                    "assistant",
                    "[{\"type\":\"text\",\"text\":\"dispatch\"}]",
                    NOW);
        }
        RunToolCallEntity tc = new RunToolCallEntity();
        tc.setId(id);
        tc.setRunId(runId);
        tc.setSessionId(sessionId);
        tc.setProtocolToolCallId(callId);
        tc.setOrdinal(ordinal);
        tc.setToolId(SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID);
        tc.setToolKind(ToolKind.BUILTIN);
        tc.setFunctionName("dispatch_subagents");
        tc.setExecutionEpoch(1L);
        tc.setStatus(RunToolCallStatus.EXECUTING);
        tc.setCallMessageId(callMsgId);
        tc.setRequiresApproval(false);
        tc.setRoundNo(0L);
        return tc;
    }

    @Test
    void dispatchesMultipleSubRunsAtomicallyAndSuspendsParent() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_sub_dispatch",
                ctx -> {
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
                    ModelProfileResponse parentProfile =
                            RunIntegrationTestSupport.seedDefaultModelProfile(
                                    ctx, admin, "Parent Model");
                    ModelProfileResponse subProfile =
                            RunIntegrationTestSupport.seedDefaultModelProfile(
                                    ctx, admin, "Sub Model");

                    RunEntity parent =
                            seedRunningParent(
                                    ctx, "run_parent", "ses_1", "usr_1", parentProfile.id());
                    seedSubagent(
                            ctx,
                            "sa_1",
                            "researcher",
                            "调研助手",
                            "你是调研助手",
                            null,
                            List.of("builtin_knowledge_search", "dispatch_subagents"),
                            6,
                            90);
                    seedSubagent(
                            ctx,
                            "sa_2",
                            "reviewer",
                            "代码助手",
                            "你是代码助手",
                            subProfile.id(),
                            List.of("builtin_session_file_read"),
                            null,
                            null);

                    PreparedSubagentDispatch prep1 =
                            ctx.subagentRunCoordinator()
                                    .prepareSubagentDispatch(
                                            parent,
                                            "{\"subagent_slug\":\"researcher\",\"task\":\"查财报 2024\"}",
                                            ToolOptions.DEFAULT);
                    PreparedSubagentDispatch prep2 =
                            ctx.subagentRunCoordinator()
                                    .prepareSubagentDispatch(
                                            parent,
                                            "{\"subagent_slug\":\"reviewer\",\"task\":\"查构建脚本\"}",
                                            ToolOptions.DEFAULT);
                    assertTrue(prep1.valid());
                    assertTrue(prep2.valid());

                    RunToolCallEntity tc1 =
                            newDispatchToolCall(ctx, "rtc_1", "run_parent", "ses_1", "call_1", 1L);
                    RunToolCallEntity tc2 =
                            newDispatchToolCall(ctx, "rtc_2", "run_parent", "ses_1", "call_2", 2L);

                    PreDispatchOutcome pre =
                            ctx.subagentRunCoordinator()
                                    .dispatchSubRuns(
                                            parent,
                                            1L,
                                            List.of(
                                                    new PendingSubagentDispatch(tc1, prep1),
                                                    new PendingSubagentDispatch(tc2, prep2)),
                                            List.of());
                    assertEquals(PreDispatchStatus.DISPATCHED, pre.status());
                    assertTrue(pre.rejectedMessages().isEmpty());

                    FinalizeDispatchOutcome fin =
                            ctx.subagentRunCoordinator()
                                    .suspendParentOrCollectCompleted(
                                            parent, 1L, pre.dispatchedToolCallIds(), pre.subRunIds());
                    assertEquals(FinalizeDispatchStatus.SUSPENDED, fin.status());

                    RunEntity updatedParent = ctx.runMapper().selectById("run_parent");
                    assertEquals(RunStatus.WAITING_FOR_SUBAGENTS, updatedParent.getStatus());

                    List<RunEntity> children = ctx.runMapper().listByParentRunId("run_parent");
                    assertEquals(2, children.size());
                    children.forEach(ctx.snapshotService()::hydrate);

                    RunEntity child1 =
                            children.stream()
                                    .filter(c -> "call_1".equals(c.getParentProtocolToolCallId()))
                                    .findFirst()
                                    .orElseThrow();
                    assertEquals(1, child1.getDepth());
                    assertEquals("run_parent", child1.getParentRunId());
                    assertEquals("run_parent", child1.getRootRunId());
                    assertEquals(RunStatus.QUEUED, child1.getStatus());
                    assertEquals("researcher", child1.getSubagentSlug());
                    assertEquals(6, child1.getMaxLlmRequests());
                    assertEquals(90, child1.getTimeoutSeconds());
                    assertEquals(1, child1.getToolSnapshot().taskIndex());
                    assertEquals("查财报 2024", child1.getToolSnapshot().taskSummary());
                    assertEquals(
                            List.of(
                                    "builtin_knowledge_search",
                                    "builtin_tool_call_result_get",
                                    "builtin_request_user_input"),
                            child1.getToolSnapshot().allowedToolIds());

                    RunEntity child2 =
                            children.stream()
                                    .filter(c -> "call_2".equals(c.getParentProtocolToolCallId()))
                                    .findFirst()
                                    .orElseThrow();
                    assertEquals(subProfile.id(), child2.getModelProfileId());
                    assertEquals(2, child2.getToolSnapshot().taskIndex());
                    RunWorkerProperties defaultProps = RunWorkerProperties.defaults();
                    assertEquals(
                            defaultProps.subagentDefaultMaxLlmRequests(),
                            child2.getMaxLlmRequests());
                    assertEquals(
                            defaultProps.subagentDefaultTimeoutSeconds(),
                            child2.getTimeoutSeconds());

                    List<ExecutionMessageEntity> execMsgs =
                            ctx.executionMessageMapper()
                                    .selectList(
                                            new LambdaQueryWrapper<ExecutionMessageEntity>()
                                                    .eq(
                                                            ExecutionMessageEntity::getSessionId,
                                                            "ses_1")
                                                    .eq(
                                                            ExecutionMessageEntity::getRole,
                                                            ExecutionMessageRole.USER)
                                                    .orderByAsc(
                                                            ExecutionMessageEntity::getSequence));
                    assertEquals(2, execMsgs.size());
                    assertEquals(ExecutionMessageRole.USER, execMsgs.get(0).getRole());

                    List<RunEventEntity> events =
                            ctx.runEventMapper().listAfterSequence("run_parent", "ses_1", 0L, 10);
                    assertTrue(
                            events.stream()
                                    .anyMatch(
                                            e ->
                                                    e.getType()
                                                            == RunEventType.WAITING_FOR_SUBAGENTS));
                });
    }

    @Test
    void doesNotInsertChildrenWhenParentLeaseLostBeforeSuspend() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_sub_leaselost",
                ctx -> {
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
                    ModelProfileResponse profile =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "M1");
                    RunEntity parent =
                            seedRunningParent(ctx, "run_parent", "ses_1", "usr_1", profile.id());
                    seedSubagent(
                            ctx,
                            "sa_1",
                            "researcher",
                            "调研助手",
                            "prompt",
                            null,
                            List.of("builtin_knowledge_search"),
                            null,
                            null);

                    PreparedSubagentDispatch prep =
                            ctx.subagentRunCoordinator()
                                    .prepareSubagentDispatch(
                                            parent,
                                            "{\"subagent_slug\":\"researcher\",\"task\":\"任务\"}",
                                            ToolOptions.DEFAULT);
                    RunToolCallEntity tc =
                            newDispatchToolCall(ctx, "rtc_1", "run_parent", "ses_1", "call_1", 1L);

                    // 模拟另一个 worker 抢占了父 Run 租约
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET worker_id = 'wrk_other', execution_epoch = 2"
                                            + " WHERE id = 'run_parent'");

                    PreDispatchOutcome outcome =
                            ctx.subagentRunCoordinator()
                                    .dispatchSubRuns(
                                            parent,
                                            1L,
                                            List.of(new PendingSubagentDispatch(tc, prep)),
                                            List.of());
                    assertEquals(PreDispatchStatus.LEASE_LOST_OR_CANCELLED, outcome.status());
                    assertEquals(0L, ctx.runMapper().countByParentRunId("run_parent"));
                    assertEquals(0, ctx.runToolCallMapper().selectList(null).size());
                    assertEquals(
                            0L,
                            ctx.executionMessageMapper()
                                    .selectCount(
                                            new LambdaQueryWrapper<ExecutionMessageEntity>()
                                                    .eq(
                                                            ExecutionMessageEntity::getRole,
                                                            ExecutionMessageRole.USER)));
                });
    }

    @Test
    void convergesConcurrentChildrenSequentiallyAndResumesParentOnlyWhenAllTerminal()
            throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_sub_converge",
                ctx -> {
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
                    ModelProfileResponse profile =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "M1");

                    RunEntity parent =
                            seedRunningParent(ctx, "run_parent", "ses_1", "usr_1", profile.id());
                    seedSubagent(
                            ctx,
                            "sa_1",
                            "researcher",
                            "调研助手",
                            "p1",
                            null,
                            List.of(),
                            null,
                            null);
                    seedSubagent(
                            ctx,
                            "sa_2",
                            "reviewer",
                            "代码助手",
                            "p2",
                            null,
                            List.of(),
                            null,
                            null);

                    PreparedSubagentDispatch p1 =
                            ctx.subagentRunCoordinator()
                                    .prepareSubagentDispatch(
                                            parent,
                                            "{\"subagent_slug\":\"researcher\",\"task\":\"t1\"}",
                                            ToolOptions.DEFAULT);
                    PreparedSubagentDispatch p2 =
                            ctx.subagentRunCoordinator()
                                    .prepareSubagentDispatch(
                                            parent,
                                            "{\"subagent_slug\":\"reviewer\",\"task\":\"t2\"}",
                                            ToolOptions.DEFAULT);
                    RunToolCallEntity tc1 =
                            newDispatchToolCall(ctx, "rtc_1", "run_parent", "ses_1", "call_1", 1L);
                    RunToolCallEntity tc2 =
                            newDispatchToolCall(ctx, "rtc_2", "run_parent", "ses_1", "call_2", 2L);
                    PreDispatchOutcome pre =
                            ctx.subagentRunCoordinator()
                                    .dispatchSubRuns(
                                            parent,
                                            1L,
                                            List.of(
                                                    new PendingSubagentDispatch(tc1, p1),
                                                    new PendingSubagentDispatch(tc2, p2)),
                                            List.of());
                    ctx.subagentRunCoordinator()
                            .suspendParentOrCollectCompleted(
                                    parent, 1L, pre.dispatchedToolCallIds(), pre.subRunIds());

                    List<RunEntity> children = ctx.runMapper().listByParentRunId("run_parent");
                    RunEntity sub1 =
                            children.stream()
                                    .filter(c -> "call_1".equals(c.getParentProtocolToolCallId()))
                                    .findFirst()
                                    .orElseThrow();
                    RunEntity sub2 =
                            children.stream()
                                    .filter(c -> "call_2".equals(c.getParentProtocolToolCallId()))
                                    .findFirst()
                                    .orElseThrow();

                    // 第 1 个子 Run 进入完成终态（第 2 个仍 queued）
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET status = 'completed' WHERE id = ?",
                                    sub1.getId());
                    ctx.subagentRunCoordinator()
                            .onSubRunTerminal(sub1, RunStatus.COMPLETED, "结果1", null);

                    RunToolCallEntity reloadedTc1 = ctx.runToolCallMapper().selectById("rtc_1");
                    assertEquals(RunToolCallStatus.COMPLETED, reloadedTc1.getStatus());
                    assertNotNull(reloadedTc1.getResultMessageId());
                    assertEquals(
                            RunStatus.WAITING_FOR_SUBAGENTS,
                            ctx.runMapper().selectById("run_parent").getStatus());

                    long toolMsgCountAfterFirst =
                            ctx.executionMessageMapper()
                                    .selectCount(
                                            new LambdaQueryWrapper<ExecutionMessageEntity>()
                                                    .eq(
                                                            ExecutionMessageEntity::getRole,
                                                            ExecutionMessageRole.TOOL));
                    assertEquals(1L, toolMsgCountAfterFirst);

                    // 幂等重放第 1 个子 Run 终态：绝不重复写入 tool 消息
                    ctx.subagentRunCoordinator()
                            .onSubRunTerminal(sub1, RunStatus.COMPLETED, "结果1", null);
                    assertEquals(
                            1L,
                            ctx.executionMessageMapper()
                                    .selectCount(
                                            new LambdaQueryWrapper<ExecutionMessageEntity>()
                                                    .eq(
                                                            ExecutionMessageEntity::getRole,
                                                            ExecutionMessageRole.TOOL)));

                    // 第 2 个子 Run 超时失败：全部终态，唤醒父 Run 为 queued
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET status = 'failed', error_code ="
                                            + " 'run_execution_timeout' WHERE id = ?",
                                    sub2.getId());
                    ctx.subagentRunCoordinator()
                            .onSubRunTerminal(
                                    sub2, RunStatus.FAILED, null, "run_execution_timeout");

                    RunToolCallEntity reloadedTc2 = ctx.runToolCallMapper().selectById("rtc_2");
                    assertEquals(RunToolCallStatus.FAILED, reloadedTc2.getStatus());
                    assertEquals("run_execution_timeout", reloadedTc2.getErrorCode());
                    assertEquals("error", reloadedTc2.getOutcome().get("status"));
                    assertEquals(
                            RunStatus.QUEUED, ctx.runMapper().selectById("run_parent").getStatus());

                    List<RunEventEntity> events =
                            ctx.runEventMapper().listAfterSequence("run_parent", "ses_1", 0L, 20);
                    assertTrue(
                            events.stream()
                                    .anyMatch(
                                            e -> e.getType() == RunEventType.SUBAGENTS_RESUMED));
                });
    }

    @Test
    void doesNotResumeCancelledParentWhenChildFinishesLater() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_sub_canparent",
                ctx -> {
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_parent",
                            "ses_1",
                            "usr_1",
                            RunStatus.CANCELLED,
                            NOW);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "sub_1",
                            "ses_1",
                            "usr_1",
                            RunStatus.CANCELLED,
                            1,
                            "run_parent",
                            null,
                            1L,
                            null,
                            NOW);
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET parent_protocol_tool_call_id = 'call_1'"
                                            + " WHERE id = 'sub_1'");
                    RunToolCallEntity tc =
                            newDispatchToolCall(ctx, "rtc_1", "run_parent", "ses_1", "call_1", 1L);
                    tc.setStatus(RunToolCallStatus.CANCELLED);
                    ctx.runToolCallMapper().insert(tc);

                    RunEntity sub1 = ctx.runMapper().selectById("sub_1");
                    ctx.subagentRunCoordinator()
                            .onSubRunTerminal(sub1, RunStatus.CANCELLED, null, "run_cancelled");

                    assertEquals(
                            RunStatus.CANCELLED,
                            ctx.runMapper().selectById("run_parent").getStatus());
                    assertEquals(
                            0L,
                            ctx.executionMessageMapper()
                                    .selectCount(
                                            new LambdaQueryWrapper<ExecutionMessageEntity>()
                                                    .eq(
                                                            ExecutionMessageEntity::getRole,
                                                            ExecutionMessageRole.TOOL)));
                    List<RunEventEntity> events =
                            ctx.runEventMapper().listAfterSequence("run_parent", "ses_1", 0L, 10);
                    assertTrue(
                            events.stream()
                                    .noneMatch(
                                            e -> e.getType() == RunEventType.SUBAGENTS_RESUMED));
                });
    }

    @Test
    void cascadeCancelChildrenHandlesRunningQueuedWaitingApprovalsAndDeletesSnapshot()
            throws Exception {
        RunIntegrationTestSupport.withIsolatedPgAndRedis(
                "run_sub_cascade",
                ctx -> {
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_parent",
                            "ses_1",
                            "usr_1",
                            RunStatus.WAITING_FOR_SUBAGENTS,
                            NOW);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "sub_run",
                            "ses_1",
                            "usr_1",
                            RunStatus.RUNNING,
                            1,
                            "run_parent",
                            "wrk_1",
                            1L,
                            NOW.plusSeconds(60),
                            NOW);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "sub_app",
                            "ses_1",
                            "usr_1",
                            RunStatus.WAITING_FOR_APPROVAL,
                            1,
                            "run_parent",
                            null,
                            1L,
                            null,
                            NOW);

                    ctx.trackRunRedisKeys("sub_app");
                    ctx.contextSnapshotStore()
                            .save(
                                    new RunContextSnapshot(
                                            1,
                                            "sub_app",
                                            1L,
                                            1L,
                                            1L,
                                            0,
                                            List.of(LlmMessage.ofText(LlmRole.SYSTEM, "sys")),
                                            NOW));
                    assertTrue(ctx.contextSnapshotStore().load("sub_app").isPresent());

                    RunToolCallEntity pendingApprovalCall =
                            newDispatchToolCall(
                                    ctx, "rtc_sub_app", "sub_app", "ses_1", "call_app", 1L);
                    pendingApprovalCall.setStatus(RunToolCallStatus.PENDING_APPROVAL);
                    ctx.runToolCallMapper().insert(pendingApprovalCall);

                    RunToolCallEntity parentExecCall =
                            newDispatchToolCall(
                                    ctx, "rtc_parent_exec", "run_parent", "ses_1", "call_p", 1L);
                    parentExecCall.setStatus(RunToolCallStatus.EXECUTING);
                    ctx.runToolCallMapper().insert(parentExecCall);

                    RunEntity parent = ctx.runMapper().selectById("run_parent");
                    ctx.subagentRunCoordinator().cascadeCancelChildren(parent, NOW);

                    assertEquals(
                            RunStatus.CANCELLING,
                            ctx.runMapper().selectById("sub_run").getStatus());
                    assertEquals(
                            RunStatus.CANCELLED,
                            ctx.runMapper().selectById("sub_app").getStatus());
                    assertEquals(
                            RunToolCallStatus.CANCELLED,
                            ctx.runToolCallMapper().selectById("rtc_sub_app").getStatus());
                    assertEquals(
                            RunToolCallStatus.CANCELLED,
                            ctx.runToolCallMapper().selectById("rtc_parent_exec").getStatus());
                    assertFalse(ctx.contextSnapshotStore().load("sub_app").isPresent());

                    List<RunEventEntity> subRunEvents =
                            ctx.runEventMapper().listAfterSequence("sub_run", "ses_1", 0L, 10);
                    assertTrue(
                            subRunEvents.stream()
                                    .anyMatch(
                                            e -> e.getType() == RunEventType.RUN_CANCELLING));
                    List<RunEventEntity> subAppEvents =
                            ctx.runEventMapper().listAfterSequence("sub_app", "ses_1", 0L, 10);
                    assertTrue(
                            subAppEvents.stream()
                                    .anyMatch(e -> e.getType() == RunEventType.RUN_CANCELLED));
                });
    }

    @Test
    void reconcileWaitingParentSweepsResidualCallsAndResumes() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_sub_reconcile",
                ctx -> {
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_parent",
                            "ses_1",
                            "usr_1",
                            RunStatus.WAITING_FOR_SUBAGENTS,
                            NOW);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "sub_1",
                            "ses_1",
                            "usr_1",
                            RunStatus.COMPLETED,
                            1,
                            "run_parent",
                            null,
                            1L,
                            null,
                            NOW);
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET parent_protocol_tool_call_id = 'call_1',"
                                            + " subagent_slug = 'researcher', subagent_name ="
                                            + " '调研助手' WHERE id = 'sub_1'");

                    RunToolCallEntity residual =
                            newDispatchToolCall(ctx, "rtc_1", "run_parent", "ses_1", "call_1", 1L);
                    residual.setStatus(RunToolCallStatus.EXECUTING);
                    ctx.runToolCallMapper().insert(residual);

                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(),
                            "emsg_sub_ans",
                            "ses_1",
                            "sub_1",
                            2L,
                            "assistant",
                            "[{\"type\":\"text\",\"text\":\"汇总报告\"}]",
                            NOW);

                    ctx.subagentRunCoordinator().reconcileWaitingParent("run_parent");

                    RunToolCallEntity updatedResidual = ctx.runToolCallMapper().selectById("rtc_1");
                    assertEquals(RunToolCallStatus.COMPLETED, updatedResidual.getStatus());
                    assertNotNull(updatedResidual.getResultMessageId());
                    assertEquals(
                            RunStatus.QUEUED, ctx.runMapper().selectById("run_parent").getStatus());
                    List<RunEventEntity> events =
                            ctx.runEventMapper().listAfterSequence("run_parent", "ses_1", 0L, 10);
                    assertTrue(
                            events.stream()
                                    .anyMatch(
                                            e -> e.getType() == RunEventType.SUBAGENTS_RESUMED));
                });
    }

    @Test
    void onSubRunTerminalMapsMaxLlmRequestsExceededToFriendlySummary() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_sub_maxllm",
                ctx -> {
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_parent",
                            "ses_1",
                            "usr_1",
                            RunStatus.WAITING_FOR_SUBAGENTS,
                            NOW);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "sub_1",
                            "ses_1",
                            "usr_1",
                            RunStatus.FAILED,
                            1,
                            "run_parent",
                            null,
                            1L,
                            null,
                            NOW);
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET parent_protocol_tool_call_id = 'call_1',"
                                            + " subagent_slug = 'researcher', subagent_name ="
                                            + " '调研助手', error_code = ? WHERE id = 'sub_1'",
                                    RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED);
                    RunToolCallEntity tc =
                            newDispatchToolCall(ctx, "rtc_1", "run_parent", "ses_1", "call_1", 1L);
                    ctx.runToolCallMapper().insert(tc);

                    RunEntity child = ctx.runMapper().selectById("sub_1");
                    ctx.subagentRunCoordinator()
                            .onSubRunTerminal(
                                    child,
                                    RunStatus.FAILED,
                                    null,
                                    RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED);

                    RunToolCallEntity updated = ctx.runToolCallMapper().selectById("rtc_1");
                    assertEquals(RunToolCallStatus.FAILED, updated.getStatus());
                    assertEquals(RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED, updated.getErrorCode());
                    assertEquals("error", updated.getOutcome().get("status"));
                    assertEquals("子智能体已达到最大推理轮次上限。", updated.getOutcome().get("summary"));

                    ExecutionMessageEntity toolMsg =
                            ctx.executionMessageMapper().selectById(updated.getResultMessageId());
                    assertNotNull(toolMsg);
                    assertTrue(toolMsg.getParts().toString().contains("子智能体已达到最大推理轮次上限。"));
                    assertEquals(
                            RunStatus.QUEUED, ctx.runMapper().selectById("run_parent").getStatus());
                });
    }

    @Test
    void dispatchCapsPerRoundClampsCumulativeQuotaAndRejectsWhenExhausted() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_sub_quota",
                ctx -> {
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
                    ModelProfileResponse profile =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "M1");

                    RunEntity parent =
                            seedRunningParent(ctx, "run_parent", "ses_1", "usr_1", profile.id());
                    seedSubagent(
                            ctx, "sa_1", "researcher", "调研助手", "p", null, List.of(), null, null);
                    PreparedSubagentDispatch prep =
                            ctx.subagentRunCoordinator()
                                    .prepareSubagentDispatch(
                                            parent,
                                            "{\"subagent_slug\":\"researcher\",\"task\":\"任务\"}",
                                            ToolOptions.DEFAULT);
                    assertTrue(prep.valid());

                    // 1. 单轮 6 个 -> 接受前 5 个，第 6 个标为 round limit 失败
                    List<PendingSubagentDispatch> sixDispatches = new ArrayList<>();
                    for (int i = 1; i <= 6; i++) {
                        RunToolCallEntity tc =
                                newDispatchToolCall(
                                        ctx, "rtc_r_" + i, "run_parent", "ses_1", "call_r_" + i, i);
                        sixDispatches.add(new PendingSubagentDispatch(tc, prep));
                    }
                    PreDispatchOutcome roundPre =
                            ctx.subagentRunCoordinator()
                                    .dispatchSubRuns(parent, 1L, sixDispatches, List.of());
                    assertEquals(PreDispatchStatus.DISPATCHED, roundPre.status());
                    assertEquals(1, roundPre.rejectedMessages().size());
                    assertEquals("call_r_6", roundPre.rejectedMessages().get(0).toolCallId());
                    FinalizeDispatchOutcome roundFin =
                            ctx.subagentRunCoordinator()
                                    .suspendParentOrCollectCompleted(
                                            parent, 1L, roundPre.dispatchedToolCallIds(), roundPre.subRunIds());
                    assertEquals(FinalizeDispatchStatus.SUSPENDED, roundFin.status());
                    assertEquals(
                            SubagentModels.MAX_SUBAGENTS_PER_ROUND,
                            ctx.runMapper().countByParentRunId("run_parent"));
                    RunToolCallEntity overflow6 = ctx.runToolCallMapper().selectById("rtc_r_6");
                    assertEquals(RunToolCallStatus.FAILED, overflow6.getStatus());
                    assertEquals(
                            SubagentModels.ERROR_SUBAGENT_ROUND_LIMIT_EXCEEDED,
                            overflow6.getErrorCode());

                    // 2. 补齐至 9 个子 Run，恢复父 Run 为 running，传入 2 个已审批预落库调用 -> 接受第 10 个，拒绝第 11 个
                    for (int i = 6; i <= 9; i++) {
                        RunIntegrationTestSupport.seedRun(
                                ctx.transactionTemplate(),
                                ctx.jdbc(),
                                "sub_pad_" + i,
                                "ses_1",
                                "usr_1",
                                RunStatus.COMPLETED,
                                1,
                                "run_parent",
                                null,
                                1L,
                                null,
                                NOW);
                    }
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET status = 'running', worker_id = 'wrk_1',"
                                            + " execution_epoch = 2 WHERE id = 'run_parent'");
                    RunEntity parentE2 = ctx.runMapper().selectById("run_parent");
                    ctx.snapshotService().hydrate(parentE2);

                    RunToolCallEntity app1 =
                            newDispatchToolCall(
                                    ctx, "rtc_app_1", "run_parent", "ses_1", "call_app_1", 10L);
                    app1.setStatus(RunToolCallStatus.APPROVED);
                    ctx.runToolCallMapper().insert(app1);
                    RunToolCallEntity app2 =
                            newDispatchToolCall(
                                    ctx, "rtc_app_2", "run_parent", "ses_1", "call_app_2", 11L);
                    app2.setStatus(RunToolCallStatus.APPROVED);
                    ctx.runToolCallMapper().insert(app2);

                    PreDispatchOutcome partialPre =
                            ctx.subagentRunCoordinator()
                                    .dispatchSubRuns(
                                            parentE2,
                                            2L,
                                            List.of(
                                                    new PendingSubagentDispatch(app1, prep, true),
                                                    new PendingSubagentDispatch(app2, prep, true)),
                                            List.of());
                    assertEquals(PreDispatchStatus.DISPATCHED, partialPre.status());
                    assertEquals(1, partialPre.rejectedMessages().size());
                    FinalizeDispatchOutcome partialFin =
                            ctx.subagentRunCoordinator()
                                    .suspendParentOrCollectCompleted(
                                            parentE2, 2L, partialPre.dispatchedToolCallIds(), partialPre.subRunIds());
                    assertEquals(FinalizeDispatchStatus.SUSPENDED, partialFin.status());
                    assertEquals(
                            RunToolCallStatus.EXECUTING,
                            ctx.runToolCallMapper().selectById("rtc_app_1").getStatus());
                    assertEquals(
                            RunToolCallStatus.FAILED,
                            ctx.runToolCallMapper().selectById("rtc_app_2").getStatus());
                    assertEquals(
                            SubagentModels.ERROR_SUBAGENT_TOTAL_LIMIT_EXCEEDED,
                            ctx.runToolCallMapper().selectById("rtc_app_2").getErrorCode());

                    // 3. 累计已达 10 个上限 -> 全部拒绝且父 Run 保持 running 不挂起
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET status = 'running', worker_id = 'wrk_1',"
                                            + " execution_epoch = 3 WHERE id = 'run_parent'");
                    RunEntity parentE3 = ctx.runMapper().selectById("run_parent");
                    ctx.snapshotService().hydrate(parentE3);

                    RunToolCallEntity ex1 =
                            newDispatchToolCall(
                                    ctx, "rtc_ex_1", "run_parent", "ses_1", "call_ex_1", 12L);
                    RunToolCallEntity ex2 =
                            newDispatchToolCall(
                                    ctx, "rtc_ex_2", "run_parent", "ses_1", "call_ex_2", 13L);
                    ex2.setStatus(RunToolCallStatus.APPROVED);
                    ctx.runToolCallMapper().insert(ex2);

                    PreDispatchOutcome exhaustedOutcome =
                            ctx.subagentRunCoordinator()
                                    .dispatchSubRuns(
                                            parentE3,
                                            3L,
                                            List.of(
                                                    new PendingSubagentDispatch(ex1, prep, false),
                                                    new PendingSubagentDispatch(ex2, prep, true)),
                                            List.of());
                    assertEquals(PreDispatchStatus.ALL_REJECTED_CONTINUE, exhaustedOutcome.status());
                    assertEquals(2, exhaustedOutcome.rejectedMessages().size());
                    assertEquals(
                            RunStatus.RUNNING,
                            ctx.runMapper().selectById("run_parent").getStatus());
                    assertEquals(
                            RunToolCallStatus.FAILED,
                            ctx.runToolCallMapper().selectById("rtc_ex_1").getStatus());
                    assertEquals(
                            RunToolCallStatus.FAILED,
                            ctx.runToolCallMapper().selectById("rtc_ex_2").getStatus());
                });
    }

    @Test
    void rejectsNullTransactionTemplateInConstructors() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_sub_nulltx",
                ctx -> {
                    assertThrows(
                            NullPointerException.class,
                            () -> new ExecutionMessageWriter(ctx.executionMessageMapper(), null));
                    assertThrows(
                            NullPointerException.class,
                            () ->
                                    new SubagentRunCoordinator(
                                            ctx.runMapper(),
                                            ctx.runToolCallMapper(),
                                            ctx.runInputRequestMapper(),
                                            ctx.executionMessageMapper(),
                                            ctx.executionMessageWriter(),
                                            ctx.subagentMapper(),
                                            ctx.accessPolicyService(),
                                            ctx.modelProfileService(),
                                            ctx.eventPublisher(),
                                            Clock.fixed(NOW, ZoneOffset.UTC),
                                            null,
                                            ctx.snapshotService(),
                                            (com.athena.run.service.RunContextSnapshotStore) null,
                                            (com.athena.config.properties.RunWorkerProperties) null));
                });
    }
}
