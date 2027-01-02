package com.athena.graph.middleware;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.common.policy.CapabilityPolicy;
import com.athena.graph.core.ActionNodeDefinition;
import com.athena.graph.core.GraphCancelledException;
import com.athena.graph.core.GraphExecutionException;
import com.athena.graph.core.GraphShutdownException;
import com.athena.graph.core.InterruptSignal;
import com.athena.graph.core.InterruptSpec;
import com.athena.graph.core.InterruptType;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeOutcome;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.core.NodeTaskAddress;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.runtime.ExecutionIdentity;
import com.athena.graph.runtime.ExecutionObservability;
import com.athena.graph.runtime.ExecutionResources;
import com.athena.graph.runtime.ExecutionSecurity;
import com.athena.graph.runtime.GraphStreamSink;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

class NodeTelemetryTracerTest {

    @Test
    void recordsPositiveEpochNanoTimestampsForSuccessCancelledAndShutdownPaths() {
        NodeTelemetryTracer tracer = new NodeTelemetryTracer();
        StepTelemetryCollector collector = new StepTelemetryCollector();
        NodeContext ctx = createContext(collector);
        NodeInvocation invocation = createInvocation(ctx);

        NodeOutcome outcome =
                tracer.trace(invocation, () -> new StateUpdate(Map.of("ok", true)));
        assertThat(outcome).isInstanceOf(StateUpdate.class);

        assertThatThrownBy(
                        () ->
                                tracer.trace(
                                        invocation,
                                        () -> {
                                            throw new GraphCancelledException("cancelled");
                                        }))
                .isInstanceOf(GraphCancelledException.class);

        assertThatThrownBy(
                        () ->
                                tracer.trace(
                                        invocation,
                                        () -> {
                                            throw new GraphShutdownException(
                                                    "run_1", "worker_1", 1L);
                                        }))
                .isInstanceOf(GraphShutdownException.class);

        List<NodeStepMetricRecord> metrics = collector.drainStepMetrics();
        assertThat(metrics).hasSize(3);
        for (NodeStepMetricRecord metric : metrics) {
            assertThat(metric.startTimeUnixNano()).isPositive();
            assertThat(metric.endTimeUnixNano()).isGreaterThanOrEqualTo(metric.startTimeUnixNano());
        }
        assertThat(metrics.get(0).status()).isEqualTo("SUCCEEDED");
        assertThat(metrics.get(1).status()).isEqualTo("CANCELLED");
        assertThat(metrics.get(2).status()).isEqualTo("INTERRUPTED");
    }

    @Test
    void recordsStatusErrorCodeAndEpochNanoForFallbackInterruptAndExecutionFailure() {
        NodeTelemetryTracer tracer = new NodeTelemetryTracer();
        StepTelemetryCollector collector = new StepTelemetryCollector();
        NodeContext ctx = createContext(collector);
        NodeInvocation invocation = createInvocation(ctx);

        NodeOutcome fallbackOk =
                tracer.traceFallback(invocation, () -> new StateUpdate(Map.of("fb", true)));
        assertThat(fallbackOk).isInstanceOf(StateUpdate.class);

        assertThatThrownBy(
                        () ->
                                tracer.traceFallback(
                                        invocation,
                                        () -> {
                                            throw new GraphExecutionException(
                                                    "fallback_boom", "fallback failed");
                                        }))
                .isInstanceOf(GraphExecutionException.class);

        NodeOutcome interrupted =
                tracer.trace(
                        invocation,
                        () ->
                                InterruptSignal.of(
                                        new InterruptSpec(
                                                "int_1",
                                                InterruptType.TOOL_APPROVAL,
                                                Map.of("reason", "approval"),
                                                Map.of()),
                                        Map.of()));
        assertThat(interrupted).isInstanceOf(InterruptSignal.class);

        assertThatThrownBy(
                        () ->
                                tracer.trace(
                                        invocation,
                                        () -> {
                                            throw new GraphExecutionException(
                                                    "exec_boom", "node failed");
                                        }))
                .isInstanceOf(GraphExecutionException.class);

        List<NodeStepMetricRecord> metrics = collector.drainStepMetrics();
        assertThat(metrics).hasSize(4);
        for (NodeStepMetricRecord metric : metrics) {
            assertThat(metric.startTimeUnixNano()).isPositive();
            assertThat(metric.endTimeUnixNano()).isGreaterThanOrEqualTo(metric.startTimeUnixNano());
        }
        assertThat(metrics.get(0).status()).isEqualTo("FALLBACK_SUCCEEDED");
        assertThat(metrics.get(1).status()).isEqualTo("FALLBACK_FAILED");
        assertThat(metrics.get(1).errorCode()).isEqualTo("fallback_boom");
        assertThat(metrics.get(2).status()).isEqualTo("INTERRUPTED");
        assertThat(metrics.get(3).status()).isEqualTo("FAILED");
        assertThat(metrics.get(3).errorCode()).isEqualTo("exec_boom");
    }

    private static NodeContext createContext(StepTelemetryCollector collector) {
        ExecutionIdentity identity =
                new ExecutionIdentity("run_1", "thr_1", "br_1", "worker_1", 1L, null, "gver_1");
        return new NodeContext(
                new NodeTaskAddress("thr_1", "run_1", "", "ckpt_1", "task_1", 1),
                Map.of(),
                () -> false,
                new ExecutionSecurity(CapabilityPolicy.defaults(), null),
                ExecutionResources.empty(identity),
                new ExecutionObservability(GraphStreamSink.NOOP, collector),
                Map.of());
    }

    private static NodeInvocation createInvocation(NodeContext ctx) {
        ActionNodeDefinition node =
                new ActionNodeDefinition(
                        "test_node",
                        (s, c) -> new StateUpdate(Map.of()),
                        Set.of(),
                        CapabilityPolicy.defaults());
        NodeStateView state =
                new NodeStateView() {
                    @Override
                    public Object get(String channelName) {
                        return null;
                    }

                    @Override
                    public <T> T get(String channelName, Class<T> type) {
                        return null;
                    }

                    @Override
                    public long versionOf(String channelName) {
                        return 0;
                    }

                    @Override
                    public Map<String, Object> inputPayload() {
                        return Map.of();
                    }

                    @Override
                    public Map<String, Object> snapshot() {
                        return Map.of();
                    }
                };
        return new NodeInvocation(null, node, CapabilityPolicy.defaults(), state, ctx);
    }
}
