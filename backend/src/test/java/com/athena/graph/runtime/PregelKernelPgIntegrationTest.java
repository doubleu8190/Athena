package com.athena.graph.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.graph.GraphPostgresTestSupport;
import com.athena.graph.GraphPostgresTestSupport.GraphTestContext.ThreadSeed;
import com.athena.graph.checkpoint.entity.CheckpointEntity;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.entity.InterruptTicketEntity;
import com.athena.graph.checkpoint.enums.CheckpointStatus;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.checkpoint.enums.GraphRunTriggerType;
import com.athena.graph.checkpoint.enums.InterruptTicketStatus;
import com.athena.graph.core.BarrierChannel;
import com.athena.graph.core.Command;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.EdgeRouter;
import com.athena.graph.core.EphemeralChannel;
import com.athena.graph.core.GraphConstants;
import com.athena.graph.core.GraphLeaseLostException;
import com.athena.graph.core.GraphRecursionLimitException;
import com.athena.graph.core.InterruptSignal;
import com.athena.graph.core.InterruptSpec;
import com.athena.graph.core.InterruptType;
import com.athena.graph.core.InvalidConcurrentUpdateException;
import com.athena.graph.core.JacksonJsonStateCodec;
import com.athena.graph.core.LastValueChannel;
import com.athena.graph.core.ReducerChannel;
import com.athena.graph.core.Send;
import com.athena.graph.core.SendBatch;
import com.athena.graph.core.StateCodecRegistry;
import com.athena.graph.core.StateUpcaster;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.dsl.StateGraphBuilder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class PregelKernelPgIntegrationTest {

    @Test
    void executesLinearGraphWithEphemeralClearAndBlobDeduplication() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "graph_linear",
                ctx -> {
                    ctx.seedUser("u1");
                    CompiledGraph graph =
                            new StateGraphBuilder()
                                    .channel(LastValueChannel.of("static_cfg", String.class, ""))
                                    .channel(ReducerChannel.appendList("trace", String.class))
                                    .channel(EphemeralChannel.single("transient", String.class))
                                    .addNode(
                                            "a",
                                            (s, c) ->
                                                    StateUpdate.of(
                                                            Map.of(
                                                                    "static_cfg", "v1",
                                                                    "trace", "a",
                                                                    "transient", "from_a")))
                                    .addNode(
                                            "b",
                                            (s, c) -> {
                                                assertEquals("from_a", s.get("transient"));
                                                return StateUpdate.of(Map.of("trace", "b"));
                                            })
                                    .addNode(
                                            "c",
                                            (s, c) -> {
                                                assertNull(s.get("transient"));
                                                return StateUpdate.of(Map.of("trace", "c"));
                                            })
                                    .addEdge("a", "b")
                                    .addEdge("b", "c")
                                    .addEdge("c", GraphConstants.END)
                                    .entryPoint("a")
                                    .compile("gv_linear_1");
                    ctx.seedGraphVersion(graph, "u1");
                    ThreadSeed seed = ctx.seedThreadAndBranch("u1", graph.graphVersionId());
                    GraphRunEntity run =
                            ctx.enqueueRun(
                                    seed.threadId(),
                                    seed.branchId(),
                                    graph.graphVersionId(),
                                    GraphRunTriggerType.USER_MESSAGE,
                                    null,
                                    Map.of(),
                                    3);
                    ctx.scheduler().pollAndDispatchOnce();
                    awaitStatus(ctx, run.getId(), GraphRunStatus.COMPLETED);

                    Integer staticBlobs =
                            ctx.jdbc()
                                    .queryForObject(
                                            "SELECT COUNT(*) FROM checkpoint_blobs "
                                                    + "WHERE thread_id = ? AND channel_name = 'static_cfg'",
                                            Integer.class,
                                            seed.threadId());
                    assertEquals(1, staticBlobs);

                    List<CheckpointEntity> ckpts =
                            ctx.checkpointMapper()
                                    .listByThreadAndNs(seed.threadId(), GraphConstants.ROOT_NAMESPACE);
                    assertEquals(3, ckpts.size());
                    assertEquals(
                            ckpts.get(0).getChannelVersions().get("static_cfg"),
                            ckpts.get(2).getChannelVersions().get("static_cfg"));
                    assertFalse(ckpts.get(2).getChannelVersions().containsKey("transient"));
                });
    }

    @Test
    void executesConditionalLoopAndEnforcesRecursionLimit() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "graph_loop",
                ctx -> {
                    ctx.seedUser("u1");
                    CompiledGraph loopGraph =
                            new StateGraphBuilder()
                                    .channel(LastValueChannel.of("count", Integer.class, 0))
                                    .addNode(
                                            "inc",
                                            (s, c) -> {
                                                int next = s.get("count", Integer.class) + 1;
                                                return StateUpdate.of(Map.of("count", next));
                                            })
                                    .addConditionalEdge(
                                            "inc",
                                            EdgeRouter.single(
                                                    s ->
                                                            s.get("count", Integer.class) >= 3
                                                                    ? GraphConstants.END
                                                                    : "inc"),
                                            Set.of("inc", GraphConstants.END))
                                    .entryPoint("inc")
                                    .recursionLimit(10)
                                    .compile("gv_loop_ok");
                    ctx.seedGraphVersion(loopGraph, "u1");
                    ThreadSeed s1 = ctx.seedThreadAndBranch("u1", loopGraph.graphVersionId());
                    GraphRunEntity r1 =
                            ctx.enqueueRun(
                                    s1.threadId(),
                                    s1.branchId(),
                                    loopGraph.graphVersionId(),
                                    GraphRunTriggerType.USER_MESSAGE,
                                    null,
                                    Map.of(),
                                    3);
                    GraphRunEntity claimed1 =
                            ctx.graphRunMapper().claimRunById(r1.getId(), "wrk_1", 30, 60);
                    ctx.scheduler().executeClaimedRun(claimed1);
                    assertEquals(
                            GraphRunStatus.COMPLETED,
                            ctx.graphRunMapper().selectById(r1.getId()).getStatus());
                    assertEquals(
                            3,
                            ctx.checkpointMapper()
                                    .listByThreadAndNs(s1.threadId(), "")
                                    .size());

                    CompiledGraph infiniteGraph =
                            new StateGraphBuilder()
                                    .channel(LastValueChannel.of("count", Integer.class, 0))
                                    .addNode("spin", (s, c) -> StateUpdate.of(Map.of("count", 1)))
                                    .addEdge("spin", "spin")
                                    .entryPoint("spin")
                                    .recursionLimit(3)
                                    .compile("gv_loop_limit");
                    ctx.seedGraphVersion(infiniteGraph, "u1");
                    ThreadSeed s2 = ctx.seedThreadAndBranch("u1", infiniteGraph.graphVersionId());
                    GraphRunEntity r2 =
                            ctx.enqueueRun(
                                    s2.threadId(),
                                    s2.branchId(),
                                    infiniteGraph.graphVersionId(),
                                    GraphRunTriggerType.USER_MESSAGE,
                                    null,
                                    Map.of(),
                                    3);
                    GraphRunEntity claimed2 =
                            ctx.graphRunMapper().claimRunById(r2.getId(), "wrk_1", 30, 60);
                    assertThrows(
                            GraphRecursionLimitException.class,
                            () -> {
                                ExecutionRuntimeContext rt =
                                        ExecutionRuntimeContexts.minimal(
                                                claimed2.getId(),
                                                claimed2.getThreadId(),
                                                claimed2.getBranchId(),
                                                "wrk_1",
                                                claimed2.getExecutionEpoch(),
                                                null,
                                                null,
                                                null);
                                ExecutionRuntimeScope.callWith(
                                        rt,
                                        () ->
                                                ctx.runner()
                                                        .execute(
                                                                infiniteGraph,
                                                                new RunTrigger.InitialInputTrigger(
                                                                        s2.threadId(),
                                                                        s2.branchId(),
                                                                        null,
                                                                        Map.of()),
                                                                ctx.checkpointer()));
                            });
                });
    }

    @Test
    void executesConcurrentSendBatchWithBarrierAndDetectsLastValueConflict() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "graph_send_barrier",
                ctx -> {
                    ctx.seedUser("u1");
                    AtomicInteger reducedCount = new AtomicInteger(0);
                    CompiledGraph fanOutGraph =
                            new StateGraphBuilder()
                                    .channel(ReducerChannel.appendList("items", String.class))
                                    .channel(BarrierChannel.of("gate", Set.of("w1", "w2", "w3")))
                                    .addNode(
                                            "dispatch",
                                            (s, c) ->
                                                    new SendBatch(
                                                            List.of(
                                                                    new Send("worker", Map.of("id", "w1")),
                                                                    new Send("worker", Map.of("id", "w2")),
                                                                    new Send("worker", Map.of("id", "w3"))),
                                                            Map.of()))
                                    .addNode(
                                            "worker",
                                            (s, c) -> {
                                                String id = String.valueOf(s.inputPayload().get("id"));
                                                return StateUpdate.of(
                                                        Map.of("items", id, "gate", id));
                                            })
                                    .addNode(
                                            "aggregate",
                                            (s, c) -> {
                                                @SuppressWarnings("unchecked")
                                                List<String> items = (List<String>) s.get("items");
                                                reducedCount.set(items.size());
                                                return StateUpdate.empty();
                                            },
                                            Set.of("gate"))
                                    .addConditionalEdge(
                                            "dispatch",
                                            s -> List.of(),
                                            Set.of("worker"))
                                    .entryPoint("dispatch")
                                    .compile("gv_fanout_1");
                    ctx.seedGraphVersion(fanOutGraph, "u1");
                    ThreadSeed s1 = ctx.seedThreadAndBranch("u1", fanOutGraph.graphVersionId());
                    GraphRunEntity r1 =
                            ctx.enqueueRun(
                                    s1.threadId(),
                                    s1.branchId(),
                                    fanOutGraph.graphVersionId(),
                                    GraphRunTriggerType.USER_MESSAGE,
                                    null,
                                    Map.of(),
                                    3);
                    GraphRunEntity claimed =
                            ctx.graphRunMapper().claimRunById(r1.getId(), "wrk_1", 30, 60);
                    ctx.scheduler().executeClaimedRun(claimed);
                    assertEquals(3, reducedCount.get());
                    assertEquals(
                            GraphRunStatus.COMPLETED,
                            ctx.graphRunMapper().selectById(r1.getId()).getStatus());

                    CompiledGraph conflictGraph =
                            new StateGraphBuilder()
                                    .channel(LastValueChannel.of("single", String.class, ""))
                                    .addNode(
                                            "dispatch",
                                            (s, c) ->
                                                    new SendBatch(
                                                            List.of(
                                                                    new Send("writer", Map.of("v", "x")),
                                                                    new Send("writer", Map.of("v", "y"))),
                                                            Map.of()))
                                    .addNode(
                                            "writer",
                                            (s, c) ->
                                                    StateUpdate.of(
                                                            Map.of("single", s.inputPayload().get("v"))))
                                    .addConditionalEdge(
                                            "dispatch",
                                            s -> List.of(),
                                            Set.of("writer"))
                                    .entryPoint("dispatch")
                                    .compile("gv_conflict_1");
                    ctx.seedGraphVersion(conflictGraph, "u1");
                    ThreadSeed s2 = ctx.seedThreadAndBranch("u1", conflictGraph.graphVersionId());
                    GraphRunEntity r2 =
                            ctx.enqueueRun(
                                    s2.threadId(),
                                    s2.branchId(),
                                    conflictGraph.graphVersionId(),
                                    GraphRunTriggerType.USER_MESSAGE,
                                    null,
                                    Map.of(),
                                    3);
                    GraphRunEntity claimed2 =
                            ctx.graphRunMapper().claimRunById(r2.getId(), "wrk_1", 30, 60);
                    assertThrows(
                            InvalidConcurrentUpdateException.class,
                            () -> {
                                ExecutionRuntimeContext rt =
                                        ExecutionRuntimeContexts.minimal(
                                                claimed2.getId(),
                                                claimed2.getThreadId(),
                                                claimed2.getBranchId(),
                                                "wrk_1",
                                                claimed2.getExecutionEpoch(),
                                                null,
                                                null,
                                                null);
                                ExecutionRuntimeScope.callWith(
                                        rt,
                                        () ->
                                                ctx.runner()
                                                        .execute(
                                                                conflictGraph,
                                                                new RunTrigger.InitialInputTrigger(
                                                                        s2.threadId(),
                                                                        s2.branchId(),
                                                                        null,
                                                                        Map.of()),
                                                                ctx.checkpointer()));
                            });
                });
    }

    @Test
    void supportsParentCommandHandoffAndNestedSubgraphNamespaces() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "graph_subgraph_ns",
                ctx -> {
                    ctx.seedUser("u1");
                    CompiledGraph leaf =
                            new StateGraphBuilder()
                                    .channel(LastValueChannel.of("out", String.class, ""))
                                    .addNode("do_leaf", (s, c) -> StateUpdate.of(Map.of("out", "leaf_done")))
                                    .addEdge("do_leaf", GraphConstants.END)
                                    .entryPoint("do_leaf")
                                    .compile("gv_leaf_1");

                    CompiledGraph mid =
                            new StateGraphBuilder()
                                    .channel(LastValueChannel.of("mid_out", String.class, ""))
                                    .addSubgraphNode(
                                            "nested",
                                            leaf,
                                            s -> Map.of(),
                                            (p, childState) -> Map.of("mid_out", childState.get("out")),
                                            Set.of(),
                                            CapabilityPolicy.defaults())
                                    .addEdge("nested", GraphConstants.END)
                                    .entryPoint("nested")
                                    .compile("gv_mid_1");

                    CompiledGraph handoffChild =
                            new StateGraphBuilder()
                                    .channel(LastValueChannel.of("note", String.class, ""))
                                    .addNode(
                                            "bounce",
                                            (s, c) ->
                                                    Command.gotoParent(
                                                            "recover", Map.of("status", "recovered_by_child")))
                                    .addEdge("bounce", GraphConstants.END)
                                    .entryPoint("bounce")
                                    .compile("gv_handoff_child");

                    AtomicBoolean recoverRan = new AtomicBoolean(false);
                    CompiledGraph root =
                            new StateGraphBuilder()
                                    .channel(LastValueChannel.of("status", String.class, ""))
                                    .channel(ReducerChannel.appendList("results", String.class))
                                    .addSubgraphNode(
                                            "dispatch",
                                            mid,
                                            s -> Map.of(),
                                            (p, c) -> Map.of("results", c.get("mid_out")),
                                            Set.of(),
                                            CapabilityPolicy.defaults())
                                    .addSubgraphNode(
                                            "handoff",
                                            handoffChild,
                                            s -> Map.of(),
                                            (p, c) -> Map.of(),
                                            Set.of(),
                                            CapabilityPolicy.defaults())
                                    .addNode(
                                            "recover",
                                            (s, c) -> {
                                                recoverRan.set("recovered_by_child".equals(s.get("status")));
                                                return StateUpdate.of(Map.of("results", "recovered"));
                                            })
                                    .addEdge("dispatch", "handoff")
                                    .addConditionalEdge(
                                            "handoff",
                                            s -> List.of(),
                                            Set.of("recover"))
                                    .addEdge("recover", GraphConstants.END)
                                    .entryPoint("dispatch")
                                    .compile("gv_root_ns");

                    ctx.seedGraphVersion(leaf, "u1");
                    ctx.seedGraphVersion(mid, "u1");
                    ctx.seedGraphVersion(handoffChild, "u1");
                    ctx.seedGraphVersion(root, "u1");
                    ThreadSeed seed = ctx.seedThreadAndBranch("u1", root.graphVersionId());
                    GraphRunEntity run =
                            ctx.enqueueRun(
                                    seed.threadId(),
                                    seed.branchId(),
                                    root.graphVersionId(),
                                    GraphRunTriggerType.USER_MESSAGE,
                                    null,
                                    Map.of(),
                                    3);
                    GraphRunEntity claimed =
                            ctx.graphRunMapper().claimRunById(run.getId(), "wrk_1", 30, 60);
                    ctx.scheduler().executeClaimedRun(claimed);

                    assertTrue(recoverRan.get());
                    List<String> namespaces =
                            ctx.jdbc()
                                    .queryForList(
                                            "SELECT DISTINCT checkpoint_ns FROM checkpoints "
                                                    + "WHERE thread_id = ? ORDER BY checkpoint_ns",
                                            String.class,
                                            seed.threadId());
                    assertTrue(namespaces.contains(""));
                    assertTrue(namespaces.stream().anyMatch(ns -> ns.startsWith("dispatch:")));
                    assertTrue(
                            namespaces.stream()
                                    .anyMatch(ns -> ns.startsWith("dispatch:") && ns.contains("|nested:")));
                    assertTrue(namespaces.stream().anyMatch(ns -> ns.startsWith("handoff:")));
                });
    }

    @Test
    void replaysOnlyUnfinishedTaskFromCheckpointWritesAndBlocksStaleEpoch() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "graph_replay_fence",
                ctx -> {
                    ctx.seedUser("u1");
                    AtomicInteger t1Calls = new AtomicInteger(0);
                    AtomicInteger t2Calls = new AtomicInteger(0);
                    AtomicInteger t3Calls = new AtomicInteger(0);
                    AtomicBoolean failT3Once = new AtomicBoolean(true);

                    java.util.concurrent.CountDownLatch siblingsCompleted =
                            new java.util.concurrent.CountDownLatch(2);
                    CompiledGraph graph =
                            new StateGraphBuilder()
                                    .channel(ReducerChannel.appendList("done", String.class))
                                    .addNode(
                                            "fanout",
                                            (s, c) ->
                                                    new SendBatch(
                                                            List.of(
                                                                    new Send("t1", Map.of()),
                                                                    new Send("t2", Map.of()),
                                                                    new Send("t3", Map.of())),
                                                            Map.of()))
                                    .addNode(
                                            "t1",
                                            (s, c) -> {
                                                t1Calls.incrementAndGet();
                                                siblingsCompleted.countDown();
                                                return StateUpdate.of(Map.of("done", "t1"));
                                            })
                                    .addNode(
                                            "t2",
                                            (s, c) -> {
                                                t2Calls.incrementAndGet();
                                                siblingsCompleted.countDown();
                                                return StateUpdate.of(Map.of("done", "t2"));
                                            })
                                    .addNode(
                                            "t3",
                                            (s, c) -> {
                                                int n = t3Calls.incrementAndGet();
                                                if (failT3Once.compareAndSet(true, false)) {
                                                    try {
                                                        siblingsCompleted.await();
                                                        // 等待 t1/t2 完成增量落盘后模拟 t3 崩溃
                                                        Thread.sleep(150L);
                                                    } catch (InterruptedException e) {
                                                        Thread.currentThread().interrupt();
                                                    }
                                                    throw new RuntimeException("simulated worker crash on t3");
                                                }
                                                return StateUpdate.of(Map.of("done", "t3_" + n));
                                            })
                                    .addConditionalEdge(
                                            "fanout",
                                            s -> List.of(),
                                            Set.of("t1", "t2", "t3"))
                                    .entryPoint("fanout")
                                    .compile("gv_replay_1");

                    ctx.seedGraphVersion(graph, "u1");
                    ThreadSeed seed = ctx.seedThreadAndBranch("u1", graph.graphVersionId());
                    GraphRunEntity run =
                            ctx.enqueueRun(
                                    seed.threadId(),
                                    seed.branchId(),
                                    graph.graphVersionId(),
                                    GraphRunTriggerType.USER_MESSAGE,
                                    null,
                                    Map.of(),
                                    3);

                    GraphRunEntity attempt1 =
                            ctx.graphRunMapper().claimRunById(run.getId(), "wrk_old", 30, 60);
                    ctx.scheduler().executeClaimedRun(attempt1);
                    assertEquals(1, t1Calls.get());
                    assertEquals(1, t2Calls.get());
                    assertEquals(1, t3Calls.get());

                    ctx.jdbc()
                            .update(
                                    "UPDATE graph_runs SET status = 'QUEUED', worker_id = NULL,"
                                            + " lease_expires_at = NULL WHERE id = ?",
                                    run.getId());
                    GraphRunEntity attempt2 =
                            ctx.graphRunMapper().claimRunById(run.getId(), "wrk_new", 30, 60);
                    assertEquals(2L, attempt2.getExecutionEpoch());
                    ctx.scheduler().executeClaimedRun(attempt2);

                    assertEquals(1, t1Calls.get());
                    assertEquals(1, t2Calls.get());
                    assertEquals(2, t3Calls.get());
                    assertEquals(
                            GraphRunStatus.COMPLETED,
                            ctx.graphRunMapper().selectById(run.getId()).getStatus());

                    ExecutionRuntimeContext staleCtx =
                            ExecutionRuntimeContexts.minimal(
                                    run.getId(), seed.threadId(), seed.branchId(), "wrk_old", 1L, null, null, null);
                    assertThrows(
                            GraphLeaseLostException.class,
                            () ->
                                    ExecutionRuntimeScope.runWith(
                                            staleCtx,
                                            () ->
                                                    ctx.checkpointer()
                                                            .appendWrites(
                                                                    List.of(
                                                                            new com.athena.graph.checkpoint.model.TaskWriteRecord(
                                                                                    seed.threadId(),
                                                                                    "",
                                                                                    "ckpt_stale",
                                                                                    run.getId(),
                                                                                    99,
                                                                                    "task_stale",
                                                                                    0,
                                                                                    com.athena.graph.checkpoint.enums.CheckpointWriteKind.TASK_COMPLETED,
                                                                                    "__task__",
                                                                                    Map.of("ok", false),
                                                                                    "")))));
                });
    }

    @Test
    void bubblesNestedSubgraphInterruptAndResumesWithoutRerunningSibling() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "graph_interrupt_resume",
                ctx -> {
                    ctx.seedUser("u1");
                    AtomicInteger siblingCalls = new AtomicInteger(0);
                    CompiledGraph child =
                            new StateGraphBuilder()
                                    .channel(LastValueChannel.of("decision", String.class, ""))
                                    .addNode(
                                            "ask_approval",
                                            (s, c) -> {
                                                Object resumed = c.resumePayloadFor("tkt_nested_1");
                                                if (resumed == null) {
                                                    return InterruptSignal.of(
                                                            new InterruptSpec(
                                                                    "tkt_nested_1",
                                                                    InterruptType.TOOL_APPROVAL,
                                                                    Map.of("amount", 1000),
                                                                    Map.of("amount", "number"),
                                                                    Map.of("actor_ids", List.of("approver_1"))),
                                                            Map.of());
                                                }
                                                return StateUpdate.of(
                                                        Map.of("decision", String.valueOf(resumed)));
                                            })
                                    .addEdge("ask_approval", GraphConstants.END)
                                    .entryPoint("ask_approval")
                                    .compile("gv_int_child");

                    CompiledGraph root =
                            new StateGraphBuilder()
                                    .channel(ReducerChannel.appendList("log", String.class))
                                    .addNode(
                                            "fanout",
                                            (s, c) ->
                                                    new SendBatch(
                                                            List.of(
                                                                    new Send("sibling", Map.of()),
                                                                    new Send("approval_sub", Map.of())),
                                                            Map.of()))
                                    .addNode(
                                            "sibling",
                                            (s, c) -> {
                                                siblingCalls.incrementAndGet();
                                                return StateUpdate.of(Map.of("log", "sibling_ok"));
                                            })
                                    .addSubgraphNode(
                                            "approval_sub",
                                            child,
                                            s -> Map.of(),
                                            (p, childState) ->
                                                    Map.of("log", "sub_" + childState.get("decision")),
                                            Set.of(),
                                            CapabilityPolicy.defaults())
                                    .addConditionalEdge(
                                            "fanout",
                                            s -> List.of(),
                                            Set.of("sibling", "approval_sub"))
                                    .entryPoint("fanout")
                                    .compile("gv_int_root");

                    ctx.seedGraphVersion(child, "u1");
                    ctx.seedGraphVersion(root, "u1");
                    ThreadSeed seed = ctx.seedThreadAndBranch("u1", root.graphVersionId());
                    GraphRunEntity run1 =
                            ctx.enqueueRun(
                                    seed.threadId(),
                                    seed.branchId(),
                                    root.graphVersionId(),
                                    GraphRunTriggerType.USER_MESSAGE,
                                    null,
                                    Map.of(),
                                    3);
                    GraphRunEntity claimed1 =
                            ctx.graphRunMapper().claimRunById(run1.getId(), "wrk_1", 30, 60);
                    ctx.scheduler().executeClaimedRun(claimed1);

                    GraphRunEntity afterPause = ctx.graphRunMapper().selectById(run1.getId());
                    assertEquals(GraphRunStatus.WAITING_FOR_INTERACTION, afterPause.getStatus());
                    assertEquals(1, siblingCalls.get());

                    List<InterruptTicketEntity> tickets =
                            ctx.interruptTicketMapper().selectPendingByRunId(run1.getId());
                    assertEquals(1, tickets.size());
                    InterruptTicketEntity ticket = tickets.getFirst();
                    assertEquals(InterruptTicketStatus.PENDING, ticket.getStatus());
                    assertTrue(ticket.getCheckpointNs().startsWith("approval_sub:"));

                    CheckpointEntity rootInterrupted =
                            ctx.checkpointMapper().selectLatestByRunAndNs(run1.getId(), "");
                    assertEquals(CheckpointStatus.INTERRUPTED, rootInterrupted.getStatus());

                    int resumed =
                            ctx.graphRunMapper()
                                    .resumeWaitingRun(
                                            run1.getId(),
                                            Map.of(
                                                    "resume_payloads",
                                                    Map.of("tkt_nested_1", "APPROVED"),
                                                    "interrupt_namespaces",
                                                    Map.of("tkt_nested_1", ticket.getCheckpointNs())),
                                            java.time.Instant.now());
                    assertEquals(1, resumed);

                    GraphRunEntity claimed2 =
                            ctx.graphRunMapper().claimRunById(run1.getId(), "wrk_2", 30, 60);
                    assertEquals(2L, claimed2.getExecutionEpoch());
                    ctx.scheduler().executeClaimedRun(claimed2);

                    GraphRunEntity completed = ctx.graphRunMapper().selectById(run1.getId());
                    assertEquals(GraphRunStatus.COMPLETED, completed.getStatus());
                    assertEquals(1, siblingCalls.get());

                    com.athena.graph.checkpoint.model.LoadedCheckpoint finalCkpt =
                            ctx.checkpointer()
                                    .loadCheckpoint(
                                            root,
                                            seed.threadId(),
                                            "",
                                            completed.getHeadCheckpointId())
                                    .orElseThrow();
                    @SuppressWarnings("unchecked")
                    List<String> logValues = (List<String>) finalCkpt.channelValues().get("log");
                    assertEquals(2, logValues.size());
                    assertTrue(logValues.contains("sibling_ok"));
                    assertTrue(logValues.contains("sub_APPROVED"));
                });
    }

    @Test
    void upcastsHistoricalStateSchemaForward() {
        StateCodecRegistry registry = new StateCodecRegistry();
        String codecId = JacksonJsonStateCodec.defaultCodecId(Map.class);
        registry.registerCodec(JacksonJsonStateCodec.forClass(Map.class, 2));
        registry.registerUpcaster(
                new StateUpcaster() {
                    @Override
                    public String codecId() {
                        return codecId;
                    }

                    @Override
                    public int sourceSchemaVersion() {
                        return 1;
                    }

                    @Override
                    public int targetSchemaVersion() {
                        return 2;
                    }

                    @Override
                    public byte[] upcast(byte[] rawBytes) {
                        String oldJson = new String(rawBytes, StandardCharsets.UTF_8);
                        return oldJson
                                .replace("\"old_key\"", "\"new_key\"")
                                .getBytes(StandardCharsets.UTF_8);
                    }
                });

        @SuppressWarnings("unchecked")
        LastValueChannel<Map> channel = new LastValueChannel<>("payload", 2, Map.class, codecId, Map.of());
        byte[] v1Bytes = "{\"old_key\":\"hello\"}".getBytes(StandardCharsets.UTF_8);
        Map<?, ?> decoded = registry.decode(codecId, 1, v1Bytes, channel);
        assertEquals("hello", decoded.get("new_key"));
        assertNotNull(decoded);
    }

    private void awaitStatus(
            GraphPostgresTestSupport.GraphTestContext ctx, String runId, GraphRunStatus expected)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000L;
        while (System.currentTimeMillis() < deadline) {
            GraphRunEntity current = ctx.graphRunMapper().selectById(runId);
            if (current != null && current.getStatus() == expected) {
                return;
            }
            Thread.sleep(50L);
        }
        GraphRunEntity last = ctx.graphRunMapper().selectById(runId);
        assertEquals(expected, last == null ? null : last.getStatus());
    }
}
