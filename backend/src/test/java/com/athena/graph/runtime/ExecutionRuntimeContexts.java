package com.athena.graph.runtime;

import com.athena.common.policy.CapabilityPolicy;
import com.athena.common.store.GraphStore;
import com.athena.common.store.StoreAccessContext;
import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.graph.middleware.StepTelemetryCollector;

import java.time.Instant;
import java.util.Map;

/**
 * 集成测试用 {@link ExecutionRuntimeContext} 工厂辅助类。
 */
public final class ExecutionRuntimeContexts {

    private ExecutionRuntimeContexts() {
    }

    public static ExecutionRuntimeContext minimal(
            String runId,
            String threadId,
            String branchId,
            String workerId,
            long executionEpoch,
            CancellationToken cancellationToken,
            GraphStreamSink streamSink,
            Instant deadlineAt) {
        ExecutionIdentity identity =
                new ExecutionIdentity(runId, threadId, branchId, workerId, executionEpoch, null, null);
        CancellationToken token =
                cancellationToken != null
                        ? cancellationToken
                        : new CancellationToken(runId, workerId, executionEpoch);
        ExecutionLifecycle lifecycle = new ExecutionLifecycle(token, deadlineAt);
        ExecutionObservability observability =
                new ExecutionObservability(streamSink, new StepTelemetryCollector());
        return new ExecutionRuntimeContext(
                identity,
                lifecycle,
                ExecutionSecurity.DEFAULT,
                ExecutionResources.empty(identity),
                observability,
                Map.of());
    }

    public static ExecutionRuntimeContext of(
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
        return of(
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

    public static ExecutionRuntimeContext of(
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
        ExecutionIdentity identity =
                new ExecutionIdentity(
                        runId,
                        threadId,
                        branchId,
                        workerId,
                        executionEpoch,
                        sessionId,
                        rootGraphVersionId);
        CancellationToken token =
                cancellationToken != null
                        ? cancellationToken
                        : new CancellationToken(runId, workerId, executionEpoch);
        ExecutionLifecycle lifecycle = new ExecutionLifecycle(token, deadlineAt);
        ExecutionSecurity security = new ExecutionSecurity(rootPolicy, storeAccessContext);
        ExecutionResources resources =
                new ExecutionResources(
                        graphStore, artifactStore, IdempotencyScope.root(threadId, runId));
        ExecutionObservability observability =
                new ExecutionObservability(streamSink, telemetryCollector);
        return new ExecutionRuntimeContext(
                identity, lifecycle, security, resources, observability, Map.of());
    }
}
