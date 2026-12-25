package com.athena.graph.runtime;

import java.util.Map;

public interface GraphStreamSink {

    GraphStreamSink NOOP = (mode, event, checkpointNs, superstep, nodeId, payload) -> {
    };

    void emit(
            StreamMode mode,
            String event,
            String checkpointNs,
            int superstep,
            String nodeId,
            Map<String, Object> payload);

    default void emit(
            String event,
            String checkpointNs,
            int superstep,
            String nodeId,
            Map<String, Object> payload) {
        emit(StreamMode.UPDATES, event, checkpointNs, superstep, nodeId, payload);
    }
}
