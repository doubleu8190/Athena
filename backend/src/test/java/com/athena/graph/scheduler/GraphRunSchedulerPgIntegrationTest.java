package com.athena.graph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import java.util.Map;
import org.junit.jupiter.api.Test;

class GraphRunSchedulerPgIntegrationTest {

    @Test
    void claimsRunRequeuesExpiredLeaseAndFailsAfterMaxAttempts() throws Exception {
        GraphWorkerProperties props =
                new GraphWorkerProperties(false, 2, 10, 1, 60, 100L, 1, 5, 1000L);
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
                            ctx.graphRunMapper().claimRunById(r1.getId(), "dead_wrk", 10, 60);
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
                    ctx.graphRunMapper().claimRunById(r2.getId(), "dead_wrk_2", 10, 60);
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
}
