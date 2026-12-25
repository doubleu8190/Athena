package com.athena.graph.runtime;

import java.util.Optional;
import java.util.concurrent.Callable;

public final class ExecutionRuntimeScope {

    private static final ScopedValue<ExecutionRuntimeContext> CURRENT = ScopedValue.newInstance();

    private ExecutionRuntimeScope() {
    }

    public static void runWith(ExecutionRuntimeContext context, Runnable action) {
        ScopedValue.where(CURRENT, context).run(action);
    }

    public static <R> R callWith(ExecutionRuntimeContext context, Callable<R> action)
            throws Exception {
        return ScopedValue.where(CURRENT, context).call(action::call);
    }

    public static Optional<ExecutionRuntimeContext> currentOptional() {
        return CURRENT.isBound() ? Optional.of(CURRENT.get()) : Optional.empty();
    }

    public static ExecutionRuntimeContext requireCurrent() {
        return CURRENT.orElseThrow(
                () -> new IllegalStateException("No ExecutionRuntimeContext bound to current scope"));
    }
}
