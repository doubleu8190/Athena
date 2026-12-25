package com.athena.graph.middleware.tool;

import com.athena.graph.core.InterruptSpec;

public final class ToolApprovalInterruptException extends RuntimeException {

    private final InterruptSpec interruptSpec;

    public ToolApprovalInterruptException(InterruptSpec interruptSpec) {
        super("Tool execution requires interrupt: " + interruptSpec.interruptId());
        this.interruptSpec = interruptSpec;
    }

    public InterruptSpec interruptSpec() {
        return interruptSpec;
    }
}
