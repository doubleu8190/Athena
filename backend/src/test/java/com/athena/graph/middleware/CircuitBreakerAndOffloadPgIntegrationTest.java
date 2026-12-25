package com.athena.graph.middleware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.graph.GraphPostgresTestSupport;
import com.athena.graph.GraphPostgresTestSupport.GraphTestContext.ThreadSeed;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.enums.GraphRunTriggerType;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.InterruptType;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.dsl.StateGraphBuilder;
import com.athena.graph.middleware.tool.CircuitBreakerChannel;
import com.athena.graph.middleware.tool.CircuitBreakerInterceptor;
import com.athena.graph.middleware.tool.CircuitBreakerState;
import com.athena.graph.middleware.tool.ToolApprovalInterruptException;
import com.athena.graph.middleware.tool.ToolEffectLedgerSupport;
import com.athena.graph.middleware.tool.ToolInterceptorChain;
import com.athena.graph.middleware.tool.ToolInvocation;
import com.athena.graph.middleware.tool.ToolInvocationResult;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class CircuitBreakerAndOffloadPgIntegrationTest {

    @Test
    void persistsCircuitBreakerDeltaAndTriggersUnknownSideEffectConfirmOnInFlightWrite()
            throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "graph_cb_ledger",
                ctx -> {
                    ctx.seedUser("u1");
                    var channel = CircuitBreakerChannel.create();
                    CircuitBreakerInterceptor cb = new CircuitBreakerInterceptor(2, 3);
                    ToolInterceptorChain chain = new ToolInterceptorChain(
                            List.of(cb),
                            inv -> ToolInvocationResult.error("boom", "failed"));

                    ToolInvocation firstInv = new ToolInvocation(
                            "flaky", "flaky", "tc_1", "builtin", 0, null, Set.of(), "read",
                            false, false, Map.of(), Map.of("id", 1), Map.of("id", 1), Map.of(),
                            Set.of(), false, false, null, null, null, null, 0, CircuitBreakerState.empty());
                    ToolInvocationResult r1 = chain.execute(firstInv);
                    assertNotNull(r1.circuitBreakerDelta());
                    CircuitBreakerState s1 = channel.apply(channel.initialValue(), List.of(r1.circuitBreakerDelta()));

                    ToolInvocationResult r2 = chain.execute(firstInv.withCircuitBreakerState(s1));
                    CircuitBreakerState s2 = channel.apply(s1, List.of(r2.circuitBreakerDelta()));

                    ToolInvocationResult r3 = chain.execute(firstInv.withCircuitBreakerState(s2));
                    assertEquals("tool_circuit_breaker_open", r3.errorCode());

                    CompiledGraph noopGraph = new StateGraphBuilder()
                            .addNode("noop", (s, c) -> StateUpdate.empty())
                            .entryPoint("noop")
                            .compile("gv_cb_test");
                    ctx.seedGraphVersion(noopGraph, "u1");
                    ThreadSeed seed = ctx.seedThreadAndBranch("u1", "gv_cb_test");
                    GraphRunEntity run = ctx.enqueueRun(
                            seed.threadId(), seed.branchId(), "gv_cb_test",
                            GraphRunTriggerType.USER_MESSAGE, null, Map.of(), 3);
                    NodeContext nodeCtx = new NodeContext(
                            seed.threadId(), run.getId(), "", "ckpt_1", "task_1", 0, Map.of(), () -> false);
                    ToolInvocation writeInv = new ToolInvocation(
                            "pay_tool", "pay_tool", "tc_pay", "mcp", 0, "srv_1", Set.of(), "write",
                            false, false, Map.of(), Map.of("amount", 100), Map.of("amount", 100), Map.of(),
                            Set.of(), true, false, "u1", null, null, nodeCtx, 0, CircuitBreakerState.empty());

                    ToolEffectLedgerSupport ledger = new ToolEffectLedgerSupport(
                            ctx.toolEffectLedgerMapper(), ctx.artifactStore());
                    String key = ToolEffectLedgerSupport.idempotencyKey(nodeCtx, 0);
                    ctx.jdbc().update(
                            "INSERT INTO tool_effect_ledger (idempotency_key, thread_id, run_id, checkpoint_ns, tool_id, status)"
                                    + " VALUES (?, ?, ?, '', 'pay_tool', 'IN_FLIGHT')",
                            key, seed.threadId(), run.getId());

                    ToolApprovalInterruptException ex = assertThrows(
                            ToolApprovalInterruptException.class,
                            () -> ledger.executeWithLedger(
                                    writeInv, inv -> ToolInvocationResult.ok("paid", Map.of())));
                    assertEquals(InterruptType.UNKNOWN_SIDE_EFFECT_CONFIRM, ex.interruptSpec().type());
                    assertTrue(ex.interruptSpec().interruptId().startsWith("tkt_unk_"));
                });
    }
}
