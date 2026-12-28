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
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.InterruptType;
import com.athena.tool.pipeline.ToolInterceptorChain;
import com.athena.tool.pipeline.ToolInvocation;
import com.athena.tool.pipeline.ToolInvocationResult;
import com.athena.graph.projection.ConversationMessageViewEntity;
import com.athena.conversation.workflow.ConversationGraphFactory.LlmTurnResponse;
import com.athena.llm.client.LlmMessage;
import com.athena.llm.client.LlmToolCall;
import com.athena.llm.client.LlmUsage;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ConversationGraphPgIntegrationTest {

    @Test
    void supportsMultiTurnParallelFanOutAndSiblingResumeWithoutReexecutingCompletedTool()
            throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "graph_conv_bsp",
                ctx -> {
                    ctx.seedUser("u1");
                    AtomicInteger turnCounter = new AtomicInteger(0);
                    AtomicInteger readToolCalls = new AtomicInteger(0);
                    AtomicInteger writeToolCalls = new AtomicInteger(0);
                    List<List<LlmMessage>> recordedPrompts = new CopyOnWriteArrayList<>();

                    CompiledGraph graph = ConversationGraphFactory.build(
                            new ConversationGraphFactory.Config(
                                    "gv_conv_bsp",
                                    "SYS_PROMPT",
                                    "FROZEN_REF",
                                    null,
                                    null,
                                    CapabilityPolicy.defaults()
                                            .withToolPolicy(new ToolPolicy(
                                                    Set.of("read_info", "write_action"),
                                                    Set.of(),
                                                    true,
                                                    List.of())),
                                    24,
                                    (msgs, nctx) -> {
                                        recordedPrompts.add(msgs);
                                        int step = turnCounter.incrementAndGet();
                                        if (step == 1) {
                                            return new LlmTurnResponse(
                                                    "",
                                                    "thinking round 1",
                                                    List.of(
                                                            new LlmToolCall("tc_read", "read_info", "{\"q\":\"a\"}"),
                                                            new LlmToolCall("tc_write", "write_action", "{\"x\":1}")),
                                                    new LlmUsage(12, 6, 18, 5),
                                                    15L);
                                        }
                                        if (step == 2) {
                                            return new LlmTurnResponse(
                                                    "第一轮已完成",
                                                    null,
                                                    List.of(),
                                                    new LlmUsage(24, 10, 34, 12),
                                                    10L);
                                        }
                                        return new LlmTurnResponse(
                                                "第二轮回复",
                                                null,
                                                List.of(),
                                                new LlmUsage(30, 8, 38, 20),
                                                9L);
                                    },
                                    (call, seq, state, nctx) -> {
                                        boolean requiresApproval = "write_action".equals(call.name());
                                        return new ToolInvocation(
                                                call.name(),
                                                call.name(),
                                                call.id(),
                                                "builtin",
                                                seq,
                                                null,
                                                Set.of(),
                                                requiresApproval ? "write" : "read",
                                                requiresApproval,
                                                false,
                                                Map.of("type", "object", "properties", Map.of("x", Map.of("type", "integer"))),
                                                requiresApproval ? Map.of("x", 1) : Map.of("q", "a"),
                                                requiresApproval ? Map.of("x", 1) : Map.of("q", "a"),
                                                Map.of(),
                                                Set.of(),
                                                false,
                                                false,
                                                null,
                                                null,
                                                nctx.effectivePolicy(),
                                                nctx,
                                                seq,
                                                null);
                                    },
                                    ToolInterceptorChain.standard(
                                            null,
                                            null,
                                            null,
                                            null,
                                            null,
                                            null,
                                            inv -> {
                                                if ("read_info".equals(inv.functionName())) {
                                                    readToolCalls.incrementAndGet();
                                                    return ToolInvocationResult.ok("read_ok", Map.of("status", "ok"));
                                                }
                                                writeToolCalls.incrementAndGet();
                                                return ToolInvocationResult.ok(
                                                        "write_ok_x=" + inv.arguments().get("x"),
                                                        Map.of("status", "ok"));
                                            }),
                                    Map.of()));

                    ctx.seedGraphVersion(graph, "u1");
                    ThreadSeed seed = ctx.seedThreadAndBranch("u1", graph.graphVersionId());
                    GraphRunEntity run1 = ctx.enqueueRun(
                            seed.threadId(),
                            seed.branchId(),
                            graph.graphVersionId(),
                            GraphRunTriggerType.USER_MESSAGE,
                            null,
                            Map.of("user_text", "请同时查询并执行写操作"),
                            3);

                    ctx.scheduler().executeClaimedRun(ctx.graphRunMapper().claimRunById(run1.getId(), "w1", 30, 60));
                    GraphRunEntity waiting = ctx.graphRunMapper().selectById(run1.getId());
                    assertEquals(GraphRunStatus.WAITING_FOR_INTERACTION, waiting.getStatus());
                    assertEquals(1, readToolCalls.get());
                    assertEquals(0, writeToolCalls.get());

                    List<InterruptTicketEntity> tickets = ctx.interruptTicketMapper().selectPendingByRunId(run1.getId());
                    assertEquals(1, tickets.size());
                    InterruptTicketEntity ticket = tickets.getFirst();
                    assertEquals(InterruptType.TOOL_APPROVAL, ticket.getInterruptType());

                    ctx.graphRunMapper().resumeWaitingRun(
                            run1.getId(),
                            Map.of(
                                    "resume_payloads", Map.of(
                                            ticket.getId(), Map.of(
                                                    "decision", "edited_approved",
                                                    "edited_arguments", Map.of("x", 99),
                                                    "approved_by", "u1")),
                                    "interrupt_namespaces", Map.of(ticket.getId(), ticket.getCheckpointNs())),
                            Instant.now());
                    ctx.scheduler().executeClaimedRun(ctx.graphRunMapper().claimRunById(run1.getId(), "w2", 30, 60));

                    GraphRunEntity done1 = ctx.graphRunMapper().selectById(run1.getId());
                    assertEquals(GraphRunStatus.COMPLETED, done1.getStatus());
                    // 同批次已完成的兄弟只读工具从 checkpoint_writes 直接复用，不重复执行。
                    assertEquals(1, readToolCalls.get());
                    assertEquals(1, writeToolCalls.get());

                    GraphRunEntity run2 = ctx.enqueueRun(
                            seed.threadId(),
                            seed.branchId(),
                            graph.graphVersionId(),
                            GraphRunTriggerType.USER_MESSAGE,
                            done1.getHeadCheckpointId(),
                            Map.of("user_text", "继续第二轮"),
                            3);
                    ctx.scheduler().executeClaimedRun(ctx.graphRunMapper().claimRunById(run2.getId(), "w3", 30, 60));
                    assertEquals(GraphRunStatus.COMPLETED, ctx.graphRunMapper().selectById(run2.getId()).getStatus());

                    List<ConversationMessageViewEntity> messages =
                            ctx.conversationMessageViewMapper().listByThreadAndBranch(seed.threadId(), seed.branchId());
                    assertTrue(messages.size() >= 4);
                    assertFalse(recordedPrompts.getLast().isEmpty());
                    assertEquals("SYS_PROMPT", recordedPrompts.getFirst().getFirst().plainText());
                    assertEquals("SYS_PROMPT", recordedPrompts.getLast().getFirst().plainText());
                });
    }
}
