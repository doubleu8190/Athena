package com.athena.common.execution;

public interface ExecutionControl {

    AutoCloseable NOOP_CLOSEABLE = () -> {};

    ExecutionControl NONE = new ExecutionControl() {
        @Override
        public boolean isCancelled() {
            return false;
        }

        @Override
        public ExecutionStopReason stopReason() {
            return ExecutionStopReason.NONE;
        }

        @Override
        public AutoCloseable bind(Runnable abortAction) {
            return NOOP_CLOSEABLE;
        }
    };

    boolean isCancelled();

    ExecutionStopReason stopReason();

    default boolean isUserCancelled() {
        return stopReason() == ExecutionStopReason.USER_CANCELLED;
    }

    default boolean isAbortedWithoutUserCancel() {
        ExecutionStopReason reason = stopReason();
        return reason == ExecutionStopReason.LEASE_LOST || reason == ExecutionStopReason.SHUTDOWN;
    }

    AutoCloseable bind(Runnable abortAction);
}
