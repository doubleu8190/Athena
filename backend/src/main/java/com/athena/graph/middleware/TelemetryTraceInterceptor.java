package com.athena.graph.middleware;

import com.athena.graph.core.GraphCancelledException;
import com.athena.graph.core.GraphExecutionException;
import com.athena.graph.core.GraphShutdownException;
import com.athena.graph.core.InterruptSignal;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeOutcome;
import com.athena.graph.middleware.StepTelemetryCollector.LlmUsageSnapshot;
import com.athena.graph.runtime.ExecutionRuntimeScope;
import com.athena.graph.runtime.GraphStreamSink;
import com.athena.graph.runtime.StreamMode;

import java.util.Map;
import java.util.concurrent.TimeUnit;

public final class TelemetryTraceInterceptor implements NodeInterceptor {

    private static final String EVENT_NODE_STARTED = "node_started";
    private static final String EVENT_NODE_COMPLETED = "node_completed";
    private static final String EVENT_NODE_INTERRUPTED = "node_interrupted";
    private static final String EVENT_NODE_FAILED = "node_failed";
    private static final String KEY_DURATION_MS = "duration_ms";
    private static final String KEY_STATUS = "status";
    private static final String KEY_ERROR_CODE = "error_code";
    private static final String STATUS_SUCCEEDED = "SUCCEEDED";
    private static final String STATUS_INTERRUPTED = "INTERRUPTED";
    private static final String STATUS_CANCELLED = "CANCELLED";
    private static final String STATUS_FAILED = "FAILED";
    private static final String ERROR_WORKER_SHUTDOWN = "worker_shutdown";
    private static final String ERROR_RUN_CANCELLED = "run_cancelled";
    private static final String ERROR_NODE_FAILED = "node_failed";

    @Override
    public NodeOutcome intercept(NodeInvocation invocation, NodeInvocationChain next) {
        NodeContext ctx = invocation.context();
        String nodeId = invocation.node().id();
        GraphStreamSink sink = resolveSink(ctx);
        long startNs = System.nanoTime();
        sink.emit(
                StreamMode.TRACE,
                EVENT_NODE_STARTED,
                ctx.checkpointNs(),
                ctx.superstep(),
                nodeId,
                Map.of());

        try {
            NodeOutcome outcome = next.proceed(invocation);
            long durationMs = elapsedMs(startNs);
            boolean interrupted = outcome instanceof InterruptSignal;
            String status = interrupted ? STATUS_INTERRUPTED : STATUS_SUCCEEDED;
            recordMetric(ctx, nodeId, durationMs, status, null);
            String event = interrupted ? EVENT_NODE_INTERRUPTED : EVENT_NODE_COMPLETED;
            sink.emit(
                    StreamMode.TRACE,
                    event,
                    ctx.checkpointNs(),
                    ctx.superstep(),
                    nodeId,
                    Map.of(KEY_DURATION_MS, durationMs, KEY_STATUS, status));
            return outcome;
        } catch (GraphShutdownException e) {
            long durationMs = elapsedMs(startNs);
            recordMetric(ctx, nodeId, durationMs, STATUS_INTERRUPTED, ERROR_WORKER_SHUTDOWN);
            throw e;
        } catch (GraphCancelledException e) {
            long durationMs = elapsedMs(startNs);
            recordMetric(ctx, nodeId, durationMs, STATUS_CANCELLED, ERROR_RUN_CANCELLED);
            sink.emit(
                    StreamMode.TRACE,
                    EVENT_NODE_FAILED,
                    ctx.checkpointNs(),
                    ctx.superstep(),
                    nodeId,
                    Map.of(
                            KEY_DURATION_MS,
                            durationMs,
                            KEY_STATUS,
                            STATUS_CANCELLED,
                            KEY_ERROR_CODE,
                            ERROR_RUN_CANCELLED));
            throw e;
        } catch (RuntimeException e) {
            long durationMs = elapsedMs(startNs);
            String errorCode =
                    e instanceof GraphExecutionException gee ? gee.errorCode() : ERROR_NODE_FAILED;
            recordMetric(ctx, nodeId, durationMs, STATUS_FAILED, errorCode);
            sink.emit(
                    StreamMode.TRACE,
                    EVENT_NODE_FAILED,
                    ctx.checkpointNs(),
                    ctx.superstep(),
                    nodeId,
                    Map.of(
                            KEY_DURATION_MS,
                            durationMs,
                            KEY_STATUS,
                            STATUS_FAILED,
                            KEY_ERROR_CODE,
                            errorCode));
            throw e;
        }
    }

    private void recordMetric(
            NodeContext ctx, String nodeId, long durationMs, String status, String errorCode) {
        StepTelemetryCollector collector = ctx.telemetryCollector();
        if (collector == null) {
            return;
        }
        LlmUsageSnapshot usage = collector.consumeTaskUsage(ctx.telemetryTaskKey());
        collector.recordStepMetric(
                new NodeStepMetricRecord(
                        ctx.checkpointNs(),
                        nodeId,
                        ctx.superstep(),
                        durationMs,
                        usage.ttftMs(),
                        usage.inputTokens(),
                        usage.cachedInputTokens(),
                        usage.outputTokens(),
                        status,
                        errorCode,
                        usage.reasoningText()));
    }

    private GraphStreamSink resolveSink(NodeContext ctx) {
        if (ctx.streamSink() != null && ctx.streamSink() != GraphStreamSink.NOOP) {
            return ctx.streamSink();
        }
        return ExecutionRuntimeScope.currentOptional()
                .map(runtime -> runtime.observability().streamSink())
                .orElse(GraphStreamSink.NOOP);
    }

    private static long elapsedMs(long startNs) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs));
    }
}
