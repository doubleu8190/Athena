package com.athena.tool.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.config.properties.ToolEffectReconciliationProperties;
import com.athena.graph.GraphPostgresTestSupport;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.enums.GraphRunTriggerType;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.GraphConstants;
import com.athena.graph.core.InterruptType;
import com.athena.graph.core.LastValueChannel;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeContexts;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.dsl.StateGraphBuilder;
import com.athena.graph.runtime.DeterministicIds;
import com.athena.tool.model.ToolEffectModels.ToolEffectReconciliationItemResponse;
import com.athena.tool.model.ToolEffectModels.ToolEffectReconciliationListResponse;
import com.athena.tool.model.ToolEffectModels.ToolEffectReconciliationResolveRequest;
import com.athena.tool.pipeline.CircuitBreakerState;
import com.athena.tool.pipeline.ToolEffectLedgerEntity;
import com.athena.tool.pipeline.ToolEffectLedgerMapper.ExecutionResultUpdate;
import com.athena.tool.pipeline.ToolEffectLedgerSupport;
import com.athena.tool.pipeline.ToolEffectReconciliationAction;
import com.athena.tool.pipeline.ToolEffectReconciliationStatus;
import com.athena.tool.pipeline.ToolEffectStatus;
import com.athena.tool.pipeline.ToolExecutionOutcome;
import com.athena.tool.pipeline.ToolExecutionPipeline;
import com.athena.tool.pipeline.ToolInvocation;
import com.athena.tool.pipeline.ToolInvocationResult;
import com.athena.web.DomainException;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

class ToolEffectReconciliationPgIntegrationTest {

    private static ToolInvocation invocation(NodeContext nodeCtx, Map<String, Object> arguments) {
        return invocation(nodeCtx, arguments, false);
    }

    private static ToolInvocation invocation(
            NodeContext nodeCtx, Map<String, Object> arguments, boolean supportsIdempotencyKey) {
        return invocation(nodeCtx, arguments, supportsIdempotencyKey, "write");
    }

    private static ToolInvocation invocation(
            NodeContext nodeCtx,
            Map<String, Object> arguments,
            boolean supportsIdempotencyKey,
            String sideEffectLevel) {
        return new ToolInvocation(
                "pay_tool",
                "pay_tool",
                "tc_pay",
                "mcp",
                0,
                "srv_1",
                Set.of(),
                sideEffectLevel,
                false,
                false,
                Map.of(),
                arguments,
                arguments,
                Map.of(),
                Set.of(),
                true,
                false,
                "u1",
                null,
                null,
                nodeCtx,
                0,
                CircuitBreakerState.empty(),
                supportsIdempotencyKey,
                null);
    }

    private static ToolEffectLedgerSupport ledger(GraphPostgresTestSupport.GraphTestContext ctx) {
        return new ToolEffectLedgerSupport(ctx.toolEffectLedgerMapper(), ctx.artifactStore());
    }

    private static ToolEffectReconciliationService service(
            GraphPostgresTestSupport.GraphTestContext ctx) {
        return new ToolEffectReconciliationService(
                ctx.toolEffectLedgerMapper(),
                ctx.artifactStore(),
                new ToolEffectReconciliationProperties(true, 5L, 5L, "人工对账确认外部副作用已完成。"),
                Clock.systemUTC());
    }

    private static GraphRunEntity seedRun(
            GraphPostgresTestSupport.GraphTestContext ctx, String suffix) {
        ctx.seedUser("u1");
        String graphVersionId = "gv_ledger_reconcile_" + suffix;
        CompiledGraph graph =
                new StateGraphBuilder()
                        .channel(LastValueChannel.of("out", String.class, ""))
                        .addNode("noop", (state, nodeCtx) -> StateUpdate.of(Map.of("out", "ok")))
                        .entryPoint("noop")
                        .addEdge("noop", GraphConstants.END)
                        .compile(graphVersionId);
        ctx.seedGraphVersion(graph, "u1");
        var seed = ctx.seedThreadAndBranch("u1", graphVersionId);
        GraphRunEntity run =
                ctx.enqueueRun(
                        seed.threadId(),
                        seed.branchId(),
                        graphVersionId,
                        GraphRunTriggerType.USER_MESSAGE,
                        null,
                        Map.of(),
                        3);
        ctx.jdbc()
                .update(
                        "UPDATE graph_runs SET owner_id = 'u1', status = 'FAILED', "
                                + "error_code = 'graph_execution_error' WHERE id = ?",
                        run.getId());
        return run;
    }

    private static ToolEffectLedgerEntity startInFlight(
            GraphPostgresTestSupport.GraphTestContext ctx, GraphRunEntity run) {
        return startInFlight(ctx, run, "task_1");
    }

    private static ToolEffectLedgerEntity startInFlight(
            GraphPostgresTestSupport.GraphTestContext ctx, GraphRunEntity run, String taskId) {
        NodeContext nodeCtx =
                NodeContexts.minimal(
                        run.getThreadId(),
                        run.getId(),
                        "",
                        "ckpt_1",
                        taskId,
                        0,
                        Map.of(),
                        () -> false);
        ToolInvocation invocation = invocation(nodeCtx, Map.of("amount", 100, "currency", "CNY"));
        assertThrows(
                IllegalStateException.class,
                () ->
                        ledger(ctx)
                                .executeWithLedger(
                                        invocation,
                                        ignored -> {
                                            throw new IllegalStateException("network dropped");
                                        }));
        String key = ToolEffectLedgerSupport.idempotencyKey(nodeCtx, 0);
        return ctx.toolEffectLedgerMapper().selectById(key);
    }

