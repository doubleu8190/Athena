package com.athena.graph.core;

import com.athena.common.policy.CapabilityPolicy;
import com.athena.common.store.GraphStore;
import com.athena.common.store.StoreAccessContext;
import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.graph.middleware.StepTelemetryCollector;
import com.athena.graph.runtime.ExecutionObservability;
import com.athena.graph.runtime.ExecutionResources;
import com.athena.graph.runtime.ExecutionSecurity;
import com.athena.graph.runtime.GraphStreamSink;
import com.athena.graph.runtime.IdempotencyScope;

import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * 集成测试用 {@link NodeContext} 工厂辅助类。
 */
public final class NodeContexts {

    private NodeContexts() {
    }

    public static NodeContext minimal(
            String threadId,
            String runId,
            String checkpointNs,
            String checkpointId,
            String taskId,
            int superstep,
            Map<String, Object> resumePayloads,
            BooleanSupplier cancelProbe) {
        return of(
                threadId,
                runId,
                checkpointNs,
                checkpointId,
                taskId,
                superstep,
                resumePayloads,
                cancelProbe,
                null,
                null,
                null,
                null,
                null,
                GraphStreamSink.NOOP,
                Map.of());
    }

    public static NodeContext of(
            String threadId,
            String runId,
            String checkpointNs,
            String checkpointId,
            String taskId,
            int superstep,
            Map<String, Object> resumePayloads,
            BooleanSupplier cancelProbe,
            CapabilityPolicy effectivePolicy,
            GraphStore store,
            StoreAccessContext storeAccessContext,
            GraphArtifactStore artifactStore,
            StepTelemetryCollector telemetryCollector) {
        return of(
                threadId,
                runId,
                checkpointNs,
                checkpointId,
                taskId,
                superstep,
                resumePayloads,
                cancelProbe,
                effectivePolicy,
                store,
                storeAccessContext,
                artifactStore,
                telemetryCollector,
                GraphStreamSink.NOOP,
                Map.of());
    }

    public static NodeContext of(
            String threadId,
            String runId,
            String checkpointNs,
            String checkpointId,
            String taskId,
            int superstep,
            Map<String, Object> resumePayloads,
            BooleanSupplier cancelProbe,
            CapabilityPolicy effectivePolicy,
            GraphStore store,
            StoreAccessContext storeAccessContext,
            GraphArtifactStore artifactStore,
            StepTelemetryCollector telemetryCollector,
            GraphStreamSink streamSink,
            Map<Class<?>, Object> extensions) {
        NodeTaskAddress address =
                new NodeTaskAddress(
                        threadId, runId, checkpointNs, checkpointId, taskId, superstep);
        ExecutionSecurity security = new ExecutionSecurity(effectivePolicy, storeAccessContext);
        String safeThreadId = threadId == null ? "" : threadId;
        String safeRunId = runId == null ? "" : runId;
        ExecutionResources resources =
                new ExecutionResources(
                        store, artifactStore, IdempotencyScope.root(safeThreadId, safeRunId));
        ExecutionObservability observability =
                new ExecutionObservability(streamSink, telemetryCollector);
        return new NodeContext(
                address, resumePayloads, cancelProbe, security, resources, observability, extensions);
    }
}
