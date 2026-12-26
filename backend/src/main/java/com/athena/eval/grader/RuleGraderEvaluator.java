package com.athena.eval.grader;

import com.athena.common.Ids;
import com.athena.eval.entity.EvalGraderResultEntity;
import com.athena.eval.enums.EvalGraderRule;
import com.athena.eval.enums.EvalGraderType;
import com.athena.eval.model.EvalCaseModels.GraderSpec;
import com.athena.eval.model.GraderEvidence;
import com.athena.graph.projection.ToolCallAuditEntity;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 确定性规则断言评分器。
 */
@Component
public class RuleGraderEvaluator {

    private static final Cache<String, Pattern> REGEX_CACHE =
            Caffeine.newBuilder().maximumSize(256).build();

    private final TrajectoryAssertionGrader trajectoryGrader;

    public RuleGraderEvaluator() {
        this(new TrajectoryAssertionGrader(new EvalCelAssertionEngine()));
    }

    @Autowired
    public RuleGraderEvaluator(TrajectoryAssertionGrader trajectoryGrader) {
        this.trajectoryGrader = trajectoryGrader != null
                ? trajectoryGrader
                : new TrajectoryAssertionGrader(new EvalCelAssertionEngine());
    }

    private record RuleOutcome(boolean passed, String reasoning, GraderEvidence evidence) {
    }

    public EvalGraderResultEntity evaluate(
            String trialId,
            String graderName,
            GraderSpec graderDef,
            TrialEvidence evidence,
            Instant now) {
        EvalGraderRule rule = graderDef != null ? graderDef.rule() : null;
        Map<String, Object> params = graderDef != null ? graderDef.safeParams() : Map.of();
        String reply = evidence.finalAssistantReply() != null ? evidence.finalAssistantReply() : "";

        RuleOutcome outcome = evaluateRule(rule, params, reply, evidence);
        EvalGraderResultEntity result = new EvalGraderResultEntity();
        result.setId(Ids.newId("escore"));
        result.setTrialId(trialId);
        result.setGraderName(graderName);
        result.setGraderType(EvalGraderType.RULE);
        result.setScore(outcome.passed() ? BigDecimal.ONE : BigDecimal.ZERO);
        result.setMaxScore(BigDecimal.ONE);
        result.setPassed(outcome.passed());
        result.setReasoning(outcome.reasoning());
        result.setEvidence(outcome.evidence());
        result.setCreatedAt(now);
        return result;
    }

    private RuleOutcome evaluateRule(
            EvalGraderRule rule,
            Map<String, Object> params,
            String reply,
            TrialEvidence evidence) {
        if (rule == null) {
            return new RuleOutcome(false, "未知规则类型: null", GraderEvidence.EMPTY);
        }
        return switch (rule) {
            case CONTAINS_KEYWORDS -> evaluateContainsKeywords(params, reply);
            case NOT_CONTAINS -> evaluateNotContains(params, reply);
            case REGEX_MATCH -> evaluateRegexMatch(params, reply);
            case TOOL_CALLED -> evaluateToolCalled(params, evidence);
            case TOOL_NOT_CALLED -> evaluateToolNotCalled(params, evidence);
            case MAX_LATENCY_MS -> evaluateMaxLatency(params, evidence);
            case MAX_TOKENS -> evaluateMaxTokens(params, evidence);
            case NODE_VISITED,
                 NODE_NOT_VISITED,
                 NODE_ORDER,
                 SUBGRAPH_VISITED,
                 MAX_SUPERSTEPS,
                 MAX_COST_USD,
                 INTERRUPT_ASSERTION,
                 CHANNEL_SCHEMA_VALID,
                 CEL_ASSERTION -> {
                TrajectoryAssertionGrader.AssertionResult res = trajectoryGrader.evaluate(rule, params, evidence);
                yield new RuleOutcome(res.passed(), res.reasoning(), GraderEvidence.trajectory(res.details()));
            }
        };
    }

    private static RuleOutcome evaluateContainsKeywords(Map<String, Object> params, String reply) {
        List<String> keywords = stringList(params.get("keywords"));
        boolean matchAll = !(params.get("match_all") instanceof Boolean b) || b;
        String lowerReply = reply.toLowerCase(Locale.ROOT);
        List<String> matched = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (String kw : keywords) {
            if (lowerReply.contains(kw.toLowerCase(Locale.ROOT))) {
                matched.add(kw);
            } else {
                missing.add(kw);
            }
        }
        boolean passed = keywords.isEmpty() || (matchAll ? missing.isEmpty() : !matched.isEmpty());
        String reasoning = passed ? "关键词匹配通过: " + matched : "缺少期望关键词: " + missing;
        return new RuleOutcome(passed, reasoning, GraderEvidence.keywords(matched, missing));
    }

