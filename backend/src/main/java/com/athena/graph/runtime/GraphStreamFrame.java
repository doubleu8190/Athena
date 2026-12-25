package com.athena.graph.runtime;

import java.util.Map;

public record GraphStreamFrame(
        StreamMode mode,
        String event,
        String runId,
        String branchId,
        String checkpointNs,
        int superstep,
        String nodeId,
        long seq,
        Map<String, Object> payload) {

    public GraphStreamFrame {
        mode = mode == null ? StreamMode.UPDATES : mode;
        event = event == null ? "" : event;
        checkpointNs = checkpointNs == null ? "" : checkpointNs;
        payload = payload == null ? Map.of() : Map.copyOf(payload);
    }
}
