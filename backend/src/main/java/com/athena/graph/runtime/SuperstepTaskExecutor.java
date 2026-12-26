package com.athena.graph.runtime;

import com.athena.graph.checkpoint.Checkpointer;
import com.athena.graph.checkpoint.entity.CheckpointWriteEntity;
import com.athena.graph.checkpoint.model.BubbledInterrupt;
import com.athena.graph.checkpoint.model.TaskWriteRecord;
import com.athena.graph.core.ActionNodeDefinition;
import com.athena.graph.core.CapabilityPolicy;
import com.athena.graph.core.Command;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.DefaultNodeStateView;
import com.athena.graph.core.DynamicSubgraphNodeDefinition;
import com.athena.graph.core.GraphCancelledException;
import com.athena.graph.core.GraphExecutionException;
import com.athena.graph.core.GraphLeaseLostException;
import com.athena.graph.core.GraphShutdownException;
import com.athena.graph.core.GraphScope;
import com.athena.graph.core.InterruptSignal;
import com.athena.graph.core.InterruptSpec;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeDefinition;
import com.athena.graph.core.NodeOutcome;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.core.SendBatch;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.core.SubgraphNodeDefinition;
import com.athena.graph.middleware.NodeInterceptorChain;
import com.athena.graph.middleware.NodeInvocation;
import com.athena.graph.store.GraphStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.StructuredTaskScope;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

final class SuperstepTaskExecutor {

    private static final ScheduledExecutorService GRACE_SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(
                    runnable -> {
                        Thread thread = new Thread(runnable, "athena-graph-interrupt-grace");
                        thread.setDaemon(true);
                        return thread;
                    });

    private final PregelRunner runner;
    private final long interruptGraceMillis;
    private final NodeInterceptorChain nodeInterceptorChain;

    SuperstepTaskExecutor(
            PregelRunner runner, long interruptGraceMillis, NodeInterceptorChain nodeInterceptorChain) {
        this.runner = runner;
        this.interruptGraceMillis = Math.max(100L, interruptGraceMillis);
        this.nodeInterceptorChain = nodeInterceptorChain == null
                ? NodeInterceptorChain.defaults()
                : nodeInterceptorChain;
    }

    List<TaskExecutionOutput> executeBatch(
            CompiledGraph graph,
            String checkpointNs,
            String targetCheckpointId,
            String interruptedCheckpointId,
            int superstep,
            List<ScheduledTask> tasks,
            Map<String, Object> currentValues,
            Map<String, Long> currentVersions,
            RunTrigger trigger,
            Checkpointer checkpointer,
            GraphStore store,
            CapabilityPolicy inheritedPolicy) {
        ExecutionRuntimeContext ctx = ExecutionRuntimeScope.requireCurrent();
        List<CheckpointWriteEntity> writeRows = new ArrayList<>();
        writeRows.addAll(checkpointer.loadWrites(ctx.threadId(), checkpointNs, targetCheckpointId));
        if (interruptedCheckpointId != null && !interruptedCheckpointId.isBlank()) {
            writeRows.addAll(
                    checkpointer.loadWrites(ctx.threadId(), checkpointNs, interruptedCheckpointId));
        }

        Map<String, TaskExecutionOutput> cached =
                TaskWriteCodec.reconstructCompleted(graph, tasks, writeRows);
        List<ScheduledTask> pending = new ArrayList<>();
        List<TaskExecutionOutput> results = new ArrayList<>();
        for (ScheduledTask task : tasks) {
            TaskExecutionOutput hit = cached.get(task.taskId());
            if (hit != null) {
                results.add(hit);
            } else {
                pending.add(task);
            }
        }
        if (pending.isEmpty()) {
            return results;
        }

        Map<String, TaskExecutionOutput> completedInScope = new ConcurrentHashMap<>();
        List<TaskExecutionOutput> executed =
                runWithStructuredScope(
                        graph,
                        checkpointNs,
                        targetCheckpointId,
                        superstep,
                        pending,
                        currentValues,
                        currentVersions,
                        trigger,
                        checkpointer,
                        store,
                        inheritedPolicy,
                        ctx,
                        completedInScope);
        results.addAll(executed);
        return results;
    }

