package com.athena.graph.middleware.tool;

public record CircuitBreakerDelta(
        String toolKey,
        String argsKey,
        boolean success,
        boolean resetAll) {

    public static CircuitBreakerDelta record(String toolKey, String argsKey, boolean success) {
        return new CircuitBreakerDelta(
                toolKey == null ? "" : toolKey,
                argsKey == null ? "" : argsKey,
                success,
                false);
    }

    public static CircuitBreakerDelta reset() {
        return new CircuitBreakerDelta("", "", true, true);
    }
}
