package com.athena.graph.stage4;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.common.Ids;
import com.athena.common.session.SessionThreadQueryPort.InitializeWorkflowThreadCommand;
import com.athena.common.session.SessionThreadQueryPort.SessionThreadRef;
import com.athena.config.properties.SecurityProperties;
import com.athena.conversation.nodes.ContextCompactNodeHandlerProvider;
import com.athena.conversation.nodes.LlmNodeHandlerProvider;
import com.athena.graph.GraphPostgresTestSupport;
import com.athena.graph.checkpoint.DefaultSessionThreadQueryPort;
import com.athena.graph.checkpoint.entity.GraphDefinitionEntity;
import com.athena.graph.checkpoint.entity.GraphVersionEntity;
import com.athena.graph.checkpoint.enums.GraphKind;
import com.athena.graph.checkpoint.enums.GraphVersionStatus;
import com.athena.graph.core.ActionNodeDefinition;
import com.athena.graph.core.GraphCancelledException;
import com.athena.graph.core.GraphExecutionException;
import com.athena.graph.core.GraphShutdownException;
import com.athena.graph.core.InterruptSignal;
import com.athena.graph.core.InterruptSpec;
import com.athena.graph.core.InterruptType;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeTaskAddress;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.declarative.CelExpressionEngine;
import com.athena.graph.declarative.GraphVersionResolver;
import com.athena.graph.middleware.NodeInvocation;
import com.athena.graph.middleware.NodeStepMetricRecord;
import com.athena.graph.middleware.NodeTelemetryTracer;
import com.athena.graph.middleware.StepTelemetryCollector;
import com.athena.graph.nodes.DeclarativeNodeActionRegistry;
import com.athena.graph.runtime.ExecutionObservability;
import com.athena.graph.runtime.ExecutionResources;
import com.athena.graph.runtime.ExecutionSecurity;
import com.athena.graph.runtime.GraphStreamSink;
import com.athena.graph.runtime.IdempotencyScope;
import com.athena.graph.runtime.StreamMode;
import com.athena.graph.studio.PublishedWorkflowModels.PublishedWorkflowListResponse;
import com.athena.graph.studio.PublishedWorkflowModels.PublishedWorkflowSummary;
import com.athena.graph.studio.StudioGraphService;
import com.athena.graph.studio.StudioResourceCatalogPort;
import com.athena.run.graph.SpringGraphReferenceLookup;
import com.athena.web.DomainException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class UserWorkflowAndTelemetryIntegrationTest {

    @Test
    void listsOnlyActivePublishedDeclarativeWorkflowsAndValidatesThreadInitialization()
            throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "user_wf",
                db -> {
                    String ownerId = "wf_owner_" + Ids.newId("u");
                    db.seedUser(ownerId);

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
                    GraphVersionResolver resolver =
                            new GraphVersionResolver(
                                    db.graphVersionMapper(), celEngine, nodeRegistry);
                    StudioGraphService studioService =
                            new StudioGraphService(
                                    db.graphDefinitionMapper(),
                                    db.graphVersionMapper(),
                                    db.threadMapper(),
                                    db.threadBranchMapper(),
                                    db.graphRunMapper(),
                                    celEngine,
                                    nodeRegistry,
                                    lookup,
                                    resolver,
                                    StudioResourceCatalogPort.EMPTY);

                    String pubSlug = "pub_wf_" + Ids.newId("g");
                    Map<String, Object> pubSpec = Map.of(
                            "schema_version", 1,
                            "slug", pubSlug,
                            "name", "已发布工作流",
                            "entry_node", "compact",
                            "recursion_limit", 8,
                            "channels", Map.of(
                                    "working_context",
                                    Map.of("type", "last_value", "schema_version", 1)),
                            "nodes", List.of(Map.of(
                                    "id", "compact",
                                    "type", "context_compact_node",
                                    "label", "压缩",
                                    "config", Map.of("output_channel", "working_context"))),
                            "edges", List.of(Map.of(
                                    "id", "e1",
                                    "from", "compact",
                                    "to", "__END__",
                                    "kind", "STATIC")));
                    Map<String, Object> createdPub =
                            studioService.createGraph(ownerId, pubSlug, "已发布工作流", null, pubSpec);
                    String pubGraphId = (String) createdPub.get("id");
                    Map<String, Object> published = studioService.publishDraft(ownerId, pubGraphId, "v1");
                    String pubVersionId = (String) published.get("version_id");

                    String draftSlug = "draft_wf_" + Ids.newId("g");
                    Map<String, Object> createdDraft =
                            studioService.createGraph(ownerId, draftSlug, "草稿工作流", "未发布", null);
                    String draftGraphId = (String) createdDraft.get("id");
                    GraphVersionEntity draftVersion =
                            db.graphVersionMapper().selectLatestDraft(draftGraphId);

                    String archivedSlug = "archived_wf_" + Ids.newId("g");
                    Map<String, Object> archivedSpec = Map.of(
                            "schema_version", 1,
                            "slug", archivedSlug,
                            "name", "已归档工作流",
                            "entry_node", "compact",
                            "recursion_limit", 8,
                            "channels", Map.of(
                                    "working_context",
                                    Map.of("type", "last_value", "schema_version", 1)),
                            "nodes", List.of(Map.of(
                                    "id", "compact",
                                    "type", "context_compact_node",
                                    "label", "压缩",
                                    "config", Map.of("output_channel", "working_context"))),
                            "edges", List.of(Map.of(
                                    "id", "e1",
                                    "from", "compact",
                                    "to", "__END__",
                                    "kind", "STATIC")));
                    Map<String, Object> createdArchived =
                            studioService.createGraph(ownerId, archivedSlug, "已归档工作流", "已归档", archivedSpec);
                    String archivedGraphId = (String) createdArchived.get("id");
                    String archivedVersionId =
                            (String) studioService.publishDraft(ownerId, archivedGraphId, "v1").get("version_id");
                    GraphDefinitionEntity archivedDef = db.graphDefinitionMapper().selectById(archivedGraphId);
                    archivedDef.setArchivedAt(Instant.now());
                    db.graphDefinitionMapper().updateById(archivedDef);

                    GraphDefinitionEntity codeDef = new GraphDefinitionEntity();
                    codeDef.setId(Ids.newId("grd"));
                    codeDef.setSlug("code_wf_" + Ids.newId("g"));
                    codeDef.setName("代码图");
                    codeDef.setKind(GraphKind.CODE);
                    codeDef.setCreatedAt(Instant.now());
                    codeDef.setUpdatedAt(Instant.now());
                    db.graphDefinitionMapper().insert(codeDef);
                    GraphVersionEntity codeVersion = new GraphVersionEntity();
                    codeVersion.setId(Ids.newId("grv"));
                    codeVersion.setGraphId(codeDef.getId());
                    codeVersion.setVersionNo(1);
                    codeVersion.setStatus(GraphVersionStatus.PUBLISHED);
                    codeVersion.setIrSha256("hash_code");
                    codeVersion.setCreatedAt(Instant.now());
                    codeVersion.setUpdatedAt(Instant.now());
                    db.graphVersionMapper().insert(codeVersion);
                    codeDef.setActiveVersionId(codeVersion.getId());
                    db.graphDefinitionMapper().updateById(codeDef);

                    PublishedWorkflowListResponse listResp = studioService.listPublishedDeclarativeWorkflows();
                    assertEquals(1, listResp.items().size());
                    PublishedWorkflowSummary item = listResp.items().getFirst();
                    assertEquals(pubGraphId, item.id());
                    assertEquals(pubSlug, item.slug());
                    assertEquals("", item.description());
                    assertEquals(pubVersionId, item.activeVersionId());
                    assertEquals(1, item.nodeCount());
                    assertFalse(item.hasHumanTask());

                    DefaultSessionThreadQueryPort port =
                            new DefaultSessionThreadQueryPort(
                                    db.threadMapper(),
                                    db.threadBranchMapper(),
                                    db.graphVersionMapper(),
                                    db.graphDefinitionMapper());

                    String sessionId = Ids.newId("sess");
                    db.jdbc().update(
                            "INSERT INTO sessions (id, owner_id, title, last_message_sequence, created_at, updated_at, origin) "
                                    + "VALUES (?, ?, 'test', 0, now(), now(), 'user')",
                            sessionId,
                            ownerId);

                    SessionThreadRef initialized =
                            port.initializeWorkflowThread(
                                    new InitializeWorkflowThreadCommand(
                                            sessionId, ownerId, pubVersionId, Instant.now()));
                    assertNotNull(initialized.threadId());
                    assertNotNull(initialized.activeBranchId());
                    assertNotNull(initialized.workflow());
                    assertEquals(pubGraphId, initialized.workflow().graphId());
                    assertEquals(pubVersionId, initialized.workflow().graphVersionId());

                    Optional<SessionThreadRef> loaded = port.findBySessionId(sessionId);
                    assertTrue(loaded.isPresent());
                    assertEquals(initialized.threadId(), loaded.get().threadId());
                    assertNotNull(loaded.get().workflow());
                    assertEquals(pubSlug, loaded.get().workflow().slug());

                    String badSessionId = Ids.newId("sess");
                    for (String badVersionId :
                            List.of("grv_missing", draftVersion.getId(), archivedVersionId, codeVersion.getId())) {
                        DomainException ex =
                                assertThrows(
                                        DomainException.class,
                                        () -> port.initializeWorkflowThread(
                                                new InitializeWorkflowThreadCommand(
                                                        badSessionId, ownerId, badVersionId, Instant.now())));
                        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, ex.getStatus());
                        assertEquals("invalid_workflow_version", ex.getCode());
                    }
                });
    }

    @Test
    void telemetryTraceInterceptorEmitsOnlyTraceEventsAcrossAllOutcomes() {
        List<EmittedEvent> emitted = new CopyOnWriteArrayList<>();
        GraphStreamSink sink =
                (mode, event, checkpointNs, superstep, nodeId, payload) ->
                        emitted.add(new EmittedEvent(mode, event, payload));
        NodeTelemetryTracer tracer = new NodeTelemetryTracer();
        ActionNodeDefinition nodeDef =
                new ActionNodeDefinition("step_a", (s, c) -> StateUpdate.empty(), null, null);
        NodeContext nodeCtx =
                new NodeContext(
                        new NodeTaskAddress("t", "r", "", "cp", "task_1", 1),
                        Map.of(),
                        () -> false,
                        ExecutionSecurity.DEFAULT,
                        new ExecutionResources(null, null, IdempotencyScope.root("t", "r")),
                        new ExecutionObservability(sink, null),
                        Map.of());
        NodeInvocation invocation = new NodeInvocation(null, nodeDef, null, null, nodeCtx);

        tracer.trace(invocation, StateUpdate::empty);
        assertEquals(2, emitted.size());
        assertTrue(emitted.stream().allMatch(e -> e.mode() == StreamMode.TRACE));
        assertEquals("node_started", emitted.get(0).event());
        assertEquals("node_completed", emitted.get(1).event());
        assertEquals("SUCCEEDED", emitted.get(1).payload().get("status"));
        assertNotNull(emitted.get(1).payload().get("duration_ms"));

        emitted.clear();
        InterruptSpec spec =
                new InterruptSpec("int_1", InterruptType.HUMAN_TASK, Map.of(), Map.of(), Map.of());
        tracer.trace(invocation, () -> InterruptSignal.of(spec, Map.of()));
        assertEquals(2, emitted.size());
        assertTrue(emitted.stream().allMatch(e -> e.mode() == StreamMode.TRACE));
        assertEquals("node_interrupted", emitted.get(1).event());

        emitted.clear();
        assertThrows(
                GraphCancelledException.class,
                () -> tracer.trace(invocation, () -> {
                    throw new GraphCancelledException("cancelled");
                }));
        assertEquals(2, emitted.size());
        assertTrue(emitted.stream().allMatch(e -> e.mode() == StreamMode.TRACE));
        assertEquals("node_failed", emitted.get(1).event());
        assertEquals("CANCELLED", emitted.get(1).payload().get("status"));
        assertEquals("run_cancelled", emitted.get(1).payload().get("error_code"));

        emitted.clear();
        assertThrows(
                GraphExecutionException.class,
                () -> tracer.trace(invocation, () -> {
                    throw new GraphExecutionException("boom_code", "boom");
                }));
        assertEquals(2, emitted.size());
        assertTrue(emitted.stream().allMatch(e -> e.mode() == StreamMode.TRACE));
        assertEquals("node_failed", emitted.get(1).event());
        assertEquals("FAILED", emitted.get(1).payload().get("status"));
        assertEquals("boom_code", emitted.get(1).payload().get("error_code"));

        emitted.clear();
        StepTelemetryCollector collector = new StepTelemetryCollector();
        NodeContext metricsCtx =
                new NodeContext(
                        new NodeTaskAddress("t", "r", "", "cp", "task_2", 1),
                        Map.of(),
                        () -> false,
                        ExecutionSecurity.DEFAULT,
                        new ExecutionResources(null, null, IdempotencyScope.root("t", "r")),
                        new ExecutionObservability(sink, collector),
                        Map.of());
        NodeInvocation metricsInvocation =
                new NodeInvocation(null, nodeDef, null, null, metricsCtx);
        assertThrows(
                GraphShutdownException.class,
                () ->
                        tracer.trace(
                                metricsInvocation,
                                () -> {
                                    throw new GraphShutdownException("r", "w", 1L);
                                }));
        assertEquals(2, emitted.size());
        assertTrue(emitted.stream().allMatch(e -> e.mode() == StreamMode.TRACE));
        assertEquals("node_interrupted", emitted.get(1).event());
        assertEquals("INTERRUPTED", emitted.get(1).payload().get("status"));
        assertEquals("worker_shutdown", emitted.get(1).payload().get("error_code"));
        List<NodeStepMetricRecord> shutdownMetrics = collector.drainStepMetrics();
        assertEquals(1, shutdownMetrics.size());
        assertEquals("INTERRUPTED", shutdownMetrics.get(0).status());
        assertEquals("worker_shutdown", shutdownMetrics.get(0).errorCode());

        emitted.clear();
        assertThrows(
                IllegalStateException.class,
                () ->
                        tracer.trace(
                                metricsInvocation,
                                () -> {
                                    throw new IllegalStateException("unexpected");
                                }));
        assertEquals(2, emitted.size());
        assertTrue(emitted.stream().allMatch(e -> e.mode() == StreamMode.TRACE));
        assertEquals("node_failed", emitted.get(1).event());
        assertEquals("FAILED", emitted.get(1).payload().get("status"));
        assertEquals("node_failed", emitted.get(1).payload().get("error_code"));
        List<NodeStepMetricRecord> runtimeMetrics = collector.drainStepMetrics();
        assertEquals(1, runtimeMetrics.size());
        assertEquals("FAILED", runtimeMetrics.get(0).status());
        assertEquals("node_failed", runtimeMetrics.get(0).errorCode());
    }

    private record EmittedEvent(StreamMode mode, String event, Map<String, Object> payload) {}
}
