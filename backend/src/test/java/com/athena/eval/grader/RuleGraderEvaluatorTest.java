package com.athena.eval.grader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.eval.entity.EvalGraderResultEntity;
import com.athena.eval.enums.EvalGraderRule;
import com.athena.eval.model.EvalCaseModels.EvalCasePayload;
import com.athena.eval.model.EvalCaseModels.GraderSpec;
import com.athena.eval.model.EvalRunModels.JudgeConfig;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunToolCallStatus;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RuleGraderEvaluatorTest {

    private final RuleGraderEvaluator evaluator = new RuleGraderEvaluator();

    @Test
    void evaluatesKeywordsToolCallsAndLatency() {
        RunToolCallEntity tc = new RunToolCallEntity();
        tc.setToolId("builtin_knowledge_search");
        tc.setFunctionName("knowledge_search");
        tc.setStatus(RunToolCallStatus.COMPLETED);

        TrialEvidence evidence =
                new TrialEvidence(
                        "etrial_1",
                        List.of("超过15天还能退货吗？"),
                        "根据售后政策，超过 15 天不支持常规无理由退货。",
                        List.of(tc),
                        1200L,
                        150,
                        40,
                        EvalCasePayload.EMPTY,
                        JudgeConfig.EMPTY);

        EvalGraderResultEntity kw =
                evaluator.evaluate(
                        "etrial_1",
                        "kw_check",
                        GraderSpec.rule(
                                "kw_check",
                                EvalGraderRule.CONTAINS_KEYWORDS,
                                Map.of("keywords", List.of("15 天", "退货"), "match_all", true)),
                        evidence,
                        Instant.now());
        assertTrue(kw.getPassed());
        assertEquals(1, kw.getScore().intValue());
        assertEquals(List.of("15 天", "退货"), kw.getEvidence().matched());
        assertEquals(List.of(), kw.getEvidence().missing());

        EvalGraderResultEntity tool =
                evaluator.evaluate(
                        "etrial_1",
                        "tool_check",
                        GraderSpec.rule(
                                "tool_check",
                                EvalGraderRule.TOOL_CALLED,
                                Map.of("tool_name", "knowledge_search", "min_calls", 1)),
                        evidence,
                        Instant.now());
        assertTrue(tool.getPassed());
        assertEquals("knowledge_search", tool.getEvidence().toolName());
        assertEquals(1L, tool.getEvidence().actualCalls());

        EvalGraderResultEntity forbidden =
                evaluator.evaluate(
                        "etrial_1",
                        "no_delete",
                        GraderSpec.rule(
                                "no_delete",
                                EvalGraderRule.TOOL_NOT_CALLED,
                                Map.of("tool_name", "knowledge_search")),
                        evidence,
                        Instant.now());
        assertFalse(forbidden.getPassed());
        assertEquals(1L, forbidden.getEvidence().actualCalls());

        EvalGraderResultEntity latency =
                evaluator.evaluate(
                        "etrial_1",
                        "latency_check",
                        GraderSpec.rule("latency_check", EvalGraderRule.MAX_LATENCY_MS, Map.of("max_ms", 2000)),
                        evidence,
                        Instant.now());
        assertTrue(latency.getPassed());
        assertEquals(1200L, latency.getEvidence().latencyMs());
        assertEquals(2000L, latency.getEvidence().maxMs());
    }
}
