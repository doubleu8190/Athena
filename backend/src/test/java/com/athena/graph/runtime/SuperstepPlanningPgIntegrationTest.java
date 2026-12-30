package com.athena.graph.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.graph.GraphPostgresTestSupport;
import com.athena.graph.GraphPostgresTestSupport.GraphTestContext;
import com.athena.graph.GraphPostgresTestSupport.GraphTestContext.ThreadSeed;
import com.athena.graph.checkpoint.entity.CheckpointEntity;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.enums.CheckpointStatus;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.checkpoint.enums.GraphRunTriggerType;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.GraphConstants;
import com.athena.graph.core.InterruptSignal;
import com.athena.graph.core.InterruptSpec;
import com.athena.graph.core.InterruptType;
import com.athena.graph.core.LastValueChannel;
import com.athena.graph.core.ReducerChannel;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.dsl.StateGraphBuilder;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class SuperstepPlanningPgIntegrationTest {

    @Test
    void planContinuationRejectsNullParent() {
        CompiledGraph graph =
                new StateGraphBuilder()
                        .channel(LastValueChannel.of("val", String.class, ""))
                        .addNode("entry", (s, c) -> StateUpdate.of(Map.of("val", "ok")))
                        .addEdge("entry", GraphConstants.END)
                        .entryPoint("entry")
                        .compile("gv_plan_null_parent");

        assertThrows(
                NullPointerException.class,
                () ->
                        SuperstepPlanner.planContinuation(
                                new SuperstepPlanner.PlanContext(
                                        graph, "thr_null_parent", GraphConstants.ROOT_NAMESPACE, 0),
                                null));
    }

    @Test
    void initialTurnPassesEntryInputOnlyToEntryTask() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "graph_plan_initial",
                ctx -> {
                    ctx.seedUser("u1");
                    List<Map<String, Object>> entryInputs = new ArrayList<>();
                    List<Map<String, Object>> nextInputs = new ArrayList<>();
                    CompiledGraph graph =
                            new StateGraphBuilder()
                                    .channel(LastValueChannel.of("msg", String.class, ""))
                                    .addNode(
                                            "entry",
                                            (s, c) -> {
                                                entryInputs.add(s.inputPayload());
                                                return StateUpdate.of(
                                                        Map.of("msg", String.valueOf(s.inputPayload().get("text"))));
                                            })
                                    .addNode(
                                            "next",
                                            (s, c) -> {
                                                nextInputs.add(s.inputPayload());
                                                return StateUpdate.of(Map.of("msg", s.get("msg") + ":done"));
                                            })
                                    .addEdge("entry", "next")
                                    .addEdge("next", GraphConstants.END)
                                    .entryPoint("entry")
                                    .compile("gv_plan_initial_1");
                    ctx.seedGraphVersion(graph, "u1");
                    ThreadSeed seed = ctx.seedThreadAndBranch("u1", graph.graphVersionId());

                    GraphRunEntity claimed = claimNewRun(
                            ctx, seed, graph.graphVersionId(), GraphRunTriggerType.USER_MESSAGE, null, Map.of("text", "hi"));
                    RunExecutionResult res = executeWithContext(
                            ctx,
                            claimed,
                            graph,
                            new RunTrigger.InitialInputTrigger(
                                    seed.threadId(), seed.branchId(), null, Map.of("text", "hi")));

                    assertEquals(GraphRunStatus.COMPLETED, res.status());
                    assertEquals("hi:done", res.finalState().get("msg"));
                    assertEquals(1, entryInputs.size());
                    assertEquals(Map.of("text", "hi"), entryInputs.get(0));
                    assertEquals(1, nextInputs.size());
                    assertTrue(nextInputs.get(0).isEmpty());
                });
    }

    @Test
    void newTurnOnSameThreadReplansEntryWithNewInput() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "graph_plan_new_turn",
                ctx -> {
                    ctx.seedUser("u1");
                    List<Map<String, Object>> entryInputs = new ArrayList<>();
                    CompiledGraph graph =
                            new StateGraphBuilder()
                                    .channel(ReducerChannel.appendList("history", String.class))
                                    .addNode(
                                            "entry",
                                            (s, c) -> {
                                                entryInputs.add(s.inputPayload());
                                                return StateUpdate.of(
                                                        Map.of("history", String.valueOf(s.inputPayload().get("turn"))));
                                            })
                                    .addEdge("entry", GraphConstants.END)
                                    .entryPoint("entry")
                                    .compile("gv_plan_new_turn_1");
                    ctx.seedGraphVersion(graph, "u1");
                    ThreadSeed seed = ctx.seedThreadAndBranch("u1", graph.graphVersionId());

                    GraphRunEntity run1 = claimNewRun(
                            ctx, seed, graph.graphVersionId(), GraphRunTriggerType.USER_MESSAGE, null, Map.of("turn", "t1"));
                    RunExecutionResult res1 = executeWithContext(
                            ctx,
                            run1,
                            graph,
                            new RunTrigger.InitialInputTrigger(
                                    seed.threadId(), seed.branchId(), null, Map.of("turn", "t1")));
                    assertEquals(GraphRunStatus.COMPLETED, res1.status());

                    GraphRunEntity run2 = claimNewRun(
                            ctx,
                            seed,
                            graph.graphVersionId(),
                            GraphRunTriggerType.USER_MESSAGE,
                            res1.headCheckpointId(),
                            Map.of("turn", "t2"));
                    RunExecutionResult res2 = executeWithContext(
                            ctx,
                            run2,
                            graph,
                            new RunTrigger.InitialInputTrigger(
                                    seed.threadId(), seed.branchId(), res1.headCheckpointId(), Map.of("turn", "t2")));
                    assertEquals(GraphRunStatus.COMPLETED, res2.status());
                    assertEquals(List.of("t1", "t2"), res2.finalState().get("history"));
                    assertEquals(List.of(Map.of("turn", "t1"), Map.of("turn", "t2")), entryInputs);
                });
    }

    @Test
    void resumeFromInterruptDoesNotReplanEntry() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "graph_plan_resume",
                ctx -> {
                    ctx.seedUser("u1");
                    AtomicInteger entryCalls = new AtomicInteger();
                    AtomicInteger gateCalls = new AtomicInteger();
                    CompiledGraph graph =
                            new StateGraphBuilder()
                                    .channel(LastValueChannel.of("answer", String.class, ""))
                                    .addNode(
                                            "entry",
                                            (s, c) -> {
                                                entryCalls.incrementAndGet();
                                                return StateUpdate.empty();
                                            })
                                    .addNode(
                                            "gate",
                                            (s, c) -> {
                                                gateCalls.incrementAndGet();
                                                Object resumed = c.resumePayloads().get("ticket_key");
                                                if (resumed == null) {
                                                    return InterruptSignal.of(
                                                            new InterruptSpec(
                                                                    "ticket_key",
                                                                    InterruptType.TOOL_APPROVAL,
                                                                    Map.of("prompt", "confirm"),
                                                                    Map.of()),
                                                            Map.of());
                                                }
                                                return StateUpdate.of(Map.of("answer", String.valueOf(resumed)));
                                            })
                                    .addEdge("entry", "gate")
                                    .addEdge("gate", GraphConstants.END)
                                    .entryPoint("entry")
                                    .compile("gv_plan_resume_1");
                    ctx.seedGraphVersion(graph, "u1");
                    ThreadSeed seed = ctx.seedThreadAndBranch("u1", graph.graphVersionId());

                    GraphRunEntity run1 = claimNewRun(
                            ctx, seed, graph.graphVersionId(), GraphRunTriggerType.USER_MESSAGE, null, Map.of("q", "go"));
                    RunExecutionResult interrupted = executeWithContext(
                            ctx,
                            run1,
                            graph,
                            new RunTrigger.InitialInputTrigger(
                                    seed.threadId(), seed.branchId(), null, Map.of("q", "go")));
                    assertEquals(GraphRunStatus.WAITING_FOR_INTERACTION, interrupted.status());
                    assertEquals(1, entryCalls.get());
                    assertEquals(1, gateCalls.get());

                    ctx.jdbc().update(
                            "UPDATE graph_runs SET status = ? WHERE id = ?",
                            GraphRunStatus.QUEUED.name(),
                            run1.getId());
                    GraphRunEntity claimedResume =
                            ctx.graphRunMapper().claimRunById(run1.getId(), "wrk_plan_test", 60);
                    RunExecutionResult resumed = executeWithContext(
                            ctx,
                            claimedResume,
                            graph,
                            new RunTrigger.ResumeInterruptTrigger(
                                    seed.threadId(),
                                    seed.branchId(),
                                    interrupted.headCheckpointId(),
                                    Map.of("ticket_key", "approved"),
                                    Map.of()));
                    assertEquals(GraphRunStatus.COMPLETED, resumed.status());
                    assertEquals("approved", resumed.finalState().get("answer"));
                    assertEquals(1, entryCalls.get());
                    assertEquals(2, gateCalls.get());
                });
    }

    @Test
    void forkReplayWithPendingFrontierContinuesInsteadOfReentering() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "graph_plan_fork_cont",
                ctx -> {
                    ctx.seedUser("u1");
                    List<String> executed = new ArrayList<>();
                    CompiledGraph graph =
                            new StateGraphBuilder()
                                    .channel(LastValueChannel.of("val", String.class, ""))
                                    .addNode(
                                            "a",
                                            (s, c) -> {
                                                executed.add("a");
                                                return StateUpdate.of(Map.of("val", "from_a"));
                                            })
                                    .addNode(
                                            "b",
                                            (s, c) -> {
                                                executed.add("b");
                                                return StateUpdate.of(Map.of("val", s.get("val") + "+b"));
                                            })
                                    .addEdge("a", "b")
                                    .addEdge("b", GraphConstants.END)
                                    .entryPoint("a")
                                    .compile("gv_plan_fork_cont_1");
                    ctx.seedGraphVersion(graph, "u1");
                    ThreadSeed seed = ctx.seedThreadAndBranch("u1", graph.graphVersionId());

                    GraphRunEntity run1 = claimNewRun(
                            ctx, seed, graph.graphVersionId(), GraphRunTriggerType.USER_MESSAGE, null, Map.of());
                    RunExecutionResult res1 = executeWithContext(
                            ctx,
                            run1,
                            graph,
                            new RunTrigger.InitialInputTrigger(seed.threadId(), seed.branchId(), null, Map.of()));
                    assertEquals(GraphRunStatus.COMPLETED, res1.status());

                    List<CheckpointEntity> ckpts =
                            ctx.checkpointMapper().listByThreadAndNs(seed.threadId(), GraphConstants.ROOT_NAMESPACE);
                    CheckpointEntity afterA =
                            ckpts.stream()
                                    .filter(c -> c.getSuperstep() == 0 && c.getStatus() == CheckpointStatus.COMMITTED)
                                    .findFirst()
                                    .orElseThrow();
                    executed.clear();

                    GraphRunEntity forkRun = claimNewRun(
                            ctx,
                            seed,
                            graph.graphVersionId(),
                            GraphRunTriggerType.FORK_RETRY,
                            afterA.getCheckpointId(),
                            Map.of("val", "patched"));
                    RunExecutionResult forkRes = executeWithContext(
                            ctx,
                            forkRun,
                            graph,
                            new RunTrigger.ForkReplayTrigger(
                                    seed.threadId(),
                                    seed.branchId(),
                                    afterA.getCheckpointId(),
                                    Map.of("val", "patched")));
                    assertEquals(GraphRunStatus.COMPLETED, forkRes.status());
                    assertEquals(List.of("b"), executed);
                    assertEquals("patched+b", forkRes.finalState().get("val"));
                });
    }

    @Test
    void forkReplayWithEmptyFrontierFallsBackToEntryWithStatePatch() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "graph_plan_fork_fallback",
                ctx -> {
                    ctx.seedUser("u1");
                    List<Map<String, Object>> entryInputs = new ArrayList<>();
                    CompiledGraph graph =
                            new StateGraphBuilder()
                                    .channel(LastValueChannel.of("val", String.class, ""))
                                    .addNode(
                                            "entry",
                                            (s, c) -> {
                                                entryInputs.add(s.inputPayload());
                                                return StateUpdate.of(Map.of("val", s.get("val") + "+entry"));
                                            })
                                    .addEdge("entry", GraphConstants.END)
                                    .entryPoint("entry")
                                    .compile("gv_plan_fork_fallback_1");
                    ctx.seedGraphVersion(graph, "u1");
                    ThreadSeed seed = ctx.seedThreadAndBranch("u1", graph.graphVersionId());

                    GraphRunEntity run1 = claimNewRun(
                            ctx, seed, graph.graphVersionId(), GraphRunTriggerType.USER_MESSAGE, null, Map.of());
                    RunExecutionResult res1 = executeWithContext(
                            ctx,
                            run1,
                            graph,
                            new RunTrigger.InitialInputTrigger(seed.threadId(), seed.branchId(), null, Map.of()));
                    assertEquals(GraphRunStatus.COMPLETED, res1.status());
                    entryInputs.clear();

                    Map<String, Object> patch = Map.of("val", "patched");
                    GraphRunEntity forkRun = claimNewRun(
                            ctx,
                            seed,
                            graph.graphVersionId(),
                            GraphRunTriggerType.FORK_RETRY,
                            res1.headCheckpointId(),
                            patch);
                    RunExecutionResult forkRes = executeWithContext(
                            ctx,
                            forkRun,
                            graph,
                            new RunTrigger.ForkReplayTrigger(
                                    seed.threadId(), seed.branchId(), res1.headCheckpointId(), patch));
                    assertEquals(GraphRunStatus.COMPLETED, forkRes.status());
                    assertEquals("patched+entry", forkRes.finalState().get("val"));
                    assertEquals(List.of(patch), entryInputs);
                });
    }

    @Test
    void forkReplayWithoutParentAppliesPatchToChannelsWithEmptyEntryInput() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "graph_plan_fork_no_parent",
                ctx -> {
                    ctx.seedUser("u1");
                    List<Map<String, Object>> entryInputs = new ArrayList<>();
                    CompiledGraph graph =
                            new StateGraphBuilder()
                                    .channel(LastValueChannel.of("val", String.class, "default"))
                                    .addNode(
                                            "entry",
                                            (s, c) -> {
                                                entryInputs.add(s.inputPayload());
                                                return StateUpdate.of(Map.of("val", s.get("val") + "+ran"));
                                            })
                                    .addEdge("entry", GraphConstants.END)
                                    .entryPoint("entry")
                                    .compile("gv_plan_fork_no_parent_1");
                    ctx.seedGraphVersion(graph, "u1");
                    ThreadSeed seed = ctx.seedThreadAndBranch("u1", graph.graphVersionId());

                    Map<String, Object> patch = Map.of("val", "from_patch");
                    GraphRunEntity forkRun = claimNewRun(
                            ctx, seed, graph.graphVersionId(), GraphRunTriggerType.FORK_RETRY, null, patch);
                    RunExecutionResult forkRes = executeWithContext(
                            ctx,
                            forkRun,
                            graph,
                            new RunTrigger.ForkReplayTrigger(seed.threadId(), seed.branchId(), null, patch));

                    assertEquals(GraphRunStatus.COMPLETED, forkRes.status());
                    assertEquals("from_patch+ran", forkRes.finalState().get("val"));
                    assertEquals(1, entryInputs.size());
                    assertTrue(entryInputs.get(0).isEmpty());
                    assertFalse(forkRes.headCheckpointId().isBlank());
                    assertNotNull(forkRes.headCheckpointId());
                });
    }

    private GraphRunEntity claimNewRun(
            GraphTestContext ctx,
            ThreadSeed seed,
            String graphVersionId,
            GraphRunTriggerType triggerType,
            String startCheckpointId,
            Map<String, Object> payload) {
        GraphRunEntity run = ctx.enqueueRun(
                seed.threadId(),
                seed.branchId(),
                graphVersionId,
                triggerType,
                startCheckpointId,
                payload,
                3);
        return ctx.graphRunMapper().claimRunById(run.getId(), "wrk_plan_test", 60);
    }

    private RunExecutionResult executeWithContext(
            GraphTestContext ctx,
            GraphRunEntity claimed,
            CompiledGraph graph,
            RunTrigger trigger) throws Exception {
        ExecutionRuntimeContext rtCtx = ExecutionRuntimeContexts.minimal(
                claimed.getId(),
                claimed.getThreadId(),
                claimed.getBranchId(),
                "wrk_plan_test",
                claimed.getExecutionEpoch(),
                new CancellationToken(claimed.getId(), "wrk_plan_test", claimed.getExecutionEpoch()),
                GraphStreamSink.NOOP);
        RunExecutionResult result = ExecutionRuntimeScope.callWith(
                rtCtx, () -> ctx.runner().execute(graph, trigger, ctx.checkpointer()));
        ctx.jdbc().update(
                "UPDATE graph_runs SET status = ?, head_checkpoint_id = ? WHERE id = ?",
                result.status().name(),
                result.headCheckpointId(),
                claimed.getId());
        return result;
    }
}
