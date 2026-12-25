package com.athena.run.worker;


import com.athena.config.TestProperties;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.config.properties.LlmProperties;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.config.properties.ToolProperties;
import com.athena.llm.client.LlmMessage;
import com.athena.llm.client.LlmRole;
import com.athena.llm.client.LlmToolDefinition;
import com.athena.run.RunIntegrationTestSupport;
import com.athena.run.RunIntegrationTestSupport.RunContext;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunInputRequestEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunInputRequestStatus;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.enums.ToolKind;
import com.athena.run.service.RunContextSnapshotStore.RunContextSnapshot;
import com.athena.run.service.RunStreamProtocol;
import com.athena.security.enums.UserRole;
import com.athena.subagent.model.SubagentModels;
import com.athena.tool.runtime.ToolExecutionBridge;
import com.athena.tool.runtime.ToolOptions;
import com.athena.tool.runtime.ToolRunView;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class RunWorkerSchedulerTest {

    private static final Instant NOW = RunIntegrationTestSupport.DEFAULT_NOW;

    private static final ToolExecutionBridge NOOP_TOOL_BRIDGE =
            new ToolExecutionBridge() {
                @Override
                public List<LlmToolDefinition> listToolsForRun(
                        ToolRunView run, ToolOptions options) {
                    return List.of();
                }

                @Override
                public PreparedToolCall prepareToolCall(
                        ToolRunView run, ToolExecutionContext context) {
                    return null;
                }

                @Override
                public ToolExecutionResult executePreparedToolCall(
                        PreparedToolCall prepared, ToolExecutionContext executionContext) {
                    return ToolExecutionResult.ok("", Map.of());
                }

                @Override
                public ToolExecutionResult executeToolCall(
                        ToolRunView run, ToolExecutionContext context) {
                    return ToolExecutionResult.ok("", Map.of());
                }
            };

    private static final class RecordingRunExecutor extends RunExecutor {
        private final BiConsumer<RunEntity, Boolean> handler;

        RecordingRunExecutor(
                RunContext ctx,
                RunExecutionControlRegistry controlRegistry,
                BiConsumer<RunEntity, Boolean> handler) {
            super(
                    ctx.runMapper(),
                    ctx.runToolCallMapper(),
                    ctx.sessionMapper(),
                    ctx.conversationMessageMapper(),
                    ctx.executionMessageWriter(),
                    ctx.modelProfileService(),
                    ctx.openAiClient(),
                    NOOP_TOOL_BRIDGE,
                    new ToolRoundCoordinator(
                            ctx.runMapper(),
                            ctx.runToolCallMapper(),
                            ctx.runInputRequestMapper(),
                            ctx.conversationMessageMapper(),
                            ctx.sessionMapper(),
                            ctx.executionMessageWriter(),
                            NOOP_TOOL_BRIDGE,
                            ctx.eventPublisher(),
                            ctx.subagentRunCoordinator(),
                            ctx.contextAssembler(),
                            ctx.contextSnapshotStore(),
                            ctx.clock(),
                            RunWorkerProperties.defaults(),
                            LlmProperties.defaults(),
                            ctx.transactionTemplate(),
                            null,
                            null,
                            controlRegistry),
                    ctx.eventPublisher(),
                    ctx.autoTitleService(),
                    ctx.clock(),
                    RunWorkerProperties.defaults(),
                    LlmProperties.defaults(),
                    ToolProperties.defaults(),
                    ctx.subagentRunCoordinator(),
                    ctx.contextAssembler(),
                    ctx.reasoningService(),
                    ctx.transactionTemplate(),
                    controlRegistry);
            this.handler = handler;
        }

        @Override
        public void execute(RunEntity run, boolean streamAllowed) {
            handler.accept(run, streamAllowed);
        }
    }

    private RunWorkerScheduler activeScheduler;

    @AfterEach
    void tearDown() {
        if (activeScheduler != null) {
            activeScheduler.stop();
            activeScheduler = null;
        }
        Thread.interrupted();
    }

    private RunWorkerScheduler buildScheduler(
            RunContext ctx,
            RunWorkerProperties props,
            BiConsumer<RunEntity, Boolean> executeHandler) {
        RunExecutionControlRegistry controlRegistry = new RunExecutionControlRegistry();
        RunWorkerScheduler scheduler =
                new RunWorkerScheduler(
                        ctx.runMapper(),
                        new RecordingRunExecutor(ctx, controlRegistry, executeHandler),
                        props,
                        ctx.subagentRunCoordinator(),
                        ctx.epochRegistry(),
                        ctx.eventPublisher(),
                        ctx.snapshotService(),
                        ctx.transactionTemplate(),
                        ctx.runToolCallMapper(),
                        ctx.runInputRequestMapper(),
                        ctx.contextSnapshotStore(),
                        controlRegistry);
        this.activeScheduler = scheduler;
        return scheduler;
    }

    private static RunWorkerProperties baseProps() {
        RunWorkerProperties props =
                TestProperties.runWorker()
                        .enabled(true)
                        .workerConcurrency(1)
                        .heartbeatSeconds(1)
                        .leaseSeconds(30)
                        .queuePollSeconds(60.0)
                        .reclaimSeconds(60.0)
                        .build();
        return props;
    }

    @Test
    void renewLeaseReturningZeroInterruptsExecutingWorkerAndReleasesSemaphore() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_sched_leaselost",
                ctx -> {
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_2", "usr_1", "测试会话2", NOW);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_1",
                            "ses_1",
                            "usr_1",
                            RunStatus.QUEUED,
                            NOW);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_2",
                            "ses_2",
                            "usr_1",
                            RunStatus.QUEUED,
                            NOW.plusSeconds(1));

                    CountDownLatch run1Started = new CountDownLatch(1);
                    CountDownLatch run2Finished = new CountDownLatch(1);
                    AtomicBoolean run1Interrupted = new AtomicBoolean(false);
                    AtomicReference<Thread> run1ThreadRef = new AtomicReference<>();

                    RunWorkerScheduler scheduler =
                            buildScheduler(
                                    ctx,
                                    baseProps(),
                                    (run, streamAllowed) -> {
                                        if ("run_1".equals(run.getId())) {
                                            run1ThreadRef.set(Thread.currentThread());
                                            // 模拟外部抢占/失租，使下一次 renewLease 返回 0
                                            ctx.jdbc()
                                                    .update(
                                                            "UPDATE runs SET worker_id ="
                                                                    + " 'wrk_other',"
                                                                    + " execution_epoch = 99"
                                                                    + " WHERE id = 'run_1'");
                                            run1Started.countDown();
                                            try {
                                                Thread.sleep(5000L);
                                            } catch (InterruptedException e) {
                                                run1Interrupted.set(true);
                                                Thread.currentThread().interrupt();
                                            }
                                        } else if ("run_2".equals(run.getId())) {
                                            assertFalse(Thread.currentThread().isInterrupted());
                                            run2Finished.countDown();
                                        }
                                    });

                    scheduler.start();
                    scheduler.pollAndDispatch();

                    assertTrue(run1Started.await(2, TimeUnit.SECONDS));
                    Thread workerThread = run1ThreadRef.get();
                    workerThread.join(3500L);

                    assertFalse(workerThread.isAlive(), "失租中断后虚拟线程应在远小于 5s 内退出");
                    assertTrue(run1Interrupted.get(), "renewLease 返回 0 时心跳线程应立刻中断执行线程");

                    scheduler.pollAndDispatch();
                    assertTrue(run2Finished.await(2, TimeUnit.SECONDS));
                });
    }

    @Test
    void executeWithLeaseHeartbeatClearsResidualInterruptFlagInFinally() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_sched_clearflag",
                ctx -> {
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_clear_flag",
                            "ses_1",
                            "usr_1",
                            RunStatus.RUNNING,
                            0,
                            null,
                            "wrk_other",
                            2L,
                            NOW.plusSeconds(30),
                            NOW);
                    RunEntity run = ctx.runMapper().selectById("run_clear_flag");

                    AtomicBoolean interrupted = new AtomicBoolean(false);
                    RunWorkerScheduler scheduler =
                            buildScheduler(
                                    ctx,
                                    baseProps(),
                                    (r, streamAllowed) -> {
                                        try {
                                            Thread.sleep(5000L);
                                        } catch (InterruptedException e) {
                                            interrupted.set(true);
                                            Thread.currentThread().interrupt();
                                        }
                                    });

                    scheduler.start();
                    scheduler.executeWithLeaseHeartbeat(run);

                    assertTrue(interrupted.get());
                    assertFalse(
                            Thread.currentThread().isInterrupted(),
                            "executeWithLeaseHeartbeat 的 finally 块必须清理工作线程残留的中断标志");
                });
    }

    @Test
    void reclaimExpiredLeasesNotifiesParentReconcilesWaitingParentsAndDeletesSnapshots()
            throws Exception {
        RunIntegrationTestSupport.withIsolatedPgAndRedis(
                "run_sched_reclaim",
                ctx -> {
                    Instant past = Instant.now().minusSeconds(120);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, past);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", past);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_2", "usr_1", "测试会话2", past);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_3", "usr_1", "测试会话3", past);

                    // 1. 等待中的父 Run 1（下挂 2 个超时/取消中的子 Run）
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_parent_1",
                            "ses_1",
                            "usr_1",
                            RunStatus.WAITING_FOR_SUBAGENTS,
                            past);

                    // cancelling 超时子 Run
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "sub_can",
                            "ses_1",
                            "usr_1",
                            RunStatus.CANCELLING,
                            1,
                            "run_parent_1",
                            "wrk_1",
                            1L,
                            past,
                            past);
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET parent_protocol_tool_call_id = 'call_can',"
                                            + " lease_expires_at = ? WHERE id = 'sub_can'",
                                    Timestamp.from(past));

                    // deadline 超时子 Run
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "sub_to",
                            "ses_1",
                            "usr_1",
                            RunStatus.RUNNING,
                            1,
                            "run_parent_1",
                            "wrk_1",
                            1L,
                            Instant.now().plusSeconds(300),
                            past);
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET parent_protocol_tool_call_id = 'call_to',"
                                            + " execution_deadline_at = ? WHERE id = 'sub_to'",
                                    Timestamp.from(past));

                    // lease 过期主 Run（且含快照）
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_main_lost",
                            "ses_2",
                            "usr_1",
                            RunStatus.RUNNING,
                            0,
                            null,
                            "wrk_dead",
                            3L,
                            past,
                            past);

                    // 2. 已无活跃子 Run 的 waiting_for_subagents 父 Run 2 -> 应被兜底唤醒
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_parent_2",
                            "ses_3",
                            "usr_1",
                            RunStatus.WAITING_FOR_SUBAGENTS,
                            past);

                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(),
                            "emsg_reclaim_call",
                            "ses_1",
                            "run_parent_1",
                            1L,
                            "assistant",
                            "[]",
                            past);
                    for (String callId : List.of("call_can", "call_to")) {
                        RunToolCallEntity tc = new RunToolCallEntity();
                        tc.setId("rtc_" + callId);
                        tc.setRunId("run_parent_1");
                        tc.setSessionId("ses_1");
                        tc.setProtocolToolCallId(callId);
                        tc.setOrdinal("call_can".equals(callId) ? 1L : 2L);
                        tc.setToolId(SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID);
                        tc.setToolKind(ToolKind.BUILTIN);
                        tc.setFunctionName("dispatch_subagents");
                        tc.setExecutionEpoch(1L);
                        tc.setCallMessageId("emsg_reclaim_call");
                        tc.setStatus(RunToolCallStatus.EXECUTING);
                        tc.setRequiresApproval(false);
                        tc.setRoundNo(0L);
                        ctx.runToolCallMapper().insert(tc);
                    }

                    ctx.trackRunRedisKeys("run_main_lost");
                    ctx.trackRunRedisKeys("sub_to");
                    ctx.contextSnapshotStore()
                            .save(
                                    new RunContextSnapshot(
                                            1,
                                            "run_main_lost",
                                            3L,
                                            1L,
                                            1L,
                                            0,
                                            List.of(LlmMessage.ofText(LlmRole.SYSTEM, "s")),
                                            past));
                    ctx.contextSnapshotStore()
                            .save(
                                    new RunContextSnapshot(
                                            1,
                                            "sub_to",
                                            1L,
                                            1L,
                                            1L,
                                            0,
                                            List.of(LlmMessage.ofText(LlmRole.SYSTEM, "s")),
                                            past));

                    RunWorkerScheduler scheduler =
                            buildScheduler(ctx, baseProps(), (r, s) -> {});
                    scheduler.start();
                    scheduler.reclaimExpiredLeases();

                    assertEquals(
                            RunStatus.CANCELLED,
                            ctx.runMapper().selectById("sub_can").getStatus());
                    assertEquals(
                            RunStatus.FAILED, ctx.runMapper().selectById("sub_to").getStatus());
                    assertEquals(
                            "run_execution_timeout",
                            ctx.runMapper().selectById("sub_to").getErrorCode());
                    assertEquals(
                            RunStatus.FAILED,
                            ctx.runMapper().selectById("run_main_lost").getStatus());
                    assertEquals(
                            "run_worker_lost",
                            ctx.runMapper().selectById("run_main_lost").getErrorCode());

                    // 所有子 Run 均进入终态后，父 Run 1 与兜底父 Run 2 均被唤醒为 queued
                    assertEquals(
                            RunStatus.QUEUED,
                            ctx.runMapper().selectById("run_parent_1").getStatus());
                    assertEquals(
                            RunStatus.QUEUED,
                            ctx.runMapper().selectById("run_parent_2").getStatus());
                    assertFalse(ctx.contextSnapshotStore().load("run_main_lost").isPresent());
                    assertFalse(ctx.contextSnapshotStore().load("sub_to").isPresent());
                });
    }

    @Test
    void reclaimExpiredCancellingRunFinalizesToolCallsInputRequestsChildrenAndPublishesEvent()
            throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_sched_reclaim_cancelling",
                ctx -> {
                    Instant past = Instant.now().minusSeconds(120);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, past);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", past);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_can_main",
                            "ses_1",
                            "usr_1",
                            RunStatus.CANCELLING,
                            0,
                            null,
                            "wrk_dead",
                            1L,
                            past,
                            past);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "sub_can_child",
                            "ses_1",
                            "usr_1",
                            RunStatus.QUEUED,
                            1,
                            "run_can_main",
                            null,
                            1L,
                            null,
                            past);
                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(),
                            "emsg_can_call",
                            "ses_1",
                            "run_can_main",
                            1L,
                            "assistant",
                            "[]",
                            past);
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO conversation_messages("
                                            + "id,session_id,role,status,sequence,parts,run_id,context_turn_id,created_at,completed_at,metadata)"
                                            + " VALUES('cmsg_q','ses_1','assistant','completed',3,'[]'::jsonb,'run_can_main','cmsg_q',?,?,'{}'::jsonb)",
                                    Timestamp.from(past),
                                    Timestamp.from(past));

                    RunToolCallEntity execRegular = new RunToolCallEntity();
                    execRegular.setId("rtc_exec_reg");
                    execRegular.setRunId("run_can_main");
                    execRegular.setSessionId("ses_1");
                    execRegular.setProtocolToolCallId("call_exec_reg");
                    execRegular.setOrdinal(1L);
                    execRegular.setToolKind(ToolKind.BUILTIN);
                    execRegular.setFunctionName("search_docs");
                    execRegular.setExecutionEpoch(1L);
                    execRegular.setCallMessageId("emsg_can_call");
                    execRegular.setStatus(RunToolCallStatus.EXECUTING);
                    execRegular.setRequiresApproval(false);
                    execRegular.setRoundNo(0L);
                    ctx.runToolCallMapper().insert(execRegular);

                    RunToolCallEntity pendingApproval = new RunToolCallEntity();
                    pendingApproval.setId("rtc_pending_appr");
                    pendingApproval.setRunId("run_can_main");
                    pendingApproval.setSessionId("ses_1");
                    pendingApproval.setProtocolToolCallId("call_pending_appr");
                    pendingApproval.setOrdinal(2L);
                    pendingApproval.setToolKind(ToolKind.BUILTIN);
                    pendingApproval.setFunctionName("delete_file");
                    pendingApproval.setExecutionEpoch(1L);
                    pendingApproval.setCallMessageId("emsg_can_call");
                    pendingApproval.setStatus(RunToolCallStatus.PENDING_APPROVAL);
                    pendingApproval.setRequiresApproval(true);
                    pendingApproval.setRoundNo(0L);
                    ctx.runToolCallMapper().insert(pendingApproval);

                    RunToolCallEntity approvedCall = new RunToolCallEntity();
                    approvedCall.setId("rtc_approved");
                    approvedCall.setRunId("run_can_main");
                    approvedCall.setSessionId("ses_1");
                    approvedCall.setProtocolToolCallId("call_approved");
                    approvedCall.setOrdinal(3L);
                    approvedCall.setToolKind(ToolKind.BUILTIN);
                    approvedCall.setFunctionName("write_file");
                    approvedCall.setExecutionEpoch(1L);
                    approvedCall.setCallMessageId("emsg_can_call");
                    approvedCall.setStatus(RunToolCallStatus.APPROVED);
                    approvedCall.setRequiresApproval(true);
                    approvedCall.setRoundNo(0L);
                    ctx.runToolCallMapper().insert(approvedCall);

                    RunInputRequestEntity inputReq = new RunInputRequestEntity();
                    inputReq.setId("inpreq_can");
                    inputReq.setRunId("run_can_main");
                    inputReq.setSessionId("ses_1");
                    inputReq.setQuestionMessageId("cmsg_q");
                    inputReq.setStatus(RunInputRequestStatus.PENDING);
                    inputReq.setOptions(List.of());
                    inputReq.setAllowMultiple(false);
                    inputReq.setCreatedAt(past);
                    ctx.runInputRequestMapper().insert(inputReq);

                    RunWorkerScheduler scheduler =
                            buildScheduler(ctx, baseProps(), (r, s) -> {});
                    scheduler.start();
                    scheduler.reclaimExpiredLeases();

                    RunEntity mainAfter = ctx.runMapper().selectById("run_can_main");
                    assertEquals(RunStatus.CANCELLED, mainAfter.getStatus());
                    assertNotNull(mainAfter.getFinishedAt());

                    RunToolCallEntity execAfter = ctx.runToolCallMapper().selectById("rtc_exec_reg");
                    assertEquals(RunToolCallStatus.UNKNOWN, execAfter.getStatus());
                    assertEquals("tool_execution_interrupted", execAfter.getErrorCode());

                    RunToolCallEntity pendingAfter =
                            ctx.runToolCallMapper().selectById("rtc_pending_appr");
                    assertEquals(RunToolCallStatus.CANCELLED, pendingAfter.getStatus());
                    assertEquals("run_cancelled", pendingAfter.getErrorCode());

                    RunToolCallEntity approvedAfter =
                            ctx.runToolCallMapper().selectById("rtc_approved");
                    assertEquals(RunToolCallStatus.CANCELLED, approvedAfter.getStatus());
                    assertEquals("run_cancelled", approvedAfter.getErrorCode());

                    assertEquals(
                            RunInputRequestStatus.CLOSED,
                            ctx.runInputRequestMapper().selectById("inpreq_can").getStatus());
                    assertEquals(
                            RunStatus.CANCELLED,
                            ctx.runMapper().selectById("sub_can_child").getStatus());

                    Integer cancelledEvents =
                            ctx.jdbc()
                                    .queryForObject(
                                            "SELECT COUNT(*) FROM run_events"
                                                    + " WHERE run_id = 'run_can_main'"
                                                    + " AND type = ? AND payload->>'status' = ?",
                                            Integer.class,
                                            RunEventType.RUN_CANCELLED.value(),
                                            RunStatus.CANCELLED.value());
                    assertEquals(1, cancelledEvents);

                    scheduler.reclaimExpiredLeases();
                    Integer cancelledEventsAfterRetry =
                            ctx.jdbc()
                                    .queryForObject(
                                            "SELECT COUNT(*) FROM run_events"
                                                    + " WHERE run_id = 'run_can_main'"
                                                    + " AND type = ?",
                                            Integer.class,
                                            RunEventType.RUN_CANCELLED.value());
                    assertEquals(1, cancelledEventsAfterRetry);
                });
    }

    @Test
    void failTimedOutAndLeaseExpiredRunsFinalizeSubRunToolsAndPublishFailedEvents()
            throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_sched_reclaim_failed_events",
                ctx -> {
                    Instant past = Instant.now().minusSeconds(120);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, past);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", past);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_2", "usr_1", "测试会话2", past);

                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_parent_to",
                            "ses_1",
                            "usr_1",
                            RunStatus.WAITING_FOR_SUBAGENTS,
                            past);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "sub_timeout_evt",
                            "ses_1",
                            "usr_1",
                            RunStatus.RUNNING,
                            1,
                            "run_parent_to",
                            "wrk_1",
                            1L,
                            Instant.now().plusSeconds(300),
                            past);
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET execution_deadline_at = ?"
                                            + " WHERE id = 'sub_timeout_evt'",
                                    Timestamp.from(past));
                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(),
                            "emsg_sub_to",
                            "ses_1",
                            "sub_timeout_evt",
                            1L,
                            "assistant",
                            "[]",
                            past);
                    RunToolCallEntity subExecTool = new RunToolCallEntity();
                    subExecTool.setId("rtc_sub_exec");
                    subExecTool.setRunId("sub_timeout_evt");
                    subExecTool.setSessionId("ses_1");
                    subExecTool.setProtocolToolCallId("call_sub_exec");
                    subExecTool.setOrdinal(1L);
                    subExecTool.setToolKind(ToolKind.BUILTIN);
                    subExecTool.setFunctionName("fetch_page");
                    subExecTool.setExecutionEpoch(1L);
                    subExecTool.setCallMessageId("emsg_sub_to");
                    subExecTool.setStatus(RunToolCallStatus.EXECUTING);
                    subExecTool.setRequiresApproval(false);
                    subExecTool.setRoundNo(0L);
                    ctx.runToolCallMapper().insert(subExecTool);

                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_lost_evt",
                            "ses_2",
                            "usr_1",
                            RunStatus.RUNNING,
                            0,
                            null,
                            "wrk_dead",
                            2L,
                            past,
                            past);

                    RunWorkerScheduler scheduler =
                            buildScheduler(ctx, baseProps(), (r, s) -> {});
                    scheduler.start();
                    scheduler.reclaimExpiredLeases();

                    assertEquals(
                            RunToolCallStatus.UNKNOWN,
                            ctx.runToolCallMapper().selectById("rtc_sub_exec").getStatus());
                    Integer subFailedEvents =
                            ctx.jdbc()
                                    .queryForObject(
                                            "SELECT COUNT(*) FROM run_events"
                                                    + " WHERE run_id = 'sub_timeout_evt'"
                                                    + " AND type = ?"
                                                    + " AND payload->>'error_code' = 'run_execution_timeout'",
                                            Integer.class,
                                            RunEventType.RUN_FAILED.value());
                    Integer mainFailedEvents =
                            ctx.jdbc()
                                    .queryForObject(
                                            "SELECT COUNT(*) FROM run_events"
                                                    + " WHERE run_id = 'run_lost_evt'"
                                                    + " AND type = ?"
                                                    + " AND payload->>'error_code' = 'run_worker_lost'",
                                            Integer.class,
                                            RunEventType.RUN_FAILED.value());
                    assertEquals(1, subFailedEvents);
                    assertEquals(1, mainFailedEvents);
                });
    }

    @Test
    void streamEpochRegistrationEnablesStreamingForMainRunAndSkipsSubagentRun() throws Exception {
        RunIntegrationTestSupport.withIsolatedPgAndRedis(
                "run_sched_epoch",
                ctx -> {
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_main_stream",
                            "ses_1",
                            "usr_1",
                            RunStatus.QUEUED,
                            NOW);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "sub_no_stream",
                            "ses_1",
                            "usr_1",
                            RunStatus.QUEUED,
                            1,
                            "run_main_stream",
                            null,
                            1L,
                            null,
                            NOW.plusSeconds(1));
                    ctx.trackRunRedisKeys("run_main_stream");
                    ctx.trackRunRedisKeys("sub_no_stream");

                    CountDownLatch mainDone = new CountDownLatch(1);
                    CountDownLatch subDone = new CountDownLatch(1);
                    AtomicBoolean mainStreamAllowed = new AtomicBoolean(false);
                    AtomicBoolean subStreamAllowed = new AtomicBoolean(true);

                    RunWorkerScheduler scheduler =
                            buildScheduler(
                                    ctx,
                                    baseProps(),
                                    (run, streamAllowed) -> {
                                        if ("run_main_stream".equals(run.getId())) {
                                            mainStreamAllowed.set(streamAllowed);
                                            mainDone.countDown();
                                        } else if ("sub_no_stream".equals(run.getId())) {
                                            subStreamAllowed.set(streamAllowed);
                                            subDone.countDown();
                                        }
                                    });

                    scheduler.start();
                    scheduler.pollAndDispatch();
                    assertTrue(mainDone.await(2, TimeUnit.SECONDS));
                    assertTrue(mainStreamAllowed.get(), "主 Run 注册 Redis epoch 成功后应开启直推");
                    assertTrue(
                            Boolean.TRUE.equals(
                                    ctx.redis()
                                            .hasKey(
                                                    RunStreamProtocol.metaKey(
                                                            "run_main_stream"))));

                    for (int i = 0; i < 20 && subDone.getCount() > 0; i++) {
                        scheduler.pollAndDispatch();
                        if (subDone.await(50, TimeUnit.MILLISECONDS)) {
                            break;
                        }
                    }
                    assertTrue(subDone.await(2, TimeUnit.SECONDS));
                    assertFalse(subStreamAllowed.get(), "子 Run 应跳过流式 epoch 注册且禁用直推");
                    assertFalse(
                            Boolean.TRUE.equals(
                                    ctx.redis()
                                            .hasKey(RunStreamProtocol.metaKey("sub_no_stream"))));
                });
    }

    @Test
    void stopWaitsForInFlightRunWithinDrainGracePeriodAndInterruptsWhenExpired() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_sched_drain",
                ctx -> {
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_drain_ok",
                            "ses_1",
                            "usr_1",
                            RunStatus.QUEUED,
                            NOW);

                    // 1. 宽限期内正常完成，不应提前中断
                    RunWorkerProperties okProps =
                            TestProperties.runWorker(baseProps()).shutdownDrainSeconds(2.0).build();
                    CountDownLatch started1 = new CountDownLatch(1);
                    CountDownLatch allowFinish1 = new CountDownLatch(1);
                    AtomicBoolean completed1 = new AtomicBoolean(false);
                    AtomicBoolean interrupted1 = new AtomicBoolean(false);

                    RunWorkerScheduler scheduler1 =
                            buildScheduler(
                                    ctx,
                                    okProps,
                                    (run, s) -> {
                                        started1.countDown();
                                        try {
                                            assertTrue(allowFinish1.await(2, TimeUnit.SECONDS));
                                            completed1.set(true);
                                        } catch (InterruptedException e) {
                                            interrupted1.set(true);
                                            Thread.currentThread().interrupt();
                                        }
                                    });
                    scheduler1.start();
                    scheduler1.pollAndDispatch();
                    assertTrue(started1.await(2, TimeUnit.SECONDS));

                    AtomicBoolean stopReturned = new AtomicBoolean(false);
                    Thread stopThread =
                            Thread.ofVirtual()
                                    .start(
                                            () -> {
                                                scheduler1.stop();
                                                stopReturned.set(true);
                                            });
                    Thread.sleep(150L);
                    assertFalse(stopReturned.get(), "在途 Run 未结束前 stop() 应在宽限期内等待");
                    allowFinish1.countDown();
                    stopThread.join(2000L);
                    assertTrue(stopReturned.get());
                    assertTrue(completed1.get(), "宽限期内完成的 Run 不应被提前中断");
                    assertFalse(interrupted1.get());

                    // 2. 超过宽限期仍未完成 -> 强制中断在途线程
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_2", "usr_1", "测试会话2", NOW);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_drain_timeout",
                            "ses_2",
                            "usr_1",
                            RunStatus.QUEUED,
                            NOW.plusSeconds(1));
                    RunWorkerProperties toProps =
                            TestProperties.runWorker(baseProps()).shutdownDrainSeconds(0.2).build();
                    CountDownLatch started2 = new CountDownLatch(1);
                    CountDownLatch exited2 = new CountDownLatch(1);
                    AtomicBoolean interrupted2 = new AtomicBoolean(false);

                    RunWorkerScheduler scheduler2 =
                            buildScheduler(
                                    ctx,
                                    toProps,
                                    (run, s) -> {
                                        started2.countDown();
                                        try {
                                            Thread.sleep(5000L);
                                        } catch (InterruptedException e) {
                                            interrupted2.set(true);
                                            Thread.currentThread().interrupt();
                                        } finally {
                                            exited2.countDown();
                                        }
                                    });
                    scheduler2.start();
                    scheduler2.pollAndDispatch();
                    assertTrue(started2.await(2, TimeUnit.SECONDS));
                    scheduler2.stop();
                    assertTrue(exited2.await(2, TimeUnit.SECONDS));
                    assertTrue(interrupted2.get(), "超过停机排空宽限期后应中断仍未完成的在途线程");
                });
    }
}
