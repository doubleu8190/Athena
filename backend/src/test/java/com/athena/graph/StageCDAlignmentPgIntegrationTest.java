package com.athena.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.common.enums.EvalToolExecutionMode;
import com.athena.common.policy.ApprovalOverrideRule;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.common.policy.ToolAccessQuery;
import com.athena.common.store.StoreAccessContext;
import com.athena.common.store.StoreItem;
import com.athena.common.store.StoreSearchHit;
import com.athena.conversation.context.CanonicalHistoryChannel;
import com.athena.conversation.context.CanonicalHistoryEntry;
import com.athena.conversation.context.CompactionPolicy;
import com.athena.conversation.context.ContextCompactionNode;
import com.athena.conversation.context.ContextEpisode;
import com.athena.conversation.context.ContextProjector;
import com.athena.conversation.context.EpisodeSummarizer;
import com.athena.conversation.context.WorkingContextView;
import com.athena.conversation.context.WorkingContextViewV1ToV2Upcaster;
import com.athena.conversation.context.WorkingStateLedger;
import com.athena.conversation.projection.PostgresCqrsProjector;
import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.athena.eval.model.EvalRunModels.IsolatedEnvironmentConfig;
import com.athena.eval.worker.EvalExecutionOverrides;
import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.enums.GraphRunTriggerType;
import com.athena.graph.checkpoint.model.BubbledInterrupt;
import com.athena.graph.checkpoint.model.InterruptCommitRequest;
import com.athena.graph.checkpoint.model.LoadedCheckpoint;
import com.athena.graph.checkpoint.model.NextFrontier;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.DefaultNodeStateView;
import com.athena.graph.core.EphemeralChannel;
import com.athena.graph.core.GraphCheckpointException;
import com.athena.graph.core.GraphConstants;
import com.athena.graph.core.InterruptSignal;
import com.athena.graph.core.InterruptSpec;
import com.athena.graph.core.InterruptType;
import com.athena.graph.core.JacksonJsonStateCodec;
import com.athena.graph.core.LastValueChannel;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeContexts;
import com.athena.graph.core.StateCodecRegistry;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.declarative.BuiltInReducers;
import com.athena.graph.declarative.CelApprovalConditionEvaluator;
import com.athena.graph.declarative.CelExpressionEngine;
import com.athena.graph.declarative.DeclarativeGraphCompiler;
import com.athena.graph.declarative.GraphReferenceLookup;
import com.athena.graph.declarative.GraphSpecModels.ChannelSpec;
import com.athena.graph.declarative.GraphSpecModels.EdgeSpec;
import com.athena.graph.declarative.GraphSpecModels.GraphSpec;
import com.athena.graph.declarative.GraphSpecModels.NodeSpec;
import com.athena.graph.dsl.StateGraphBuilder;
import com.athena.graph.middleware.NodeInterceptorChain;
import com.athena.graph.nodes.DeclarativeNodeActionRegistry;
import com.athena.graph.projection.ConversationMessageViewEntity;
import com.athena.graph.runtime.CancellationToken;
import com.athena.graph.runtime.ExecutionRuntimeContext;
import com.athena.graph.runtime.ExecutionRuntimeContexts;
import com.athena.graph.runtime.ExecutionRuntimeScope;
import com.athena.graph.runtime.GraphStreamSink;
import com.athena.graph.runtime.RunExecutionResult;
import com.athena.graph.runtime.RunTrigger;
import com.athena.graph.studio.BuiltInDeclarativeTemplateCatalog;
import com.athena.llm.client.TokenCounter;
import com.athena.memory.store.PostgresGraphStore;
import com.athena.memory.store.QdrantGraphStoreVectorIndex;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

class StageCDAlignmentPgIntegrationTest {

