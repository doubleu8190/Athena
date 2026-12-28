package com.athena.graph.runtime;

import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.graph.middleware.StepTelemetryCollector;
import com.athena.common.store.GraphStore;
import com.athena.common.store.StoreAccessContext;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

public record ExecutionRuntimeContext(
        String runId,
        String threadId,
        String branchId,
        String workerId,
        long executionEpoch,
        CancellationToken cancellationToken,
        GraphStreamSink streamSink,
        Instant deadlineAt,
        GraphStore graphStore,
        StoreAccessContext storeAccessContext,
        GraphArtifactStore artifactStore,
        CapabilityPolicy rootPolicy,
        StepTelemetryCollector telemetryCollector,
        String sessionId,
        String rootGraphVersionId,
        IdempotencyScope idempotencyScope,
        Map<Class<?>, Object> nodeExtensions) {

    public ExecutionRuntimeContext {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(threadId, "threadId");
        Objects.requireNonNull(branchId, "branchId");
        Objects.requireNonNull(workerId, "workerId");
        cancellationToken = cancellationToken == null
                ? new CancellationToken(runId, workerId, executionEpoch)
                : cancellationToken;
        streamSink = streamSink == null ? GraphStreamSink.NOOP : streamSink;
        rootPolicy = rootPolicy == null ? CapabilityPolicy.defaults() : rootPolicy;
        telemetryCollector = telemetryCollector == null
                ? new StepTelemetryCollector()
                : telemetryCollector;
        idempotencyScope = idempotencyScope == null
                ? IdempotencyScope.root(threadId, runId)
                : idempotencyScope;
        nodeExtensions = nodeExtensions == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(nodeExtensions));
    }

    public ExecutionRuntimeContext(
            String runId,
            String threadId,
            String branchId,
            String workerId,
            long executionEpoch,
            CancellationToken cancellationToken,
            GraphStreamSink streamSink,
            Instant deadlineAt,
            GraphStore graphStore,
            StoreAccessContext storeAccessContext,
            GraphArtifactStore artifactStore,
            CapabilityPolicy rootPolicy,
            StepTelemetryCollector telemetryCollector,
            String sessionId,
            String rootGraphVersionId,
            IdempotencyScope idempotencyScope) {
        this(
                runId,
                threadId,
                branchId,
                workerId,
                executionEpoch,
                cancellationToken,
                streamSink,
                deadlineAt,
                graphStore,
                storeAccessContext,
                artifactStore,
                rootPolicy,
                telemetryCollector,
                sessionId,
                rootGraphVersionId,
                idempotencyScope,
                Map.of());
    }

    public ExecutionRuntimeContext(
            String runId,
            String threadId,
            String branchId,
            String workerId,
            long executionEpoch,
            CancellationToken cancellationToken,
            GraphStreamSink streamSink,
            Instant deadlineAt,
            GraphStore graphStore,
            StoreAccessContext storeAccessContext,
            GraphArtifactStore artifactStore,
            CapabilityPolicy rootPolicy,
            StepTelemetryCollector telemetryCollector,
            String sessionId,
            String rootGraphVersionId) {
        this(
                runId,
                threadId,
                branchId,
                workerId,
                executionEpoch,
                cancellationToken,
                streamSink,
                deadlineAt,
                graphStore,
                storeAccessContext,
                artifactStore,
                rootPolicy,
                telemetryCollector,
                sessionId,
                rootGraphVersionId,
                null);
    }

    public ExecutionRuntimeContext(
            String runId,
            String threadId,
            String branchId,
            String workerId,
            long executionEpoch,
            CancellationToken cancellationToken,
            GraphStreamSink streamSink,
            Instant deadlineAt,
            GraphStore graphStore,
            StoreAccessContext storeAccessContext,
            GraphArtifactStore artifactStore,
            CapabilityPolicy rootPolicy,
            StepTelemetryCollector telemetryCollector,
            String sessionId) {
        this(
                runId,
                threadId,
                branchId,
                workerId,
                executionEpoch,
                cancellationToken,
                streamSink,
                deadlineAt,
                graphStore,
                storeAccessContext,
                artifactStore,
                rootPolicy,
                telemetryCollector,
                sessionId,
                null);
    }

    public ExecutionRuntimeContext(
            String runId,
            String threadId,
            String branchId,
            String workerId,
            long executionEpoch,
            CancellationToken cancellationToken,
            GraphStreamSink streamSink,
            Instant deadlineAt,
            GraphStore graphStore,
            StoreAccessContext storeAccessContext,
            GraphArtifactStore artifactStore,
            CapabilityPolicy rootPolicy,
            StepTelemetryCollector telemetryCollector) {
        this(
                runId,
                threadId,
                branchId,
                workerId,
                executionEpoch,
                cancellationToken,
                streamSink,
                deadlineAt,
                graphStore,
                storeAccessContext,
                artifactStore,
                rootPolicy,
                telemetryCollector,
                null,
                null);
    }

    public ExecutionRuntimeContext(
            String runId,
            String threadId,
            String branchId,
            String workerId,
            long executionEpoch,
            CancellationToken cancellationToken,
            GraphStreamSink streamSink,
            Instant deadlineAt) {
        this(
                runId,
                threadId,
                branchId,
                workerId,
                executionEpoch,
                cancellationToken,
                streamSink,
                deadlineAt,
                null,
                null,
                null,
                null,
                null,
                null);
    }

    public ExecutionRuntimeContext withGraphStore(GraphStore store) {
        if (store == null || store == this.graphStore) {
            return this;
        }
        return new ExecutionRuntimeContext(
                runId,
                threadId,
                branchId,
                workerId,
                executionEpoch,
                cancellationToken,
                streamSink,
                deadlineAt,
                store,
                storeAccessContext,
                artifactStore,
                rootPolicy,
                telemetryCollector,
                sessionId,
                rootGraphVersionId,
                idempotencyScope,
                nodeExtensions);
    }

    public ExecutionRuntimeContext withNodeExtensions(Map<Class<?>, Object> extensions) {
        Map<Class<?>, Object> safe = extensions == null ? Map.of() : extensions;
        return new ExecutionRuntimeContext(
                runId,
                threadId,
                branchId,
                workerId,
                executionEpoch,
                cancellationToken,
                streamSink,
                deadlineAt,
                graphStore,
                storeAccessContext,
                artifactStore,
                rootPolicy,
                telemetryCollector,
                sessionId,
                rootGraphVersionId,
                idempotencyScope,
                safe);
    }
}
