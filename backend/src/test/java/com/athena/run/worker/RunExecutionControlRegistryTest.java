package com.athena.run.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.common.execution.ExecutionControl;
import com.athena.common.execution.ExecutionStopReason;
import com.athena.run.entity.RunEntity;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class RunExecutionControlRegistryTest {

    private static RunEntity runOf(String id, long epoch, String parentRunId) {
        RunEntity run = new RunEntity();
        run.setId(id);
        run.setExecutionEpoch(epoch);
        run.setParentRunId(parentRunId);
        return run;
    }

    @Test
    void registerUnregisterRespectsEpochAndCleansParentIndex() {
        RunExecutionControlRegistry registry = new RunExecutionControlRegistry();
        registry.register(runOf("run_p", 1L, null), null);
        registry.register(runOf("run_c", 2L, "run_p"), null);
        assertEquals(2, registry.activeCount());

        registry.unregister("run_c", 1L);
        assertEquals(2, registry.activeCount());

        registry.unregister("run_c", 2L);
        assertEquals(1, registry.activeCount());
        assertSame(ExecutionControl.NONE, registry.getOrNone("run_c"));

        registry.register(runOf("run_p", 2L, null), null);
        registry.unregister("run_p", 1L);
        assertEquals(1, registry.activeCount());
        registry.unregister("run_p", 2L);
        assertEquals(0, registry.activeCount());
    }

    @Test
    void signalCancelIsIdempotentAndCascadesToChildren() {
        RunExecutionControlRegistry registry = new RunExecutionControlRegistry();
        var parentControl = registry.register(runOf("run_p", 1L, null), null);
        var childControl = registry.register(runOf("run_c", 1L, "run_p"), null);

        AtomicInteger parentHooks = new AtomicInteger();
        AtomicInteger childHooks = new AtomicInteger();
        parentControl.bind(parentHooks::incrementAndGet);
        childControl.bind(childHooks::incrementAndGet);

        registry.signalCancel("run_p", ExecutionStopReason.USER_CANCELLED);
        registry.signalCancel("run_p", ExecutionStopReason.LEASE_LOST);

        assertTrue(parentControl.isCancelled());
        assertEquals(ExecutionStopReason.USER_CANCELLED, parentControl.stopReason());
        assertTrue(childControl.isCancelled());
        assertEquals(ExecutionStopReason.USER_CANCELLED, childControl.stopReason());
        assertEquals(1, parentHooks.get());
        assertEquals(1, childHooks.get());
    }

    @Test
    void bindAfterCancelledRunsImmediatelyAndCloseUnbindsBeforeCancel() throws Exception {
        RunExecutionControlRegistry registry = new RunExecutionControlRegistry();
        var control = registry.register(runOf("run_1", 1L, null), null);

        AtomicInteger unboundCalls = new AtomicInteger();
        try (AutoCloseable guard = control.bind(unboundCalls::incrementAndGet)) {
            assertFalse(control.isCancelled());
        }

        registry.signalCancel("run_1", ExecutionStopReason.USER_CANCELLED);
        assertEquals(0, unboundCalls.get());

        AtomicInteger lateCalls = new AtomicInteger();
        try (AutoCloseable ignored = control.bind(lateCalls::incrementAndGet)) {
            assertEquals(1, lateCalls.get());
        }
    }

    @Test
    void signalAllTriggersEveryActiveRun() {
        RunExecutionControlRegistry registry = new RunExecutionControlRegistry();
        var c1 = registry.register(runOf("run_a", 1L, null), null);
        var c2 = registry.register(runOf("run_b", 1L, null), null);

        registry.signalAll(ExecutionStopReason.SHUTDOWN);

        assertEquals(ExecutionStopReason.SHUTDOWN, c1.stopReason());
        assertEquals(ExecutionStopReason.SHUTDOWN, c2.stopReason());
    }
}
