package com.athena.graph.topology;

import com.athena.conversation.workflow.ConversationGraphFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.graph.GraphPostgresTestSupport;
import com.athena.graph.GraphPostgresTestSupport.GraphTestContext.ThreadSeed;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.entity.InterruptTicketEntity;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.checkpoint.enums.GraphRunTriggerType;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.common.policy.ToolPolicy;
import com.athena.tool.runtime.AthenaToolPolicies;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.InterruptType;
import com.athena.graph.core.ResolvedSubgraph;
import com.athena.tool.pipeline.ToolInterceptorChain;
import com.athena.conversation.workflow.ConversationGraphFactory.LlmTurnResponse;
import com.athena.llm.client.LlmToolCall;
import com.athena.llm.client.LlmUsage;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class DynamicSubgraphPgIntegrationTest {

    @Test
    void runsParallelDynamicSubgraphsWithBubbledUserInputAndNoSiblingRerun() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "graph_dyn_sub",
                ctx -> {
                    ctx.seedUser("u1");
                    AtomicInteger parentCalls = new AtomicInteger(0);
                    AtomicInteger childACalls = new AtomicInteger(0);
                    AtomicInteger childBCalls = new AtomicInteger(0);

                    CompiledGraph childA = ConversationGraphFactory.build(
                            new ConversationGraphFactory.Config(
                                    "gv_dyn_sub_a",
                                    "SUB_A",
                                    "",
                                    null,
                                    null,
                                    CapabilityPolicy.defaults()
                                            .withToolPolicy(ToolPolicy.unrestricted().withAllowedTools(Set.of())),
                                    10,
                                    (msgs, nctx) -> {
                                        childACalls.incrementAndGet();
                                        return new LlmTurnResponse(
                                                "A_DONE", List.of(), new LlmUsage(5, 3, 8, 0), 5L);
                                    },
                                    null,
                                    ToolInterceptorChain.standard(null, null, null, null, null, null, inv -> null),
                                    Map.of()));

                    CompiledGraph childB = ConversationGraphFactory.build(
                            new ConversationGraphFactory.Config(
                                    "gv_dyn_sub_b",
                                    "SUB_B",
                                    "",
                                    null,
                                    null,
                                    CapabilityPolicy.defaults()
                                            .withToolPolicy(ToolPolicy.unrestricted()
                                                    .withAllowedTools(Set.of("request_user_input"))),
                                    12,
                                    (msgs, nctx) -> {
                                        int c = childBCalls.incrementAndGet();
                                        if (c == 1) {
                                            return new LlmTurnResponse(
                                                    "",
                                                    List.of(new LlmToolCall(
                                                            "tc_in_b",
                                                            "request_user_input",
                                                            "{\"question\":\"请确认子任务B参数\"}")),
                                                    new LlmUsage(5, 3, 8, 0),
                                                    5L);
                                        }
                                        return new LlmTurnResponse(
                                                "B_DONE", List.of(), new LlmUsage(6, 4, 10, 0), 5L);
                                    },
                                    null,
                                    ToolInterceptorChain.standard(null, null, null, null, null, null, inv -> null),
                                    Map.of()));

                    CompiledGraph parent = ConversationGraphFactory.build(
                            new ConversationGraphFactory.Config(
                                    "gv_dyn_parent",
                                    "PARENT",
                                    "",
                                    null,
                                    null,
                                    AthenaToolPolicies.mainAgentDefault(),
                                    20,
                                    (msgs, nctx) -> {
                                        if (parentCalls.incrementAndGet() == 1) {
                                            return new LlmTurnResponse(
                                                    "",
                                                    List.of(
                                                            new LlmToolCall(
                                                                    "sub_a",
                                                                    "dispatch_subagents",
                                                                    "{\"subagent_slug\":\"a\",\"task\":\"do A\"}"),
                                                            new LlmToolCall(
                                                                    "sub_b",
                                                                    "dispatch_subagents",
                                                                    "{\"subagent_slug\":\"b\",\"task\":\"do B\"}")),
                                                    new LlmUsage(10, 5, 15, 0),
                                                    8L);
                                        }
                                        return new LlmTurnResponse(
                                                "ALL_SUBS_COMPLETED",
                                                List.of(),
                                                new LlmUsage(15, 5, 20, 0),
                                                8L);
                                    },
                                    null,
                                    ToolInterceptorChain.standard(null, null, null, null, null, null, inv -> null),
                                    Map.of(),
                                    (parentState, nctx) -> {
                                        String args = String.valueOf(parentState.inputPayload().get("arguments_json"));
                                        if (args.contains("\"subagent_slug\":\"a\"")) {
                                            return new ResolvedSubgraph(
                                                    childA, Map.of("user_text", "do A"), CapabilityPolicy.defaults());
                                        }
                                        return new ResolvedSubgraph(
                                                childB, Map.of("user_text", "do B"), CapabilityPolicy.defaults());
                                    },
                                    null,
                                    0,
                                    null));

                    ctx.seedGraphVersion(parent, "u1");
                    ThreadSeed seed = ctx.seedThreadAndBranch("u1", parent.graphVersionId());
                    GraphRunEntity run = ctx.enqueueRun(
                            seed.threadId(),
                            seed.branchId(),
                            parent.graphVersionId(),
                            GraphRunTriggerType.USER_MESSAGE,
                            null,
                            Map.of("user_text", "启动两个子智能体"),
                            3);

                    ctx.scheduler().executeClaimedRun(ctx.graphRunMapper().claimRunById(run.getId(), "w1", 30, 60));
                    assertEquals(
                            GraphRunStatus.WAITING_FOR_INTERACTION,
                            ctx.graphRunMapper().selectById(run.getId()).getStatus());
                    assertEquals(1, childACalls.get());
                    assertEquals(1, childBCalls.get());

                    InterruptTicketEntity ticket = ctx.interruptTicketMapper().selectPendingByRunId(run.getId()).getFirst();
                    assertEquals(InterruptType.USER_INPUT, ticket.getInterruptType());
                    assertFalse(ticket.getCheckpointNs().isBlank());
                    assertTrue(ticket.getCheckpointNs().startsWith("dispatch_subagent:"));

                    ctx.graphRunMapper().resumeWaitingRun(
                            run.getId(),
                            Map.of(
                                    "resume_payloads", Map.of(ticket.getId(), Map.of("answer", "已确认")),
                                    "interrupt_namespaces", Map.of(ticket.getId(), ticket.getCheckpointNs())),
                            Instant.now());
                    ctx.scheduler().executeClaimedRun(ctx.graphRunMapper().claimRunById(run.getId(), "w2", 30, 60));

                    assertEquals(GraphRunStatus.COMPLETED, ctx.graphRunMapper().selectById(run.getId()).getStatus());
                    assertEquals(1, childACalls.get());
                    assertEquals(2, childBCalls.get());
                });
    }
}
