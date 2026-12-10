package com.athena.eval.grader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.eval.entity.EvalGraderResultEntity;
import com.athena.run.entity.RunToolCallEntity;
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
        tc.setModelName("knowledge_search");
        tc.setStatus("completed");

        TrialEvidence evidence =
                new TrialEvidence(
                        "etrial_1",
                        List.of("超过15天还能退货吗？"),
                        "根据售后政策，超过 15 天不支持常规无理由退货。",
                        List.of(tc),
                        1200L,
                        150,
                        40,
                        Map.of(),
                        Map.of());

        EvalGraderResultEntity kw =
                evaluator.evaluate(
                        "etrial_1",
                        "kw_check",
                        Map.of(
                                "type",
                                "rule",
                                "rule",
                                "contains_keywords",
                                "params",
                                Map.of("keywords", List.of("15 天", "退货"), "match_all", true)),
                        evidence,
                        Instant.now());
        assertTrue(kw.getPassed());
        assertEquals(1, kw.getScore().intValue());

        EvalGraderResultEntity tool =
                evaluator.evaluate(
                        "etrial_1",
                        "tool_check",
                        Map.of(
                                "type",
                                "rule",
                                "rule",
                                "tool_called",
                                "params",
                                Map.of("tool_name", "knowledge_search", "min_calls", 1)),
                        evidence,
                        Instant.now());
        assertTrue(tool.getPassed());

        EvalGraderResultEntity forbidden =
                evaluator.evaluate(
                        "etrial_1",
                        "no_delete",
                        Map.of(
                                "type",
                                "rule",
                                "rule",
                                "tool_not_called",
                                "params",
                                Map.of("tool_name", "knowledge_search")),
                        evidence,
                        Instant.now());
        assertFalse(forbidden.getPassed());

        EvalGraderResultEntity latency =
                evaluator.evaluate(
                        "etrial_1",
                        "latency_check",
                        Map.of(
                                "type",
                                "rule",
                                "rule",
                                "max_latency_ms",
                                "params",
                                Map.of("max_ms", 2000)),
                        evidence,
                        Instant.now());
        assertTrue(latency.getPassed());
    }
}
