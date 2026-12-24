package com.athena.run.worker;

import com.athena.common.execution.ExecutionControl;
import com.athena.common.execution.ExecutionStopReason;
import com.athena.run.entity.RunEntity;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class RunExecutionControlRegistry {

    private static final Logger log = LoggerFactory.getLogger(RunExecutionControlRegistry.class);

    private final ConcurrentHashMap<String, ActiveRunControl> activeByRunId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Set<String>> activeChildrenByParentId = new ConcurrentHashMap<>();

    public ActiveRunControl register(RunEntity run, Thread execThread) {
        String runId = run.getId();
        long epoch = run.effectiveEpoch(1L);
        String parentRunId = run.getParentRunId();
        ActiveRunControl control = new ActiveRunControl(runId, epoch, parentRunId, execThread);
        activeByRunId.put(runId, control);
        if (parentRunId != null && !parentRunId.isBlank()) {
            activeChildrenByParentId
                    .computeIfAbsent(parentRunId, key -> ConcurrentHashMap.newKeySet())
                    .add(runId);
        }
        return control;
    }

    public void unregister(String runId, long executionEpoch) {
        if (runId == null || runId.isBlank()) {
            return;
        }
        ActiveRunControl existing = activeByRunId.get(runId);
        if (existing == null || existing.executionEpoch != executionEpoch) {
            return;
        }
        if (!activeByRunId.remove(runId, existing)) {
            return;
        }
        String parentRunId = existing.parentRunId;
        if (parentRunId != null && !parentRunId.isBlank()) {
            activeChildrenByParentId.computeIfPresent(parentRunId, (key, children) -> {
                children.remove(runId);
                return children.isEmpty() ? null : children;
            });
        }
    }

    public ExecutionControl getOrNone(String runId) {
        if (runId == null || runId.isBlank()) {
            return ExecutionControl.NONE;
        }
        ActiveRunControl control = activeByRunId.get(runId);
        return control != null ? control : ExecutionControl.NONE;
    }

    public void signalCancel(String runId, ExecutionStopReason reason) {
        if (runId == null || runId.isBlank()) {
            return;
        }
        ExecutionStopReason effectiveReason = reason != null && reason != ExecutionStopReason.NONE
                ? reason
                : ExecutionStopReason.USER_CANCELLED;
        ActiveRunControl control = activeByRunId.get(runId);
        if (control != null) {
            control.trigger(effectiveReason);
        }
        Set<String> children = activeChildrenByParentId.get(runId);
        if (children != null && !children.isEmpty()) {
            List<String> snapshot = new ArrayList<>(children);
            for (String childId : snapshot) {
                signalCancel(childId, effectiveReason);
            }
        }
    }

    public void signalAll(ExecutionStopReason reason) {
        ExecutionStopReason effectiveReason = reason != null && reason != ExecutionStopReason.NONE
                ? reason
                : ExecutionStopReason.SHUTDOWN;
        for (ActiveRunControl control : activeByRunId.values()) {
            control.trigger(effectiveReason);
        }
    }

    public int activeCount() {
        return activeByRunId.size();
    }

    public static final class ActiveRunControl implements ExecutionControl {

        private final String runId;
        private final long executionEpoch;
        private final String parentRunId;
        private final Thread execThread;
        private final AtomicReference<ExecutionStopReason> reason = new AtomicReference<>(ExecutionStopReason.NONE);
        private final AtomicLong hookSeq = new AtomicLong(0L);
        private final ConcurrentHashMap<Long, Runnable> abortHooks = new ConcurrentHashMap<>();

        ActiveRunControl(String runId, long executionEpoch, String parentRunId, Thread execThread) {
            this.runId = runId;
            this.executionEpoch = executionEpoch;
            this.parentRunId = parentRunId;
            this.execThread = execThread;
        }

        public String runId() {
            return runId;
        }

        public long executionEpoch() {
            return executionEpoch;
        }

        public String parentRunId() {
            return parentRunId;
        }

        @Override
        public boolean isCancelled() {
            return reason.get() != ExecutionStopReason.NONE;
        }

        @Override
        public ExecutionStopReason stopReason() {
            return reason.get();
        }

        @Override
        public AutoCloseable bind(Runnable abortAction) {
            if (abortAction == null) {
                return ExecutionControl.NOOP_CLOSEABLE;
            }
            long hookId = hookSeq.incrementAndGet();
            abortHooks.put(hookId, abortAction);
            if (isCancelled()) {
                if (abortHooks.remove(hookId) != null) {
                    runHookSafely(abortAction);
                }
                return ExecutionControl.NOOP_CLOSEABLE;
            }
            return () -> abortHooks.remove(hookId);
        }

        public void trigger(ExecutionStopReason nextReason) {
            ExecutionStopReason effective = nextReason != null && nextReason != ExecutionStopReason.NONE
                    ? nextReason
                    : ExecutionStopReason.USER_CANCELLED;
            if (!reason.compareAndSet(ExecutionStopReason.NONE, effective)) {
                return;
            }
            List<Long> ids = new ArrayList<>(abortHooks.keySet());
            for (Long id : ids) {
                Runnable hook = abortHooks.remove(id);
                if (hook != null) {
                    runHookSafely(hook);
                }
            }
            if (execThread != null) {
                execThread.interrupt();
            }
        }

        private void runHookSafely(Runnable hook) {
            try {
                hook.run();
            } catch (Exception e) {
                log.debug("run_control_abort_hook_failed run_id={} epoch={} err={}",
                        runId, executionEpoch, e.getMessage());
            }
        }
    }
}