    private List<TaskExecutionOutput> runWithStructuredScope(
            CompiledGraph graph,
            String checkpointNs,
            String targetCheckpointId,
            int superstep,
            List<ScheduledTask> pending,
            Map<String, Object> currentValues,
            Map<String, Long> currentVersions,
            RunTrigger trigger,
            Checkpointer checkpointer,
            GraphStore store,
            CapabilityPolicy inheritedPolicy,
            ExecutionRuntimeContext ctx,
            Map<String, TaskExecutionOutput> completedInScope) {
        Thread ownerThread = Thread.currentThread();
        AtomicBoolean graceStarted = new AtomicBoolean(false);
        AtomicBoolean graceTimedOut = new AtomicBoolean(false);
        AtomicReference<ScheduledFuture<?>> graceFuture = new AtomicReference<>();
        Duration scopeTimeout = resolveScopeTimeout(graph, pending, inheritedPolicy);

        // StructuredTaskScope.open(Joiner) 在 owner 线程被中断或任一子任务返回 true 时取消剩余虚拟线程。
        try (AutoCloseable ignoredBind = ctx.cancellationToken().bind(ownerThread::interrupt);
                StructuredTaskScope<TaskExecutionOutput, Void> scope =
                        StructuredTaskScope.open(
                                StructuredTaskScope.Joiner.awaitAllSuccessfulOrThrow(),
                                cfg ->
                                        cfg.withName("pregel-step-" + superstep)
                                                .withThreadFactory(
                                                        Thread.ofVirtual()
                                                                .name("athena-graph-task-", 0)
                                                                .factory())
                                                .withTimeout(scopeTimeout))) {
            for (ScheduledTask task : pending) {
                scope.fork(
                        () -> {
                            TaskExecutionOutput out =
                                    executeSingleTask(
                                            graph,
                                            checkpointNs,
                                            targetCheckpointId,
                                            superstep,
                                            task,
                                            currentValues,
                                            currentVersions,
                                            trigger,
                                            checkpointer,
                                            store,
                                            inheritedPolicy,
                                            ctx);
                            completedInScope.put(task.taskId(), out);
                            if (!out.interrupts().isEmpty()
                                    && graceStarted.compareAndSet(false, true)) {
                                ScheduledFuture<?> future = GRACE_SCHEDULER.schedule(
                                        () -> {
                                            if (completedInScope.size() < pending.size()) {
                                                graceTimedOut.set(true);
                                                ownerThread.interrupt();
                                            }
                                        },
                                        interruptGraceMillis,
                                        TimeUnit.MILLISECONDS);
                                graceFuture.set(future);
                            }
                            return out;
                        });
            }

            joinScope(scope, ctx, graceTimedOut);
            return new ArrayList<>(completedInScope.values());
        } catch (Exception e) {
            if (graceTimedOut.get()) {
                Thread.interrupted();
                return new ArrayList<>(completedInScope.values());
            }
            throw unwrapScopeException(e, ctx);
        } finally {
            ScheduledFuture<?> future = graceFuture.getAndSet(null);
            if (future != null) {
                future.cancel(false);
            }
        }
    }

    private void joinScope(
            StructuredTaskScope<TaskExecutionOutput, Void> scope,
            ExecutionRuntimeContext ctx,
            AtomicBoolean graceTimedOut)
            throws InterruptedException {
        try {
            scope.join();
        } catch (InterruptedException e) {
            if (graceTimedOut.get()) {
                Thread.interrupted();
                return;
            }
            ctx.cancellationToken().throwIfCancelled();
            throw e;
        }
    }

    private RuntimeException unwrapScopeException(Exception e, ExecutionRuntimeContext ctx) {
        if (e instanceof StructuredTaskScope.FailedException failed && failed.getCause() != null) {
            Throwable cause = failed.getCause();
            if (cause instanceof RuntimeException runtime) {
                return runtime;
            }
            return new GraphExecutionException("task_execution_failed", cause.getMessage(), cause);
        }
        if (e instanceof StructuredTaskScope.TimeoutException) {
            return new GraphExecutionException(
                    "superstep_timeout", "Superstep execution timed out", e);
        }
        if (e instanceof GraphLeaseLostException
                || e instanceof GraphCancelledException
                || e instanceof GraphShutdownException) {
            return (RuntimeException) e;
        }
        if (e instanceof RuntimeException runtime) {
            return runtime;
        }
        ctx.cancellationToken().throwIfCancelled();
        return new GraphExecutionException("task_execution_failed", e.getMessage(), e);
    }

