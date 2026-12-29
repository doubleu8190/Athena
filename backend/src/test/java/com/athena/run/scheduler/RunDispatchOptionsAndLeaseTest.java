package com.athena.run.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.common.execution.ExecutionStopReason;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.core.GraphLeaseLostException;
import com.athena.graph.runtime.CancellationToken;
import com.athena.run.worker.RunExecutionOptions;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RunDispatchOptionsAndLeaseTest {

    @Test
    void dispatchOptionsNormalizesNullsCopiesRoutingOverridesAndMergesWithoutMutation() {
        assertSame(RunExecutionOptions.DEFAULT, RunDispatchOptions.DEFAULT.executionOptions());
        assertFalse(RunDispatchOptions.DEFAULT.suppressRealtime());
        assertEquals(Map.of(), RunDispatchOptions.DEFAULT.routingOverrides());

        RunDispatchOptions fromNull = new RunDispatchOptions(null, true, null);
        assertSame(RunExecutionOptions.DEFAULT, fromNull.executionOptions());
        assertTrue(fromNull.suppressRealtime());
        assertEquals(Map.of(), fromNull.routingOverrides());

        RunDispatchOptions twoArg = new RunDispatchOptions(RunExecutionOptions.DEFAULT, true);
        assertTrue(twoArg.suppressRealtime());
        assertEquals(Map.of(), twoArg.routingOverrides());

        Map<String, Object> source = new LinkedHashMap<>();
        source.put("eval_tool_execution_mode", "mock");
        RunDispatchOptions copied =
                new RunDispatchOptions(RunExecutionOptions.DEFAULT, false, source);
        source.put("eval_isolated_db_schema", "mutated_after_construct");
        assertEquals(Map.of("eval_tool_execution_mode", "mock"), copied.routingOverrides());
        assertThrows(
                UnsupportedOperationException.class,
                () -> copied.routingOverrides().put("k", "v"));

        assertSame(copied, copied.withRoutingOverrides(null));
        assertSame(copied, copied.withRoutingOverrides(Map.of()));

        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("eval_tool_execution_mode", "isolated");
        extra.put("eval_isolated_db_schema", "eval_s1");
        RunDispatchOptions merged = copied.withRoutingOverrides(extra);
        assertEquals("mock", copied.routingOverrides().get("eval_tool_execution_mode"));
        assertFalse(copied.routingOverrides().containsKey("eval_isolated_db_schema"));
        assertEquals("isolated", merged.routingOverrides().get("eval_tool_execution_mode"));
        assertEquals("eval_s1", merged.routingOverrides().get("eval_isolated_db_schema"));
    }

    @Test
    void runLeaseValidatesNonNullsNormalizesFallbackFieldsAndDetectsRetryAttempt() {
        CancellationToken token = new CancellationToken("run_1", "worker_1", 1L);
        assertThrows(NullPointerException.class, () -> new RunLease(null, "worker_1", 1L, token));
        assertThrows(NullPointerException.class, () -> new RunLease("run_1", null, 1L, token));
        assertThrows(NullPointerException.class, () -> new RunLease("run_1", "worker_1", 1L, null));

        GraphRunEntity withoutEpochOrWorker = new GraphRunEntity();
        withoutEpochOrWorker.setId("run_fallback");
        RunLease fallbackLease = RunLease.fromClaimedRun(withoutEpochOrWorker, "fallback_worker");
        assertEquals("run_fallback", fallbackLease.runId());
        assertEquals("fallback_worker", fallbackLease.workerId());
        assertEquals(1L, fallbackLease.executionEpoch());
        assertFalse(fallbackLease.isRetryAttempt());
        fallbackLease.cancellationToken().trigger(ExecutionStopReason.LEASE_LOST);
        GraphLeaseLostException leaseLost =
                assertThrows(
                        GraphLeaseLostException.class,
                        fallbackLease.cancellationToken()::throwIfCancelled);
        assertTrue(leaseLost.getMessage().contains("run_fallback"));
        assertTrue(leaseLost.getMessage().contains("fallback_worker"));

        GraphRunEntity retryRun = new GraphRunEntity();
        retryRun.setId("run_retry");
        retryRun.setWorkerId("assigned_worker");
        retryRun.setExecutionEpoch(2L);
        RunLease retryLease = RunLease.fromClaimedRun(retryRun, "fallback_worker");
        assertEquals("assigned_worker", retryLease.workerId());
        assertEquals(2L, retryLease.executionEpoch());
        assertTrue(retryLease.isRetryAttempt());
    }
}
