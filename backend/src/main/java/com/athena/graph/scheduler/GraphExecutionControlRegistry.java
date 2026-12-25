package com.athena.graph.scheduler;

import com.athena.common.execution.ExecutionStopReason;
import com.athena.graph.runtime.CancellationToken;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

@Component
public class GraphExecutionControlRegistry {

    private final ConcurrentHashMap<String, CancellationToken> active = new ConcurrentHashMap<>();

    public void register(String runId, CancellationToken token) {
        active.put(runId, token);
    }

    public void unregister(String runId, CancellationToken token) {
        active.remove(runId, token);
    }

    public void signalCancel(String runId, ExecutionStopReason reason) {
        CancellationToken token = active.get(runId);
        if (token != null) {
            token.trigger(reason);
        }
    }

    public void signalAll(ExecutionStopReason reason) {
        for (CancellationToken token : active.values()) {
            token.trigger(reason);
        }
    }
}