    private TaskExecutionOutput executeSingleTask(
            CompiledGraph graph,
            String checkpointNs,
            String targetCheckpointId,
            int superstep,
            ScheduledTask task,
            Map<String, Object> currentValues,
            Map<String, Long> currentVersions,
            RunTrigger trigger,
            Checkpointer checkpointer,
            GraphStore store,
            CapabilityPolicy inheritedPolicy,
            ExecutionRuntimeContext ctx) {
        ctx.cancellationToken().throwIfCancelled();
        NodeDefinition nodeDef = graph.nodes().get(task.nodeId());
        NodeStateView stateView =
                new DefaultNodeStateView(currentValues, currentVersions, task.inputPayload());
        CapabilityPolicy basePolicy = inheritedPolicy == null ? ctx.rootPolicy() : inheritedPolicy;
        GraphStore effectiveStore = store != null ? store : ctx.graphStore();

        TaskExecutionOutput output;
        if (nodeDef instanceof ActionNodeDefinition actionNode) {
            Map<String, Object> resumePayloads =
                    trigger instanceof RunTrigger.ResumeInterruptTrigger resume
                            ? resume.resumePayloads()
                            : Map.of();
            CapabilityPolicy effectivePolicy = basePolicy
                    .intersect(graph.defaultPolicy())
                    .intersect(actionNode.policy());
            NodeContext nodeContext =
                    new NodeContext(
                            ctx.threadId(),
                            ctx.runId(),
                            checkpointNs,
                            targetCheckpointId,
                            task.taskId(),
                            superstep,
                            resumePayloads,
                            () -> ctx.cancellationToken().isCancelled(),
                            effectivePolicy,
                            effectiveStore,
                            ctx.storeAccessContext(),
                            ctx.artifactStore(),
                            ctx.telemetryCollector(),
                            ctx.streamSink());
            NodeInvocation invocation = new NodeInvocation(
                    graph, actionNode, effectivePolicy, stateView, nodeContext);
            NodeOutcome outcome = nodeInterceptorChain.execute(invocation);
            output = toTaskOutput(checkpointNs, targetCheckpointId, task, outcome);
        } else if (nodeDef instanceof SubgraphNodeDefinition subgraphNode) {
            output =
                    SubgraphExecutor.execute(
                            runner,
                            graph,
                            subgraphNode,
                            task,
                            checkpointNs,
                            stateView,
                            trigger,
                            checkpointer,
                            effectiveStore,
                            basePolicy);
        } else if (nodeDef instanceof DynamicSubgraphNodeDefinition dynamicNode) {
            output =
                    SubgraphExecutor.executeDynamic(
                            runner,
                            graph,
                            dynamicNode,
                            task,
                            checkpointNs,
                            targetCheckpointId,
                            superstep,
                            stateView,
                            trigger,
                            checkpointer,
                            effectiveStore,
                            basePolicy,
                            ctx);
        } else {
            throw new GraphExecutionException(
                    "unknown_node", "Node not found in compiled graph: " + task.nodeId());
        }

        // 增量落盘在任务返回后立即提交；发生中断时不写 TASK_COMPLETED 哨兵以便恢复时重入。
        List<TaskWriteRecord> records =
                TaskWriteCodec.toRecords(
                        ctx.threadId(),
                        checkpointNs,
                        targetCheckpointId,
                        ctx.runId(),
                        superstep,
                        output);
        checkpointer.appendWrites(records);
        return output;
    }

    private TaskExecutionOutput toTaskOutput(
            String checkpointNs,
            String targetCheckpointId,
            ScheduledTask task,
            NodeOutcome outcome) {
        if (outcome == null) {
            return new TaskExecutionOutput(
                    task, true, Map.of(), List.of(), List.of(), List.of(), null, false);
        }
        return switch (outcome) {
            case StateUpdate update -> new TaskExecutionOutput(
                    task, true, update.writes(), List.of(), List.of(), List.of(), null, false);
            case Command command -> {
                if (command.scope() == GraphScope.PARENT) {
                    yield new TaskExecutionOutput(
                            task, true, Map.of(), List.of(), List.of(), List.of(), command, false);
                }
                List<String> gotos =
                        command.gotoTarget() == null || command.gotoTarget().isBlank()
                                ? List.of()
                                : List.of(command.gotoTarget());
                yield new TaskExecutionOutput(
                        task, true, command.update(), List.of(), gotos, List.of(), null, false);
            }
            case SendBatch batch -> new TaskExecutionOutput(
                    task, true, batch.update(), batch.sends(), List.of(), List.of(), null, false);
            case InterruptSignal signal -> {
                List<BubbledInterrupt> interrupts = new ArrayList<>();
                for (InterruptSpec spec : signal.specs()) {
                    interrupts.add(
                            new BubbledInterrupt(
                                    checkpointNs, targetCheckpointId, task.taskId(), spec));
                }
                yield new TaskExecutionOutput(
                        task,
                        false,
                        signal.partialWrites(),
                        List.of(),
                        List.of(),
                        interrupts,
                        null,
                        false);
            }
        };
    }

    private Duration resolveScopeTimeout(
            CompiledGraph graph, List<ScheduledTask> pending, CapabilityPolicy inheritedPolicy) {
        CapabilityPolicy base = inheritedPolicy == null
                ? graph.defaultPolicy()
                : inheritedPolicy.intersect(graph.defaultPolicy());
        Duration min = base.nodeTimeout();
        for (ScheduledTask task : pending) {
            NodeDefinition def = graph.nodes().get(task.nodeId());
            if (def != null) {
                Duration candidate = base.intersect(def.policy()).nodeTimeout();
                if (candidate.compareTo(min) < 0) {
                    min = candidate;
                }
            }
        }
        return min;
    }
}
