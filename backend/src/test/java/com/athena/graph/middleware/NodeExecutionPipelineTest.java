package com.athena.graph.middleware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.common.policy.CapabilityPolicy;
import com.athena.common.policy.ExecutionBudget;
import com.athena.config.properties.GraphWorkerProperties;
import com.athena.graph.core.ActionNodeDefinition;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.GraphCancelledException;
import com.athena.graph.core.GraphExecutionException;
import com.athena.graph.core.GraphLeaseLostException;
import com.athena.graph.core.GraphRecursionLimitException;
import com.athena.graph.core.GraphShutdownException;
import com.athena.graph.core.LastValueChannel;
import com.athena.graph.core.NodeAction;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeOutcome;
import com.athena.graph.core.NodeTaskAddress;
import com.athena.graph.core.Send;
import com.athena.graph.core.SendBatch;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.dsl.StateGraphBuilder;
import com.athena.graph.runtime.ExecutionObservability;
import com.athena.graph.runtime.ExecutionResources;
import com.athena.graph.runtime.ExecutionSecurity;
import com.athena.graph.runtime.GraphStreamSink;
import com.athena.graph.runtime.IdempotencyScope;
import com.athena.graph.runtime.StreamMode;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class NodeExecutionPipelineTest {

    @Test
    void budgetCheckBeforeBlocksSuperstepLimitWithoutRetryOrTrace() {
        List<TraceRecord> events = new CopyOnWriteArrayList<>();
        AtomicInteger attempts = new AtomicInteger();
        CapabilityPolicy policy =
                CapabilityPolicy.defaults()
                        .withBudget(ExecutionBudget.defaults().withMaxSupersteps(2));
        NodeExecutionPipeline pipeline =
                NodeExecutionPipeline.builder()
                        .budgetGuard(new NodeBudgetGuard())
                        .retryExecutor(
                                new NodeRetryExecutor(
                                        2, 0L, e -> true, (inv, err) -> StateUpdate.empty()))
                        .telemetryTracer(new NodeTelemetryTracer())
                        .build();
        NodeInvocation invocation =
                invocation(
                        2,
                        policy,
                        (s, c) -> {
                            attempts.incrementAndGet();
                            return StateUpdate.empty();
                        },
                        events,
                        null);

        assertThrows(GraphRecursionLimitException.class, () -> pipeline.execute(invocation));
        assertEquals(0, attempts.get());
        assertTrue(events.isEmpty());
    }

    @Test
    void budgetCheckBeforeBlocksTokenLimitWithoutRetryOrTrace() {
        List<TraceRecord> events = new CopyOnWriteArrayList<>();
        AtomicInteger attempts = new AtomicInteger();
        StepTelemetryCollector collector = new StepTelemetryCollector();
        collector.recordLlmUsage("k1", 10L, 120, 0, 30);
        CapabilityPolicy policy =
                CapabilityPolicy.defaults()
                        .withBudget(ExecutionBudget.defaults().withMaxTokens(100));
        NodeExecutionPipeline pipeline =
                NodeExecutionPipeline.builder()
                        .budgetGuard(new NodeBudgetGuard())
                        .retryExecutor(
                                new NodeRetryExecutor(
                                        2, 0L, e -> true, (inv, err) -> StateUpdate.empty()))
                        .telemetryTracer(new NodeTelemetryTracer())
                        .build();
        NodeInvocation invocation =
                invocation(
                        1,
                        policy,
                        (s, c) -> {
                            attempts.incrementAndGet();
                            return StateUpdate.empty();
                        },
                        events,
                        collector);

        GraphExecutionException error =
                assertThrows(GraphExecutionException.class, () -> pipeline.execute(invocation));
        assertEquals("token_budget_exceeded", error.errorCode());
        assertEquals(0, attempts.get());
        assertTrue(events.isEmpty());
    }

    @Test
    void budgetBoundaryValuesPassAndNormalNodeFanOutExceededIsRejected() {
        StepTelemetryCollector collector = new StepTelemetryCollector();
        collector.recordLlmUsage("k1", 10L, 60, 0, 40);
        CapabilityPolicy policy =
                CapabilityPolicy.defaults()
                        .withBudget(
                                ExecutionBudget.defaults()
                                        .withMaxSupersteps(2)
                                        .withMaxTokens(100)
                                        .withMaxFanOut(2));
        NodeExecutionPipeline pipeline =
                NodeExecutionPipeline.builder()
                        .budgetGuard(new NodeBudgetGuard())
                        .telemetryTracer(new NodeTelemetryTracer())
                        .build();
        SendBatch exactBatch =
                new SendBatch(
                        List.of(new Send("w", Map.of("i", 1)), new Send("w", Map.of("i", 2))),
                        Map.of());
        NodeOutcome ok =
                pipeline.execute(
                        invocation(1, policy, (s, c) -> exactBatch, new CopyOnWriteArrayList<>(), collector));
        assertEquals(exactBatch, ok);

        SendBatch exceededBatch =
                new SendBatch(
                        List.of(
                                new Send("w", Map.of("i", 1)),
                                new Send("w", Map.of("i", 2)),
                                new Send("w", Map.of("i", 3))),
                        Map.of());
        GraphExecutionException error =
                assertThrows(
                        GraphExecutionException.class,
                        () ->
                                pipeline.execute(
                                        invocation(
                                                1,
                                                policy,
                                                (s, c) -> exceededBatch,
                                                new CopyOnWriteArrayList<>(),
                                                new StepTelemetryCollector())));
        assertEquals("max_fan_out_exceeded", error.errorCode());
    }

    @Test
    void retriesTransientErrorAndTracesEachAttemptWithMetrics() {
        List<TraceRecord> events = new CopyOnWriteArrayList<>();
        AtomicInteger attempts = new AtomicInteger();
        StepTelemetryCollector collector = new StepTelemetryCollector();
        NodeExecutionPipeline pipeline =
                NodeExecutionPipeline.builder()
                        .budgetGuard(new NodeBudgetGuard())
                        .retryExecutor(
                                new NodeRetryExecutor(
                                        2, 0L, NodeRetryExecutor::isTransientError, null))
                        .telemetryTracer(new NodeTelemetryTracer())
                        .build();
        NodeInvocation invocation =
                invocation(
                        1,
                        CapabilityPolicy.defaults(),
                        (s, c) -> {
                            int current = attempts.incrementAndGet();
                            if (current == 1) {
                                collector.recordLlmUsage(c.telemetryTaskKey(), 5L, 10, 0, 5);
                                throw new GraphExecutionException("timeout", "upstream timeout");
                            }
                            collector.recordLlmUsage(c.telemetryTaskKey(), 8L, 20, 0, 10);
                            return StateUpdate.empty();
                        },
                        events,
                        collector);

        NodeOutcome outcome = pipeline.execute(invocation);
        assertEquals(StateUpdate.empty(), outcome);
        assertEquals(2, attempts.get());
        assertEquals(
                List.of("node_started", "node_failed", "node_started", "node_completed"),
                events.stream().map(TraceRecord::event).toList());
        assertTrue(events.stream().allMatch(e -> e.mode() == StreamMode.TRACE));
        List<NodeStepMetricRecord> metrics = collector.drainStepMetrics();
        assertEquals(2, metrics.size());
        assertEquals("FAILED", metrics.get(0).status());
        assertEquals("timeout", metrics.get(0).errorCode());
        assertEquals(10, metrics.get(0).inputTokens());
        assertEquals("SUCCEEDED", metrics.get(1).status());
        assertNull(metrics.get(1).errorCode());
        assertEquals(20, metrics.get(1).inputTokens());
    }

    @Test
    void exhaustsRetriesWithoutFallbackAndRethrowsLastException() {
        AtomicInteger attempts = new AtomicInteger();
        NodeExecutionPipeline pipeline =
                NodeExecutionPipeline.builder()
                        .retryExecutor(
                                new NodeRetryExecutor(
                                        2, 0L, NodeRetryExecutor::isTransientError, null))
                        .build();
        NodeInvocation invocation =
                invocation(
                        1,
                        CapabilityPolicy.defaults(),
                        (s, c) -> {
                            attempts.incrementAndGet();
                            throw new GraphExecutionException("rate_limit", "too many requests");
                        },
                        new CopyOnWriteArrayList<>(),
                        null);

        GraphExecutionException error =
                assertThrows(GraphExecutionException.class, () -> pipeline.execute(invocation));
        assertEquals("rate_limit", error.errorCode());
        assertEquals(3, attempts.get());
    }

    @Test
    void nonTransientErrorSkipsRetryAndIoExceptionCauseTriggersRetry() {
        AtomicInteger nonTransientAttempts = new AtomicInteger();
        NodeExecutionPipeline pipeline =
                NodeExecutionPipeline.builder()
                        .retryExecutor(
                                new NodeRetryExecutor(
                                        2, 0L, NodeRetryExecutor::isTransientError, null))
                        .build();
        assertThrows(
                GraphExecutionException.class,
                () ->
                        pipeline.execute(
                                invocation(
                                        1,
                                        CapabilityPolicy.defaults(),
                                        (s, c) -> {
                                            nonTransientAttempts.incrementAndGet();
                                            throw new GraphExecutionException(
                                                    "validation_error", "bad input");
                                        },
                                        new CopyOnWriteArrayList<>(),
                                        null)));
        assertEquals(1, nonTransientAttempts.get());

        AtomicInteger ioAttempts = new AtomicInteger();
        NodeOutcome outcome =
                pipeline.execute(
                        invocation(
                                1,
                                CapabilityPolicy.defaults(),
                                (s, c) -> {
                                    if (ioAttempts.incrementAndGet() == 1) {
                                        throw new RuntimeException(new IOException("reset"));
                                    }
                                    return StateUpdate.of(Map.of("v", "recovered"));
                                },
                                new CopyOnWriteArrayList<>(),
                                null));
        assertEquals(2, ioAttempts.get());
        assertEquals(StateUpdate.of(Map.of("v", "recovered")), outcome);
    }

    @Test
    void fallbackSuccessEmitsTraceAndRecordsMetric() {
        List<TraceRecord> events = new CopyOnWriteArrayList<>();
        StepTelemetryCollector collector = new StepTelemetryCollector();
        NodeExecutionPipeline pipeline =
                NodeExecutionPipeline.builder()
                        .budgetGuard(new NodeBudgetGuard())
                        .retryExecutor(
                                new NodeRetryExecutor(
                                        0,
                                        0L,
                                        NodeRetryExecutor::isTransientError,
                                        (inv, err) -> StateUpdate.of(Map.of("v", "fallback"))))
                        .telemetryTracer(new NodeTelemetryTracer())
                        .build();
        NodeOutcome outcome =
                pipeline.execute(
                        invocation(
                                1,
                                CapabilityPolicy.defaults(),
                                (s, c) -> {
                                    throw new GraphExecutionException("timeout", "upstream timeout");
                                },
                                events,
                                collector));

        assertEquals(StateUpdate.of(Map.of("v", "fallback")), outcome);
        assertEquals(
                List.of("node_started", "node_failed", "node_fallback_started", "node_completed"),
                events.stream().map(TraceRecord::event).toList());
        assertEquals("FALLBACK_SUCCEEDED", events.get(3).payload().get("status"));
        List<NodeStepMetricRecord> metrics = collector.drainStepMetrics();
        assertEquals(2, metrics.size());
        assertEquals("FAILED", metrics.get(0).status());
        assertEquals("FALLBACK_SUCCEEDED", metrics.get(1).status());
        assertNull(metrics.get(1).errorCode());
    }

    @Test
    void backoffExecutesAndInterruptPreservesFlagAndHandlesExtremeBackoff() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        NodeExecutionPipeline shortBackoffPipeline =
                NodeExecutionPipeline.builder()
                        .retryExecutor(
                                new NodeRetryExecutor(
                                        1, 10L, NodeRetryExecutor::isTransientError, null))
                        .build();
        long startNs = System.nanoTime();
        NodeOutcome ok =
                shortBackoffPipeline.execute(
                        invocation(
                                1,
                                CapabilityPolicy.defaults(),
                                (s, c) -> {
                                    if (attempts.incrementAndGet() == 1) {
                                        throw new GraphExecutionException("timeout", "transient");
                                    }
                                    return StateUpdate.empty();
                                },
                                new CopyOnWriteArrayList<>(),
                                null));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
        assertEquals(StateUpdate.empty(), ok);
        assertEquals(2, attempts.get());
        assertTrue(elapsedMs >= 5L);

        CountDownLatch entered = new CountDownLatch(1);
        AtomicReference<Throwable> thrownRef = new AtomicReference<>();
        AtomicBoolean interruptedFlag = new AtomicBoolean();
        NodeExecutionPipeline extremeBackoffPipeline =
                NodeExecutionPipeline.builder()
                        .retryExecutor(
                                new NodeRetryExecutor(
                                        1,
                                        Long.MAX_VALUE / 2,
                                        NodeRetryExecutor::isTransientError,
                                        null))
                        .build();
        Thread worker =
                new Thread(
                        () -> {
                            try {
                                extremeBackoffPipeline.execute(
                                        invocation(
                                                1,
                                                CapabilityPolicy.defaults(),
                                                (s, c) -> {
                                                    entered.countDown();
                                                    throw new GraphExecutionException(
                                                            "timeout", "transient");
                                                },
                                                new CopyOnWriteArrayList<>(),
                                                null));
                            } catch (Throwable t) {
                                thrownRef.set(t);
                                interruptedFlag.set(Thread.currentThread().isInterrupted());
                            }
                        });
        worker.start();
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        Thread.sleep(20L);
        worker.interrupt();
        worker.join(2000L);
        assertFalse(worker.isAlive());
        assertTrue(thrownRef.get() instanceof GraphCancelledException);
        assertTrue(interruptedFlag.get());
    }

    @Test
    void retryExecutorRejectsNullPredicateAndExposesConfigAndFromProperties() {
        assertThrows(
                NullPointerException.class, () -> new NodeRetryExecutor(1, 0L, null, null));

        GraphWorkerProperties props =
                new GraphWorkerProperties(true, 2, 30, 5, 500L, 5, 30, 3000L, 3, 150L);
        NodeExecutionPipeline pipeline = NodeExecutionPipeline.fromProperties(props);
        assertNotNull(pipeline.budgetGuard());
        assertNotNull(pipeline.telemetryTracer());
        assertNotNull(pipeline.retryExecutor());
        assertEquals(3, pipeline.retryExecutor().maxRetries());
        assertEquals(150L, pipeline.retryExecutor().initialBackoffMillis());
        assertFalse(pipeline.retryExecutor().hasFallback());
    }

    @Test
    void fatalExceptionsBypassRetryAndFallback() {
        List<RuntimeException> fatals =
                List.of(
                        new GraphCancelledException("cancelled"),
                        new GraphLeaseLostException("r", "w", 1L),
                        new GraphShutdownException("r", "w", 1L));
        for (RuntimeException fatal : fatals) {
            AtomicInteger attempts = new AtomicInteger();
            AtomicInteger fallbackCalls = new AtomicInteger();
            NodeExecutionPipeline pipeline =
                    NodeExecutionPipeline.builder()
                            .budgetGuard(new NodeBudgetGuard())
                            .retryExecutor(
                                    new NodeRetryExecutor(
                                            3,
                                            0L,
                                            e -> true,
                                            (inv, err) -> {
                                                fallbackCalls.incrementAndGet();
                                                return StateUpdate.empty();
                                            }))
                            .telemetryTracer(new NodeTelemetryTracer())
                            .build();
            NodeInvocation invocation =
                    invocation(
                            1,
                            CapabilityPolicy.defaults(),
                            (s, c) -> {
                                attempts.incrementAndGet();
                                throw fatal;
                            },
                            new CopyOnWriteArrayList<>(),
                            null);

            RuntimeException thrown =
                    assertThrows(fatal.getClass(), () -> pipeline.execute(invocation));
            assertEquals(fatal, thrown);
            assertEquals(1, attempts.get());
            assertEquals(0, fallbackCalls.get());
        }
    }

    @Test
    void fallbackSendBatchStillEnforcesFanOutBudget() {
        CapabilityPolicy policy =
                CapabilityPolicy.defaults()
                        .withBudget(ExecutionBudget.defaults().withMaxFanOut(1));
        NodeExecutionPipeline pipeline =
                NodeExecutionPipeline.builder()
                        .budgetGuard(new NodeBudgetGuard())
                        .retryExecutor(
                                new NodeRetryExecutor(
                                        0,
                                        0L,
                                        NodeRetryExecutor::isTransientError,
                                        (inv, err) ->
                                                new SendBatch(
                                                        List.of(
                                                                new Send("w", Map.of("i", 1)),
                                                                new Send("w", Map.of("i", 2))),
                                                        Map.of())))
                        .telemetryTracer(new NodeTelemetryTracer())
                        .build();
        NodeInvocation invocation =
                invocation(
                        1,
                        policy,
                        (s, c) -> {
                            throw new GraphExecutionException("timeout", "upstream timeout");
                        },
                        new CopyOnWriteArrayList<>(),
                        null);

        GraphExecutionException error =
                assertThrows(GraphExecutionException.class, () -> pipeline.execute(invocation));
        assertEquals("max_fan_out_exceeded", error.errorCode());
    }

    @Test
    void emptyBuilderExecutesActionDirectly() {
        AtomicInteger calls = new AtomicInteger();
        NodeExecutionPipeline pipeline = NodeExecutionPipeline.builder().build();
        NodeInvocation invocation =
                invocation(
                        1,
                        CapabilityPolicy.defaults(),
                        (s, c) -> {
                            calls.incrementAndGet();
                            return StateUpdate.of(Map.of("v", "ok"));
                        },
                        new CopyOnWriteArrayList<>(),
                        null);

        NodeOutcome outcome = pipeline.execute(invocation);
        assertEquals(1, calls.get());
        assertEquals(StateUpdate.of(Map.of("v", "ok")), outcome);
    }

    private static NodeInvocation invocation(
            int superstep,
            CapabilityPolicy policy,
            NodeAction action,
            List<TraceRecord> events,
            StepTelemetryCollector collector) {
        CompiledGraph graph =
                new StateGraphBuilder()
                        .channel(LastValueChannel.of("v", String.class, ""))
                        .addNode("step_a", action)
                        .entryPoint("step_a")
                        .compile("gv_pipeline_test");
        ActionNodeDefinition nodeDef = new ActionNodeDefinition("step_a", action, null, policy);
        GraphStreamSink sink =
                (mode, event, checkpointNs, step, nodeId, payload) ->
                        events.add(new TraceRecord(mode, event, payload));
        NodeContext nodeCtx =
                new NodeContext(
                        new NodeTaskAddress("t", "r", "", "cp", "task_1", superstep),
                        Map.of(),
                        () -> false,
                        ExecutionSecurity.DEFAULT,
                        new ExecutionResources(null, null, IdempotencyScope.root("t", "r")),
                        new ExecutionObservability(sink, collector),
                        Map.of());
        return new NodeInvocation(graph, nodeDef, policy, null, nodeCtx);
    }

    private record TraceRecord(StreamMode mode, String event, Map<String, Object> payload) {}
}
