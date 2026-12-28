package com.athena.graph.core;

import com.athena.common.policy.CapabilityPolicy;

import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.graph.middleware.StepTelemetryCollector;
import com.athena.graph.runtime.ExecutionRuntimeContext;
import com.athena.graph.runtime.ExecutionRuntimeScope;
import com.athena.graph.runtime.GraphStreamSink;
import com.athena.common.store.GraphStore;
import com.athena.common.store.StoreAccessContext;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.BooleanSupplier;

public record NodeContext(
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

    public NodeContext {
        resumePayloads = resumePayloads == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(resumePayloads));
        cancelProbe = cancelProbe == null ? () -> false : cancelProbe;
        effectivePolicy = effectivePolicy == null ? CapabilityPolicy.defaults() : effectivePolicy;
        streamSink = streamSink == null ? GraphStreamSink.NOOP : streamSink;
        extensions = extensions == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(extensions));
    }

    public NodeContext(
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
            GraphStreamSink streamSink) {
        this(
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
                streamSink,
                Map.of());
    }

    @SuppressWarnings("unchecked")
    public <T> Optional<T> extension(Class<T> type) {
        if (type == null) {
            return Optional.empty();
        }
        Object val = extensions.get(type);
        return type.isInstance(val) ? Optional.of((T) val) : Optional.empty();
    }

    public NodeContext(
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
        this(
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
                GraphStreamSink.NOOP);
    }

    public NodeContext(
            String threadId,
            String runId,
            String checkpointNs,
            String checkpointId,
            String taskId,
            int superstep,
            Map<String, Object> resumePayloads,
            BooleanSupplier cancelProbe) {
        this(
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
                GraphStreamSink.NOOP);
    }

    public boolean isCancelled() {
        return cancelProbe.getAsBoolean();
    }

    public void checkCancelled() {
        ExecutionRuntimeContext runtime = ExecutionRuntimeScope.currentOptional().orElse(null);
        if (runtime != null && runtime.cancellationToken() != null) {
            runtime.cancellationToken().throwIfCancelled();
        }
        if (isCancelled()) {
            throw new GraphCancelledException("Execution cancelled at task " + taskId);
        }
    }

    public Object resumePayloadFor(String interruptId) {
        return resumePayloads.get(interruptId);
    }

    public String telemetryTaskKey() {
        return checkpointNs + "|" + taskId;
    }
}
