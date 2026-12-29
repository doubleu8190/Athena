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

    @Override
    public NodeOutcome intercept(NodeInvocation invocation, NodeInvocationChain next) {
        NodeContext ctx = invocation.context();
        String nodeId = invocation.node().id();
        GraphStreamSink sink = resolveSink(ctx);
        long startNs = System.nanoTime();
        sink.emit(
                StreamMode.TRACE,
                "node_started",
                ctx.checkpointNs(),
                ctx.superstep(),
                nodeId,
                Map.of());

        try {
            NodeOutcome outcome = next.proceed(invocation);
            long durationMs = elapsedMs(startNs);
            String status = outcome instanceof InterruptSignal ? "INTERRUPTED" : "SUCCEEDED";
            recordMetric(ctx, nodeId, durationMs, status, null);
            String event =
                    outcome instanceof InterruptSignal ? "node_interrupted" : "node_completed";
            sink.emit(
                    StreamMode.TRACE,
                    event,
                    ctx.checkpointNs(),
                    ctx.superstep(),
                    nodeId,
                    Map.of("duration_ms", durationMs, "status", status));
            return outcome;
        } catch (GraphShutdownException e) {
            long durationMs = elapsedMs(startNs);
            recordMetric(ctx, nodeId, durationMs, "INTERRUPTED", "worker_shutdown");
            throw e;
        } catch (GraphCancelledException e) {
            long durationMs = elapsedMs(startNs);
            recordMetric(ctx, nodeId, durationMs, "CANCELLED", "run_cancelled");
            sink.emit(
                    StreamMode.TRACE,
                    "node_failed",
                    ctx.checkpointNs(),
                    ctx.superstep(),
                    nodeId,
                    Map.of(
                            "duration_ms",
                            durationMs,
                            "status",
                            "CANCELLED",
                            "error_code",
                            "run_cancelled"));
            throw e;
        } catch (RuntimeException e) {
            long durationMs = elapsedMs(startNs);
            String errorCode =
                    e instanceof GraphExecutionException gee ? gee.errorCode() : "node_failed";
            recordMetric(ctx, nodeId, durationMs, "FAILED", errorCode);
            sink.emit(
                    StreamMode.TRACE,
                    "node_failed",
                    ctx.checkpointNs(),
                    ctx.superstep(),
                    nodeId,
                    Map.of("duration_ms", durationMs, "status", "FAILED", "error_code", errorCode));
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
