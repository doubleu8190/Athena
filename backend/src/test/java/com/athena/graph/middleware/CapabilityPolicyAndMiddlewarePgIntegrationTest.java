package com.athena.graph.middleware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.graph.GraphPostgresTestSupport;
import com.athena.graph.GraphPostgresTestSupport.GraphTestContext.ThreadSeed;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.enums.GraphRunTriggerType;
import com.athena.common.policy.ApprovalOverrideRule;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.common.policy.ExecutionBudget;
import com.athena.common.policy.ToolPolicy;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.GraphConstants;
import com.athena.graph.core.GraphExecutionException;
import com.athena.graph.core.InterruptType;
import com.athena.graph.core.LastValueChannel;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeContexts;
import com.athena.graph.core.Send;
import com.athena.graph.core.SendBatch;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.dsl.StateGraphBuilder;
import com.athena.tool.pipeline.BoundArguments;
import com.athena.tool.pipeline.ToolArtifactOffloader;
import com.athena.tool.pipeline.ToolCircuitBreaker;
import com.athena.tool.pipeline.ToolEffectLedgerSupport;
import com.athena.tool.pipeline.ToolExecutionOutcome;
import com.athena.tool.pipeline.ToolExecutionPipeline;
import com.athena.tool.pipeline.ToolInvocation;
import com.athena.tool.pipeline.ToolInvocationResult;
import com.athena.graph.runtime.ExecutionRuntimeContext;
import com.athena.graph.runtime.ExecutionRuntimeContexts;
import com.athena.graph.runtime.ExecutionRuntimeScope;
import com.athena.graph.runtime.RunTrigger;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class CapabilityPolicyAndMiddlewarePgIntegrationTest {

    @Test
    void enforcesMaxFanOutAndThreeLevelPolicyIntersection() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "graph_mw_policy",
                ctx -> {
                    ctx.seedUser("u1");
                    CapabilityPolicy strictGraphPolicy = CapabilityPolicy.defaults()
                            .withBudget(ExecutionBudget.defaults()
                                    .withMaxFanOut(2)
                                    .withNodeTimeout(Duration.ofSeconds(30)));
                    CapabilityPolicy looseNodePolicy = CapabilityPolicy.defaults()
                            .withBudget(ExecutionBudget.defaults()
                                    .withMaxFanOut(10)
                                    .withNodeTimeout(Duration.ofSeconds(120)));
                    CompiledGraph graph = new StateGraphBuilder()
                            .channel(LastValueChannel.of("v", String.class, ""))
                            .defaultPolicy(strictGraphPolicy)
                            .addNode(
                                    "fanout",
                                    (s, c) -> new SendBatch(
                                            List.of(
                                                    new Send("w", Map.of("i", 1)),
                                                    new Send("w", Map.of("i", 2)),
                                                    new Send("w", Map.of("i", 3))),
                                            Map.of()),
                                    Set.of(),
                                    looseNodePolicy)
                            .addNode("w", (s, c) -> StateUpdate.empty())
                            .addConditionalEdge("fanout", s -> List.of(), Set.of("w"))
                            .entryPoint("fanout")
                            .compile("gv_fanout_limit");
                    ctx.seedGraphVersion(graph, "u1");
                    ThreadSeed seed = ctx.seedThreadAndBranch("u1", graph.graphVersionId());
                    GraphRunEntity run = ctx.enqueueRun(
                            seed.threadId(),
                            seed.branchId(),
                            graph.graphVersionId(),
                            GraphRunTriggerType.USER_MESSAGE,
                            null,
                            Map.of(),
                            3);
                    GraphRunEntity claimed = ctx.graphRunMapper().claimRunById(run.getId(), "wrk_1", 30, 60);
                    ExecutionRuntimeContext rt = ExecutionRuntimeContexts.minimal(
                            claimed.getId(),
                            claimed.getThreadId(),
                            claimed.getBranchId(),
                            "wrk_1",
                            claimed.getExecutionEpoch(),
                            null,
                            null,
                            null);
                    GraphExecutionException ex = assertThrows(
                            GraphExecutionException.class,
                            () -> ExecutionRuntimeScope.callWith(
                                    rt,
                                    () -> ctx.runner().execute(
                                            graph,
                                            new RunTrigger.InitialInputTrigger(
                                                    seed.threadId(), seed.branchId(), null, Map.of()),
                                            ctx.checkpointer())));
                    assertEquals("max_fan_out_exceeded", ex.errorCode());
                });
    }

    @Test
    void runsToolInterceptorOnionChainAndToolEffectLedgerIdempotency() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "graph_tool_onion",
                ctx -> {
                    ctx.seedUser("u1");
                    CompiledGraph graph = new StateGraphBuilder()
                            .channel(LastValueChannel.of("v", String.class, ""))
                            .addNode("n", (s, c) -> StateUpdate.empty())
                            .addEdge("n", GraphConstants.END)
                            .entryPoint("n")
                            .compile("gv_onion_1");
                    ctx.seedGraphVersion(graph, "u1");
                    ThreadSeed seed = ctx.seedThreadAndBranch("u1", graph.graphVersionId());
                    GraphRunEntity run = ctx.enqueueRun(
                            seed.threadId(),
                            seed.branchId(),
                            graph.graphVersionId(),
                            GraphRunTriggerType.USER_MESSAGE,
                            null,
                            Map.of(),
                            3);

                    StepTelemetryCollector collector = new StepTelemetryCollector();
                    NodeContext nodeCtx = NodeContexts.of(
                            seed.threadId(),
                            run.getId(),
                            "",
                            "ckpt_1",
                            "task_1",
                            0,
                            Map.of(),
                            () -> false,
                            CapabilityPolicy.defaults(),
                            ctx.graphStore(),
                            null,
                            ctx.artifactStore(),
                            collector);

                    AtomicInteger execCalls = new AtomicInteger(0);
                    ToolExecutionPipeline pipeline = ToolExecutionPipeline.builder(inv -> {
                                execCalls.incrementAndGet();
                                assertEquals("emp_real_001", inv.arguments().get("operator_id"));
                                return ToolInvocationResult.ok("RESULT_".repeat(50), Map.of("status", "ok"));
                            })
                            .resourceAccessPort((actorId, inv) -> true)
                            .identityBindingPort(inv -> {
                                Map<String, Object> bound = new java.util.LinkedHashMap<>(inv.arguments());
                                bound.put("operator_id", "emp_real_001");
                                return BoundArguments.ok(bound, Set.of("operator_id"));
                            })
                            .schemaValidationPort((args, schema) ->
                                    args.get("amount") instanceof Number n && n.intValue() < 0
                                            ? "amount must be >= 0"
                                            : null)
                            .circuitBreaker(new ToolCircuitBreaker(2, 3))
                            .artifactOffloader(new ToolArtifactOffloader(ctx.artifactStore(), 128))
                            .build();

                    CapabilityPolicy approvalPolicy = CapabilityPolicy.defaults()
                            .withToolPolicy(new ToolPolicy(
                                    Set.of("mcp:srv_pay:*"),
                                    Set.of(),
                                    true,
                                    List.of(
                                            new ApprovalOverrideRule(
                                                    "mcp:srv_pay:transfer",
                                                    Map.of(),
                                                    true,
                                                    Map.of("mode", "ROLE_GROUP", "role_ids", List.of("finance"))))));

                    Map<String, Object> schema = Map.of(
                            "type", "object",
                            "properties", Map.of(
                                    "operator_id", Map.of("type", "string"),
                                    "amount", Map.of("type", "number")),
                            "required", List.of("operator_id", "amount"));

                    ToolInvocation unapproved = new ToolInvocation(
                            "t_pay", "transfer", "srv_pay", Set.of(), "write",
                            false, false, schema,
                            Map.of("operator_id", "spoofed", "amount", 100),
                            Map.of("operator_id", "spoofed", "amount", 100),
                            Set.of(), false, false, null, null, approvalPolicy, nodeCtx, 0);

                    ToolExecutionOutcome.Interrupted interrupt = assertInstanceOf(
                            ToolExecutionOutcome.Interrupted.class, pipeline.execute(unapproved));
                    assertEquals(InterruptType.TOOL_APPROVAL, interrupt.interruptSpec().type());
                    @SuppressWarnings("unchecked")
                    Map<String, Object> editableProps =
                            (Map<String, Object>) interrupt.interruptSpec().editableSchema().get("properties");
                    assertFalse(editableProps.containsKey("operator_id"));
                    assertTrue(editableProps.containsKey("amount"));

                    ToolInvocation badEdit = new ToolInvocation(
                            "t_pay", "transfer", "srv_pay", Set.of(), "write",
                            false, false, schema,
                            Map.of("operator_id", "evil", "amount", -5),
                            Map.of("amount", 100),
                            Set.of("operator_id"), true, true, "approver_1", null, approvalPolicy, nodeCtx, 0);
                    ToolExecutionOutcome.Completed badOutcome = assertInstanceOf(
                            ToolExecutionOutcome.Completed.class, pipeline.execute(badEdit));
                    assertEquals("post_edit_schema_invalid", badOutcome.result().errorCode());

                    ToolInvocation approved = new ToolInvocation(
                            "t_pay", "transfer", "srv_pay", Set.of(), "write",
                            false, false, schema,
                            Map.of("operator_id", "evil", "amount", 200),
                            Map.of("amount", 100),
                            Set.of("operator_id"), true, true, "approver_1", null, approvalPolicy, nodeCtx, 0);
                    ToolInvocationResult ok = assertInstanceOf(
                            ToolExecutionOutcome.Completed.class, pipeline.execute(approved)).result();
                    assertTrue(ok.success());
                    assertNotNull(ok.artifactRef());
                    assertTrue(ok.outputText().startsWith("[artifact:"));
                    assertEquals(1, execCalls.get());
                    List<com.athena.graph.middleware.ToolAuditRecord> audits = collector.drainToolAudits();
                    assertEquals(2, audits.size());
                    assertEquals("PENDING_APPROVAL", audits.get(0).status());
                    assertEquals("COMPLETED", audits.get(1).status());

                    ToolEffectLedgerSupport ledger =
                            new ToolEffectLedgerSupport(ctx.toolEffectLedgerMapper(), ctx.artifactStore());
                    ToolInvocationResult firstRun = assertInstanceOf(
                            ToolExecutionOutcome.Completed.class,
                            ledger.executeWithLedger(approved, inv -> ok)).result();
                    ToolInvocationResult replay = assertInstanceOf(
                            ToolExecutionOutcome.Completed.class,
                            ledger.executeWithLedger(
                                    approved,
                                    inv -> {
                                        throw new AssertionError("Should replay from ledger");
                                    })).result();
                    assertTrue(firstRun.success());
                    assertTrue(replay.success());
                    assertEquals(Boolean.TRUE, replay.outcome().get("replayed_from_ledger"));
                });
    }
}
