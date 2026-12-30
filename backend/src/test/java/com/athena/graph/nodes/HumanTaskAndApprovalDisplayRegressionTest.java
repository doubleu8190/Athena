package com.athena.graph.nodes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.graph.checkpoint.entity.InterruptTicketEntity;
import com.athena.graph.core.InterruptSignal;
import com.athena.graph.core.InterruptSpec;
import com.athena.graph.core.InterruptType;
import com.athena.graph.core.NodeAction;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeOutcome;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.core.NodeTaskAddress;
import com.athena.graph.declarative.GraphSpecModels.NodeSpec;
import com.athena.graph.runtime.ExecutionObservability;
import com.athena.graph.runtime.ExecutionResources;
import com.athena.graph.runtime.ExecutionSecurity;
import com.athena.graph.runtime.DeterministicIds;
import com.athena.graph.runtime.IdempotencyScope;
import com.athena.run.model.RunModels.RunPendingInteractionResponse;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;

class HumanTaskAndApprovalDisplayRegressionTest {

    @Test
    void planReviewNodeProjectsPlanAndEditableSchemaFieldsIntoTopLevelPayload() {
        NodeSpec spec =
                new NodeSpec(
                        "plan_review",
                        "human_task_node",
                        "计划审阅",
                        Map.of(
                                "interrupt_type",
                                "PLAN_REVIEW",
                                "title_expr",
                                "'执行计划审阅'",
                                "editable_schema",
                                Map.of(
                                        "type",
                                        "object",
                                        "properties",
                                        Map.of(
                                                "plan",
                                                Map.of("type", "string"),
                                                "note",
                                                Map.of("type", "string")))),
                        null,
                        null);
        NodeAction action = HumanTaskNodeExecutor.create(spec);
        Map<String, Object> snapshotData =
                Map.of("plan", "1. 收集数据\n2. 生成报告", "note", "请先核对口径");
        NodeStateView state =
                new NodeStateView() {
                    @Override
                    public Object get(String channelName) {
                        return snapshotData.get(channelName);
                    }

                    @Override
                    @SuppressWarnings("unchecked")
                    public <T> T get(String channelName, Class<T> type) {
                        return (T) snapshotData.get(channelName);
                    }

                    @Override
                    public long versionOf(String channelName) {
                        return 1L;
                    }

                    @Override
                    public Map<String, Object> inputPayload() {
                        return Map.of();
                    }

                    @Override
                    public Map<String, Object> snapshot() {
                        return snapshotData;
                    }
                };
        NodeContext ctx =
                new NodeContext(
                        new NodeTaskAddress("thr_1", "run_1", "", "cp_1", "task_1", 1),
                        Map.of(),
                        () -> false,
                        ExecutionSecurity.DEFAULT,
                        new ExecutionResources(null, null, IdempotencyScope.root("thr_1")),
                        ExecutionObservability.noop(),
                        Map.of());

        NodeOutcome outcome = action.execute(state, ctx);
        InterruptSignal signal = assertInstanceOf(InterruptSignal.class, outcome);
        InterruptSpec interruptSpec = signal.specs().getFirst();
        assertEquals(InterruptType.PLAN_REVIEW, interruptSpec.type());
        assertEquals("执行计划审阅", interruptSpec.payload().get("title"));
        assertEquals("1. 收集数据\n2. 生成报告", interruptSpec.payload().get("plan"));
        assertEquals("请先核对口径", interruptSpec.payload().get("note"));
        assertNotNull(interruptSpec.payload().get("state_snapshot"));
    }

    @Test
    void pendingInteractionResolvesDisplayNameFallbackForHumanTaskTickets() {
        InterruptTicketEntity withTitle = new InterruptTicketEntity();
        withTitle.setId("tkt_1");
        withTitle.setInterruptType(InterruptType.PLAN_REVIEW);
        withTitle.setPayload(Map.of("title", "自定义计划审阅", "node_id", "plan_review"));
        withTitle.setCreatedAt(Instant.EPOCH);
        RunPendingInteractionResponse resp1 = RunPendingInteractionResponse.fromTicket(withTitle);
        assertEquals("自定义计划审阅", resp1.toolName());
        assertEquals("自定义计划审阅", resp1.approvalPayload().functionName());

        InterruptTicketEntity withoutTitle = new InterruptTicketEntity();
        withoutTitle.setId("tkt_2");
        withoutTitle.setInterruptType(InterruptType.PLAN_REVIEW);
        withoutTitle.setPayload(Map.of("node_id", "plan_review"));
        withoutTitle.setCreatedAt(Instant.EPOCH);
        assertEquals("执行计划审阅", RunPendingInteractionResponse.fromTicket(withoutTitle).toolName());

        InterruptTicketEntity humanTask = new InterruptTicketEntity();
        humanTask.setId("tkt_3");
        humanTask.setInterruptType(InterruptType.HUMAN_TASK);
        humanTask.setPayload(Map.of());
        humanTask.setCreatedAt(Instant.EPOCH);
        assertEquals("人工审阅", RunPendingInteractionResponse.fromTicket(humanTask).toolName());

        InterruptTicketEntity toolCall = new InterruptTicketEntity();
        toolCall.setId("tkt_4");
        toolCall.setInterruptType(InterruptType.TOOL_APPROVAL);
        toolCall.setPayload(Map.of("function_name", "write_file", "title", "忽略标题"));
        toolCall.setCreatedAt(Instant.EPOCH);
        assertEquals("write_file", RunPendingInteractionResponse.fromTicket(toolCall).toolName());
    }

