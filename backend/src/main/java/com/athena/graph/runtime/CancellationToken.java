package com.athena.graph.runtime;

import com.athena.common.execution.ExecutionControl;
import com.athena.common.execution.ExecutionStopReason;
import com.athena.graph.core.GraphCancelledException;
import com.athena.graph.core.GraphLeaseLostException;
import com.athena.graph.core.GraphShutdownException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

public final class CancellationToken implements ExecutionControl {

    private final String runId;
    private final String workerId;
    private final long executionEpoch;
    private final AtomicReference<ExecutionStopReason> stopReason =
            new AtomicReference<>(ExecutionStopReason.NONE);
    private final AtomicLong seq = new AtomicLong(0L);
    private final ConcurrentHashMap<Long, Runnable> hooks = new ConcurrentHashMap<>();

    public CancellationToken(String runId, String workerId, long executionEpoch) {
        this.runId = runId;
        this.workerId = workerId;
        this.executionEpoch = executionEpoch;
    }

    public boolean isCancelled() {
        return stopReason.get() != ExecutionStopReason.NONE;
    }

    public ExecutionStopReason stopReason() {
        return stopReason.get();
    }

    public void trigger(ExecutionStopReason reason) {
        ExecutionStopReason effective =
                reason == null || reason == ExecutionStopReason.NONE
                        ? ExecutionStopReason.USER_CANCELLED
                        : reason;
        if (!stopReason.compareAndSet(ExecutionStopReason.NONE, effective)) {
            return;
        }
        List<Long> keys = new ArrayList<>(hooks.keySet());
        for (Long key : keys) {
            Runnable hook = hooks.remove(key);
            if (hook != null) {
                hook.run();
            }
        }
    }

    public AutoCloseable bind(Runnable abortAction) {
        if (abortAction == null) {
            return () -> {};
        }
        long id = seq.incrementAndGet();
        hooks.put(id, abortAction);
        if (isCancelled()) {
            if (hooks.remove(id) != null) {
                abortAction.run();
            }
            return () -> {};
        }
        return () -> hooks.remove(id);
    }

    public void throwIfCancelled() {
        ExecutionStopReason reason = stopReason.get();
        if (reason == ExecutionStopReason.NONE) {
            return;
        }
        if (reason == ExecutionStopReason.LEASE_LOST) {
            throw new GraphLeaseLostException(runId, workerId, executionEpoch);
        }
        if (reason == ExecutionStopReason.SHUTDOWN) {
            throw new GraphShutdownException(runId, workerId, executionEpoch);
        }
        throw new GraphCancelledException("Graph run cancelled: reason=" + reason);
    }
}
