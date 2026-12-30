package com.athena.tool.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.config.properties.ToolEffectReconciliationProperties;
import com.athena.graph.GraphPostgresTestSupport;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.enums.GraphRunTriggerType;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.GraphConstants;
import com.athena.graph.core.LastValueChannel;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeContexts;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.dsl.StateGraphBuilder;
import com.athena.tool.pipeline.CircuitBreakerState;
import com.athena.tool.pipeline.ToolEffectLedgerSupport;
import com.athena.tool.pipeline.ToolInvocation;
import com.athena.tool.service.ToolEffectReconciliationService;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.Map;
import java.util.Set;

class ToolEffectReconciliationWorkerIntegrationTest {

    @Test
    void workerStartsStopsAndRecordsReconciliationMetrics() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "tool_effect_reconcile_worker",
                ctx -> {
                    ctx.seedUser("u1");
                    String graphVersionId = "gv_worker_reconcile";
                    CompiledGraph graph =
                            new StateGraphBuilder()
                                    .channel(LastValueChannel.of("out", String.class, ""))
                                    .addNode(
                                            "noop",
                                            (state, nodeCtx) -> StateUpdate.of(Map.of("out", "ok")))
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
                                    "UPDATE graph_runs SET owner_id = 'u1', status = 'FAILED',"
                                            + " error_code = 'graph_execution_error' WHERE id = ?",
                                    run.getId());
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
                    ToolEffectLedgerSupport ledger =
                            new ToolEffectLedgerSupport(
                                    ctx.toolEffectLedgerMapper(), ctx.artifactStore());
                    try {
                        ledger.executeWithLedger(
                                new ToolInvocation(
                                        "pay_tool",
                                        "pay_tool",
                                        "tc_w1",
                                        "mcp",
                                        0,
                                        "srv_1",
                                        Set.of(),
                                        "write",
                                        false,
                                        false,
                                        Map.of(),
                                        Map.of("amount", 1),
                                        Map.of("amount", 1),
                                        Map.of(),
                                        Set.of(),
                                        true,
                                        false,
                                        "u1",
                                        null,
                                        null,
                                        nodeCtx,
                                        0,
                                        CircuitBreakerState.empty()),
                                ignored -> {
                                    throw new IllegalStateException("drop");
                                });
                    } catch (IllegalStateException ignored) {
                        // expected
                    }

                    ToolEffectReconciliationProperties props =
                            new ToolEffectReconciliationProperties(
                                    true, 60L, 60L, "人工对账确认外部副作用已完成。");
                    ToolEffectReconciliationService service =
                            new ToolEffectReconciliationService(
                                    ctx.toolEffectLedgerMapper(),
                                    ctx.artifactStore(),
                                    props,
                                    Clock.systemUTC());
                    ToolEffectReconciliationWorker worker =
                            new ToolEffectReconciliationWorker(service, props);

                    assertFalse(worker.isRunning());
                    worker.start();
                    assertTrue(worker.isRunning());
                    assertEquals(props, worker.getConfig());

                    worker.runReconcileCycle();
                    assertEquals(1L, worker.getMarkedUnknownTotal());
                    assertEquals(0L, worker.getCycleFailuresTotal());
                    assertTrue(worker.getLastCycleDurationMs() >= 0L);

                    worker.stop();
                    assertFalse(worker.isRunning());
                });
    }
}
