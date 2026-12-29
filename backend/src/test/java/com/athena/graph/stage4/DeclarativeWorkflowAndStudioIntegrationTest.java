package com.athena.graph.stage4;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.common.Ids;
import com.athena.config.properties.GraphWorkerProperties;
import com.athena.config.properties.SecurityProperties;
import com.athena.conversation.nodes.ContextCompactNodeHandlerProvider;
import com.athena.conversation.nodes.LlmNodeHandlerProvider;
import com.athena.graph.GraphPostgresTestSupport;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.declarative.CelExpressionEngine;
import com.athena.graph.declarative.GraphVersionResolver;
import com.athena.graph.nodes.DeclarativeNodeActionRegistry;
import com.athena.graph.runtime.CancellationToken;
import com.athena.graph.runtime.DefaultPregelRunner;
import com.athena.graph.runtime.ExecutionRuntimeContext;
import com.athena.graph.runtime.ExecutionRuntimeScope;
import com.athena.graph.runtime.GraphStreamSink;
import com.athena.graph.runtime.RunExecutionResult;
import com.athena.graph.runtime.RunTrigger;
import com.athena.graph.runtime.StreamMode;
import com.athena.graph.studio.StudioDebugService;
import com.athena.graph.studio.StudioGraphService;
import com.athena.graph.studio.StudioResourceCatalogPort;
import com.athena.graph.timetravel.TimeTravelService;
import com.athena.run.graph.SpringGraphReferenceLookup;
import com.athena.run.service.RunStreamService;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

class DeclarativeWorkflowAndStudioIntegrationTest {

    @Test
    void traceModeRequiresSuperAdmin() {
        RunStreamService runStreamService =
                new RunStreamService(null, null, null, null, null, new ObjectMapper(), null);
        DomainException ex =
                assertThrows(
                        DomainException.class,
                        () -> runStreamService.parseModes("trace,updates", false));
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatus());

