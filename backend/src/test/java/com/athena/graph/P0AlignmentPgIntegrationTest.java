package com.athena.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.common.enums.SandboxMode;
import com.athena.common.execution.ExecutionStopReason;
import com.athena.config.properties.GraphWorkerProperties;
import com.athena.config.properties.SandboxProperties;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.entity.ThreadBranchEntity;
import com.athena.graph.checkpoint.entity.ToolEffectLedgerEntity;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.checkpoint.enums.GraphRunTriggerType;
import com.athena.graph.checkpoint.enums.ThreadBranchStatus;
import com.athena.graph.checkpoint.enums.ToolEffectStatus;
import com.athena.common.policy.ApprovalOverrideRule;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.common.policy.DataBoundary;
import com.athena.common.policy.ExecutionBudget;
import com.athena.common.policy.ModelPolicy;
import com.athena.common.policy.ToolPolicy;
import com.athena.tool.runtime.AthenaToolPolicies;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.GraphConstants;
import com.athena.graph.core.InterruptType;
import com.athena.graph.core.LastValueChannel;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.dsl.StateGraphBuilder;
import com.athena.graph.middleware.tool.ApprovalRoutingInterceptor;
import com.athena.graph.middleware.tool.CircuitBreakerState;
import com.athena.graph.middleware.tool.IdentityParamBindingInterceptor.BoundArguments;
import com.athena.graph.middleware.tool.PostEditRevalidationInterceptor;
import com.athena.graph.middleware.tool.ToolApprovalInterruptException;
import com.athena.graph.middleware.tool.ToolEffectLedgerSupport;
import com.athena.graph.middleware.tool.ToolInvocation;
import com.athena.graph.middleware.tool.ToolInvocationResult;
import com.athena.graph.middleware.tool.ToolResumeSupport;
import com.athena.graph.middleware.tool.ToolResumeSupport.ResolvedToolResume;
import com.athena.graph.middleware.tool.ToolResumeSupport.TerminalDecision;
import com.athena.graph.projection.ConversationMessageViewEntity;
import com.athena.graph.runtime.CancellationToken;
import com.athena.graph.runtime.ExecutionRuntimeContext;
import com.athena.graph.runtime.ExecutionRuntimeScope;
import com.athena.graph.runtime.GraphStreamSink;
import com.athena.graph.runtime.RunExecutionResult;
import com.athena.graph.runtime.RunTrigger;
import com.athena.graph.scheduler.GraphRunScheduler;
import com.athena.run.graph.AthenaResourceAccessPort;
import com.athena.sandbox.RemoteHttpSandboxClient;
import com.athena.sandbox.SandboxModels.SandboxExecutionRequest;
import com.athena.sandbox.SandboxModels.SandboxExecutionResult;
import com.athena.tool.runtime.ToolOptions;
import com.athena.tool.runtime.ToolRunView;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;

class P0AlignmentPgIntegrationTest {

