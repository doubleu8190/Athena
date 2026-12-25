package com.athena.graph.core;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;

public record NodeContext(
        String threadId,
        String runId,
        String checkpointNs,
        String checkpointId,
        String taskId,
        int superstep,
        Map<String, Object> resumePayloads,
        BooleanSupplier cancelProbe) {

    public NodeContext {
        resumePayloads = resumePayloads == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(resumePayloads));
        cancelProbe = cancelProbe == null ? () -> false : cancelProbe;
    }

    public boolean isCancelled() {
        return cancelProbe.getAsBoolean();
    }

    public void checkCancelled() {
        if (isCancelled()) {
            throw new GraphCancelledException("Execution cancelled at task " + taskId);
        }
    }

    public Object resumePayloadFor(String interruptId) {
        return resumePayloads.get(interruptId);
    }
}
