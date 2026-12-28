package com.athena.graph.topology;

import com.athena.conversation.workflow.ConversationGraphFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.graph.GraphPostgresTestSupport;
import com.athena.graph.GraphPostgresTestSupport.GraphTestContext.ThreadSeed;
import com.athena.graph.checkpoint.LeasedCheckpointStore;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.entity.InterruptTicketEntity;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.checkpoint.enums.GraphRunTriggerType;
import com.athena.graph.checkpoint.model.InterruptCommitRequest;
import com.athena.graph.checkpoint.model.NextFrontier;
import com.athena.graph.checkpoint.model.SuperstepCommitRequest;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.common.policy.ToolPolicy;
import com.athena.graph.core.Command;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.GraphConstants;
import com.athena.graph.core.InterruptType;
import com.athena.graph.core.LastValueChannel;
import com.athena.graph.core.Send;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.dsl.StateGraphBuilder;
import com.athena.tool.pipeline.ToolInterceptorChain;
import com.athena.tool.pipeline.ToolInvocation;
import com.athena.tool.pipeline.ToolInvocationResult;
import com.athena.graph.projection.ConversationMessageViewEntity;
import com.athena.graph.projection.CqrsProjectionHook;
import com.athena.graph.projection.RunStepMetricEntity;
import com.athena.graph.runtime.ExecutionRuntimeContext;
import com.athena.graph.runtime.ExecutionRuntimeScope;
import com.athena.conversation.workflow.ConversationGraphFactory.LlmTurnResponse;
import com.athena.llm.client.LlmToolCall;
import com.athena.llm.client.LlmUsage;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class CqrsProjectionAndTopologiesPgIntegrationTest {

    @Test
    void projectsConversationMessagesAuditsAndMetricsAtomicallyWithCheckpoints() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "graph_cqrs_proj",
                ctx -> {
                    ctx.seedUser("u1");
                    AtomicInteger llmCalls = new AtomicInteger(0);
                    CompiledGraph graph = ConversationGraphFactory.build(
                            new ConversationGraphFactory.Config(
                                    "gv_conv_cqrs",
                                    "You are Athena",
                                    "",
                                    null,
                                    null,
                                    CapabilityPolicy.defaults()
                                            .withToolPolicy(ToolPolicy.unrestricted()
                                                    .withAllowedTools(Set.of("echo"))),
                                    16,
                                    (msgs, nctx) -> {
                                        if (llmCalls.incrementAndGet() == 1) {
                                            return new LlmTurnResponse(
                                                    "",
                                                    List.of(new LlmToolCall("tc_1", "echo", "{\"msg\":\"hi\"}")),
                                                    new LlmUsage(10, 5, 15, 4),
                                                    12L);
                                        }
                                        return new LlmTurnResponse(
                                                "最终回复：hi",
                                                List.of(),
                                                new LlmUsage(20, 8, 28, 10),
                                                8L);
                                    },
                                    (call, seq, state, nctx) -> new ToolInvocation(
                                            "echo", "echo", null, Set.of(), "read",
                                            false, false, Map.of(), Map.of("msg", "hi"),
                                            Map.of("msg", "hi"), Set.of(), false, false,
                                            null, null, nctx.effectivePolicy(), nctx, seq),
                                    ToolInterceptorChain.standard(
                                            null,
                                            null,
                                            null,
                                            null,
                                            null,
                                            null,
                                            inv -> ToolInvocationResult.ok("echoed:hi", Map.of("status", "ok"))),
                                    Map.of()));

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
                    ctx.scheduler().executeClaimedRun(claimed);

                    assertEquals(GraphRunStatus.COMPLETED, ctx.graphRunMapper().selectById(run.getId()).getStatus());
                    List<ConversationMessageViewEntity> messages =
                            ctx.conversationMessageViewMapper().listByThreadAndBranch(seed.threadId(), seed.branchId());
                    assertEquals(1, messages.size());
                    assertEquals("ASSISTANT", messages.getFirst().getRole());

                    assertEquals(1, ctx.toolCallAuditMapper().listByRunId(run.getId()).size());
                    List<RunStepMetricEntity> metrics = ctx.runStepMetricMapper().listByRunId(run.getId());
                    assertTrue(metrics.size() >= 4);
                    assertTrue(metrics.stream().anyMatch(m -> "llm_node".equals(m.getNodeId()) && m.getInputTokens() == 10));

                    ThreadSeed rollbackSeed = ctx.seedThreadAndBranch("u1", graph.graphVersionId());
                    GraphRunEntity rollbackRun = ctx.enqueueRun(
                            rollbackSeed.threadId(),
                            rollbackSeed.branchId(),
                            graph.graphVersionId(),
                            GraphRunTriggerType.USER_MESSAGE,
                            null,
                            Map.of(),
                            3);
                    GraphRunEntity claimedRollback = ctx.graphRunMapper().claimRunById(rollbackRun.getId(), "wrk_rb", 30, 60);
                    CqrsProjectionHook failingHook = new CqrsProjectionHook() {
                        @Override
                        public void projectSuperstep(ExecutionRuntimeContext rt, SuperstepCommitRequest req) {
                            throw new IllegalStateException("simulated projection failure");
                        }

                        @Override
                        public void projectInterrupt(ExecutionRuntimeContext rt, InterruptCommitRequest req) {
                            throw new IllegalStateException("simulated projection failure");
                        }
                    };
                    LeasedCheckpointStore rollbackStore = new LeasedCheckpointStore(
                            ctx.graphRunMapper(),
                            ctx.threadBranchMapper(),
                            ctx.checkpointMapper(),
                            ctx.checkpointBlobMapper(),
                            ctx.checkpointWriteMapper(),
                            ctx.interruptTicketMapper(),
                            ctx.tx(),
                            ctx.codecRegistry(),
                            failingHook, null, null);
                    ExecutionRuntimeContext rbCtx = new ExecutionRuntimeContext(
                            claimedRollback.getId(),
                            rollbackSeed.threadId(),
                            rollbackSeed.branchId(),
                            "wrk_rb",
                            claimedRollback.getExecutionEpoch(),
                            null,
                            null,
                            null);
                    assertThrows(
                            IllegalStateException.class,
                            () -> ExecutionRuntimeScope.runWith(
                                    rbCtx,
                                    () -> rollbackStore.commitSuperstep(
                                            graph,
                                            new SuperstepCommitRequest(
                                                    rollbackSeed.threadId(),
                                                    rollbackSeed.branchId(),
                                                    "",
                                                    "ckpt_rb_1",
                                                    null,
                                                    graph.graphVersionId(),
                                                    0,
                                                    Map.of("final_answer", "should_rollback"),
                                                    Set.of("final_answer"),
                                                    Map.of(),
                                                    Map.of(),
                                                    NextFrontier.empty(),
                                                    Map.of()))));
                    assertEquals(
                            0,
                            ctx.checkpointMapper().listByThreadAndNs(rollbackSeed.threadId(), "").size());
                });
    }

    @Test
    void executesAllFourBuiltInMultiAgentTopologies() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "graph_topologies",
                ctx -> {
                    ctx.seedUser("u1");

                    CompiledGraph hrSpec = new StateGraphBuilder()
                            .channel(LastValueChannel.of("note", String.class, ""))
                            .addNode("work", (s, c) -> StateUpdate.of(Map.of("note", "hr_ok")))
                            .addEdge("work", GraphConstants.END)
                            .entryPoint("work")
                            .compile("gv_spec_hr");
                    CompiledGraph finSpec = new StateGraphBuilder()
                            .channel(LastValueChannel.of("note", String.class, ""))
                            .addNode("work", (s, c) -> StateUpdate.of(Map.of("note", "fin_ok")))
                            .addEdge("work", GraphConstants.END)
                            .entryPoint("work")
                            .compile("gv_spec_fin");

                    CompiledGraph mapReduce = BuiltInTopologies.supervisorMapReduce(
                            "gv_topo_mr",
                            s -> List.of(
                                    new Send("hr", Map.of("branch_id", "b_hr")),
                                    new Send("fin", Map.of("branch_id", "b_fin"))),
                            Map.of("hr", hrSpec, "fin", finSpec),
                            Set.of("b_hr", "b_fin"),
                            (s, c) -> StateUpdate.of(Map.of("final_summary", "merged_2")),
                            CapabilityPolicy.defaults());
                    ctx.seedGraphVersion(hrSpec, "u1");
                    ctx.seedGraphVersion(finSpec, "u1");
                    ctx.seedGraphVersion(mapReduce, "u1");
                    ThreadSeed sMr = ctx.seedThreadAndBranch("u1", mapReduce.graphVersionId());
                    GraphRunEntity rMr = ctx.enqueueRun(
                            sMr.threadId(), sMr.branchId(), mapReduce.graphVersionId(),
                            GraphRunTriggerType.USER_MESSAGE, null, Map.of(), 3);
                    ctx.scheduler().executeClaimedRun(ctx.graphRunMapper().claimRunById(rMr.getId(), "w1", 30, 60));
                    assertEquals(GraphRunStatus.COMPLETED, ctx.graphRunMapper().selectById(rMr.getId()).getStatus());

                    CompiledGraph swarm = BuiltInTopologies.swarmHandoff(
                            "gv_topo_swarm",
                            "agent_a",
                            Map.of(
                                    "agent_a", (s, c) -> Command.gotoNode("agent_b", Map.of("handoff_log", "a->b")),
                                    "agent_b", (s, c) -> Command.gotoNode(GraphConstants.END, Map.of("result", "done_by_b"))),
                            CapabilityPolicy.defaults(),
                            10);
                    ctx.seedGraphVersion(swarm, "u1");
                    ThreadSeed sSw = ctx.seedThreadAndBranch("u1", swarm.graphVersionId());
                    GraphRunEntity rSw = ctx.enqueueRun(
                            sSw.threadId(), sSw.branchId(), swarm.graphVersionId(),
                            GraphRunTriggerType.USER_MESSAGE, null, Map.of(), 3);
                    ctx.scheduler().executeClaimedRun(ctx.graphRunMapper().claimRunById(rSw.getId(), "w1", 30, 60));
                    assertEquals(GraphRunStatus.COMPLETED, ctx.graphRunMapper().selectById(rSw.getId()).getStatus());

                    CompiledGraph planExec = BuiltInTopologies.planAndExecute(
                            "gv_topo_plan",
                            (s, c) -> StateUpdate.of(Map.of("plan", List.of(Map.of("step", "draft")))),
                            plan -> plan.stream().map(step -> new Send("executor", step)).toList(),
                            (s, c) -> StateUpdate.of(Map.of("step_results", Map.of("step", s.inputPayload().get("step")))),
                            (s, c) -> Command.gotoNode(GraphConstants.END, Map.of("final_answer", "plan_done")),
                            CapabilityPolicy.defaults(),
                            16);
                    ctx.seedGraphVersion(planExec, "u1");
                    ThreadSeed sPl = ctx.seedThreadAndBranch("u1", planExec.graphVersionId());
                    GraphRunEntity rPl = ctx.enqueueRun(
                            sPl.threadId(), sPl.branchId(), planExec.graphVersionId(),
                            GraphRunTriggerType.USER_MESSAGE, null, Map.of(), 3);
                    ctx.scheduler().executeClaimedRun(ctx.graphRunMapper().claimRunById(rPl.getId(), "w1", 30, 60));
                    assertEquals(
                            GraphRunStatus.WAITING_FOR_INTERACTION,
                            ctx.graphRunMapper().selectById(rPl.getId()).getStatus());
                    InterruptTicketEntity tkt = ctx.interruptTicketMapper().selectPendingByRunId(rPl.getId()).getFirst();
                    assertEquals(InterruptType.PLAN_REVIEW, tkt.getInterruptType());
                    ctx.graphRunMapper().resumeWaitingRun(
                            rPl.getId(),
                            Map.of(
                                    "resume_payloads", Map.of(tkt.getId(), List.of(Map.of("step", "revised"))),
                                    "interrupt_namespaces", Map.of(tkt.getId(), tkt.getCheckpointNs())),
                            Instant.now());
                    ctx.scheduler().executeClaimedRun(ctx.graphRunMapper().claimRunById(rPl.getId(), "w2", 30, 60));
                    assertEquals(GraphRunStatus.COMPLETED, ctx.graphRunMapper().selectById(rPl.getId()).getStatus());

                    CompiledGraph actorCritic = BuiltInTopologies.actorCritic(
                            "gv_topo_ac",
                            (s, c) -> {
                                int rev = (s.get("revision") instanceof Number n ? n.intValue() : 0) + 1;
                                return StateUpdate.of(Map.of("draft", "v" + rev, "revision", rev));
                            },
                            (s, c) -> {
                                int rev = s.get("revision") instanceof Number n ? n.intValue() : 0;
                                return StateUpdate.of(Map.of("verdict", rev >= 2 ? "PASS" : "REVISE"));
                            },
                            3,
                            CapabilityPolicy.defaults());
                    ctx.seedGraphVersion(actorCritic, "u1");
                    ThreadSeed sAc = ctx.seedThreadAndBranch("u1", actorCritic.graphVersionId());
                    GraphRunEntity rAc = ctx.enqueueRun(
                            sAc.threadId(), sAc.branchId(), actorCritic.graphVersionId(),
                            GraphRunTriggerType.USER_MESSAGE, null, Map.of(), 3);
                    ctx.scheduler().executeClaimedRun(ctx.graphRunMapper().claimRunById(rAc.getId(), "w1", 30, 60));
                    assertEquals(GraphRunStatus.COMPLETED, ctx.graphRunMapper().selectById(rAc.getId()).getStatus());
                });
    }
}
