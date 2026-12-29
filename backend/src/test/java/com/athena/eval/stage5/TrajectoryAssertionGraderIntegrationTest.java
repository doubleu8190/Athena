package com.athena.eval.stage5;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.eval.enums.EvalGraderRule;
import com.athena.eval.grader.EvalCelAssertionEngine;
import com.athena.eval.grader.GraphTrialEvidence;
import com.athena.eval.grader.LlmJudgeGrader;
import com.athena.eval.grader.RuleGraderEvaluator;
import com.athena.eval.grader.TrajectoryAssertionGrader;
import com.athena.eval.grader.TrialEvidence;
import com.athena.eval.grader.TrialTranscriptMessage;
import com.athena.eval.model.EvalCaseModels.EvalCasePayload;
import com.athena.eval.model.EvalCaseModels.GraderSpec;
import com.athena.eval.model.EvalCaseValidator;
import com.athena.eval.model.EvalRunModels.CompactionPolicyOverride;
import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.athena.eval.worker.EvalExecutionOverrides;
import com.athena.graph.checkpoint.entity.InterruptTicketEntity;
import com.athena.graph.core.InterruptType;
import com.athena.graph.projection.RunStepMetricEntity;
import com.athena.graph.projection.ToolCallAuditEntity;
import com.athena.web.DomainException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TrajectoryAssertionGraderIntegrationTest {

    private final EvalCelAssertionEngine celEngine = new EvalCelAssertionEngine();
    private final TrajectoryAssertionGrader trajectoryGrader = new TrajectoryAssertionGrader(celEngine);
    private final RuleGraderEvaluator evaluator = new RuleGraderEvaluator(trajectoryGrader);

    @Test
    void validatesAllNineTrajectoryAndCelRules() {
        RunStepMetricEntity m1 = new RunStepMetricEntity();
        m1.setNodeId("compact_context");
        m1.setCheckpointNs("");
        m1.setSuperstep(1);
        m1.setCachedInputTokens(120);

        RunStepMetricEntity m2 = new RunStepMetricEntity();
        m2.setNodeId("analyze");
        m2.setCheckpointNs("analyze:t1");
        m2.setSuperstep(2);

        RunStepMetricEntity m3 = new RunStepMetricEntity();
        m3.setNodeId("finalize");
        m3.setCheckpointNs("");
        m3.setSuperstep(3);

        InterruptTicketEntity ticket = new InterruptTicketEntity();
        ticket.setInterruptType(InterruptType.TOOL_APPROVAL);

        GraphTrialEvidence graph = new GraphTrialEvidence(
                List.of(),
                List.of(m1, m2, m3),
                List.of(ticket),
                Map.of("risk_level", "HIGH", "report", Map.of("score", 95, "summary", "ok")),
                3,
                List.of("compact_context", "analyze", "finalize"),
                List.of("analyze:t1"),
                120,
                new BigDecimal("0.045"));

        TrialEvidence evidence = new TrialEvidence(
                "trial_1",
                List.of("check payroll"),
                "audit complete",
                List.of(),
                1500L,
                800,
                200,
                EvalCasePayload.EMPTY,
                null,
                null,
                graph);
        Instant now = Instant.now();

        assertTrue(evaluator.evaluate("trial_1", "visited_ok",
                GraderSpec.rule("visited_ok", EvalGraderRule.NODE_VISITED,
                        Map.of("nodes", List.of("compact_context", "finalize"), "match_mode", "ALL")),
                evidence, now).getPassed());
        assertFalse(evaluator.evaluate("trial_1", "visited_fail",
                GraderSpec.rule("visited_fail", EvalGraderRule.NODE_VISITED,
                        Map.of("nodes", List.of("missing_node"), "match_mode", "ALL")),
                evidence, now).getPassed());

        assertTrue(evaluator.evaluate("trial_1", "not_visited_ok",
                GraderSpec.rule("not_visited_ok", EvalGraderRule.NODE_NOT_VISITED,
                        Map.of("nodes", List.of("fallback_node"))),
                evidence, now).getPassed());
        assertFalse(evaluator.evaluate("trial_1", "not_visited_fail",
                GraderSpec.rule("not_visited_fail", EvalGraderRule.NODE_NOT_VISITED,
                        Map.of("nodes", List.of("analyze"))),
                evidence, now).getPassed());

        assertTrue(evaluator.evaluate("trial_1", "order_ok",
                GraderSpec.rule("order_ok", EvalGraderRule.NODE_ORDER,
                        Map.of("sequence", List.of("compact_context", "finalize"))),
                evidence, now).getPassed());
        assertFalse(evaluator.evaluate("trial_1", "order_fail",
                GraderSpec.rule("order_fail", EvalGraderRule.NODE_ORDER,
                        Map.of("sequence", List.of("finalize", "compact_context"))),
                evidence, now).getPassed());

        assertTrue(evaluator.evaluate("trial_1", "sub_ok",
                GraderSpec.rule("sub_ok", EvalGraderRule.SUBGRAPH_VISITED,
                        Map.of("graph_slugs", List.of("analyze"), "min_count", 1, "max_count", 2)),
                evidence, now).getPassed());

        assertTrue(evaluator.evaluate("trial_1", "steps_ok",
                GraderSpec.rule("steps_ok", EvalGraderRule.MAX_SUPERSTEPS, Map.of("max_supersteps", 4)),
                evidence, now).getPassed());
        assertFalse(evaluator.evaluate("trial_1", "steps_fail",
                GraderSpec.rule("steps_fail", EvalGraderRule.MAX_SUPERSTEPS, Map.of("max_supersteps", 2)),
                evidence, now).getPassed());

        assertTrue(evaluator.evaluate("trial_1", "cost_ok",
                GraderSpec.rule("cost_ok", EvalGraderRule.MAX_COST_USD, Map.of("max_cost_usd", "0.10")),
                evidence, now).getPassed());
        assertFalse(evaluator.evaluate("trial_1", "cost_fail",
                GraderSpec.rule("cost_fail", EvalGraderRule.MAX_COST_USD, Map.of("max_cost_usd", "0.01")),
                evidence, now).getPassed());

        assertTrue(evaluator.evaluate("trial_1", "intr_ok",
                GraderSpec.rule("intr_ok", EvalGraderRule.INTERRUPT_ASSERTION,
                        Map.of("expected_types", List.of("TOOL_APPROVAL"), "min_count", 1)),
                evidence, now).getPassed());

        assertTrue(evaluator.evaluate("trial_1", "schema_ok",
                GraderSpec.rule("schema_ok", EvalGraderRule.CHANNEL_SCHEMA_VALID, Map.of(
                        "channel", "report",
                        "json_schema", Map.of(
                                "type", "object",
                                "required", List.of("score", "summary"),
                                "properties", Map.of("score", Map.of("type", "integer"))))),
                evidence, now).getPassed());
        assertFalse(evaluator.evaluate("trial_1", "schema_fail",
                GraderSpec.rule("schema_fail", EvalGraderRule.CHANNEL_SCHEMA_VALID, Map.of(
                        "channel", "report",
                        "json_schema", Map.of("type", "object", "required", List.of("missing_field")))),
                evidence, now).getPassed());

        assertTrue(evaluator.evaluate("trial_1", "cel_ok",
                GraderSpec.rule("cel_ok", EvalGraderRule.CEL_ASSERTION,
                        Map.of("expr", "state.risk_level == 'HIGH' && trajectory.supersteps <= 5 && metrics.cached_tokens == 120")),
                evidence, now).getPassed());
        assertFalse(evaluator.evaluate("trial_1", "cel_fail",
                GraderSpec.rule("cel_fail", EvalGraderRule.CEL_ASSERTION,
                        Map.of("expr", "state.risk_level == 'LOW'")),
                evidence, now).getPassed());
    }

    @Test
    void rejectsInvalidCelSyntaxAndNonBooleanReturn() {
        assertFalse(celEngine.validateBoolean("state.risk_level ===").valid());
        assertFalse(celEngine.validateBoolean("state.risk_level").valid());
        assertFalse(celEngine.validateBoolean("trajectory.supersteps + 1").valid());

        DomainException ex = assertThrows(DomainException.class, () ->
                EvalCaseValidator.validateGraders(List.of(
                        GraderSpec.rule("bad_cel", EvalGraderRule.CEL_ASSERTION,
                                Map.of("expr", "trajectory.supersteps + 1")))));
        assertEquals("eval_case_cel_assertion_invalid", ex.getCode());
    }

    @Test
    void validatesCompactionPolicyOverrideAndJudgeTrajectoryPrompt() {
        ExecutionOverrides valid = new ExecutionOverrides(
                null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null,
                new CompactionPolicyOverride(0.65, 0.40), null, null, null);
        EvalExecutionOverrides.validate(valid);

        ExecutionOverrides invalid = new ExecutionOverrides(
                null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null,
                new CompactionPolicyOverride(0.40, 0.65), null, null, null);
        assertThrows(DomainException.class, () -> EvalExecutionOverrides.validate(invalid));

        TrialEvidence evidence = new TrialEvidence(
                "trial_judge",
                List.of("hello"),
                "world",
                List.of(),
                100L,
                10,
                5,
                EvalCasePayload.EMPTY,
                null,
                null,
                new GraphTrialEvidence(
                        List.of(),
                        List.of(),
                        List.of(),
                        Map.of(),
                        4,
                        List.of("compact_context", "answer"),
                        List.of("sub:t1"),
                        64,
                        BigDecimal.ZERO));

        String withTraj = invokeBuildJudgePrompt(evidence, true);
        assertTrue(withTraj.contains("图执行轨迹摘要"));
        assertTrue(withTraj.contains("compact_context"));
        assertTrue(withTraj.contains("sub:t1"));

        String withoutTraj = invokeBuildJudgePrompt(evidence, false);
        assertFalse(withoutTraj.contains("图执行轨迹摘要"));
    }

    @Test
    void judgePromptIncludesFullTranscriptAndToolArgumentsAndOutputs() {
        ToolCallAuditEntity call = new ToolCallAuditEntity();
        call.setId("tc_1");
        call.setFunctionName("lookup_order");
        call.setToolKind("mcp");
        call.setStatus("COMPLETED");
        call.setDurationMs(120L);
        call.setProposedArguments(Map.of("order_id", "ORD-9001"));
        call.setOutputText("订单状态已发货");
        TrialEvidence evidence = new TrialEvidence(
                "trial_1",
                List.of("帮我查订单 ORD-9001"),
                "您的订单 ORD-9001 已发货。",
                List.of(call),
                800L,
                300,
                120,
                EvalCasePayload.EMPTY,
                null,
                null,
                GraphTrialEvidence.EMPTY,
                List.of(
                        new TrialTranscriptMessage("user", "帮我查订单 ORD-9001"),
                        new TrialTranscriptMessage(
                                "assistant",
                                "[工具调用] id=tc_1 name=lookup_order arguments={\"order_id\":\"ORD-9001\"}"),
                        new TrialTranscriptMessage(
                                "tool",
                                "[工具结果] id=tc_1 status=COMPLETED output=订单状态已发货"),
                        new TrialTranscriptMessage("assistant", "您的订单 ORD-9001 已发货。")));

        String prompt = invokeBuildJudgePrompt(evidence, false);
        assertTrue(prompt.contains("## 完整对话记录"));
        assertTrue(prompt.contains("### user"));
        assertTrue(prompt.contains("### assistant"));
        assertTrue(prompt.contains("### tool"));
        assertTrue(prompt.contains("[工具调用] id=tc_1 name=lookup_order"));
        assertTrue(prompt.contains("[工具结果] id=tc_1 status=COMPLETED output=订单状态已发货"));
        assertTrue(prompt.contains("arguments: {\"order_id\":\"ORD-9001\"}"));
        assertTrue(prompt.contains("output: 订单状态已发货"));
        assertTrue(prompt.contains("kind=mcp"));
        assertTrue(prompt.contains("duration_ms=120"));
        assertFalse(prompt.contains("图执行轨迹摘要"));
    }

    private static String invokeBuildJudgePrompt(TrialEvidence evidence, boolean includeTrajectory) {
        try {
            var m = LlmJudgeGrader.class.getDeclaredMethod(
                    "buildJudgePrompt", TrialEvidence.class, String.class, String.class, boolean.class);
            m.setAccessible(true);
            return (String) m.invoke(null, evidence, "rubric", null, includeTrajectory);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }
}