        Set<StreamMode> adminModes = runStreamService.parseModes("trace,updates", true);
        assertTrue(adminModes.contains(StreamMode.TRACE));
        assertTrue(adminModes.contains(StreamMode.UPDATES));
    }

    @Test
    void publishExecuteTraceDiffAndForkDeclarativeWorkflow() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "stage4",
                db -> {
                    String userId = "studio_admin_" + Ids.newId("u");
                    db.seedUser(userId);

                    CelExpressionEngine celEngine = new CelExpressionEngine();
                    DeclarativeNodeActionRegistry nodeRegistry =
                            new DeclarativeNodeActionRegistry(
                                    List.of(
                                            new LlmNodeHandlerProvider(),
                                            new ContextCompactNodeHandlerProvider()));
                    SpringGraphReferenceLookup lookup =
                            new SpringGraphReferenceLookup(
                                    db.graphVersionMapper(),
                                    null,
                                    null,
                                    new SecurityProperties(null, null, null),
                                    null,
                                    null);
                    GraphVersionResolver graphVersionResolver =
                            new GraphVersionResolver(
                                    db.graphVersionMapper(), celEngine, nodeRegistry);
                    StudioGraphService studioGraphService =
                            new StudioGraphService(
                                    db.graphDefinitionMapper(),
                                    db.graphVersionMapper(),
                                    db.threadMapper(),
                                    db.threadBranchMapper(),
                                    db.graphRunMapper(),
                                    celEngine,
                                    nodeRegistry,
                                    lookup,
                                    graphVersionResolver,
                                    StudioResourceCatalogPort.EMPTY);
                    TimeTravelService timeTravelService =
                            new TimeTravelService(
                                    db.threadMapper(),
                                    db.threadBranchMapper(),
                                    db.checkpointMapper(),
                                    db.checkpointBlobMapper(),
                                    db.graphRunMapper(),
                                    db.conversationMessageViewMapper(),
                                    db.graphVersionMapper(),
                                    java.time.Clock.systemUTC());
                    StudioDebugService studioDebugService =
                            new StudioDebugService(
                                    db.graphRunMapper(),
                                    db.graphVersionMapper(),
                                    db.checkpointMapper(),
                                    db.checkpointBlobMapper(),
                                    db.runStepMetricMapper(),
                                    db.graphArtifactMapper(),
                                    db.artifactStore(),
                                    timeTravelService);

                    String slug = "stage4_flow_" + Ids.newId("g");
                    Map<String, Object> parentSpec =
                            Map.of(
                                    "schema_version",
                                    1,
                                    "slug",
                                    slug,
                                    "name",
                                    "阶段4测试工作流",
                                    "entry_node",
                                    "compact",
                                    "recursion_limit",
                                    16,
                                    "channels",
                                    Map.of(
                                            "working_context",
                                                    Map.of(
                                                            "type",
                                                            "last_value",
                                                            "schema_version",
                                                            1),
                                            "risk_level",
                                                    Map.of(
                                                            "type",
                                                            "last_value",
                                                            "schema_version",
                                                            1)),
                                    "nodes",
                                    List.of(
                                            Map.of(
                                                    "id", "compact",
                                                    "type", "context_compact_node",
                                                    "label", "上下文压缩",
                                                    "config",
                                                            Map.of(
                                                                    "output_channel",
                                                                    "working_context")),
                                            Map.of(
                                                    "id", "router",
                                                    "type", "branch_router_node",
                                                    "label", "风险路由",
                                                    "config",
                                                            Map.of(
                                                                    "cases",
                                                                    List.of(
                                                                            Map.of(
                                                                                    "id", "high",
                                                                                    "expr",
                                                                                            "state.risk_level"
                                                                                                + " == 'HIGH'",
                                                                                    "target",
                                                                                            "approval")),
                                                                    "default_target",
                                                                    "__END__")),
                                            Map.of(
                                                    "id", "approval",
                                                    "type", "human_task_node",
                                                    "label", "人工审批",
                                                    "config",
                                                            Map.of(
                                                                    "interrupt_type",
                                                                    "HUMAN_TASK"))),
                                    "edges",
                                    List.of(
                                            Map.of(
                                                    "id", "e1", "from", "compact", "to", "router",
                                                    "kind", "STATIC"),
                                            Map.of(
                                                    "id",
                                                    "e2",
                                                    "from",
                                                    "approval",
                                                    "to",
                                                    "__END__",
                                                    "kind",
                                                    "STATIC")));

                    Map<String, Object> created =
                            studioGraphService.createGraph(
                                    userId, slug, "阶段4测试工作流", "desc", parentSpec);
                    String graphId = String.valueOf(created.get("id"));
                    Map<String, Object> published =
                            studioGraphService.publishDraft(userId, graphId, "v1");
                    String versionId = String.valueOf(published.get("version_id"));
                    assertNotNull(versionId);

                    Map<String, Object> testRun =
                            studioGraphService.createTestRun(
                                    userId, graphId, versionId, null, Map.of("risk_level", "LOW"));
                    String threadId = String.valueOf(testRun.get("thread_id"));
                    String branchId = String.valueOf(testRun.get("branch_id"));
                    String runId = String.valueOf(testRun.get("run_id"));

                    var claimed = db.graphRunMapper().claimRunById(runId, "test-wrk", 60, 120);
                    assertNotNull(claimed);

                    CompiledGraph compiled = graphVersionResolver.resolve(versionId).orElseThrow();
                    List<String> traceEvents = new CopyOnWriteArrayList<>();
                    GraphStreamSink recordingSink =
                            (mode, event, ns, step, nodeId, payload) -> {
                                if (mode == StreamMode.TRACE) {
                                    traceEvents.add(event);
                                }
                            };

                    ExecutionRuntimeContext ctx =
                            new ExecutionRuntimeContext(
                                    runId,
                                    threadId,
                                    branchId,
                                    "test-wrk",
                                    claimed.getExecutionEpoch(),
                                    new CancellationToken(
                                            runId, "test-wrk", claimed.getExecutionEpoch()),
                                    recordingSink,
                                    null,
                                    db.graphStore(),
                                    null,
                                    db.artifactStore(),
                                    compiled.defaultPolicy(),
                                    null,
                                    null,
                                    versionId);

                    DefaultPregelRunner runner =
                            new DefaultPregelRunner(GraphWorkerProperties.defaults());
                    RunExecutionResult result =
                            ExecutionRuntimeScope.callWith(
                                    ctx,
                                    () ->
                                            runner.execute(
                                                    compiled,
                                                    new RunTrigger.InitialInputTrigger(
                                                            threadId,
                                                            branchId,
                                                            null,
                                                            Map.of("risk_level", "LOW")),
                                                    db.checkpointer(),
                                                    db.graphStore()));

                    assertEquals(GraphRunStatus.COMPLETED, result.status());
                    assertTrue(traceEvents.contains("superstep_started"));
                    assertTrue(traceEvents.contains("compaction_applied"));
                    assertTrue(traceEvents.contains("route_evaluated"));
                    assertTrue(traceEvents.contains("checkpoint_saved"));
                    assertTrue(traceEvents.contains("run_terminal"));

                    Map<String, Object> snapshot = studioDebugService.getTraceSnapshot(runId);
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> checkpoints =
                            (List<Map<String, Object>>) snapshot.get("checkpoints");
                    assertFalse(checkpoints.isEmpty());

                    String latestCk = String.valueOf(checkpoints.getLast().get("checkpoint_id"));
                    Map<String, Object> diff =
                            studioDebugService.getCheckpointDiff(latestCk, "", latestCk);
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> diffRows =
                            (List<Map<String, Object>>) diff.get("diffs");
                    assertTrue(
                            diffRows.stream()
                                    .allMatch(row -> "UNCHANGED".equals(row.get("status"))));

                    var forkResult =
                            studioDebugService.forkForDebug(
                                    userId,
                                    threadId,
                                    latestCk,
                                    "",
                                    branchId,
                                    "debug-low-risk",
                                    Map.of("risk_level", "HIGH"),
                                    null,
                                    null,
                                    null,
                                    false);
                    assertNotNull(forkResult.branchId());
                });
    }
}
