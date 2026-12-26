package com.athena.eval.grader;

import com.athena.config.JacksonConfig;
import com.athena.eval.enums.EvalGraderRule;
import com.athena.graph.checkpoint.entity.InterruptTicketEntity;
import com.athena.graph.projection.RunStepMetricEntity;
import com.athena.graph.projection.ToolCallAuditEntity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class TrajectoryAssertionGrader {

    private static final JsonSchemaFactory SCHEMA_FACTORY = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);
    private static final ObjectMapper JSON = JacksonConfig.sharedJsonMapper();

    private final EvalCelAssertionEngine celEngine;

    public record AssertionResult(boolean passed, String reasoning, Map<String, Object> details) {
    }

    @Autowired
    public TrajectoryAssertionGrader(EvalCelAssertionEngine celEngine) {
        this.celEngine = celEngine;
    }

    public AssertionResult evaluate(
            EvalGraderRule rule,
            Map<String, Object> params,
            TrialEvidence evidence) {
        GraphTrialEvidence graph = evidence.graphEvidence() != null
                ? evidence.graphEvidence()
                : GraphTrialEvidence.EMPTY;
        return switch (rule) {
            case NODE_VISITED -> evalNodeVisited(params, graph);
            case NODE_NOT_VISITED -> evalNodeNotVisited(params, graph);
            case NODE_ORDER -> evalNodeOrder(params, graph);
            case SUBGRAPH_VISITED -> evalSubgraphVisited(params, graph);
            case MAX_SUPERSTEPS -> evalMaxSupersteps(params, graph);
            case MAX_COST_USD -> evalMaxCostUsd(params, graph);
            case INTERRUPT_ASSERTION -> evalInterruptAssertion(params, graph);
            case CHANNEL_SCHEMA_VALID -> evalChannelSchemaValid(params, graph);
            case CEL_ASSERTION -> evalCelAssertion(params, evidence, graph);
            default -> new AssertionResult(false, "不支持的轨迹断言规则: " + rule, Map.of());
        };
    }

    private AssertionResult evalNodeVisited(Map<String, Object> params, GraphTrialEvidence graph) {
        List<String> expected = stringList(params.get("nodes"));
        String matchMode = params.get("match_mode") instanceof String s ? s.trim().toUpperCase() : "ALL";
        String nsFilter = stringOrNull(params.get("checkpoint_ns"));
        Set<String> visited = collectVisitedNodes(graph, nsFilter);

        List<String> matched = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (String node : expected) {
            if (visited.contains(node)) {
                matched.add(node);
            } else {
                missing.add(node);
            }
        }
        boolean passed = expected.isEmpty()
                || ("ANY".equals(matchMode) ? !matched.isEmpty() : missing.isEmpty());
        String reasoning = passed ? "必经节点校验通过: " + matched : "缺少必经节点: " + missing;
        return new AssertionResult(passed, reasoning, Map.of("visited", new ArrayList<>(visited), "matched", matched, "missing", missing));
    }

    private AssertionResult evalNodeNotVisited(Map<String, Object> params, GraphTrialEvidence graph) {
        List<String> forbidden = stringList(params.get("nodes"));
        String nsFilter = stringOrNull(params.get("checkpoint_ns"));
        Set<String> visited = collectVisitedNodes(graph, nsFilter);
        List<String> hit = forbidden.stream().filter(visited::contains).toList();
        boolean passed = hit.isEmpty();
        String reasoning = passed ? "未触发禁止节点" : "命中禁止节点: " + hit;
        return new AssertionResult(passed, reasoning, Map.of("visited", new ArrayList<>(visited), "hit", hit));
    }

    private AssertionResult evalNodeOrder(Map<String, Object> params, GraphTrialEvidence graph) {
        List<String> sequence = stringList(params.get("sequence"));
        boolean strictAdjacent = Boolean.TRUE.equals(params.get("strict_adjacent"));
        List<String> ordered = graph.stepMetrics().stream()
                .map(RunStepMetricEntity::getNodeId)
                .filter(n -> n != null && !n.isBlank())
                .toList();
        if (ordered.isEmpty()) {
            ordered = graph.visitedNodes();
        }
        if (sequence.isEmpty()) {
            return new AssertionResult(true, "未指定节点顺序约束", Map.of("actual_order", ordered));
        }
        boolean passed;
        if (strictAdjacent) {
            passed = containsSubsequenceAdjacent(ordered, sequence);
        } else {
            int idx = 0;
            for (String node : ordered) {
                if (idx < sequence.size() && sequence.get(idx).equals(node)) {
                    idx++;
                }
            }
            passed = idx == sequence.size();
        }
        String reasoning = passed
                ? "节点执行顺序校验通过: " + sequence
                : "实际节点顺序 " + ordered + " 不满足期望 " + sequence;
        return new AssertionResult(passed, reasoning, Map.of("expected", sequence, "actual", ordered));
    }

    private AssertionResult evalSubgraphVisited(Map<String, Object> params, GraphTrialEvidence graph) {
        List<String> expectedSlugs = stringList(params.get("graph_slugs"));
        Integer minCount = intOrNull(params.get("min_count"));
        Integer maxCount = intOrNull(params.get("max_count"));
        List<String> actual = graph.visitedSubgraphs();

        boolean passed = true;
        List<String> reasons = new ArrayList<>();
        for (String slug : expectedSlugs) {
            long count = actual.stream().filter(ns -> ns.contains(slug)).count();
            int min = minCount == null ? 1 : minCount;
            if (count < min) {
                passed = false;
                reasons.add(slug + " 出现次数 " + count + " < " + min);
            }
            if (maxCount != null && count > maxCount) {
                passed = false;
                reasons.add(slug + " 出现次数 " + count + " > " + maxCount);
            }
        }
        String reasoning = passed ? "子图调用校验通过: " + actual : "子图调用不满足要求: " + reasons;
        return new AssertionResult(passed, reasoning, Map.of("visited_subgraphs", actual));
    }

    private AssertionResult evalMaxSupersteps(Map<String, Object> params, GraphTrialEvidence graph) {
        int maxSteps = params.get("max_supersteps") instanceof Number n ? n.intValue() : Integer.MAX_VALUE;
        int actual = graph.superstepCount();
        boolean passed = actual <= maxSteps;
        String reasoning = passed
                ? "Superstep 数量 " + actual + " <= " + maxSteps
                : "Superstep 数量超限: " + actual + " > " + maxSteps;
        return new AssertionResult(passed, reasoning, Map.of("actual_supersteps", actual, "max_supersteps", maxSteps));
    }

    private AssertionResult evalMaxCostUsd(Map<String, Object> params, GraphTrialEvidence graph) {
        BigDecimal maxCost = params.get("max_cost_usd") != null
                ? new BigDecimal(String.valueOf(params.get("max_cost_usd")))
                : null;
        BigDecimal actual = graph.costUsd();
        boolean passed = maxCost == null || actual.compareTo(maxCost) <= 0;
        String reasoning = passed
                ? "成本校验通过: $" + actual
                : "成本超限: $" + actual + " > $" + maxCost;
        return new AssertionResult(passed, reasoning, Map.of("actual_cost_usd", actual, "max_cost_usd", maxCost == null ? "none" : maxCost));
    }

    private AssertionResult evalInterruptAssertion(Map<String, Object> params, GraphTrialEvidence graph) {
        List<String> expectedTypes = stringList(params.get("expected_types")).stream()
                .map(String::toUpperCase)
                .toList();
        Integer minCount = intOrNull(params.get("min_count"));
        Integer maxCount = intOrNull(params.get("max_count"));
        List<InterruptTicketEntity> tickets = graph.interrupts();
        List<String> actualTypes = tickets.stream()
                .map(t -> t.getInterruptType() == null ? "" : t.getInterruptType().name())
                .toList();

        boolean passed = true;
        StringBuilder sb = new StringBuilder();
        if (minCount != null && tickets.size() < minCount) {
            passed = false;
            sb.append("中断次数 ").append(tickets.size()).append(" < ").append(minCount).append("; ");
        }
        if (maxCount != null && tickets.size() > maxCount) {
            passed = false;
            sb.append("中断次数 ").append(tickets.size()).append(" > ").append(maxCount).append("; ");
        }
        for (String t : expectedTypes) {
            if (!actualTypes.contains(t)) {
                passed = false;
                sb.append("未触发期望中断类型 ").append(t).append("; ");
            }
        }
        String reasoning = passed ? "中断断言通过: " + actualTypes : sb.toString().trim();
        return new AssertionResult(passed, reasoning, Map.of("actual_types", actualTypes, "count", tickets.size()));
    }

    private AssertionResult evalChannelSchemaValid(Map<String, Object> params, GraphTrialEvidence graph) {
        String channel = stringOrNull(params.get("channel"));
        Object rawSchema = params.get("json_schema");
        if (channel == null || rawSchema == null) {
            return new AssertionResult(false, "channel_schema_valid 缺少 channel 或 json_schema 参数", Map.of());
        }
        Object value = graph.finalChannelState().get(channel);
        try {
            JsonNode schemaNode = JSON.valueToTree(rawSchema);
            JsonNode valueNode = JSON.valueToTree(value);
            JsonSchema schema = SCHEMA_FACTORY.getSchema(schemaNode);
            Set<ValidationMessage> errors = schema.validate(valueNode);
            boolean passed = errors.isEmpty();
            List<String> errList = errors.stream().map(ValidationMessage::getMessage).toList();
            String reasoning = passed
                    ? "Channel '" + channel + "' Schema 校验通过"
                    : "Channel '" + channel + "' Schema 校验失败: " + errList;
            return new AssertionResult(passed, reasoning, Map.of("channel", channel, "errors", errList));
        } catch (Exception e) {
            return new AssertionResult(false, "JSON Schema 校验异常: " + e.getMessage(), Map.of("channel", channel));
        }
    }

    private AssertionResult evalCelAssertion(
            Map<String, Object> params, TrialEvidence evidence, GraphTrialEvidence graph) {
        String expr = stringOrNull(params.get("expr"));
        if (expr == null) {
            return new AssertionResult(false, "cel_assertion 缺少 expr 参数", Map.of());
        }
        Map<String, Object> trajectory = new LinkedHashMap<>();
        trajectory.put("supersteps", graph.superstepCount());
        trajectory.put("visited_nodes", graph.visitedNodes());
        trajectory.put("visited_subgraphs", graph.visitedSubgraphs());
        trajectory.put("compacted", graph.visitedNodes().stream().anyMatch(n -> n.contains("compact")));
        trajectory.put("interrupt_count", graph.interrupts().size());

        List<Map<String, Object>> tools = new ArrayList<>();
        if (evidence.toolCalls() != null) {
            for (ToolCallAuditEntity tc : evidence.toolCalls()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("name", tc.getFunctionName() != null ? tc.getFunctionName() : tc.getToolId());
                row.put("status", tc.getStatus() == null ? "" : tc.getStatus());
                row.put("edited", tc.getApprovedArguments() != null);
                row.put("duration_ms", tc.getDurationMs() == null ? 0L : tc.getDurationMs());
                tools.add(row);
            }
        }

        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("latency_ms", evidence.latencyMs());
        metrics.put("input_tokens", evidence.inputTokens());
        metrics.put("output_tokens", evidence.outputTokens());
        metrics.put("cached_tokens", graph.cachedInputTokens());
        metrics.put("cost_usd", graph.costUsd().doubleValue());

        try {
            boolean passed = celEngine.evalBoolean(
                    expr,
                    graph.finalChannelState(),
                    evidence.finalAssistantReply(),
                    trajectory,
                    tools,
                    metrics);
            String reasoning = passed ? "CEL 断言通过: " + expr : "CEL 断言未通过: " + expr;
            return new AssertionResult(passed, reasoning, Map.of("expr", expr));
        } catch (Exception e) {
            return new AssertionResult(false, "CEL 断言执行错误: " + e.getMessage(), Map.of("expr", expr));
        }
    }

    private static Set<String> collectVisitedNodes(GraphTrialEvidence graph, String nsFilter) {
        Set<String> result = new LinkedHashSet<>();
        if (nsFilter == null) {
            result.addAll(graph.visitedNodes());
            for (RunStepMetricEntity m : graph.stepMetrics()) {
                if (m.getNodeId() != null) {
                    result.add(m.getNodeId());
                }
            }
            return result;
        }
        for (RunStepMetricEntity m : graph.stepMetrics()) {
            String ns = m.getCheckpointNs() == null ? "" : m.getCheckpointNs();
            if (nsFilter.equals(ns) && m.getNodeId() != null) {
                result.add(m.getNodeId());
            }
        }
        return result;
    }

    private static boolean containsSubsequenceAdjacent(List<String> actual, List<String> seq) {
        for (int i = 0; i <= actual.size() - seq.size(); i++) {
            boolean match = true;
            for (int j = 0; j < seq.size(); j++) {
                if (!actual.get(i + j).equals(seq.get(j))) {
                    match = false;
                    break;
                }
            }
            if (match) {
                return true;
            }
        }
        return false;
    }

    private static List<String> stringList(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (Object item : list) {
            if (item != null && !String.valueOf(item).isBlank()) {
                out.add(String.valueOf(item).trim());
            }
        }
        return out;
    }

    private static String stringOrNull(Object raw) {
        if (raw == null) {
            return null;
        }
        String s = String.valueOf(raw).trim();
        return s.isEmpty() ? null : s;
    }

    private static Integer intOrNull(Object raw) {
        if (raw instanceof Number n) {
            return n.intValue();
        }
        return null;
    }
}