    @Test
    void humanTaskInterruptIdIsUniqueAcrossRunsAndDeterministicWithinSameRun() {
        String studioTaskId = DeterministicIds.taskId("thr_studio", "", 1, "plan_review", 0);
        String chatTaskId = DeterministicIds.taskId("thr_chat", "", 1, "plan_review", 0);
        String chatNextStepTaskId = DeterministicIds.taskId("thr_chat", "", 2, "plan_review", 0);
        NodeContext studioRunCtx =
                new NodeContext(
                        new NodeTaskAddress("thr_studio", "run_studio", "", "cp_1", studioTaskId, 1),
                        Map.of(),
                        () -> false,
                        ExecutionSecurity.DEFAULT,
                        new ExecutionResources(null, null, IdempotencyScope.root("thr_studio")),
                        ExecutionObservability.noop(),
                        Map.of());
        NodeContext chatRunCtx =
                new NodeContext(
                        new NodeTaskAddress("thr_chat", "run_chat", "", "cp_1", chatTaskId, 1),
                        Map.of(),
                        () -> false,
                        ExecutionSecurity.DEFAULT,
                        new ExecutionResources(null, null, IdempotencyScope.root("thr_chat")),
                        ExecutionObservability.noop(),
                        Map.of());
        NodeContext sameThreadResumeRunCtx =
                new NodeContext(
                        new NodeTaskAddress("thr_chat", "run_chat_2", "", "cp_1", chatTaskId, 1),
                        Map.of(),
                        () -> false,
                        ExecutionSecurity.DEFAULT,
                        new ExecutionResources(null, null, IdempotencyScope.root("thr_chat")),
                        ExecutionObservability.noop(),
                        Map.of());
        NodeContext sameThreadNextStepCtx =
                new NodeContext(
                        new NodeTaskAddress(
                                "thr_chat", "run_chat_2", "", "cp_2", chatNextStepTaskId, 2),
                        Map.of(),
                        () -> false,
                        ExecutionSecurity.DEFAULT,
                        new ExecutionResources(null, null, IdempotencyScope.root("thr_chat")),
                        ExecutionObservability.noop(),
                        Map.of());

        String studioId = HumanTaskNodeExecutor.interruptIdFor(studioRunCtx);
        String chatId = HumanTaskNodeExecutor.interruptIdFor(chatRunCtx);
        String resumeRunId = HumanTaskNodeExecutor.interruptIdFor(sameThreadResumeRunCtx);
        String nextStepId = HumanTaskNodeExecutor.interruptIdFor(sameThreadNextStepCtx);
        String studioIdAgain = HumanTaskNodeExecutor.interruptIdFor(studioRunCtx);

        assertNotEquals(studioId, chatId);
        assertNotEquals(chatId, resumeRunId);
        assertNotEquals(chatId, nextStepId);
        assertEquals(studioId, studioIdAgain);
        assertTrue(studioId.startsWith("tkt_"));
        assertTrue(studioId.length() <= 64);

        NodeSpec spec =
                new NodeSpec(
                        "plan_review",
                        "human_task_node",
                        "计划审阅",
                        Map.of(
                                "interrupt_type",
                                "PLAN_REVIEW",
                                "output_channel",
                                "review_decision",
                                "edited_channel_mapping",
                                Map.of("plan", "plan")),
                        null,
                        null);
        NodeAction action = HumanTaskNodeExecutor.create(spec);
        NodeStateView state =
                new NodeStateView() {
                    @Override
                    public Object get(String channelName) {
                        return null;
                    }

                    @Override
                    public <T> T get(String channelName, Class<T> type) {
                        return null;
                    }

                    @Override
                    public long versionOf(String channelName) {
                        return 1L;
                    }

                    @Override
                    public Map<String, Object> inputPayload() {
                        return Map.of();
                    }

                    @Override
                    public Map<String, Object> snapshot() {
                        return Map.of("plan", "1. 初始计划");
                    }
                };
        NodeContext resumeCtx =
                new NodeContext(
                        new NodeTaskAddress("thr_studio", "run_studio", "", "cp_1", studioTaskId, 1),
                        Map.of(
                                studioId,
                                Map.of(
                                        "action",
                                        "EDIT_APPROVE",
                                        "edited_arguments",
                                        Map.of("plan", "1. 修订计划"))),
                        () -> false,
                        ExecutionSecurity.DEFAULT,
                        new ExecutionResources(null, null, IdempotencyScope.root("thr_studio")),
                        ExecutionObservability.noop(),
                        Map.of());
        NodeOutcome outcome = action.execute(state, resumeCtx);
        com.athena.graph.core.StateUpdate update =
                assertInstanceOf(com.athena.graph.core.StateUpdate.class, outcome);
        assertEquals("1. 修订计划", update.writes().get("plan"));
        assertNotNull(update.writes().get("review_decision"));
    }
}
