package com.athena.common.execution;

public enum ExecutionStopReason {
    NONE,
    USER_CANCELLED,
    LEASE_LOST,
    SHUTDOWN
}
