package com.athena.run.worker;

import com.athena.config.JacksonConfig;
import com.athena.tool.runtime.ToolRetryPolicy;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * 单次 Run 生命周期内的双维度工具失败软熔断器：
 * 1) 同工具 + 同规范化参数连续失败达阈值（默认 2 次）触发重复调用熔断；
 * 2) 同工具任意参数连续失败达阈值（默认 3 次）在本轮 Run 禁用该工具。
 */
final class ToolFailureCircuitBreaker {

    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();

    enum TripReason {
        SAME_ARGS_REPEATED,
        TOOL_DISABLED
    }

    record CircuitTrip(TripReason reason, int consecutiveFailures, String message) {
    }

    private final int sameArgsLimit;
    private final int sameToolLimit;
    private final Map<String, Integer> consecutiveFailuresByToolAndArgs = new HashMap<>();
    private final Map<String, Integer> consecutiveFailuresByTool = new HashMap<>();

    ToolFailureCircuitBreaker(int sameArgsLimit, int sameToolLimit) {
        this.sameArgsLimit = Math.max(1, sameArgsLimit);
        this.sameToolLimit = Math.max(1, sameToolLimit);
    }

    static ToolFailureCircuitBreaker from(ToolRetryPolicy policy) {
        ToolRetryPolicy safe = policy != null ? policy : ToolRetryPolicy.defaults();
        return new ToolFailureCircuitBreaker(
                safe.sameArgsCircuitLimit(), safe.sameToolCircuitLimit());
    }

    Optional<CircuitTrip> checkTripped(String toolName, String argumentsJson) {
        String safeName = toolName != null ? toolName : "";
        int toolFailures = consecutiveFailuresByTool.getOrDefault(safeName, 0);
        if (toolFailures >= sameToolLimit) {
            return Optional.of(
                    new CircuitTrip(
                            TripReason.TOOL_DISABLED,
                            toolFailures,
                            "工具 "
                                    + safeName
                                    + " 已连续失败 "
                                    + toolFailures
                                    + " 次，在本轮对话中已被熔断禁用。"));
        }
        String argsKey = buildArgsKey(safeName, argumentsJson);
        int argsFailures = consecutiveFailuresByToolAndArgs.getOrDefault(argsKey, 0);
        if (argsFailures >= sameArgsLimit) {
            return Optional.of(
                    new CircuitTrip(
                            TripReason.SAME_ARGS_REPEATED,
                            argsFailures,
                            "工具 "
                                    + safeName
                                    + " 使用相同参数已连续失败 "
                                    + argsFailures
                                    + " 次，已禁止重复相同调用。"));
        }
        return Optional.empty();
    }

    void recordSuccess(String toolName, String argumentsJson) {
        String safeName = toolName != null ? toolName : "";
        consecutiveFailuresByTool.remove(safeName);
        consecutiveFailuresByToolAndArgs.remove(buildArgsKey(safeName, argumentsJson));
    }

    @SuppressWarnings("null")
    void recordFailure(String toolName, String argumentsJson) {
        String safeName = toolName != null ? toolName : "";
        consecutiveFailuresByTool.merge(safeName, 1, Integer::sum);
        consecutiveFailuresByToolAndArgs.merge(buildArgsKey(safeName, argumentsJson), 1, Integer::sum);
    }

    /**
     * 不可重试的权限拒绝直接触发工具级熔断，阻止模型以不同参数重复试探消耗推理轮次。
     */
    void recordPermissionDenied(String toolName, String argumentsJson) {
        String safeName = toolName != null ? toolName : "";
        consecutiveFailuresByTool.merge(safeName, sameToolLimit, Math::max);
        consecutiveFailuresByToolAndArgs.merge(buildArgsKey(safeName, argumentsJson), sameArgsLimit, Math::max);
    }

    private static String buildArgsKey(String toolName, String argumentsJson) {
        return toolName + "::" + canonicalizeArgs(argumentsJson);
    }

    static String canonicalizeArgs(String argumentsJson) {
        if (argumentsJson == null || argumentsJson.isBlank()) {
            return "{}";
        }
        String trimmed = argumentsJson.trim();
        try {
            JsonNode node = JSON_MAPPER.readTree(trimmed);
            Object normalized = normalizeJsonNode(node);
            return JSON_MAPPER.writeValueAsString(normalized);
        } catch (Exception ignored) {
            return trimmed;
        }
    }

    private static Object normalizeJsonNode(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isObject()) {
            TreeMap<String, Object> sorted = new TreeMap<>();
            var fields = node.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                sorted.put(entry.getKey(), normalizeJsonNode(entry.getValue()));
            }
            return sorted;
        }
        if (node.isArray()) {
            List<Object> items = new ArrayList<>(node.size());
            for (JsonNode item : node) {
                items.add(normalizeJsonNode(item));
            }
            return items;
        }
        if (node.isBoolean()) {
            return node.asBoolean();
        }
        if (node.isNumber()) {
            return node.numberValue();
        }
        return node.asText();
    }
}
