package com.athena.tool.pipeline;

import com.athena.common.Hashes;
import com.athena.config.JacksonConfig;
import com.fasterxml.jackson.core.JsonProcessingException;
import java.util.Map;
import org.springframework.lang.Nullable;

/**
 * 工具连续失败熔断器，按相同参数与相同工具两个维度评估并记录熔断状态增量。
 */
public final class ToolCircuitBreaker {

    private static final String ERROR_CIRCUIT_BREAKER_OPEN = "tool_circuit_breaker_open";

    private final int sameArgsLimit;
    private final int sameToolLimit;

    /**
     * 构造工具熔断器实例。
     *
     * @param sameArgsLimit 相同参数连续失败阈值（最小值被钳制为 1）
     * @param sameToolLimit 相同工具连续失败阈值（最小值被钳制为 1）
     */
    public ToolCircuitBreaker(int sameArgsLimit, int sameToolLimit) {
        this.sameArgsLimit = Math.max(1, sameArgsLimit);
        this.sameToolLimit = Math.max(1, sameToolLimit);
    }

    /**
     * 返回相同参数连续失败熔断阈值。
     *
     * @return 生效的同参数失败上限
     */
    public int sameArgsLimit() {
        return sameArgsLimit;
    }

    /**
     * 返回相同工具连续失败熔断阈值。
     *
     * @return 生效的同工具失败上限
     */
    public int sameToolLimit() {
        return sameToolLimit;
    }

    /**
     * 在执行工具前检查是否已达到熔断上限。
     *
     * @param invocation 待执行的工具调用上下文
     * @return 已触发熔断时返回错误结果；允许执行时返回 {@code null}
     */
    @Nullable
    public ToolInvocationResult checkBefore(ToolInvocation invocation) {
        String toolKey = toolKey(invocation);
        String argsKey = argsKey(toolKey, invocation.arguments());
        CircuitBreakerState state = invocation.circuitBreakerState() == null
                ? CircuitBreakerState.empty()
                : invocation.circuitBreakerState();

        if (state.sameArgsCount(argsKey) >= sameArgsLimit) {
            return ToolInvocationResult.error(
                    ERROR_CIRCUIT_BREAKER_OPEN,
                    "工具 " + toolKey + " 相同参数连续失败达到熔断上限。");
        }
        if (state.sameToolCount(toolKey) >= sameToolLimit) {
            return ToolInvocationResult.error(
                    ERROR_CIRCUIT_BREAKER_OPEN,
                    "工具 " + toolKey + " 连续失败达到熔断上限。");
        }
        return null;
    }

    /**
     * 为工具执行结果附加本次调用产生的熔断状态增量。
     *
     * @param invocation 工具调用上下文
     * @param result     工具执行结果
     * @return 附加熔断增量后的结果对象
     */
    public ToolInvocationResult attachDelta(ToolInvocation invocation, ToolInvocationResult result) {
        String toolKey = toolKey(invocation);
        String argsKey = argsKey(toolKey, invocation.arguments());
        return result.withCircuitBreakerDelta(
                CircuitBreakerDelta.record(toolKey, argsKey, result.success()));
    }

    private static String toolKey(ToolInvocation invocation) {
        return invocation.functionName() == null ? "" : invocation.functionName();
    }

    private static String argsKey(String toolKey, Map<String, Object> arguments) {
        return toolKey + "|" + hashArgs(arguments);
    }

    private static String hashArgs(Map<String, Object> arguments) {
        try {
            return Hashes.sha256Hex(
                    JacksonConfig.sharedJsonMapper().writeValueAsString(arguments == null ? Map.of() : arguments));
        } catch (JsonProcessingException e) {
            // 参数映射含不可序列化对象时降级为字符串哈希，保证熔断计数键仍可稳定生成。
            return Hashes.sha256Hex(String.valueOf(arguments));
        }
    }
}
