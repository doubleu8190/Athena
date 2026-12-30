package com.athena.graph.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.common.execution.ExecutionStopReason;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.common.store.StoreAccessContext;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeTaskAddress;
import com.athena.graph.middleware.StepTelemetryCollector;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

class ExecutionContextValueObjectsTest {

    @Test
    void nodeTaskAddressValidatesRequiredFieldsAndBuildsTelemetryKey() {
        assertThrows(
                NullPointerException.class,
                () -> new NodeTaskAddress(null, "run-1", "ns", "cp-1", "task-1", 0));
        assertThrows(
                NullPointerException.class,
                () -> new NodeTaskAddress("th-1", null, "ns", "cp-1", "task-1", 0));
        assertThrows(
                NullPointerException.class,
                () -> new NodeTaskAddress("th-1", "run-1", null, "cp-1", "task-1", 0));
        assertThrows(
                NullPointerException.class,
                () -> new NodeTaskAddress("th-1", "run-1", "ns", "cp-1", null, 0));

        NodeTaskAddress addr = new NodeTaskAddress("th-1", "run-1", "sub:0", null, "t-42", 3);
        assertNull(addr.checkpointId());
        assertEquals("t-42", addr.telemetryTaskKey());
    }

    @Test
    void executionIdentityLifecycleResourcesSecurityObservabilityContracts() {
        assertThrows(
                NullPointerException.class,
                () -> new ExecutionIdentity(null, "th", "br", "w1", 1L, null, null));
        assertThrows(
                NullPointerException.class,
                () -> new ExecutionIdentity("run", null, "br", "w1", 1L, null, null));
        assertThrows(
                NullPointerException.class,
                () -> new ExecutionIdentity("run", "th", null, "w1", 1L, null, null));
        assertThrows(
                NullPointerException.class,
                () -> new ExecutionIdentity("run", "th", "br", null, 1L, null, null));

        ExecutionIdentity identity =
                new ExecutionIdentity("run-1", "th-1", "br-1", "w-1", 7L, "ses-1", "gv-1");
        assertEquals("ses-1", identity.sessionId());
        assertEquals("gv-1", identity.rootGraphVersionId());

        assertThrows(NullPointerException.class, () -> new ExecutionLifecycle(null));
        ExecutionLifecycle lifecycle = ExecutionLifecycle.forIdentity(identity);
        assertTrue(!lifecycle.cancellationToken().isCancelled());
        assertEquals(ExecutionStopReason.NONE, lifecycle.cancellationToken().stopReason());

        assertThrows(NullPointerException.class, () -> new ExecutionResources(null, null, null));
        ExecutionResources emptyResources = ExecutionResources.empty(identity);
        assertNull(emptyResources.graphStore());
        assertNull(emptyResources.artifactStore());
        assertNotNull(emptyResources.idempotencyScope());

        ExecutionSecurity security = new ExecutionSecurity(null, null);
        assertEquals(CapabilityPolicy.defaults(), security.rootPolicy());
        assertNull(security.storeAccessContext());

        ExecutionObservability obs1 = new ExecutionObservability(null, null);
        ExecutionObservability obs2 = ExecutionObservability.noop();
        assertSame(GraphStreamSink.NOOP, obs1.streamSink());
        assertNotNull(obs1.telemetryCollector());
        assertNotSame(obs1.telemetryCollector(), obs2.telemetryCollector());
    }

    @Test
    void executionRuntimeContextNormalizesCopiesAndDerives() {
        assertThrows(
                NullPointerException.class,
                () -> new ExecutionRuntimeContext(null, null, null, null, null, null));

        ExecutionIdentity identity =
                new ExecutionIdentity("run-1", "th-1", "br-1", "w-1", 2L, null, null);
        ExecutionRuntimeContext defaults =
                new ExecutionRuntimeContext(identity, null, null, null, null, null);
        assertNotNull(defaults.lifecycle());
        assertEquals(ExecutionSecurity.DEFAULT, defaults.security());
        assertNotNull(defaults.resources());
        assertNotNull(defaults.observability());
        assertTrue(defaults.nodeExtensions().isEmpty());

        Map<Class<?>, Object> mutableExt = new HashMap<>();
        mutableExt.put(String.class, "ext-a");
        StoreAccessContext storeAccess = StoreAccessContext.superAdmin("u1", null);
        ExecutionSecurity customSecurity =
                new ExecutionSecurity(CapabilityPolicy.defaults(), storeAccess);
        ExecutionRuntimeContext custom =
                new ExecutionRuntimeContext(identity, null, customSecurity, null, null, mutableExt);
        mutableExt.put(Integer.class, 99);
        assertEquals("ext-a", custom.nodeExtensions().get(String.class));
        assertNull(custom.nodeExtensions().get(Integer.class));
        assertThrows(
                UnsupportedOperationException.class,
                () -> custom.nodeExtensions().put(Long.class, 1L));

        ExecutionRuntimeContext replacedExt =
                custom.withNodeExtensions(Map.of(Integer.class, 42));
        assertEquals(42, replacedExt.nodeExtensions().get(Integer.class));
        assertNull(replacedExt.nodeExtensions().get(String.class));

        ExecutionRuntimeContext clearedExt = custom.withNodeExtensions(null);
        assertTrue(clearedExt.nodeExtensions().isEmpty());

        ExecutionRuntimeContext narrowed = custom.withRootPolicy(null);
        assertEquals(CapabilityPolicy.defaults(), narrowed.security().rootPolicy());
        assertSame(storeAccess, narrowed.security().storeAccessContext());
    }

