package com.athena.run.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.config.properties.GraphWorkerProperties;
import com.athena.graph.GraphPostgresTestSupport;
import com.athena.graph.GraphPostgresTestSupport.GraphTestContext.ThreadSeed;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.checkpoint.enums.GraphRunTriggerType;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.GraphConstants;
import com.athena.graph.core.LastValueChannel;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.dsl.StateGraphBuilder;
import com.athena.graph.runtime.ExecutionRuntimeContext;
import com.athena.graph.runtime.ExecutionRuntimeScope;
import com.athena.run.worker.RunExecutionOptions;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class GraphRunSchedulerPgIntegrationTest {

    @Test
    void claimsRunRequeuesExpiredLeaseAndFailsAfterMaxAttempts() throws Exception {
        GraphWorkerProperties props =
                new GraphWorkerProperties(false, 2, 10, 1, 100L, 1, 5, 1000L);
        GraphPostgresTestSupport.withIsolatedSchema(
                "graph_scheduler",
                props,
                ctx -> {
                    ctx.seedUser("u1");
                    CompiledGraph graph =
                            new StateGraphBuilder()
                                    .channel(LastValueChannel.of("msg", String.class, ""))
                                    .addNode("step", (s, c) -> StateUpdate.of(Map.of("msg", "ok")))
                                    .addEdge("step", GraphConstants.END)
                                    .entryPoint("step")
                                    .compile("gv_sched_1");
                    ctx.seedGraphVersion(graph, "u1");

                    ThreadSeed s1 = ctx.seedThreadAndBranch("u1", graph.graphVersionId());
                    GraphRunEntity r1 =
                            ctx.enqueueRun(
                                    s1.threadId(),
                                    s1.branchId(),
                                    graph.graphVersionId(),
                                    GraphRunTriggerType.USER_MESSAGE,
                                    null,
                                    Map.of(),
                                    2);

                    GraphRunEntity claimed1 =
                            ctx.graphRunMapper().claimRunById(r1.getId(), "dead_wrk", 10);
                    assertEquals(1L, claimed1.getExecutionEpoch());
                    ctx.jdbc()
                            .update(
                                    "UPDATE graph_runs SET lease_expires_at = clock_timestamp() - interval '1 second'"
                                            + " WHERE id = ?",
                                    r1.getId());

                    ctx.scheduler().reclaimExpiredLeases();
                    GraphRunEntity afterRequeue = ctx.graphRunMapper().selectById(r1.getId());
                    assertEquals(GraphRunStatus.QUEUED, afterRequeue.getStatus());

                    assertTrue(ctx.scheduler().pollAndDispatchOnce());
                    long deadline = System.currentTimeMillis() + 5000L;
                    while (System.currentTimeMillis() < deadline) {
                        if (ctx.graphRunMapper().selectById(r1.getId()).getStatus()
                                == GraphRunStatus.COMPLETED) {
                            break;
                        }
                        Thread.sleep(50L);
                    }
                    assertEquals(
                            GraphRunStatus.COMPLETED,
                            ctx.graphRunMapper().selectById(r1.getId()).getStatus());

                    ThreadSeed s2 = ctx.seedThreadAndBranch("u1", graph.graphVersionId());
                    GraphRunEntity r2 =
                            ctx.enqueueRun(
                                    s2.threadId(),
                                    s2.branchId(),
                                    graph.graphVersionId(),
                                    GraphRunTriggerType.USER_MESSAGE,
                                    null,
                                    Map.of(),
                                    1);
                    ctx.graphRunMapper().claimRunById(r2.getId(), "dead_wrk_2", 10);
                    ctx.jdbc()
                            .update(
                                    "UPDATE graph_runs SET lease_expires_at = clock_timestamp() - interval '1 second'"
                                            + " WHERE id = ?",
                                    r2.getId());

                    ctx.scheduler().reclaimExpiredLeases();
                    GraphRunEntity failed = ctx.graphRunMapper().selectById(r2.getId());
                    assertEquals(GraphRunStatus.FAILED, failed.getStatus());
                    assertEquals("lease_attempts_exhausted", failed.getErrorCode());
                });
    }

    @Test
    void executeClaimedRunPassesDispatchOptionsSessionIdAndNodeExtensions() throws Exception {
        GraphWorkerProperties props =
                new GraphWorkerProperties(false, 2, 10, 1, 100L, 1, 5, 1000L);
        GraphPostgresTestSupport.withIsolatedSchema(
                "graph_sched_opts",
                props,
                ctx -> {
                    ctx.seedUser("u1");
                    String sessionId = "ses_sched_opts_1";
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO sessions (id, owner_id, title, origin, created_at, updated_at)"
                                            + " VALUES (?, 'u1', 'sched opts test', 'user', now(), now())",
                                    sessionId);

                    AtomicReference<String> observedSessionId = new AtomicReference<>();
                    AtomicReference<String> observedWorkerId = new AtomicReference<>();
                    AtomicReference<Long> observedEpoch = new AtomicReference<>();
                    AtomicReference<String> observedExtension = new AtomicReference<>();

                    CompiledGraph graph =
                            new StateGraphBuilder()
                                    .channel(LastValueChannel.of("msg", String.class, ""))
                                    .addNode(
                                            "inspect",
                                            (s, c) -> {
                                                ExecutionRuntimeContext rt =
                                                        ExecutionRuntimeScope.requireCurrent();
                                                observedSessionId.set(rt.identity().sessionId());
                                                observedWorkerId.set(rt.identity().workerId());
                                                observedEpoch.set(rt.identity().executionEpoch());
                                                observedExtension.set(
                                                        (String) rt.nodeExtensions()
                                                                .get(String.class));
                                                return StateUpdate.of(Map.of("msg", "inspected"));
                                            })
                                    .addEdge("inspect", GraphConstants.END)
                                    .entryPoint("inspect")
                                    .compile("gv_sched_opts_1");
                    ctx.seedGraphVersion(graph, "u1");

                    AtomicReference<RunDispatchOptions> observedDispatch = new AtomicReference<>();
                    var runtimeFactory =
                            new com.athena.run.graph.AthenaGraphRunRuntimeFactory(
                                    null,
                                    null,
                                    null,
                                    null,
                                    ctx.artifactStore(),
                                    ctx.toolEffectLedgerMapper(),
                                    null,
                                    com.athena.config.properties.RunWorkerProperties.defaults(),
                                    null,
                                    ctx.graphVersionResolver(),
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    ctx.graphVersionMapper(),
                                    ctx.graphDefinitionMapper()) {
                                @Override
                                public ResolvedExecution resolve(
                                        GraphRunEntity run, RunDispatchOptions dispatchOptions) {
                                    observedDispatch.set(dispatchOptions);
                                    return new ResolvedExecution(
                                            graph,
                                            com.athena.graph.runtime.GraphStreamSink.NOOP,
                                            com.athena.common.policy.CapabilityPolicy.defaults(),
                                            com.athena.common.store.StoreAccessContext.superAdmin(
                                                    "u1", null),
                                            Map.of(String.class, "ext-value"));
                                }
                            };
                    GraphRunScheduler explicitScheduler =
                            new GraphRunScheduler(
                                    ctx.graphRunMapper(),
                                    ctx.checkpointer(),
                                    ctx.runner(),
                                    ctx.controlRegistry(),
                                    props,
                                    ctx.graphStore(),
                                    ctx.artifactStore(),
                                    runtimeFactory);

                    ThreadSeed s1 = ctx.seedThreadAndBranch("u1", graph.graphVersionId());
                    GraphRunEntity r1 =
                            ctx.enqueueRun(
                                    s1.threadId(),
                                    s1.branchId(),
                                    graph.graphVersionId(),
                                    GraphRunTriggerType.USER_MESSAGE,
                                    null,
                                    Map.of(),
                                    2);
                    ctx.jdbc()
                            .update(
                                    "UPDATE graph_runs SET session_id = ?, owner_id = 'u1'"
                                            + " WHERE id = ?",
                                    sessionId,
                                    r1.getId());
                    GraphRunEntity claimed1 =
                            ctx.graphRunMapper().claimRunById(r1.getId(), "wrk_opts", 10);

                    RunDispatchOptions explicitOpts =
                            new RunDispatchOptions(RunExecutionOptions.DEFAULT, true);
                    explicitScheduler.executeClaimedRun(claimed1, explicitOpts);

                    GraphRunEntity done1 = ctx.graphRunMapper().selectById(r1.getId());
                    assertEquals(GraphRunStatus.COMPLETED, done1.getStatus());
                    assertTrue(done1.getHeadCheckpointId() != null);
                    assertEquals(true, observedDispatch.get().suppressRealtime());
                    assertEquals(sessionId, observedSessionId.get());
                    assertEquals("wrk_opts", observedWorkerId.get());
                    assertEquals(claimed1.getExecutionEpoch(), observedEpoch.get());
                    assertEquals("ext-value", observedExtension.get());

                    ThreadSeed s2 = ctx.seedThreadAndBranch("u1", graph.graphVersionId());
                    GraphRunEntity r2 =
                            ctx.enqueueRun(
                                    s2.threadId(),
                                    s2.branchId(),
                                    graph.graphVersionId(),
                                    GraphRunTriggerType.USER_MESSAGE,
                                    null,
                                    Map.of(),
                                    2);
                    GraphRunEntity claimed2 =
                            ctx.graphRunMapper().claimRunById(r2.getId(), "wrk_default", 10);
                    explicitScheduler.executeClaimedRun(claimed2, null);

                    GraphRunEntity done2 = ctx.graphRunMapper().selectById(r2.getId());
                    assertEquals(GraphRunStatus.COMPLETED, done2.getStatus());
                    assertEquals(RunDispatchOptions.DEFAULT, observedDispatch.get());
                    assertEquals(false, observedDispatch.get().suppressRealtime());
                });
    }

    @Test
    void realRuntimeFactoryResolvesDispatchOptionsAndExecutesClaimedRun() throws Exception {
        GraphWorkerProperties props =
                new GraphWorkerProperties(false, 2, 10, 1, 100L, 1, 5, 1000L);
        GraphPostgresTestSupport.withIsolatedSchema(
                "graph_scheduler_real_factory",
                props,
                ctx -> {
                    ctx.seedUser("u1");
                    String sessionId = "ses_sched_real_1";
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO sessions (id, owner_id, title, origin, created_at, updated_at)"
                                            + " VALUES (?, 'u1', 'sched real factory test', 'user', now(), now())",
                                    sessionId);
                    CompiledGraph graph =
                            new StateGraphBuilder()
                                    .channel(LastValueChannel.of("msg", String.class, ""))
                                    .addNode(
                                            "step",
                                            (s, c) -> StateUpdate.of(Map.of("msg", "resolved")))
                                    .addEdge("step", GraphConstants.END)
                                    .entryPoint("step")
                                    .compile("gv_sched_real_1");
                    ctx.seedGraphVersion(graph, "u1");
                    ctx.graphVersionResolver().registerCodeGraph(graph);

                    var pipelineFactory =
                            new com.athena.run.graph.AthenaToolPipelineFactory(
                                    null, null, null, ctx.artifactStore());
                    var runtimeFactory =
                            new com.athena.run.graph.AthenaGraphRunRuntimeFactory(
                                    null,
                                    null,
                                    null,
                                    pipelineFactory,
                                    ctx.artifactStore(),
                                    ctx.toolEffectLedgerMapper(),
                                    null,
                                    com.athena.config.properties.RunWorkerProperties.defaults(),
                                    null,
                                    ctx.graphVersionResolver(),
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    ctx.graphVersionMapper(),
                                    ctx.graphDefinitionMapper());
                    GraphRunScheduler realScheduler =
                            new GraphRunScheduler(
                                    ctx.graphRunMapper(),
                                    ctx.checkpointer(),
                                    ctx.runner(),
                                    ctx.controlRegistry(),
                                    props,
                                    ctx.graphStore(),
                                    ctx.artifactStore(),
                                    runtimeFactory);

                    ThreadSeed s1 = ctx.seedThreadAndBranch("u1", graph.graphVersionId());
                    GraphRunEntity r1 =
                            ctx.enqueueRun(
                                    s1.threadId(),
                                    s1.branchId(),
                                    graph.graphVersionId(),
                                    GraphRunTriggerType.USER_MESSAGE,
                                    null,
                                    Map.of(),
                                    2);
                    ctx.jdbc()
                            .update(
                                    "UPDATE graph_runs SET session_id = ?, owner_id = 'u1'"
                                            + " WHERE id = ?",
                                    sessionId,
                                    r1.getId());
                    GraphRunEntity claimed1 =
                            ctx.graphRunMapper().claimRunById(r1.getId(), "wrk_real", 10);

                    RunDispatchOptions explicitOpts =
                            new RunDispatchOptions(RunExecutionOptions.DEFAULT, true);
                    ResolvedExecution resolvedDefault = runtimeFactory.resolve(claimed1, null);
                    ResolvedExecution resolvedExplicit =
                            runtimeFactory.resolve(claimed1, explicitOpts);

                    assertEquals(graph.graphVersionId(), resolvedDefault.graph().graphVersionId());
                    assertEquals(graph.graphVersionId(), resolvedExplicit.graph().graphVersionId());
                    assertTrue(
                            resolvedExplicit.streamSink()
                                    instanceof com.athena.run.graph.RedisGraphStreamSink);
                    assertTrue(resolvedExplicit.rootPolicy() != null);
                    assertTrue(resolvedExplicit.storeAccessContext() != null);
                    assertTrue(
                            resolvedExplicit.nodeExtensions()
                                    .containsKey(com.athena.graph.core.SubgraphLookup.class));
                    assertTrue(
                            resolvedExplicit.nodeExtensions()
                                    .containsKey(com.athena.tool.pipeline.ToolNodeRuntime.class));
                    assertTrue(
                            resolvedExplicit.nodeExtensions()
                                    .containsKey(
                                            com.athena.conversation.nodes.LlmNodeRuntime.class));

                    realScheduler.executeClaimedRun(claimed1, explicitOpts);
                    GraphRunEntity done = ctx.graphRunMapper().selectById(r1.getId());
                    assertEquals(GraphRunStatus.COMPLETED, done.getStatus());
                    assertTrue(done.getHeadCheckpointId() != null);
                });
    }

    @Test
    void reclaimExpiredLeasesPreservesLongRunningActiveLease() throws Exception {
        GraphWorkerProperties props =
                new GraphWorkerProperties(false, 2, 60, 1, 100L, 1, 5, 1000L);
        GraphPostgresTestSupport.withIsolatedSchema(
                "graph_sched_long_running",
                props,
                ctx -> {
                    ctx.seedUser("u1");
                    CompiledGraph graph =
                            new StateGraphBuilder()
                                    .channel(LastValueChannel.of("msg", String.class, ""))
                                    .addNode("step", (s, c) -> StateUpdate.of(Map.of("msg", "ok")))
                                    .addEdge("step", GraphConstants.END)
                                    .entryPoint("step")
                                    .compile("gv_sched_long_1");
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
                                    2);
                    ctx.graphRunMapper().claimRunById(run.getId(), "active_wrk", 60);
                    ctx.jdbc()
                            .update(
                                    "UPDATE graph_runs"
                                            + " SET started_at = clock_timestamp() - interval '2 days',"
                                            + " created_at = clock_timestamp() - interval '2 days'"
                                            + " WHERE id = ?",
                                    run.getId());

                    ctx.scheduler().reclaimExpiredLeases();

                    GraphRunEntity after = ctx.graphRunMapper().selectById(run.getId());
                    assertEquals(GraphRunStatus.RUNNING, after.getStatus());
                    assertEquals("active_wrk", after.getWorkerId());
                    assertNull(after.getErrorCode());
                });
    }
}
