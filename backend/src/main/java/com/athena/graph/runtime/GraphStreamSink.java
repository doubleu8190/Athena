package com.athena.graph.runtime;

import java.util.Map;

public interface GraphStreamSink {

    GraphStreamSink NOOP = (event, checkpointNs, superstep, nodeId, payload) -> {
    };

    void emit(
            String event,
            String checkpointNs,
            int superstep,
            String nodeId,
            Map<String, Object> payload);
}