    @Test
    void pregelKernel_interruptPartialWritesReducedAndEphemeralListPreservesAllWrites()
            throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "stage_cd_partial",
                pg -> {
                    pg.seedUser("usr_partial");
                    CompiledGraph graph =
                            new StateGraphBuilder()
                                    .channel(LastValueChannel.of("draft", String.class, ""))
                                    .channel(EphemeralChannel.list("batch_events", String.class))
                                    .addNode(
                                            "step_a",
                                            (state, ctx) -> {
                                                Object resumed =
                                                        ctx.resumePayloadFor(
                                                                "int_partial:" + ctx.taskId());
                                                if (resumed == null) {
                                                    return InterruptSignal.of(
                                                            new InterruptSpec(
                                                                    "int_partial:" + ctx.taskId(),
                                                                    InterruptType.HUMAN_TASK,
                                                                    Map.of("msg", "pause"),
                                                                    Map.of(),
                                                                    Map.of(
                                                                            "mode",
                                                                            "SESSION_OWNER")),
                                                            Map.of("draft", "partial_draft_v1"));
                                                }
                                                return StateUpdate.of(
                                                        Map.of("draft", "final_" + resumed));
                                            })
                                    .addEdge("step_a", GraphConstants.END)
                                    .entryPoint("step_a")
                                    .compile("gv_partial_v1");
                    pg.seedGraphVersion(graph, "usr_partial");
                    var seed = pg.seedThreadAndBranch("usr_partial", "gv_partial_v1");
                    GraphRunEntity run =
                            pg.enqueueRun(
                                    seed.threadId(),
                                    seed.branchId(),
                                    "gv_partial_v1",
                                    GraphRunTriggerType.USER_MESSAGE,
                                    null,
                                    Map.of(),
                                    3);
                    pg.graphRunMapper().claimNextQueuedRun("worker-1", 60, 300);

                    ExecutionRuntimeContext ctx =
                            ExecutionRuntimeContexts.minimal(
                                    run.getId(),
                                    seed.threadId(),
                                    seed.branchId(),
                                    "worker-1",
                                    1L,
                                    new CancellationToken(run.getId(), "worker-1", 1L),
                                    GraphStreamSink.NOOP,
                                    Instant.now().plusSeconds(60));
                    assertNotNull(ctx.resources().idempotencyScope());
                    assertNotEquals(
                            ctx.resources().idempotencyScope().deriveKey("op1"),
                            ctx.resources().idempotencyScope().deriveKey("op2"));

                    RunExecutionResult interrupted =
                            ExecutionRuntimeScope.callWith(
                                    ctx,
                                    () ->
                                            pg.runner()
                                                    .execute(
                                                            graph,
                                                            new RunTrigger.InitialInputTrigger(
                                                                    seed.threadId(),
                                                                    seed.branchId(),
                                                                    null,
                                                                    Map.of()),
                                                            pg.checkpointer()));
                    assertEquals("partial_draft_v1", interrupted.finalState().get("draft"));

                    LoadedCheckpoint loaded =
                            pg.checkpointer()
                                    .loadCheckpoint(
                                            graph,
                                            seed.threadId(),
                                            GraphConstants.ROOT_NAMESPACE,
                                            interrupted.headCheckpointId())
                                    .orElseThrow();
                    assertEquals("partial_draft_v1", loaded.channelValues().get("draft"));

                    EphemeralChannel<List<String>> ephList =
                            EphemeralChannel.list("events", String.class);
                    List<String> merged =
                            ephList.apply(null, List.of(List.of("a"), List.of("b", "c")));
                    assertEquals(List.of("a", "b", "c"), merged);
                });
    }

    @Test
    void stateCodecRegistry_enforcesUpcasterChainAndUpcastsWorkingContextV1ToV2() {
        StateCodecRegistry emptyRegistry = new StateCodecRegistry();
        LastValueChannel<WorkingContextView> v2Channel =
                new LastValueChannel<>(
                        "working_context",
                        2,
                        WorkingContextView.class,
                        JacksonJsonStateCodec.defaultCodecId(WorkingContextView.class),
                        WorkingContextView.empty());
        byte[] v1Bytes =
                "{\"workingLedger\":{},\"episodes\":[],\"activeWindowStartSeq\":0,\"promptCacheAnchorSeq\":0,\"compactionCount\":0}"
                        .getBytes(StandardCharsets.UTF_8);

        assertThrows(
                GraphCheckpointException.class,
                () -> emptyRegistry.decode(v2Channel.codecId(), 1, v1Bytes, v2Channel));

        StateCodecRegistry withUpcaster =
                new StateCodecRegistry(List.of(new WorkingContextViewV1ToV2Upcaster()));
        WorkingContextView upgraded =
                withUpcaster.decode(v2Channel.codecId(), 1, v1Bytes, v2Channel);
        assertTrue(upgraded.workingLedger().containsKey("goal"));
        assertTrue(upgraded.workingLedger().containsKey("completed_steps"));

        JacksonJsonStateCodec<WorkingContextView> strictCodec =
                JacksonJsonStateCodec.forClass(WorkingContextView.class, 2);
        assertThrows(GraphCheckpointException.class, () -> strictCodec.decode(v1Bytes, 1));
    }

    @Test
    void celEngineAndDeclarativeCompiler_enforceBudgetsAndCompileTimeCelValidation() {
        CelExpressionEngine cel = new CelExpressionEngine();
        StringBuilder hugeExpr = new StringBuilder("1");
        for (int i = 0; i < 300; i++) {
            hugeExpr.append(" + 1");
        }
        assertFalse(cel.validateAny(hugeExpr.toString()).valid());

        Map<String, Object> hugeInput = new LinkedHashMap<>();
        List<Integer> bigList = new java.util.ArrayList<>();
        for (int i = 0; i < 12_000; i++) {
            bigList.add(i);
        }
        hugeInput.put("items", bigList);
        assertThrows(
                IllegalStateException.class,
                () -> cel.evalAny("size(input.items)", Map.of(), hugeInput, Map.of()));

        DeclarativeGraphCompiler compiler =
                new DeclarativeGraphCompiler(cel, new DeclarativeNodeActionRegistry(List.of()));
        GraphSpec badEdgeSpec =
                new GraphSpec(
                        1,
                        "bad_cel_graph",
                        "Bad CEL",
                        "start",
                        8,
                        Map.of("items", new ChannelSpec("reducer", "append_list", null, null, 3)),
                        List.of(
                                new NodeSpec(
                                        "start",
                                        "store_io_node",
                                        "Start",
                                        Map.of(
                                                "operation", "get",
                                                "namespace_template", "org/{org_id}",
                                                "key_expr", "1 +"),
                                        null,
                                        null),
                                new NodeSpec(
                                        "end_node",
                                        "branch_router_node",
                                        "End",
                                        Map.of("default_target", "__END__"),
                                        null,
                                        null)),
                        List.of(
                                new EdgeSpec(
                                        "e1", "start", "end_node", "CONDITIONAL", "123", "bad")),
                        null,
                        null);
        var compileRes =
                compiler.compile("gv_bad", badEdgeSpec, GraphReferenceLookup.permissive(), false);
        assertFalse(compileRes.valid());
        assertTrue(
                compileRes.diagnostics().stream()
                        .anyMatch(d -> "CEL_BOOL_INVALID".equals(d.code())));
        assertTrue(
                compileRes.diagnostics().stream()
                        .anyMatch(d -> "CEL_EXPR_INVALID".equals(d.code())));

        var ch =
                BuiltInReducers.buildChannel(
                        "items", new ChannelSpec("reducer", "append_list", null, null, 3));
        assertEquals(3, ch.schemaVersion());
    }

    @Test
    void contextCompaction_offloadsAttachmentsAndReasoningAndTrimsFallbackEpisodes()
            throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "stage_cd_compact",
                pg -> {
                    pg.seedUser("usr_compact");
                    CompiledGraph dummy =
                            new StateGraphBuilder()
                                    .channel(LastValueChannel.of("out", String.class, ""))
                                    .addNode("n", (s, c) -> StateUpdate.empty())
                                    .addEdge("n", GraphConstants.END)
                                    .entryPoint("n")
                                    .compile("gv_cmp");
                    pg.seedGraphVersion(dummy, "usr_compact");
                    var seed = pg.seedThreadAndBranch("usr_compact", "gv_cmp");

                    GraphArtifactStore artifactStore = pg.artifactStore();
                    String bigAttachment = "A".repeat(6000);
                    String bigReasoning = "R".repeat(6000);

                    List<CanonicalHistoryEntry> history =
                            List.of(
                                    new CanonicalHistoryEntry(
                                            1L,
                                            "user",
                                            "请分析附件",
                                            null,
                                            null,
                                            null,
                                            Map.of("attachment_text", bigAttachment)),
                                    new CanonicalHistoryEntry(
                                            2L,
                                            "assistant",
                                            "初步分析完成",
                                            null,
                                            null,
                                            null,
                                            Map.of("reasoning_content", bigReasoning)),
                                    new CanonicalHistoryEntry(
                                            3L, "user", "继续", null, null, null, Map.of()),
                                    new CanonicalHistoryEntry(
                                            4L, "assistant", "好的", null, null, null, Map.of()));

                    WorkingContextView existing =
                            new WorkingContextView(
                                    WorkingStateLedger.empty().toMap(),
                                    List.of(
                                            new ContextEpisode("ep1", 0, 0, "X".repeat(800), 250),
                                            new ContextEpisode("ep2", 0, 0, "Y".repeat(800), 250)),
                                    1L,
                                    1L,
                                    0,
                                    null);
                    CompactionPolicy tightPolicy = new CompactionPolicy(400, 0.25, 0.15, 4096, 1);
                    ContextCompactionNode node =
                            new ContextCompactionNode(
                                    tightPolicy,
                                    new TokenCounter(),
                                    new ContextProjector(),
                                    artifactStore,
                                    EpisodeSummarizer.DETERMINISTIC,
                                    "",
                                    "");

                    NodeContext ctx =
                            NodeContexts.of(
                                    seed.threadId(),
                                    "run_cmp",
                                    GraphConstants.ROOT_NAMESPACE,
                                    "ckpt_cmp",
                                    "task_cmp",
                                    0,
                                    Map.of(),
                                    () -> false,
                                    CapabilityPolicy.defaults(),
                                    null,
                                    null,
                                    artifactStore,
                                    null,
                                    GraphStreamSink.NOOP,
                                    Map.of());
                    var outcome =
                            node.execute(
                                    new DefaultNodeStateView(
                                            Map.of(
                                                    CanonicalHistoryChannel.DEFAULT_NAME, history,
                                                    ContextCompactionNode.WORKING_CONTEXT_CHANNEL,
                                                            existing),
                                            Map.of(),
                                            Map.of()),
                                    ctx);
                    assertTrue(outcome instanceof StateUpdate);
                    StateUpdate update = (StateUpdate) outcome;
                    @SuppressWarnings("unchecked")
                    List<CanonicalHistoryEntry> offloaded =
                            (List<CanonicalHistoryEntry>)
                                    update.writes().get(CanonicalHistoryChannel.DEFAULT_NAME);
                    assertNotNull(offloaded);
                    assertEquals(2, offloaded.size());
                    assertTrue(offloaded.get(0).metadata().containsKey("attachment_artifact_ref"));
                    assertTrue(offloaded.get(1).metadata().containsKey("reasoning_artifact_ref"));

                    WorkingContextView nextView =
                            (WorkingContextView)
                                    update.writes()
                                            .get(ContextCompactionNode.WORKING_CONTEXT_CHANNEL);
                    assertEquals("fallback", nextView.lastCompactionStage());
                    assertEquals(1, nextView.episodes().size());
                    assertTrue(nextView.workingLedger().containsKey("goal"));
                });
    }

    @Test
    void graphStore_enforcesRbacSqlPushdownAndPutPermissionCheck() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "stage_cd_store",
                pg -> {
                    PostgresGraphStore store = pg.graphStore();
                    StoreAccessContext alice =
                            StoreAccessContext.user(
                                    "alice", "default", Set.of("dept_eng"), Set.of("USER"));
                    StoreAccessContext bob =
                            StoreAccessContext.user(
                                    "bob", "default", Set.of("dept_hr"), Set.of("USER"));

                    store.put(
                            List.of("org", "default", "users", "alice", "memories"),
                            "m1",
                            Map.of("content", "Alice secret project note"),
                            Map.of(),
                            Map.of("owner_id", "alice"),
                            alice);

                    assertThrows(
                            SecurityException.class,
                            () ->
                                    store.put(
                                            List.of("org", "default", "users", "alice", "memories"),
                                            "m1",
                                            Map.of("content", "Bob tampered"),
                                            Map.of(),
                                            Map.of("owner_id", "bob"),
                                            bob));

                    List<StoreItem> aliceList =
                            store.listByPrefix(List.of("org", "default", "users"), 10, alice);
                    List<StoreItem> bobList =
                            store.listByPrefix(List.of("org", "default", "users"), 10, bob);
                    assertEquals(1, aliceList.size());
                    assertTrue(bobList.isEmpty());

                    List<StoreSearchHit> aliceSearch =
                            store.search(List.of("org", "default"), "secret", Map.of(), 10, alice);
                    List<StoreSearchHit> bobSearch =
                            store.search(List.of("org", "default"), "secret", Map.of(), 10, bob);
                    assertEquals(1, aliceSearch.size());
                    assertTrue(bobSearch.isEmpty());

                    assertEquals(
                            List.of(
                                    "org",
                                    "org/default",
                                    "org/default/users",
                                    "org/default/users/alice"),
                            QdrantGraphStoreVectorIndex.expandNamespacePrefixes(
                                    "org/default/users/alice"));
                });
    }

    @Test
    void capabilityPolicyAndBuiltInTopologiesAndEvalIsolationAndCqrsInterruptCard_workEndToEnd()
            throws Exception {
        ApprovalOverrideRule rule =
                new ApprovalOverrideRule(
                        "*",
                        Map.of(),
                        true,
                        Map.of("mode", "ROLE_GROUP", "role_ids", List.of("SUPER_ADMIN")),
                        "input.amount > 1000",
                        "write");
        ToolAccessQuery writeQuery =
                new ToolAccessQuery(
                        "mcp_pay",
                        "create_payment",
                        "srv1",
                        Set.of(),
                        false,
                        false,
                        "write_irreversible");
        ToolAccessQuery readQuery =
                new ToolAccessQuery(
                        "mcp_get", "get_payment", "srv1", Set.of(), false, false, "read_only");
        CelApprovalConditionEvaluator evaluator = new CelApprovalConditionEvaluator();
        assertTrue(rule.matches(writeQuery, Map.of("amount", 5000), evaluator));
        assertFalse(rule.matches(writeQuery, Map.of("amount", 500), evaluator));
        assertFalse(rule.matches(readQuery, Map.of("amount", 5000), evaluator));

        CelExpressionEngine tplCelEngine = new CelExpressionEngine();
        DeclarativeGraphCompiler tplCompiler =
                new DeclarativeGraphCompiler(
                        tplCelEngine, new DeclarativeNodeActionRegistry(List.of()));
        assertEquals(4, BuiltInDeclarativeTemplateCatalog.templates().size());
        BuiltInDeclarativeTemplateCatalog.templates()
                .forEach(entry ->
                        assertTrue(
                                tplCompiler
                                        .compile(
                                                "chk_" + entry.slug(),
                                                tplCompiler.fromMap(entry.spec()),
                                                GraphReferenceLookup.permissive(),
                                                true)
                                        .valid()));

        assertNotNull(NodeInterceptorChain.defaults());

        ExecutionOverrides isolated =
                new ExecutionOverrides(
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        EvalToolExecutionMode.ISOLATED_LIVE,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        new IsolatedEnvironmentConfig(
                                "eval_isolated_01",
                                "http://127.0.0.1:18080",
                                "tok",
                                Map.of("srv_payroll", "http://127.0.0.1:19090/mcp")));
        EvalExecutionOverrides.validate(isolated);
        Map<String, Object> routing = EvalExecutionOverrides.resolveRuntimeRouting(isolated);
        assertEquals("ISOLATED_LIVE", routing.get("eval_tool_execution_mode"));
        assertEquals("eval_isolated_01", routing.get("eval_isolated_db_schema"));

        GraphPostgresTestSupport.withIsolatedSchema(
                "stage_cd_cqrs",
                pg -> {
                    pg.seedUser("usr_cqrs");
                    CompiledGraph dummy =
                            new StateGraphBuilder()
                                    .channel(LastValueChannel.of("out", String.class, ""))
                                    .addNode("n", (s, c) -> StateUpdate.empty())
                                    .addEdge("n", GraphConstants.END)
                                    .entryPoint("n")
                                    .compile("gv_cqrs_v1");
                    pg.seedGraphVersion(dummy, "usr_cqrs");
                    var seed = pg.seedThreadAndBranch("usr_cqrs", "gv_cqrs_v1");
                    GraphRunEntity run =
                            pg.enqueueRun(
                                    seed.threadId(),
                                    seed.branchId(),
                                    "gv_cqrs_v1",
                                    GraphRunTriggerType.USER_MESSAGE,
                                    null,
                                    Map.of(),
                                    3);

                    PostgresCqrsProjector projector =
                            new PostgresCqrsProjector(
                                    pg.conversationMessageViewMapper(),
                                    pg.toolCallAuditMapper(),
                                    pg.runStepMetricMapper(),
                                    pg.threadBranchMapper());
                    ExecutionRuntimeContext ctx =
                            ExecutionRuntimeContexts.of(
                                    run.getId(),
                                    seed.threadId(),
                                    seed.branchId(),
                                    "worker-1",
                                    1L,
                                    new CancellationToken(run.getId(), "worker-1", 1L),
                                    GraphStreamSink.NOOP,
                                    Instant.now().plusSeconds(60),
                                    null,
                                    null,
                                    null,
                                    CapabilityPolicy.defaults(),
                                    null,
                                    null,
                                    null);
                    var interrupt =
                            new BubbledInterrupt(
                                    GraphConstants.ROOT_NAMESPACE,
                                    "ckpt_int_1",
                                    "task_1",
                                    new InterruptSpec(
                                            "int_card_1",
                                            InterruptType.TOOL_APPROVAL,
                                            Map.of("title", "审批转账"),
                                            Map.of(),
                                            Map.of("mode", "SESSION_OWNER")));
                    projector.projectInterrupt(
                            ctx.identity(),
                            new InterruptCommitRequest(
                                    seed.threadId(),
                                    seed.branchId(),
                                    GraphConstants.ROOT_NAMESPACE,
                                    "ckpt_int_1",
                                    null,
                                    "gv_cqrs_v1",
                                    1,
                                    Map.of(),
                                    Set.of(),
                                    Map.of(),
                                    Map.of(),
                                    NextFrontier.empty(),
                                    Map.of(),
                                    List.of(interrupt),
                                    List.of(),
                                    List.of(),
                                    List.of()));
                    List<ConversationMessageViewEntity> views =
                            pg.conversationMessageViewMapper()
                                    .listAncestorChainMessages(seed.threadId(), seed.branchId());
                    assertEquals(1, views.size());
                    assertEquals("INTERACTION", views.getFirst().getRole());
                    assertEquals("PENDING", views.getFirst().getStatus());
                });
    }
}