    @Test
    void storesCompleteInvocationAndResolvesConfirmedSideEffect() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "tool_effect_reconcile_confirm",
                ctx -> {
                    GraphRunEntity run = seedRun(ctx, "confirm");
                    ToolEffectLedgerEntity entry = startInFlight(ctx, run);
                    assertNotNull(entry);
                    assertEquals(ToolEffectStatus.IN_FLIGHT, entry.getStatus());
                    assertEquals(
                            ToolEffectReconciliationStatus.NONE, entry.getReconciliationStatus());
                    assertEquals("pay_tool", entry.getFunctionName());
                    assertEquals("tc_pay", entry.getProtocolToolCallId());
                    assertEquals("mcp", entry.getToolKind());
                    assertEquals("write", entry.getSideEffectLevel());
                    assertEquals("ckpt_1", entry.getCheckpointId());
                    assertEquals("task_1", entry.getTaskId());
                    assertEquals(0, entry.getToolCallSeq());
                    assertTrue(entry.getArgumentsJson().contains("\"amount\":100"));
                    assertTrue(entry.getProposedArgumentsJson().contains("\"currency\":\"CNY\""));
                    assertEquals(64, entry.getArgumentsSha256().length());

                    ToolEffectReconciliationService service = service(ctx);
                    assertEquals(1, service.reconcileTerminalRuns());
                    ToolEffectLedgerEntity pending =
                            ctx.toolEffectLedgerMapper().selectById(entry.getIdempotencyKey());
                    assertEquals(ToolEffectStatus.UNKNOWN, pending.getStatus());
                    assertEquals(
                            ToolEffectReconciliationStatus.PENDING,
                            pending.getReconciliationStatus());
                    assertEquals("graph_execution_error", pending.getReconciliationReason());

                    ToolEffectReconciliationListResponse list = service.listPending("u1", 10);
                    assertEquals(1, list.items().size());
                    ToolEffectReconciliationItemResponse item = list.items().get(0);
                    assertEquals(entry.getIdempotencyKey(), item.idempotencyKey());
                    assertEquals("pay_tool", item.functionName());
                    assertEquals(100, item.arguments().get("amount").asInt());
                    assertEquals("UNKNOWN", item.status());
                    assertEquals("PENDING", item.reconciliationStatus());

                    ToolEffectReconciliationItemResponse resolved =
                            service.resolve(
                                    "u1",
                                    entry.getIdempotencyKey(),
                                    new ToolEffectReconciliationResolveRequest(
                                            "CONFIRMED", "已人工核实入账", "对账完成"));
                    assertEquals("RESOLVED", resolved.reconciliationStatus());
                    assertEquals("CONFIRMED", resolved.reconciliationAction());
                    assertEquals("u1", resolved.resolvedBy());
                    assertEquals("对账完成", resolved.resolutionNote());

                    ToolEffectLedgerEntity committed =
                            ctx.toolEffectLedgerMapper().selectById(entry.getIdempotencyKey());
                    assertEquals(ToolEffectStatus.COMMITTED, committed.getStatus());
                    assertNotNull(committed.getResultRef());
                    assertEquals(
                            "已人工核实入账",
                            ctx.artifactStore()
                                    .readText(run.getThreadId(), committed.getResultRef())
                                    .orElseThrow());
                    assertEquals(0, service.listPending("u1", 10).items().size());

                    NodeContext resumedCtx =
                            NodeContexts.minimal(
                                    run.getThreadId(),
                                    run.getId(),
                                    "",
                                    "ckpt_resumed",
                                    "task_1",
                                    0,
                                    Map.of(),
                                    () -> false);
                    AtomicInteger executions = new AtomicInteger();
                    ToolExecutionOutcome.Completed replayed =
                            assertInstanceOf(
                                    ToolExecutionOutcome.Completed.class,
                                    ledger(ctx)
                                            .executeWithLedger(
                                                    invocation(
                                                            resumedCtx,
                                                            Map.of(
                                                                    "amount",
                                                                    100,
                                                                    "currency",
                                                                    "CNY")),
                                                    ignored -> {
                                                        executions.incrementAndGet();
                                                        return ToolInvocationResult.ok(
                                                                "duplicate", Map.of());
                                                    }));
                    assertTrue(replayed.result().success());
                    assertEquals("已人工核实入账", replayed.result().outputText());
                    assertEquals(0, executions.get());

                    NodeContext differentArgsCtx =
                            NodeContexts.minimal(
                                    run.getThreadId(),
                                    run.getId(),
                                    "",
                                    "ckpt_2",
                                    "task_1",
                                    0,
                                    Map.of(),
                                    () -> false);
                    ToolExecutionOutcome.Completed conflict =
                            assertInstanceOf(
                                    ToolExecutionOutcome.Completed.class,
                                    ledger(ctx)
                                            .executeWithLedger(
                                                    invocation(
                                                            differentArgsCtx,
                                                            Map.of("amount", 200)),
                                                    ignored ->
                                                            ToolInvocationResult.ok(
                                                                    "should-not-run", Map.of())));
                    assertEquals("tool_effect_arguments_conflict", conflict.result().errorCode());
                });
    }

    @Test
    void marksNotOccurredAsRetryableAndAbortedAsTerminalConflict() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "tool_effect_reconcile_retry",
                ctx -> {
                    GraphRunEntity run = seedRun(ctx, "retry");
                    ToolEffectLedgerEntity retryEntry = startInFlight(ctx, run);
                    ToolEffectReconciliationService service = service(ctx);
                    assertEquals(1, service.reconcileTerminalRuns());
                    service.resolve(
                            "u1",
                            retryEntry.getIdempotencyKey(),
                            new ToolEffectReconciliationResolveRequest(
                                    "NOT_OCCURRED", null, "下游无执行记录"));
                    ToolEffectLedgerEntity failed =
                            ctx.toolEffectLedgerMapper().selectById(retryEntry.getIdempotencyKey());
                    assertEquals(ToolEffectStatus.FAILED, failed.getStatus());
                    assertEquals(
                            ToolEffectReconciliationAction.NOT_OCCURRED,
                            failed.getReconciliationAction());
                    assertNull(failed.getResultRef());

                    NodeContext nodeCtx =
                            NodeContexts.minimal(
                                    run.getThreadId(),
                                    run.getId(),
                                    "",
                                    "ckpt_1",
                                    "task_1",
                                    0,
                                    Map.of(),
                                    () -> false);
                    AtomicInteger executions = new AtomicInteger();
                    ToolExecutionOutcome.Completed retried =
                            assertInstanceOf(
                                    ToolExecutionOutcome.Completed.class,
                                    ledger(ctx)
                                            .executeWithLedger(
                                                    invocation(
                                                            nodeCtx,
                                                            Map.of(
                                                                    "amount",
                                                                    120,
                                                                    "currency",
                                                                    "CNY")),
                                                    ignored -> {
                                                        executions.incrementAndGet();
                                                        return ToolInvocationResult.ok(
                                                                "retry-ok", Map.of());
                                                    }));
                    assertTrue(retried.result().success());
                    assertEquals("retry-ok", retried.result().outputText());
                    assertEquals(1, executions.get());
                    ToolEffectLedgerEntity recommitted =
                            ctx.toolEffectLedgerMapper().selectById(retryEntry.getIdempotencyKey());
                    assertEquals(ToolEffectStatus.COMMITTED, recommitted.getStatus());
                    assertEquals(
                            ToolEffectReconciliationStatus.NONE,
                            recommitted.getReconciliationStatus());
                    assertNull(recommitted.getReconciliationAction());
                    assertTrue(recommitted.getArgumentsJson().contains("\"amount\":120"));
                });

        GraphPostgresTestSupport.withIsolatedSchema(
                "tool_effect_reconcile_abort",
                ctx -> {
                    GraphRunEntity run = seedRun(ctx, "abort");
                    ToolEffectLedgerEntity abortEntry = startInFlight(ctx, run);
                    ToolEffectReconciliationService service = service(ctx);
                    assertEquals(1, service.reconcileTerminalRuns());
                    service.resolve(
                            "u1",
                            abortEntry.getIdempotencyKey(),
                            new ToolEffectReconciliationResolveRequest("ABORTED", null, "放弃该调用"));
                    NodeContext nodeCtx =
                            NodeContexts.minimal(
                                    run.getThreadId(),
                                    run.getId(),
                                    "",
                                    "ckpt_1",
                                    "task_1",
                                    0,
                                    Map.of(),
                                    () -> false);
                    AtomicInteger executions = new AtomicInteger();
                    ToolExecutionOutcome.Completed conflicted =
                            assertInstanceOf(
                                    ToolExecutionOutcome.Completed.class,
                                    ledger(ctx)
                                            .executeWithLedger(
                                                    invocation(
                                                            nodeCtx,
                                                            Map.of(
                                                                    "amount",
                                                                    100,
                                                                    "currency",
                                                                    "CNY")),
                                                    ignored -> {
                                                        executions.incrementAndGet();
                                                        return ToolInvocationResult.ok(
                                                                "should-not-run", Map.of());
                                                    }));
                    assertEquals(
                            "tool_effect_ledger_state_conflict", conflicted.result().errorCode());
                    assertEquals(0, executions.get());
                    int lateWrite =
                            ctx.toolEffectLedgerMapper()
                                    .markExecutionResult(
                                            new ExecutionResultUpdate(
                                                    abortEntry.getIdempotencyKey(),
                                                    abortEntry.getExecutionEpoch(),
                                                    ToolEffectStatus.COMMITTED.value(),
                                                    null,
                                                    Instant.now()));
                    assertEquals(0, lateWrite);
                    assertEquals(
                            ToolEffectStatus.FAILED,
                            ctx.toolEffectLedgerMapper()
                                    .selectById(abortEntry.getIdempotencyKey())
                                    .getStatus());
                    assertThrows(
                            DomainException.class,
                            () ->
                                    service.resolve(
                                            "u2",
                                            abortEntry.getIdempotencyKey(),
                                            new ToolEffectReconciliationResolveRequest(
                                                    "CONFIRMED", null, null)));
                });
    }

    @Test
    void rejectedInterruptDecisionResolvesUnknownLedgerAsAborted() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "tool_effect_reconcile_system",
                ctx -> {
                    GraphRunEntity run = seedRun(ctx, "system");
                    ToolEffectLedgerEntity entry = startInFlight(ctx, run);
                    ToolEffectReconciliationService service = service(ctx);
                    assertEquals(1, service.reconcileTerminalRuns());
                    NodeContext nodeCtx =
                            NodeContexts.minimal(
                                    run.getThreadId(),
                                    run.getId(),
                                    "",
                                    "ckpt_1",
                                    "task_1",
                                    0,
                                    Map.of(),
                                    () -> false);
                    ToolExecutionOutcome.Interrupted interrupted =
                            assertInstanceOf(
                                    ToolExecutionOutcome.Interrupted.class,
                                    ledger(ctx)
                                            .executeWithLedger(
                                                    invocation(
                                                            nodeCtx,
                                                            Map.of(
                                                                    "amount",
                                                                    100,
                                                                    "currency",
                                                                    "CNY")),
                                                    ignored ->
                                                            ToolInvocationResult.ok(
                                                                    "should-not-run", Map.of())));
                    assertEquals(
                            InterruptType.UNKNOWN_SIDE_EFFECT_CONFIRM,
                            interrupted.interruptSpec().type());
                    NodeContext resumedCtx =
                            NodeContexts.minimal(
                                    run.getThreadId(),
                                    run.getId(),
                                    "",
                                    "ckpt_after_interrupt",
                                    "task_1",
                                    0,
                                    Map.of(
                                            interrupted.interruptSpec().interruptId(),
                                            Map.of(
                                                    "decision", "rejected",
                                                    "approved_by", "u1",
                                                    "comment", "人工驳回")),
                                    () -> false);
                    ToolExecutionOutcome.Completed rejected =
                            assertInstanceOf(
                                    ToolExecutionOutcome.Completed.class,
                                    ledger(ctx)
                                            .executeWithLedger(
                                                    invocation(
                                                            resumedCtx,
                                                            Map.of(
                                                                    "amount",
                                                                    100,
                                                                    "currency",
                                                                    "CNY")),
                                                    ignored ->
                                                            ToolInvocationResult.ok(
                                                                    "should-not-run", Map.of())));
                    assertEquals("unknown_side_effect_aborted", rejected.result().errorCode());
                    ToolEffectLedgerEntity resolved =
                            ctx.toolEffectLedgerMapper().selectById(entry.getIdempotencyKey());
                    assertEquals(ToolEffectStatus.FAILED, resolved.getStatus());
                    assertEquals(
                            ToolEffectReconciliationAction.ABORTED,
                            resolved.getReconciliationAction());
                    assertEquals("u1", resolved.getResolvedBy());
                    assertEquals("人工驳回", resolved.getResolutionNote());
                });
    }

    @Test
    void coversLegacyKeyApprovedRetryTerminalStatusesAndValidation() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "ter_bound",
                ctx -> {
                    GraphRunEntity cancelledRun = seedRun(ctx, "cancelled");
                    ctx.jdbc()
                            .update(
                                    "UPDATE graph_runs SET status = 'CANCELLED', error_code = NULL"
                                            + " WHERE id = ?",
                                    cancelledRun.getId());
                    ToolEffectLedgerEntity cancelledEntry =
                            startInFlight(
                                    ctx,
                                    cancelledRun,
                                    DeterministicIds.taskId(
                                            cancelledRun.getThreadId(), "", 0, "pay", 0));

                    GraphRunEntity completedRun = seedRun(ctx, "completed");
                    ctx.jdbc()
                            .update(
                                    "UPDATE graph_runs SET status = 'COMPLETED', error_code = NULL"
                                            + " WHERE id = ?",
                                    completedRun.getId());
                    ToolEffectLedgerEntity completedEntry =
                            startInFlight(
                                    ctx,
                                    completedRun,
                                    DeterministicIds.taskId(
                                            completedRun.getThreadId(), "", 0, "pay", 0));

                    ToolEffectReconciliationService service = service(ctx);
                    assertEquals(2, service.reconcileTerminalRuns());
                    assertEquals(
                            "run_cancelled",
                            ctx.toolEffectLedgerMapper()
                                    .selectById(cancelledEntry.getIdempotencyKey())
                                    .getReconciliationReason());
                    assertEquals(
                            "run_completed",
                            ctx.toolEffectLedgerMapper()
                                    .selectById(completedEntry.getIdempotencyKey())
                                    .getReconciliationReason());

                    // CONFIRMED with blank resultText uses configured default text.
                    ToolEffectReconciliationItemResponse confirmed =
                            service.resolve(
                                    "u1",
                                    cancelledEntry.getIdempotencyKey(),
                                    new ToolEffectReconciliationResolveRequest(
                                            "CONFIRMED", "  ", "核实完成"));
                    assertEquals("COMMITTED", confirmed.status());
                    assertNotNull(confirmed.resultRef());
                    assertEquals(
                            "人工对账确认外部副作用已完成。",
                            ctx.artifactStore()
                                    .readText(
                                            completedRun.getThreadId().equals(confirmed.threadId())
                                                    ? completedRun.getThreadId()
                                                    : confirmed.threadId(),
                                            confirmed.resultRef())
                                    .orElse(""));

                    // Repeating resolve on already resolved entry yields 409.
                    DomainException dup =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            service.resolve(
                                                    "u1",
                                                    cancelledEntry.getIdempotencyKey(),
                                                    new ToolEffectReconciliationResolveRequest(
                                                            "ABORTED", null, null)));
                    assertEquals(409, dup.getStatus().value());

                    // Validation failures yield 422.
                    for (ToolEffectReconciliationResolveRequest badReq :
                            new ToolEffectReconciliationResolveRequest[] {
                                new ToolEffectReconciliationResolveRequest("SYSTEM", null, null),
                                new ToolEffectReconciliationResolveRequest("INVALID", null, null),
                                new ToolEffectReconciliationResolveRequest(
                                        "CONFIRMED", "a".repeat(4001), null),
                                new ToolEffectReconciliationResolveRequest(
                                        "CONFIRMED", "ok", "n".repeat(2001))
                            }) {
                        DomainException invalid =
                                assertThrows(
                                        DomainException.class,
                                        () ->
                                                service.resolve(
                                                        "u1",
                                                        completedEntry.getIdempotencyKey(),
                                                        badReq));
                        assertEquals(422, invalid.getStatus().value());
                    }

                    // Non-CONFIRMED clears pre-existing result_ref via FieldStrategy.ALWAYS.
                    String staleArtifactId =
                            ctx.artifactStore()
                                    .storeText(
                                            completedRun.getThreadId(),
                                            "stale",
                                            "text/plain",
                                            100)
                                    .artifactId();
                    ctx.jdbc()
                            .update(
                                    "UPDATE tool_effect_ledger SET result_ref = ?"
                                            + " WHERE idempotency_key = ?",
                                    staleArtifactId,
                                    completedEntry.getIdempotencyKey());
                    ToolEffectReconciliationItemResponse aborted =
                            service.resolve(
                                    "u1",
                                    completedEntry.getIdempotencyKey(),
                                    new ToolEffectReconciliationResolveRequest(
                                            "ABORTED", null, "清空结果引用"));
                    assertNull(aborted.resultRef());
                    assertNull(
                            ctx.toolEffectLedgerMapper()
                                    .selectById(completedEntry.getIdempotencyKey())
                                    .getResultRef());
                });

        GraphPostgresTestSupport.withIsolatedSchema(
                "ter_resume_ok",
                ctx -> {
                    GraphRunEntity run = seedRun(ctx, "resume_ok");
                    ToolEffectLedgerEntity entry = startInFlight(ctx, run);
                    String ticketId =
                            ToolEffectLedgerSupport.unknownSideEffectInterruptId(
                                    entry.getIdempotencyKey());
                    NodeContext approvedCtx =
                            NodeContexts.minimal(
                                    run.getThreadId(),
                                    run.getId(),
                                    "",
                                    "ckpt_1",
                                    "task_1",
                                    0,
                                    Map.of(
                                            ticketId,
                                            Map.of(
                                                    "decision", "approved",
                                                    "resolved_by", "u1",
                                                    "note", "已核对成功",
                                                    "result_text", "外部订单#1001已创建")),
                                    () -> false);
                    ToolExecutionOutcome.Completed approved =
                            assertInstanceOf(
                                    ToolExecutionOutcome.Completed.class,
                                    ledger(ctx)
                                            .executeWithLedger(
                                                    invocation(
                                                            approvedCtx,
                                                            Map.of(
                                                                    "amount",
                                                                    100,
                                                                    "currency",
                                                                    "CNY")),
                                                    ignored ->
                                                            ToolInvocationResult.ok(
                                                                    "should-not-run", Map.of())));
                    assertEquals("外部订单#1001已创建", approved.result().outputText());
                    ToolEffectLedgerEntity approvedRow =
                            ctx.toolEffectLedgerMapper().selectById(entry.getIdempotencyKey());
                    assertEquals(ToolEffectStatus.COMMITTED, approvedRow.getStatus());
                    assertEquals("已核对成功", approvedRow.getResolutionNote());

                    GraphRunEntity retryRun = seedRun(ctx, "resume_retry");
                    String retryTaskId =
                            DeterministicIds.taskId(retryRun.getThreadId(), "", 0, "pay", 0);
                    ToolEffectLedgerEntity retryEntry = startInFlight(ctx, retryRun, retryTaskId);
                    service(ctx).reconcileTerminalRuns();
                    ToolEffectLedgerEntity unknownBeforeRetry =
                            ctx.toolEffectLedgerMapper().selectById(retryEntry.getIdempotencyKey());
                    assertEquals(ToolEffectStatus.UNKNOWN, unknownBeforeRetry.getStatus());
                    long epochBeforeRetry = unknownBeforeRetry.getExecutionEpoch();
                    String retryTicketId =
                            ToolEffectLedgerSupport.unknownSideEffectInterruptId(
                                    retryEntry.getIdempotencyKey());
                    NodeContext retryCtx =
                            NodeContexts.minimal(
                                    retryRun.getThreadId(),
                                    retryRun.getId(),
                                    "",
                                    "ckpt_1",
                                    retryTaskId,
                                    0,
                                    Map.of(retryTicketId, Map.of("decision", "retry")),
                                    () -> false);
                    AtomicInteger executions = new AtomicInteger();
                    ToolExecutionOutcome.Completed retried =
                            assertInstanceOf(
                                    ToolExecutionOutcome.Completed.class,
                                    ledger(ctx)
                                            .executeWithLedger(
                                                    invocation(
                                                            retryCtx,
                                                            Map.of(
                                                                    "amount",
                                                                    100,
                                                                    "currency",
                                                                    "CNY")),
                                                    ignored -> {
                                                        executions.incrementAndGet();
                                                        return ToolInvocationResult.ok(
                                                                "retried-ok", Map.of());
                                                    }));
                    assertTrue(retried.result().success());
                    assertEquals(1, executions.get());
                    ToolEffectLedgerEntity retriedRow =
                            ctx.toolEffectLedgerMapper().selectById(retryEntry.getIdempotencyKey());
                    assertEquals(ToolEffectStatus.COMMITTED, retriedRow.getStatus());
                    assertEquals(epochBeforeRetry + 1L, retriedRow.getExecutionEpoch());
                    assertEquals("retried-ok", retried.result().outputText());
                    assertEquals(1, executions.get());
                });
    }

    @Test
    void highRiskIdempotentToolAutoReplaysInFlightWithSameKey() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "ter_idem_replay",
                ctx -> {
                    GraphRunEntity run = seedRun(ctx, "idem_replay");
                    ToolEffectLedgerEntity entry = startInFlight(ctx, run);
                    NodeContext nodeCtx =
                            NodeContexts.minimal(
                                    run.getThreadId(),
                                    run.getId(),
                                    "",
                                    "ckpt_1",
                                    "task_1",
                                    0,
                                    Map.of(),
                                    () -> false);
                    AtomicReference<String> receivedKey = new AtomicReference<>();
                    ToolExecutionOutcome.Completed completed =
                            assertInstanceOf(
                                    ToolExecutionOutcome.Completed.class,
                                    ledger(ctx)
                                            .executeWithLedger(
                                                    invocation(
                                                            nodeCtx,
                                                            Map.of(
                                                                    "amount",
                                                                    100,
                                                                    "currency",
                                                                    "CNY"),
                                                            true),
                                                    inv -> {
                                                        receivedKey.set(inv.idempotencyKey());
                                                        return ToolInvocationResult.ok(
                                                                "{\"order_id\":\"ord_123\"}",
                                                                Map.of("order_id", "ord_123"));
                                                    }));
                    assertEquals(entry.getIdempotencyKey(), receivedKey.get());
                    assertEquals("{\"order_id\":\"ord_123\"}", completed.result().outputText());
                    ToolEffectLedgerEntity updated =
                            ctx.toolEffectLedgerMapper().selectById(entry.getIdempotencyKey());
                    assertEquals(ToolEffectStatus.COMMITTED, updated.getStatus());
                });
    }

    @Test
    void highRiskNonIdempotentToolStillInterruptsWhenInFlight() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "ter_non_idem_int",
                ctx -> {
                    GraphRunEntity run = seedRun(ctx, "non_idem_int");
                    startInFlight(ctx, run);
                    NodeContext nodeCtx =
                            NodeContexts.minimal(
                                    run.getThreadId(),
                                    run.getId(),
                                    "",
                                    "ckpt_1",
                                    "task_1",
                                    0,
                                    Map.of(),
                                    () -> false);
                    ToolExecutionOutcome.Interrupted interrupted =
                            assertInstanceOf(
                                    ToolExecutionOutcome.Interrupted.class,
                                    ledger(ctx)
                                            .executeWithLedger(
                                                    invocation(
                                                            nodeCtx,
                                                            Map.of(
                                                                    "amount",
                                                                    100,
                                                                    "currency",
                                                                    "CNY"),
                                                            false),
                                                    ignored ->
                                                            ToolInvocationResult.ok(
                                                                    "should-not-run", Map.of())));
                    assertEquals(
                            InterruptType.UNKNOWN_SIDE_EFFECT_CONFIRM,
                            interrupted.interruptSpec().type());
                });
    }

    @Test
    void markExecutionResultKeepsCommittedAndManualResolutionsImmutable() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "ter_mark_guard",
                ctx -> {
                    GraphRunEntity run = seedRun(ctx, "mark_guard");
                    ToolEffectLedgerEntity entry = startInFlight(ctx, run);
                    Instant now = Instant.now();
                    long epoch = entry.getExecutionEpoch();
                    int staleEpochUpdated =
                            ctx.toolEffectLedgerMapper()
                                    .markExecutionResult(
                                            new ExecutionResultUpdate(
                                                    entry.getIdempotencyKey(),
                                                    epoch - 1L,
                                                    ToolEffectStatus.FAILED.value(),
                                                    null,
                                                    now));
                    assertEquals(0, staleEpochUpdated);
                    int committedUpdated =
                            ctx.toolEffectLedgerMapper()
                                    .markExecutionResult(
                                            new ExecutionResultUpdate(
                                                    entry.getIdempotencyKey(),
                                                    epoch,
                                                    ToolEffectStatus.COMMITTED.value(),
                                                    null,
                                                    now));
                    assertEquals(1, committedUpdated);
                    int lateFailureUpdated =
                            ctx.toolEffectLedgerMapper()
                                    .markExecutionResult(
                                            new ExecutionResultUpdate(
                                                    entry.getIdempotencyKey(),
                                                    epoch,
                                                    ToolEffectStatus.FAILED.value(),
                                                    null,
                                                    now));
                    assertEquals(0, lateFailureUpdated);
                    ToolEffectLedgerEntity committed =
                            ctx.toolEffectLedgerMapper().selectById(entry.getIdempotencyKey());
                    assertEquals(ToolEffectStatus.COMMITTED, committed.getStatus());

                    GraphRunEntity abortedRun = seedRun(ctx, "mark_guard_aborted");
                    ToolEffectLedgerEntity aborted =
                            startInFlight(
                                    ctx,
                                    abortedRun,
                                    DeterministicIds.taskId(
                                            abortedRun.getThreadId(), "", 0, "pay", 0));
                    ToolEffectReconciliationService service = service(ctx);
                    service.reconcileTerminalRuns();
                    service.resolve(
                            "u1",
                            aborted.getIdempotencyKey(),
                            new ToolEffectReconciliationResolveRequest(
                                    "ABORTED", null, "人工中止"));
                    int lateCommitUpdated =
                            ctx.toolEffectLedgerMapper()
                                    .markExecutionResult(
                                            new ExecutionResultUpdate(
                                                    aborted.getIdempotencyKey(),
                                                    aborted.getExecutionEpoch(),
                                                    ToolEffectStatus.COMMITTED.value(),
                                                    null,
                                                    now));
                    assertEquals(0, lateCommitUpdated);
                    ToolEffectLedgerEntity resolved =
                            ctx.toolEffectLedgerMapper().selectById(aborted.getIdempotencyKey());
                    assertEquals(ToolEffectStatus.FAILED, resolved.getStatus());
                    assertEquals(
                            ToolEffectReconciliationAction.ABORTED,
                            resolved.getReconciliationAction());
                });
    }

    @Test
    void autoReplayFallsBackToReplayCommittedOnConcurrentCommit() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "ter_replay_race",
                ctx -> {
                    GraphRunEntity run = seedRun(ctx, "replay_race");
                    ToolEffectLedgerEntity entry = startInFlight(ctx, run);
                    String artifactId =
                            ctx.artifactStore()
                                    .storeText(run.getThreadId(), "committed-by-old", "text/plain", 64)
                                    .artifactId();
                    NodeContext nodeCtx =
                            NodeContexts.minimal(
                                    run.getThreadId(),
                                    run.getId(),
                                    "",
                                    "ckpt_1",
                                    "task_1",
                                    0,
                                    Map.of(),
                                    () -> false);
                    ToolEffectLedgerSupport realLedger =
                            new ToolEffectLedgerSupport(
                                    ctx.toolEffectLedgerMapper(), ctx.artifactStore());
                    AtomicInteger executions = new AtomicInteger();

                    // 使用真实 PostgreSQL 行锁制造并发竞态：锁持有事务提交 COMMITTED 后，
                    // 阻塞在 restartInFlight 上的重放线程应返回 0 行并回退 replayCommitted。
                    try (java.sql.Connection lockConn = ctx.jdbc().getDataSource().getConnection()) {
                        lockConn.setAutoCommit(false);
                        try (java.sql.PreparedStatement lockStmt =
                                lockConn.prepareStatement(
                                        "SELECT idempotency_key FROM tool_effect_ledger"
                                                + " WHERE idempotency_key = ? FOR UPDATE")) {
                            lockStmt.setString(1, entry.getIdempotencyKey());
                            try (java.sql.ResultSet rs = lockStmt.executeQuery()) {
                                assertTrue(rs.next());
                            }
                        }

                        java.util.concurrent.CompletableFuture<ToolExecutionOutcome> replayFuture =
                                java.util.concurrent.CompletableFuture.supplyAsync(
                                        () ->
                                                realLedger.executeWithLedger(
                                                        invocation(
                                                                nodeCtx,
                                                                Map.of(
                                                                        "amount",
                                                                        100,
                                                                        "currency",
                                                                        "CNY"),
                                                                true),
                                                        ignored -> {
                                                            executions.incrementAndGet();
                                                            return ToolInvocationResult.ok(
                                                                    "should-not-run", Map.of());
                                                        }));

                        long waitDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                        while (System.nanoTime() < waitDeadline) {
                            Integer waiting =
                                    ctx.jdbc()
                                            .queryForObject(
                                                    "SELECT COUNT(*) FROM pg_stat_activity"
                                                            + " WHERE wait_event_type = 'Lock'"
                                                            + " AND query ILIKE '%UPDATE tool_effect_ledger%'",
                                                    Integer.class);
                            if (waiting != null && waiting > 0) {
                                break;
                            }
                            Thread.sleep(20L);
                        }

                        try (java.sql.PreparedStatement commitStmt =
                                lockConn.prepareStatement(
                                        "UPDATE tool_effect_ledger"
                                                + " SET status = 'COMMITTED', result_ref = ?"
                                                + " WHERE idempotency_key = ?")) {
                            commitStmt.setString(1, artifactId);
                            commitStmt.setString(2, entry.getIdempotencyKey());
                            assertEquals(1, commitStmt.executeUpdate());
                        }
                        lockConn.commit();

                        ToolExecutionOutcome.Completed replayed =
                                assertInstanceOf(
                                        ToolExecutionOutcome.Completed.class,
                                        replayFuture.get(10, java.util.concurrent.TimeUnit.SECONDS));
                        assertEquals(0, executions.get());
                        assertEquals("committed-by-old", replayed.result().outputText());
                        assertEquals(true, replayed.result().outcome().get("replayed_from_ledger"));
                    }
                });
    }

    @Test
    void unknownStatusWithSupportsIdempotencyKeyStillInterruptsForConfirmation() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "ter_unknown_idem",
                ctx -> {
                    GraphRunEntity run = seedRun(ctx, "unknown_idem");
                    ToolEffectLedgerEntity entry = startInFlight(ctx, run);
                    ctx.jdbc()
                            .update(
                                    "UPDATE tool_effect_ledger SET status = 'UNKNOWN'"
                                            + " WHERE idempotency_key = ?",
                                    entry.getIdempotencyKey());
                    NodeContext nodeCtx =
                            NodeContexts.minimal(
                                    run.getThreadId(),
                                    run.getId(),
                                    "",
                                    "ckpt_1",
                                    "task_1",
                                    0,
                                    Map.of(),
                                    () -> false);
                    ToolEffectLedgerSupport realLedger =
                            new ToolEffectLedgerSupport(
                                    ctx.toolEffectLedgerMapper(), ctx.artifactStore());
                    AtomicInteger executions = new AtomicInteger();
                    ToolExecutionOutcome.Interrupted interrupted =
                            assertInstanceOf(
                                    ToolExecutionOutcome.Interrupted.class,
                                    realLedger.executeWithLedger(
                                            invocation(
                                                    nodeCtx,
                                                    Map.of("amount", 100, "currency", "CNY"),
                                                    true),
                                            ignored -> {
                                                executions.incrementAndGet();
                                                return ToolInvocationResult.ok(
                                                        "should-not-run", Map.of());
                                            }));
                    assertEquals(0, executions.get());
                    assertEquals(
                            InterruptType.UNKNOWN_SIDE_EFFECT_CONFIRM,
                            interrupted.interruptSpec().type());
                });
    }

    @Test
    void executeAndRecordReturnsConflictWhenAnotherExecutionCommitted() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "ter_committed_writeback",
                ctx -> {
                    GraphRunEntity run = seedRun(ctx, "committed_writeback");
                    NodeContext nodeCtx =
                            NodeContexts.minimal(
                                    run.getThreadId(),
                                    run.getId(),
                                    "",
                                    "ckpt_1",
                                    "task_1",
                                    0,
                                    Map.of(),
                                    () -> false);
                    ToolEffectLedgerSupport realLedger =
                            new ToolEffectLedgerSupport(
                                    ctx.toolEffectLedgerMapper(), ctx.artifactStore());
                    ToolExecutionOutcome.Completed outcome =
                            assertInstanceOf(
                                    ToolExecutionOutcome.Completed.class,
                                    realLedger.executeWithLedger(
                                            invocation(
                                                    nodeCtx,
                                                    Map.of("amount", 100, "currency", "CNY"),
                                                    true),
                                            inv -> {
                                                ctx.jdbc()
                                                        .update(
                                                                "UPDATE tool_effect_ledger"
                                                                        + " SET status = 'COMMITTED'"
                                                                        + " WHERE idempotency_key = ?",
                                                                inv.idempotencyKey());
                                                return ToolInvocationResult.ok(
                                                        "late-worker-output", Map.of());
                                            }));
                    assertFalse(outcome.result().success());
                    assertEquals(
                            "tool_effect_ledger_state_conflict",
                            outcome.result().errorCode());
                    assertEquals(
                            ToolEffectStatus.COMMITTED,
                            ctx.toolEffectLedgerMapper()
                                    .selectById(
                                            ToolEffectLedgerSupport.idempotencyKey(nodeCtx, 0))
                                    .getStatus());
                });
    }

    @Test
    void idempotentWriteRetriesNormalFailureWhileNonIdempotentWriteStaysTerminal()
            throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "ter_failed_retry",
                ctx -> {
                    GraphRunEntity run = seedRun(ctx, "failed_retry");
                    NodeContext retryableCtx =
                            NodeContexts.minimal(
                                    run.getThreadId(),
                                    run.getId(),
                                    "",
                                    "ckpt_1",
                                    "task_1",
                                    0,
                                    Map.of(),
                                    () -> false);
                    ToolInvocation retryableInvocation =
                            invocation(
                                    retryableCtx,
                                    Map.of("amount", 100, "currency", "CNY"),
                                    true);
                    ToolExecutionOutcome.Completed firstFailure =
                            assertInstanceOf(
                                    ToolExecutionOutcome.Completed.class,
                                    ledger(ctx)
                                            .executeWithLedger(
                                                    retryableInvocation,
                                                    ignored ->
                                                            ToolInvocationResult.error(
                                                                    "mcp_tool_timeout",
                                                                    "timeout")));
                    assertFalse(firstFailure.result().success());
                    String retryableKey =
                            ToolEffectLedgerSupport.idempotencyKey(retryableCtx, 0);
                    ToolEffectLedgerEntity failed =
                            ctx.toolEffectLedgerMapper().selectById(retryableKey);
                    assertEquals(ToolEffectStatus.FAILED, failed.getStatus());
                    assertEquals(
                            ToolEffectReconciliationStatus.NONE, failed.getReconciliationStatus());

                    AtomicInteger executions = new AtomicInteger();
                    ToolExecutionOutcome.Completed recovered =
                            assertInstanceOf(
                                    ToolExecutionOutcome.Completed.class,
                                    ledger(ctx)
                                            .executeWithLedger(
                                                    retryableInvocation,
                                                    ignored -> {
                                                        executions.incrementAndGet();
                                                        return ToolInvocationResult.ok(
                                                                "recovered-ok", Map.of());
                                                    }));
                    assertTrue(recovered.result().success());
                    assertEquals("recovered-ok", recovered.result().outputText());
                    assertEquals(1, executions.get());
                    ToolEffectLedgerEntity recommitted =
                            ctx.toolEffectLedgerMapper().selectById(retryableKey);
                    assertEquals(ToolEffectStatus.COMMITTED, recommitted.getStatus());

                    NodeContext nonRetryableCtx =
                            NodeContexts.minimal(
                                    run.getThreadId(),
                                    run.getId(),
                                    "",
                                    "ckpt_2",
                                    "task_2",
                                    0,
                                    Map.of(),
                                    () -> false);
                    ToolInvocation nonRetryableInvocation =
                            invocation(nonRetryableCtx, Map.of("amount", 50), false);
                    ToolExecutionOutcome.Completed nonRetryableFailure =
                            assertInstanceOf(
                                    ToolExecutionOutcome.Completed.class,
                                    ledger(ctx)
                                            .executeWithLedger(
                                                    nonRetryableInvocation,
                                                    ignored ->
                                                            ToolInvocationResult.error(
                                                                    "mcp_tool_timeout",
                                                                    "timeout")));
                    assertFalse(nonRetryableFailure.result().success());
                    AtomicInteger nonRetryableExecutions = new AtomicInteger();
                    ToolExecutionOutcome.Completed blocked =
                            assertInstanceOf(
                                    ToolExecutionOutcome.Completed.class,
                                    ledger(ctx)
                                            .executeWithLedger(
                                                    nonRetryableInvocation,
                                                    ignored -> {
                                                        nonRetryableExecutions.incrementAndGet();
                                                        return ToolInvocationResult.ok(
                                                                "should-not-run", Map.of());
                                                    }));
                    assertFalse(blocked.result().success());
                    assertEquals(
                            "tool_effect_ledger_state_conflict", blocked.result().errorCode());
                    assertEquals(0, nonRetryableExecutions.get());
                    assertEquals(
                            ToolEffectStatus.FAILED,
                            ctx.toolEffectLedgerMapper()
                                    .selectById(
                                            ToolEffectLedgerSupport.idempotencyKey(
                                                    nonRetryableCtx, 0))
                                    .getStatus());
                });
    }

    @Test
    void readOnlyToolBypassesLedgerWhileWriteToolUsesLedger() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "ter_read_only",
                ctx -> {
                    GraphRunEntity run = seedRun(ctx, "read_only");
                    NodeContext readCtx =
                            NodeContexts.minimal(
                                    run.getThreadId(),
                                    run.getId(),
                                    "",
                                    "ckpt_1",
                                    "task_1",
                                    0,
                                    Map.of(),
                                    () -> false);
                    AtomicInteger executions = new AtomicInteger();
                    ToolExecutionPipeline pipeline =
                            ToolExecutionPipeline.builder(
                                            inv -> {
                                                executions.incrementAndGet();
                                                return ToolInvocationResult.ok("ok", Map.of());
                                            })
                                    .effectLedger(ledger(ctx))
                                    .build();
                    ToolExecutionOutcome.Completed readOutcome =
                            assertInstanceOf(
                                    ToolExecutionOutcome.Completed.class,
                                    pipeline.execute(
                                            invocation(
                                                    readCtx, Map.of("query", "hello"), false, "read")));
                    assertTrue(readOutcome.result().success());
                    assertEquals(1, executions.get());
                    assertNull(
                            ctx.toolEffectLedgerMapper()
                                    .selectById(
                                            ToolEffectLedgerSupport.idempotencyKey(readCtx, 0)));

                    NodeContext writeCtx =
                            NodeContexts.minimal(
                                    run.getThreadId(),
                                    run.getId(),
                                    "",
                                    "ckpt_1",
                                    "task_2",
                                    0,
                                    Map.of(),
                                    () -> false);
                    ToolExecutionOutcome.Completed writeOutcome =
                            assertInstanceOf(
                                    ToolExecutionOutcome.Completed.class,
                                    pipeline.execute(
                                            invocation(
                                                    writeCtx, Map.of("amount", 100), false)));
                    assertTrue(writeOutcome.result().success());
                    assertEquals(2, executions.get());
                    ToolEffectLedgerEntity writeEntry =
                            ctx.toolEffectLedgerMapper()
                                    .selectById(
                                            ToolEffectLedgerSupport.idempotencyKey(writeCtx, 0));
                    assertNotNull(writeEntry);
                    assertEquals(ToolEffectStatus.COMMITTED, writeEntry.getStatus());
                });
    }
}