    @Test
    void nodeContextNormalizesCopiesAndFromRuntimePropagatesFields() {
        assertThrows(
                NullPointerException.class,
                () -> new NodeContext(null, null, null, null, null, null, null));

        NodeTaskAddress addr = new NodeTaskAddress("th-1", "run-1", "", null, "node-a", 1);
        NodeContext defaults = new NodeContext(addr, null, null, null, null, null, null);
        assertTrue(defaults.resumePayloads().isEmpty());
        assertTrue(!defaults.isCancelled());
        assertEquals(CapabilityPolicy.defaults(), defaults.effectivePolicy());
        assertNull(defaults.store());
        assertNull(defaults.storeAccessContext());
        assertNull(defaults.artifactStore());
        assertNull(defaults.checkpointId());
        assertSame(GraphStreamSink.NOOP, defaults.streamSink());
        assertNotNull(defaults.telemetryCollector());
        assertEquals(Optional.empty(), defaults.extension(null));
        assertNull(defaults.resumePayloadFor(null));

        Map<String, Object> mutablePayloads = new HashMap<>();
        mutablePayloads.put("int-1", "ok");
        StepTelemetryCollector collector = new StepTelemetryCollector();
        StoreAccessContext storeAccess = StoreAccessContext.superAdmin("u1", null);
        ExecutionIdentity identity =
                new ExecutionIdentity("run-1", "th-1", "br-1", "w-1", 5L, "ses-1", "gv-1");
        ExecutionRuntimeContext runtime =
                new ExecutionRuntimeContext(
                        identity,
                        ExecutionLifecycle.forIdentity(identity),
                        new ExecutionSecurity(CapabilityPolicy.defaults(), storeAccess),
                        ExecutionResources.empty(identity),
                        new ExecutionObservability(GraphStreamSink.NOOP, collector),
                        Map.of(String.class, "node-ext"));

        AtomicBoolean cancelled = new AtomicBoolean(false);
        NodeContext fromRuntime =
                NodeContext.fromRuntime(runtime, addr, mutablePayloads, CapabilityPolicy.defaults());
        mutablePayloads.put("int-2", "mutated");

        assertEquals("ok", fromRuntime.resumePayloadFor("int-1"));
        assertNull(fromRuntime.resumePayloadFor("int-2"));
        assertThrows(
                UnsupportedOperationException.class,
                () -> fromRuntime.resumePayloads().put("int-3", "x"));
        assertSame(collector, fromRuntime.telemetryCollector());
        assertSame(storeAccess, fromRuntime.storeAccessContext());
        assertEquals(Optional.of("node-ext"), fromRuntime.extension(String.class));
        assertEquals("node-a", fromRuntime.telemetryTaskKey());
        assertTrue(!fromRuntime.isCancelled() && !cancelled.get());

        String taskA = DeterministicIds.taskId("th-1", "", 0, "node-a", 0);
        String taskB = DeterministicIds.taskId("th-2", "", 0, "node-a", 0);
        assertEquals(taskA, DeterministicIds.taskId("th-1", "", 0, "node-a", 0));
        assertTrue(!taskA.equals(taskB));
        IdempotencyScope rootScope = IdempotencyScope.root("th-1");
        IdempotencyScope taskScope = rootScope.forTask(taskA);
        assertEquals(
                taskScope.deriveKey("tool_effect", "0"),
                IdempotencyScope.forTask("th-1", taskA).deriveKey("tool_effect", "0"));
        assertTrue(
                taskScope
                        .derivePrefixedKey(
                                new IdempotencyScope.PrefixedKeySpec(
                                        "tkt_", "tool_approval", "0|fn", 24))
                        .startsWith("tkt_"));
        assertTrue(
                !taskScope
                        .deriveKey("tool_approval", "0|fn")
                        .equals(taskScope.deriveKey("tool_escalation", "0|fn")));
    }
}
