package com.athena.graph.middleware.tool;

import com.athena.common.Hashes;
import com.athena.config.JacksonConfig;
import com.fasterxml.jackson.core.JsonProcessingException;
import java.util.Map;

public final class CircuitBreakerInterceptor implements ToolInterceptor {

    private final int sameArgsLimit;
    private final int sameToolLimit;

    public CircuitBreakerInterceptor() {
        this(2, 3);
    }

    public CircuitBreakerInterceptor(int sameArgsLimit, int sameToolLimit) {
        this.sameArgsLimit = Math.max(1, sameArgsLimit);
        this.sameToolLimit = Math.max(1, sameToolLimit);
    }

    @Override
    public ToolInvocationResult intercept(ToolInvocation invocation, ToolInvocationChain next) {
        String toolKey = invocation.functionName() == null ? "" : invocation.functionName();
        String argsKey = toolKey + "|" + hashArgs(invocation.arguments());
        CircuitBreakerState state = invocation.circuitBreakerState() == null
                ? CircuitBreakerState.empty()
                : invocation.circuitBreakerState();

        if (state.sameArgsCount(argsKey) >= sameArgsLimit) {
            return ToolInvocationResult.error(
                    "tool_circuit_breaker_open",
                    "工具 " + toolKey + " 相同参数连续失败达到熔断上限。");
        }
        if (state.sameToolCount(toolKey) >= sameToolLimit) {
            return ToolInvocationResult.error(
                    "tool_circuit_breaker_open",
                    "工具 " + toolKey + " 连续失败达到熔断上限。");
        }

        ToolInvocationResult result = next.proceed(invocation);
        return result.withCircuitBreakerDelta(
                CircuitBreakerDelta.record(toolKey, argsKey, result.success()));
    }

    private String hashArgs(Map<String, Object> arguments) {
        try {
            return Hashes.sha256Hex(
                    JacksonConfig.sharedJsonMapper().writeValueAsString(arguments == null ? Map.of() : arguments));
        } catch (JsonProcessingException e) {
            return Hashes.sha256Hex(String.valueOf(arguments));
        }
    }
}