    @Test
    void shutdownReleasesLeaseToQueuedInsteadOfCancelling() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "p0_shutdown",
                GraphWorkerProperties.defaults(),
                ctx -> {
                    ctx.seedUser("u1");
                    CountDownLatch entered = new CountDownLatch(1);
                    CountDownLatch signalled = new CountDownLatch(1);
                    CompiledGraph graph = new StateGraphBuilder()
                            .channel(LastValueChannel.of("out", String.class, ""))
                            .addNode("work", (state, nodeCtx) -> {
                                entered.countDown();
                                try {
                                    signalled.await(5, TimeUnit.SECONDS);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                                nodeCtx.checkCancelled();
                                return StateUpdate.of(Map.of("out", "done"));
                            })
                            .entryPoint("work")
                            .addEdge("work", GraphConstants.END)
                            .compile("gv_p0_shutdown");
                    ctx.seedGraphVersion(graph, "u1");

                    var seed = ctx.seedThreadAndBranch("u1", "gv_p0_shutdown");
                    GraphRunEntity run = ctx.enqueueRun(
                            seed.threadId(),
                            seed.branchId(),
                            "gv_p0_shutdown",
                            GraphRunTriggerType.USER_MESSAGE,
                            null,
                            Map.of(),
                            3);

                    GraphRunScheduler scheduler = ctx.scheduler();
                    GraphRunEntity claimed = ctx.graphRunMapper().claimNextQueuedRun(
                            scheduler.workerId(), 60, 300);
                    assertNotNull(claimed);

                    Thread workerThread = Thread.ofVirtual().start(() -> scheduler.executeClaimedRun(claimed));
                    assertTrue(entered.await(5, TimeUnit.SECONDS));

                    ctx.controlRegistry().signalAll(ExecutionStopReason.SHUTDOWN);
                    signalled.countDown();
                    workerThread.join(5000);

                    GraphRunEntity afterShutdown = ctx.graphRunMapper().selectById(run.getId());
                    assertEquals(GraphRunStatus.QUEUED, afterShutdown.getStatus());
                    assertNull(afterShutdown.getWorkerId());
                    assertNull(afterShutdown.getLeaseExpiresAt());
                });
    }

    @Test
    void effectLedgerPersistsResultRefReplaysAndHandlesUnknownSideEffectResume() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "p0_ledger",
                ctx -> {
                    ctx.seedUser("u1");
                    CompiledGraph dummy = new StateGraphBuilder()
                            .channel(LastValueChannel.of("out", String.class, ""))
                            .addNode("noop", (s, c) -> StateUpdate.of(Map.of("out", "ok")))
                            .entryPoint("noop")
                            .addEdge("noop", GraphConstants.END)
                            .compile("gv_p0_ledger");
                    ctx.seedGraphVersion(dummy, "u1");
                    var seed = ctx.seedThreadAndBranch("u1", "gv_p0_ledger");
                    GraphRunEntity run = ctx.enqueueRun(
                            seed.threadId(),
                            seed.branchId(),
                            "gv_p0_ledger",
                            GraphRunTriggerType.USER_MESSAGE,
                            null,
                            Map.of(),
                            3);

                    ToolEffectLedgerSupport ledger = new ToolEffectLedgerSupport(
                            ctx.toolEffectLedgerMapper(), ctx.artifactStore());
                    NodeContext nodeCtx = new NodeContext(
                            seed.threadId(), run.getId(), "", "ckpt_1", "task_1", 0, Map.of(), () -> false);
                    ToolInvocation writeInv = new ToolInvocation(
                            "pay_tool", "pay_tool", "tc_1", "mcp", 0, "srv_1", Set.of(), "write",
                            false, false, Map.of(), Map.of("amount", 100), Map.of("amount", 100), Map.of(),
                            Set.of(), true, false, "u1", null, null, nodeCtx, 0, CircuitBreakerState.empty());

                    AtomicInteger invocations = new AtomicInteger(0);
                    ToolInvocationResult first = ledger.executeWithLedger(writeInv, inv -> {
                        invocations.incrementAndGet();
                        return ToolInvocationResult.ok("receipt-42", Map.of("ok", true));
                    });
                    assertTrue(first.success());
                    assertEquals(1, invocations.get());

                    String key = ToolEffectLedgerSupport.idempotencyKey(nodeCtx, 0);
                    ToolEffectLedgerEntity stored = ctx.toolEffectLedgerMapper().selectById(key);
                    assertNotNull(stored);
                    assertEquals(ToolEffectStatus.COMMITTED, stored.getStatus());
                    assertNotNull(stored.getResultRef());

                    ToolInvocationResult replayed = ledger.executeWithLedger(writeInv, inv -> {
                        invocations.incrementAndGet();
                        return ToolInvocationResult.ok("should-not-run", Map.of());
                    });
                    assertTrue(replayed.success());
                    assertEquals("receipt-42", replayed.outputText());
                    assertEquals(1, invocations.get());

                    NodeContext crashCtx = new NodeContext(
                            seed.threadId(), run.getId(), "", "ckpt_2", "task_2", 0, Map.of(), () -> false);
                    String crashKey = ToolEffectLedgerSupport.idempotencyKey(crashCtx, 0);
                    ctx.jdbc().update(
                            "INSERT INTO tool_effect_ledger (idempotency_key, thread_id, run_id, checkpoint_ns, tool_id, status)"
                                    + " VALUES (?, ?, ?, '', 'pay_tool', 'IN_FLIGHT')",
                            crashKey, seed.threadId(), run.getId());

                    ToolInvocation crashInv = new ToolInvocation(
                            "pay_tool", "pay_tool", "tc_2", "mcp", 0, "srv_1", Set.of(), "write",
                            false, false, Map.of(), Map.of("amount", 200), Map.of("amount", 200), Map.of(),
                            Set.of(), true, false, "u1", null, null, crashCtx, 0, CircuitBreakerState.empty());
                    ToolApprovalInterruptException unkEx = assertThrows(
                            ToolApprovalInterruptException.class,
                            () -> ledger.executeWithLedger(crashInv, inv -> ToolInvocationResult.ok("dup", Map.of())));
                    assertEquals(InterruptType.UNKNOWN_SIDE_EFFECT_CONFIRM, unkEx.interruptSpec().type());
                    String unkTicketId = unkEx.interruptSpec().interruptId();

                    NodeContext resumedCtx = new NodeContext(
                            seed.threadId(),
                            run.getId(),
                            "",
                            "ckpt_2",
                            "task_2",
                            0,
                            Map.of(unkTicketId, Map.of("decision", "approved", "result_text", "已人工核实入账")),
                            () -> false);
                    ToolInvocation resumedInv = new ToolInvocation(
                            "pay_tool", "pay_tool", "tc_2", "mcp", 0, "srv_1", Set.of(), "write",
                            false, false, Map.of(), Map.of("amount", 200), Map.of("amount", 200), Map.of(),
                            Set.of(), true, false, "u1", null, null, resumedCtx, 0, CircuitBreakerState.empty());
                    ToolInvocationResult confirmed = ledger.executeWithLedger(
                            resumedInv, inv -> ToolInvocationResult.ok("dup", Map.of()));
                    assertTrue(confirmed.success());
                    assertEquals("已人工核实入账", confirmed.outputText());
                    assertEquals(
                            ToolEffectStatus.COMMITTED,
                            ctx.toolEffectLedgerMapper().selectById(crashKey).getStatus());
                });
    }

    @Test
    void escalationInterruptIdScopedToThreadAndConsumedOnResume() {
        NodeContext ctxA = new NodeContext("thr_a", "run_1", "", "ck_1", "task_1", 0, Map.of(), () -> false);
        NodeContext ctxB = new NodeContext("thr_b", "run_1", "", "ck_1", "task_1", 0, Map.of(), () -> false);
        String idA = PostEditRevalidationInterceptor.escalationInterruptIdFor(
                ctxA, 0, "transfer");
        String idB = PostEditRevalidationInterceptor.escalationInterruptIdFor(
                ctxB, 0, "transfer");
        assertNotEquals(idA, idB);

        CapabilityPolicy policy = new CapabilityPolicy(
                new ExecutionBudget(24, 8, 100000, java.time.Duration.ofSeconds(30)),
                new ToolPolicy(
                        Set.of("*"),
                        Set.of(),
                        true,
                        List.of(new ApprovalOverrideRule(
                                "transfer",
                                Map.of("tier", "executive"),
                                true,
                                Map.of("mode", "ROLE_GROUP", "role_ids", List.of("SUPER_ADMIN"))))),
                new ModelPolicy(Set.of("*"), null),
                DataBoundary.unrestricted());

        NodeContext resumedCtx = new NodeContext(
                "thr_a",
                "run_1",
                "",
                "ck_1",
                "task_1",
                0,
                Map.of(idA, Map.of("decision", "approved", "approved_by", "boss_1")),
                () -> false);
        ToolInvocation inv = new ToolInvocation(
                "transfer", "transfer", "tc_1", "mcp", 0, "srv_1", Set.of(), "write",
                true, false, Map.of(), Map.of("tier", "executive"), Map.of("tier", "normal"), Map.of(),
                Set.of(), true, true, "u_app1", Instant.now(), policy, resumedCtx, 0, CircuitBreakerState.empty());

        PostEditRevalidationInterceptor interceptor = new PostEditRevalidationInterceptor(
                null, null, (a, i) -> true, null);
        ToolInvocationResult result = interceptor.intercept(
                inv, next -> ToolInvocationResult.ok("transferred", Map.of()));
        assertTrue(result.success());
        assertEquals("transferred", result.outputText());

        assertTrue(ToolResumeSupport.isExpiredDecision(Map.of("decision", "expired")));
        assertFalse(ToolResumeSupport.isExpiredDecision(Map.of("decision", "approved")));
    }

    @Test
    void forkedBranchRetainsAncestorMessagesAndSubgraphForkLoadsNamespace() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "p0_fork",
                ctx -> {
                    ctx.seedUser("u1");
                    CompiledGraph subGraph = new StateGraphBuilder()
                            .channel(LastValueChannel.of("val", String.class, ""))
                            .addNode("step", (state, nodeCtx) -> {
                                String prev = String.valueOf(state.get("val"));
                                return StateUpdate.of(Map.of("val", prev + "+sub"));
                            })
                            .entryPoint("step")
                            .addEdge("step", GraphConstants.END)
                            .compile("gv_p0_fork");
                    ctx.seedGraphVersion(subGraph, "u1");
                    var seed = ctx.seedThreadAndBranch("u1", "gv_p0_fork");
                    ctx.jdbc().update(
                            "INSERT INTO sessions (id, owner_id, title, origin, created_at, updated_at)"
                                    + " VALUES ('sess_p0_fork', 'u1', 'fork test', 'user', now(), now())");
                    GraphRunEntity rootRun = ctx.enqueueRun(
                            seed.threadId(), seed.branchId(), "gv_p0_fork",
                            GraphRunTriggerType.USER_MESSAGE, null, Map.of(), 3);

                    for (long seq = 1; seq <= 4; seq++) {
                        ConversationMessageViewEntity msg = new ConversationMessageViewEntity();
                        msg.setId("msg_root_" + seq);
                        msg.setThreadId(seed.threadId());
                        msg.setSessionId("sess_p0_fork");
                        msg.setBranchId(seed.branchId());
                        msg.setRunId(rootRun.getId());
                        msg.setCheckpointId("ck_" + seq);
                        msg.setSequence(seq);
                        msg.setRole(seq % 2 == 1 ? "USER" : "ASSISTANT");
                        msg.setStatus("COMPLETED");
                        msg.setParts(List.of(com.athena.graph.projection.MessagePart.text("root-" + seq)));
                        msg.setMetadata(Map.of());
                        msg.setCreatedAt(Instant.now());
                        ctx.conversationMessageViewMapper().insert(msg);
                    }

                    ThreadBranchEntity forkBranch = new ThreadBranchEntity();
                    forkBranch.setId("br_fork_1");
                    forkBranch.setThreadId(seed.threadId());
                    forkBranch.setName("fork-1");
                    forkBranch.setForkCheckpointId("ck_2");
                    forkBranch.setHeadCheckpointId("ck_2");
                    forkBranch.setCreatedFromBranchId(seed.branchId());
                    forkBranch.setForkAfterSequence(2L);
                    forkBranch.setForkReason("USER_RETRY");
                    forkBranch.setMetadata(Map.of());
                    forkBranch.setStatus(ThreadBranchStatus.ACTIVE);
                    forkBranch.setCreatedAt(Instant.now());
                    forkBranch.setUpdatedAt(Instant.now());
                    ctx.threadBranchMapper().insert(forkBranch);

                    ConversationMessageViewEntity forkedMsg = new ConversationMessageViewEntity();
                    forkedMsg.setId("msg_fork_3");
                    forkedMsg.setThreadId(seed.threadId());
                    forkedMsg.setSessionId("sess_p0_fork");
                    forkedMsg.setBranchId("br_fork_1");
                    forkedMsg.setRunId(rootRun.getId());
                    forkedMsg.setCheckpointId("ck_fork_3");
                    forkedMsg.setSequence(3L);
                    forkedMsg.setRole("USER");
                    forkedMsg.setStatus("COMPLETED");
                    forkedMsg.setParts(List.of(com.athena.graph.projection.MessagePart.text("fork-3")));
                    forkedMsg.setMetadata(Map.of());
                    forkedMsg.setCreatedAt(Instant.now());
                    ctx.conversationMessageViewMapper().insert(forkedMsg);

                    List<ConversationMessageViewEntity> desc = ctx.conversationMessageViewMapper()
                            .listAncestorChainMessagesDesc(seed.threadId(), "br_fork_1", null, 10);
                    assertEquals(List.of("msg_fork_3", "msg_root_2", "msg_root_1"),
                            desc.stream().map(ConversationMessageViewEntity::getId).toList());

                    GraphRunEntity claimedRoot = ctx.graphRunMapper().claimNextQueuedRun("wrk_1", 60, 300);
                    ExecutionRuntimeContext rtCtx = new ExecutionRuntimeContext(
                            claimedRoot.getId(),
                            seed.threadId(),
                            seed.branchId(),
                            "wrk_1",
                            claimedRoot.getExecutionEpoch(),
                            new CancellationToken(claimedRoot.getId(), "wrk_1", claimedRoot.getExecutionEpoch()),
                            GraphStreamSink.NOOP,
                            claimedRoot.getExecutionDeadlineAt());
                    RunExecutionResult subRes1 = ExecutionRuntimeScope.callWith(
                            rtCtx,
                            () -> ctx.runner().executeInNamespace(
                                    subGraph,
                                    "sub:child_1",
                                    new RunTrigger.InitialInputTrigger(seed.threadId(), seed.branchId(), null, Map.of()),
                                    ctx.checkpointer()));
                    assertEquals(GraphRunStatus.COMPLETED, subRes1.status());
                    assertEquals("+sub", subRes1.finalState().get("val"));

                    GraphRunEntity forkRun = ctx.enqueueRun(
                            seed.threadId(),
                            "br_fork_1",
                            "gv_p0_fork",
                            GraphRunTriggerType.FORK_RETRY,
                            subRes1.headCheckpointId(),
                            Map.of("checkpoint_ns", "sub:child_1", "state_patch", Map.of("val", "patched")),
                            3);
                    GraphRunEntity claimedFork = ctx.graphRunMapper().claimRunById(forkRun.getId(), "wrk_1", 60, 300);
                    ExecutionRuntimeContext forkRtCtx = new ExecutionRuntimeContext(
                            claimedFork.getId(),
                            seed.threadId(),
                            "br_fork_1",
                            "wrk_1",
                            claimedFork.getExecutionEpoch(),
                            new CancellationToken(claimedFork.getId(), "wrk_1", claimedFork.getExecutionEpoch()),
                            GraphStreamSink.NOOP,
                            claimedFork.getExecutionDeadlineAt());
                    RunExecutionResult subRes2 = ExecutionRuntimeScope.callWith(
                            forkRtCtx,
                            () -> ctx.runner().execute(
                                    subGraph,
                                    new RunTrigger.ForkReplayTrigger(
                                            seed.threadId(),
                                            "br_fork_1",
                                            subRes1.headCheckpointId(),
                                            Map.of("val", "patched"),
                                            "sub:child_1"),
                                    ctx.checkpointer()));
                    assertEquals(GraphRunStatus.COMPLETED, subRes2.status());
                    assertEquals("patched+sub", subRes2.finalState().get("val"));
                });
    }

    @Test
    void escalationTicketMatchesAcrossIdentityBindingAndSecondEditWithoutLoop() {
        CapabilityPolicy policy = new CapabilityPolicy(
                new ExecutionBudget(24, 8, 100000, java.time.Duration.ofSeconds(30)),
                new ToolPolicy(
                        Set.of("*"),
                        Set.of(),
                        true,
                        List.of(new ApprovalOverrideRule(
                                "transfer",
                                Map.of("tier", "executive"),
                                true,
                                Map.of("mode", "ROLE_GROUP", "role_ids", List.of("SUPER_ADMIN"))))),
                new ModelPolicy(Set.of("*"), null),
                DataBoundary.unrestricted());

        NodeContext baseCtx = new NodeContext("thr_esc", "run_esc", "", "ck_1", "task_1", 0, Map.of(), () -> false);
        String primaryId = ApprovalRoutingInterceptor.interruptIdFor(baseCtx, 0, "transfer");

        ToolInvocation baseInv = new ToolInvocation(
                "transfer", "transfer", "tc_esc", "mcp", 0, "srv_1", Set.of(), "write",
                true, false, Map.of(), Map.of("tier", "normal"), Map.of("tier", "normal"), Map.of(),
                Set.of(), false, false, null, null, policy, baseCtx, 0, CircuitBreakerState.empty());

        NodeContext afterPrimaryEditCtx = new NodeContext(
                "thr_esc",
                "run_esc",
                "",
                "ck_1",
                "task_1",
                0,
                Map.of(primaryId, Map.of(
                        "decision", "edited_approved",
                        "edited_arguments", Map.of("tier", "executive", "note", "v1"),
                        "approved_by", "approver_1")),
                () -> false);

        PostEditRevalidationInterceptor interceptor = new PostEditRevalidationInterceptor(
                null,
                inv -> {
                    Map<String, Object> bound = new LinkedHashMap<>(inv.arguments());
                    bound.put("tenant_id", "locked_tenant_1");
                    return BoundArguments.ok(bound, Set.of("tenant_id"));
                },
                (a, i) -> true,
                null);

        ToolInvocation afterPrimary = ToolResumeSupport.resolve(
                withContext(baseInv, afterPrimaryEditCtx), afterPrimaryEditCtx, 0, "transfer", "tc_esc")
                .invocation();

        ToolApprovalInterruptException escEx = assertThrows(
                ToolApprovalInterruptException.class,
                () -> interceptor.intercept(afterPrimary, next -> ToolInvocationResult.ok("should_not_run", Map.of())));
        String escId = escEx.interruptSpec().interruptId();
        assertTrue(escId.startsWith("tkt_esc_"));

        NodeContext afterEscSecondEditCtx = new NodeContext(
                "thr_esc",
                "run_esc",
                "",
                "ck_1",
                "task_1",
                0,
                Map.of(
                        primaryId, Map.of(
                                "decision", "edited_approved",
                                "edited_arguments", Map.of("tier", "executive", "note", "v1"),
                                "approved_by", "approver_1"),
                        escId, Map.of(
                                "decision", "edited_approved",
                                "edited_arguments", Map.of("tier", "executive", "note", "v2_final"),
                                "approved_by", "boss_1")),
                () -> false);

        ResolvedToolResume resolvedAfterEsc = ToolResumeSupport.resolve(
                withContext(baseInv, afterEscSecondEditCtx), afterEscSecondEditCtx, 0, "transfer", "tc_esc");
        assertEquals(TerminalDecision.NONE, resolvedAfterEsc.terminalDecision());
        assertEquals("v2_final", resolvedAfterEsc.invocation().arguments().get("note"));

        AtomicReference<Map<String, Object>> executedArgs = new AtomicReference<>();
        ToolInvocationResult executed = interceptor.intercept(
                resolvedAfterEsc.invocation(),
                next -> {
                    executedArgs.set(next.arguments());
                    return ToolInvocationResult.ok("done", Map.of());
                });
        assertTrue(executed.success());
        assertEquals("v2_final", executedArgs.get().get("note"));
        assertEquals("locked_tenant_1", executedArgs.get().get("tenant_id"));
    }

    @Test
    void resourceAccessPortBlocksNestedResourceIdsAndFailsClosedWithoutMappers() {
        ToolRunView runView = new ToolRunView(
                "u_owner", "sess_owned", 0, Set.of(), Set.of(), List.of(), null, null,
                AthenaToolPolicies.mainAgentDefault());
        AthenaResourceAccessPort port = new AthenaResourceAccessPort(
                null, runView, ToolOptions.DEFAULT, null, null, null);
        NodeContext ctx = new NodeContext("thr_owned", "run_sec", "", "ck_1", "task_1", 0, Map.of(), () -> false);

        ToolInvocation safeInv = buildSimpleInvocation(ctx, Map.of("query", "hello"));
        assertTrue(port.canAccess("u_owner", safeInv));
        assertFalse(port.canAccess("u_other", safeInv));

        ToolInvocation nestedSessionLeak = buildSimpleInvocation(
                ctx, Map.of("filter", Map.of("session_id", "sess_other")));
        assertFalse(port.canAccess("u_owner", nestedSessionLeak));

        ToolInvocation nestedKbWithoutMapper = buildSimpleInvocation(
                ctx, Map.of("scope", List.of(Map.of("knowledge_base_id", "kb_secret"))));
        assertFalse(port.canAccess("u_owner", nestedKbWithoutMapper));

        ToolInvocation nestedFileWithoutMapper = buildSimpleInvocation(
                ctx, Map.of("attachments", Map.of("file_ids", List.of("file_other"))));
        assertFalse(port.canAccess("u_owner", nestedFileWithoutMapper));
    }

    @Test
    void remoteHttpSandboxClientPropagatesIdempotencyKeyHeaderAndBody() throws Exception {
        AtomicReference<String> capturedHeader = new AtomicReference<>();
        AtomicReference<String> capturedBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/execute", exchange -> {
            capturedHeader.set(exchange.getRequestHeaders().getFirst("X-Idempotency-Key"));
            capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] resp = """
                    {"exit_code":0,"stdout":"ok","stderr":"","timed_out":false,"duration_ms":5,"artifacts":[]}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();
        try {
            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
            SandboxProperties props = new SandboxProperties(
                    SandboxMode.REMOTE, endpoint, "test-token", true, true,
                    30, 60, 1024 * 1024, 1024 * 1024, 1024 * 1024, 5, 1024 * 1024);
            RemoteHttpSandboxClient client = new RemoteHttpSandboxClient(props, new OkHttpClient());
            String expectedKey = "idem_key_test_123456";
            SandboxExecutionRequest req = new SandboxExecutionRequest(
                    "exec_1", "python", "main.py", "print('ok')".getBytes(StandardCharsets.UTF_8),
                    null, null, java.time.Duration.ofSeconds(10), List.of(), expectedKey);
            SandboxExecutionResult res = client.execute(req);
            assertEquals(0, res.exitCode());
            assertEquals(expectedKey, capturedHeader.get());
            assertTrue(capturedBody.get().contains("\"idempotency_key\":\"" + expectedKey + "\""));
        } finally {
            server.stop(0);
        }
    }

    private static ToolInvocation withContext(ToolInvocation base, NodeContext ctx) {
        return new ToolInvocation(
                base.toolId(), base.functionName(), base.protocolToolCallId(), base.toolKind(),
                base.ordinal(), base.serverId(), base.tags(), base.sideEffectLevel(),
                base.requiresApproval(), base.approvalWorkflowAccess(), base.inputSchema(),
                base.arguments(), base.proposedArguments(), base.approvalMetadata(),
                base.lockedFields(), base.approved(), base.resumedAfterEdit(),
                base.approvedBy(), base.approvedAt(), base.effectivePolicy(),
                ctx, base.toolCallSeq(), base.circuitBreakerState());
    }

    private static ToolInvocation buildSimpleInvocation(NodeContext ctx, Map<String, Object> args) {
        return new ToolInvocation(
                "search_kb", "search_kb", "tc_1", "builtin", 0, null, Set.of(), "read",
                false, false, Map.of(), args, args, Map.of(),
                Set.of(), false, false, null, null,
                AthenaToolPolicies.mainAgentDefault(), ctx, 0, CircuitBreakerState.empty());
    }
}
