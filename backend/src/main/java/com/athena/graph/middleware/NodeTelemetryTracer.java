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

import org.springframework.lang.Nullable;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** 节点遥测与追踪器，在每次节点尝试及降级执行期间采集耗时、LLM 用量并向 {@link StreamMode#TRACE} 流发射事件。 */
public final class NodeTelemetryTracer {

    private static final String EVENT_NODE_STARTED = "node_started";
    private static final String EVENT_NODE_FALLBACK_STARTED = "node_fallback_started";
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
    private static final String STATUS_FALLBACK_SUCCEEDED = "FALLBACK_SUCCEEDED";
    private static final String STATUS_FALLBACK_FAILED = "FALLBACK_FAILED";
    private static final String ERROR_WORKER_SHUTDOWN = "worker_shutdown";
    private static final String ERROR_RUN_CANCELLED = "run_cancelled";
    private static final String ERROR_NODE_FAILED = "node_failed";

    /**
     * 追踪常规节点执行并记录步骤指标与 {@link StreamMode#TRACE} 事件。
     *
     * @param invocation 当前节点调用上下文
     * @param action 单次节点执行动作
     * @return 节点执行结果
     */
    public NodeOutcome trace(NodeInvocation invocation, Supplier<NodeOutcome> action) {
        return traceInternal(
                invocation, action, EVENT_NODE_STARTED, STATUS_SUCCEEDED, STATUS_FAILED);
    }

    /**
     * 追踪降级回调执行并记录步骤指标与 {@link StreamMode#TRACE} 事件。
     *
     * @param invocation 当前节点调用上下文
     * @param action 降级执行动作
     * @return 降级执行结果
     */
    public NodeOutcome traceFallback(NodeInvocation invocation, Supplier<NodeOutcome> action) {
        return traceInternal(
                invocation,
                action,
                EVENT_NODE_FALLBACK_STARTED,
                STATUS_FALLBACK_SUCCEEDED,
                STATUS_FALLBACK_FAILED);
    }

    private static long currentEpochNanos() {
        Instant now = Instant.now();
        return TimeUnit.SECONDS.toNanos(now.getEpochSecond()) + now.getNano();
    }

    private NodeOutcome traceInternal(
            NodeInvocation invocation,
            Supplier<NodeOutcome> action,
            String startEvent,
            String successStatus,
            String failureStatus) {
        NodeContext ctx = invocation.context();
        String nodeId = invocation.node().id();
        GraphStreamSink sink = resolveSink(ctx);
        long startNs = System.nanoTime();
        long startUnixNano = currentEpochNanos();
        sink.emit(
                StreamMode.TRACE,
                startEvent,
                ctx.checkpointNs(),
                ctx.superstep(),
                nodeId,
                Map.of());

        try {
            NodeOutcome outcome = action.get();
            long elapsedNs = Math.max(0L, System.nanoTime() - startNs);
            long durationMs = TimeUnit.NANOSECONDS.toMillis(elapsedNs);
            boolean interrupted = outcome instanceof InterruptSignal;
            String status = interrupted ? STATUS_INTERRUPTED : successStatus;
            recordMetric(
                    ctx,
                    new StepOutcome(
                            nodeId,
                            durationMs,
                            status,
                            null,
                            startUnixNano,
                            startUnixNano + elapsedNs));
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
            long elapsedNs = Math.max(0L, System.nanoTime() - startNs);
            StepOutcome stepOutcome =
                    new StepOutcome(
                            nodeId,
                            TimeUnit.NANOSECONDS.toMillis(elapsedNs),
                            STATUS_INTERRUPTED,
                            ERROR_WORKER_SHUTDOWN,
                            startUnixNano,
                            startUnixNano + elapsedNs);
            recordMetric(ctx, stepOutcome);
            emitTerminalWithError(sink, ctx, EVENT_NODE_INTERRUPTED, stepOutcome);
            throw e;
        } catch (GraphCancelledException e) {
            long elapsedNs = Math.max(0L, System.nanoTime() - startNs);
            StepOutcome stepOutcome =
                    new StepOutcome(
                            nodeId,
                            TimeUnit.NANOSECONDS.toMillis(elapsedNs),
                            STATUS_CANCELLED,
                            ERROR_RUN_CANCELLED,
                            startUnixNano,
                            startUnixNano + elapsedNs);
            recordMetric(ctx, stepOutcome);
            emitTerminalWithError(sink, ctx, EVENT_NODE_FAILED, stepOutcome);
            throw e;
        } catch (RuntimeException e) {
            long elapsedNs = Math.max(0L, System.nanoTime() - startNs);
            String errorCode =
                    e instanceof GraphExecutionException gee ? gee.errorCode() : ERROR_NODE_FAILED;
            StepOutcome stepOutcome =
                    new StepOutcome(
                            nodeId,
                            TimeUnit.NANOSECONDS.toMillis(elapsedNs),
                            failureStatus,
                            errorCode,
                            startUnixNano,
                            startUnixNano + elapsedNs);
            recordMetric(ctx, stepOutcome);
            emitTerminalWithError(sink, ctx, EVENT_NODE_FAILED, stepOutcome);
            throw e;
        }
    }

    private void emitTerminalWithError(
            GraphStreamSink sink, NodeContext ctx, String event, StepOutcome outcome) {
        sink.emit(
                StreamMode.TRACE,
                event,
                ctx.checkpointNs(),
                ctx.superstep(),
                outcome.nodeId(),
                Map.of(
                        KEY_DURATION_MS,
                        outcome.durationMs(),
                        KEY_STATUS,
                        outcome.status(),
                        KEY_ERROR_CODE,
                        outcome.errorCode()));
    }

    private void recordMetric(NodeContext ctx, StepOutcome outcome) {
        StepTelemetryCollector collector = ctx.telemetryCollector();
        if (collector == null) {
            return;
        }
        LlmUsageSnapshot usage = collector.consumeTaskUsage(ctx.telemetryTaskKey());
        collector.recordStepMetric(
                new NodeStepMetricRecord(
                        ctx.checkpointNs(),
                        outcome.nodeId(),
                        ctx.superstep(),
                        outcome.durationMs(),
                        usage.ttftMs(),
                        usage.inputTokens(),
                        usage.cachedInputTokens(),
                        usage.outputTokens(),
                        outcome.status(),
                        outcome.errorCode(),
                        usage.reasoningText(),
                        outcome.startTimeUnixNano(),
                        outcome.endTimeUnixNano()));
    }

    private GraphStreamSink resolveSink(NodeContext ctx) {
        if (ctx.streamSink() != null && ctx.streamSink() != GraphStreamSink.NOOP) {
            return ctx.streamSink();
        }
        return ExecutionRuntimeScope.currentOptional()
                .map(runtime -> runtime.observability().streamSink())
                .orElse(GraphStreamSink.NOOP);
    }

    private record StepOutcome(
            String nodeId,
            long durationMs,
            String status,
            @Nullable String errorCode,
            long startTimeUnixNano,
            long endTimeUnixNano) {}
}