    private static RuleOutcome evaluateNotContains(Map<String, Object> params, String reply) {
        List<String> keywords = stringList(params.get("keywords"));
        String lowerReply = reply.toLowerCase(Locale.ROOT);
        List<String> hit = new ArrayList<>();
        for (String kw : keywords) {
            if (lowerReply.contains(kw.toLowerCase(Locale.ROOT))) {
                hit.add(kw);
            }
        }
        boolean passed = hit.isEmpty();
        String reasoning = passed ? "未包含禁用关键词" : "命中禁用关键词: " + hit;
        return new RuleOutcome(passed, reasoning, GraderEvidence.notContains(hit));
    }

    private static RuleOutcome evaluateRegexMatch(Map<String, Object> params, String reply) {
        String pattern = stringVal(params.get("pattern"));
        if (pattern == null || pattern.isEmpty()) {
            return new RuleOutcome(false, "regex_match 缺少 pattern 参数", GraderEvidence.EMPTY);
        }
        Pattern compiled = REGEX_CACHE.get(pattern, source -> Pattern.compile(source, Pattern.DOTALL));
        boolean passed = compiled.matcher(reply).find();
        String reasoning = passed ? "正则匹配通过" : "输出未匹配正则: " + pattern;
        return new RuleOutcome(passed, reasoning, GraderEvidence.regex(pattern));
    }

    private static RuleOutcome evaluateToolCalled(
            Map<String, Object> params, TrialEvidence evidence) {
        String toolName = stringVal(params.get("tool_name"));
        int minCalls = intVal(params.get("min_calls"), 1);
        Integer maxCalls = params.get("max_calls") instanceof Number n ? n.intValue() : null;
        long count = countToolCalls(evidence.toolCalls(), toolName);
        boolean passed = count >= minCalls && (maxCalls == null || count <= maxCalls);
        String reasoning = String.format(
                "工具 %s 调用次数=%d（要求 >=%d%s）",
                toolName, count, minCalls, maxCalls != null ? ", <=" + maxCalls : "");
        return new RuleOutcome(passed, reasoning, GraderEvidence.toolCalls(toolName, count));
    }

    private static RuleOutcome evaluateToolNotCalled(
            Map<String, Object> params, TrialEvidence evidence) {
        String toolName = stringVal(params.get("tool_name"));
        long count = countToolCalls(evidence.toolCalls(), toolName);
        boolean passed = count == 0;
        String reasoning = passed
                ? "未调用禁止工具 " + toolName
                : "违规调用工具 " + toolName + "（次数=" + count + "）";
        return new RuleOutcome(passed, reasoning, GraderEvidence.toolCalls(toolName, count));
    }

    private static RuleOutcome evaluateMaxLatency(
            Map<String, Object> params, TrialEvidence evidence) {
        long maxMs = longVal(params.get("max_ms"), 60_000L);
        boolean passed = evidence.latencyMs() <= maxMs;
        String reasoning = String.format("端到端耗时 %d ms（上限 %d ms）", evidence.latencyMs(), maxMs);
        return new RuleOutcome(passed, reasoning, GraderEvidence.latency(evidence.latencyMs(), maxMs));
    }

    private static RuleOutcome evaluateMaxTokens(
            Map<String, Object> params, TrialEvidence evidence) {
        int maxTokens = intVal(params.get("max_tokens"), 32_000);
        int totalTokens = evidence.inputTokens() + evidence.outputTokens();
        boolean passed = totalTokens <= maxTokens;
        String reasoning = String.format("总 Token 消耗 %d（上限 %d）", totalTokens, maxTokens);
        return new RuleOutcome(passed, reasoning, GraderEvidence.tokens(totalTokens, maxTokens));
    }

    private static long countToolCalls(List<ToolCallAuditEntity> calls, String toolName) {
        if (calls == null || toolName == null) {
            return 0L;
        }
        return calls.stream()
                .filter(
                        c -> toolName.equals(c.getFunctionName())
                                || toolName.equals(c.getToolId()))
                .count();
    }

    private static String stringVal(Object v) {
        return v != null ? v.toString() : null;
    }

    private static int intVal(Object v, int fallback) {
        return v instanceof Number n ? n.intValue() : fallback;
    }

    private static long longVal(Object v, long fallback) {
        return v instanceof Number n ? n.longValue() : fallback;
    }

    private static List<String> stringList(Object v) {
        if (!(v instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (Object item : list) {
            if (item != null && !item.toString().isBlank()) {
                out.add(item.toString());
            }
        }
        return out;
    }
}
