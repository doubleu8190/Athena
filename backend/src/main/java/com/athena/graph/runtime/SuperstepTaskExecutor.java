package com.athena.graph.runtime;

import com.athena.common.policy.CapabilityPolicy;
import com.athena.graph.checkpoint.Checkpointer;
import com.athena.graph.checkpoint.entity.CheckpointWriteEntity;
import com.athena.graph.checkpoint.model.BubbledInterrupt;
import com.athena.graph.checkpoint.model.TaskWriteRecord;
import com.athena.graph.core.ActionNodeDefinition;
import com.athena.graph.core.Command;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.DefaultNodeStateView;
import com.athena.graph.core.DynamicSubgraphNodeDefinition;
import com.athena.graph.core.GraphExecutionException;
import com.athena.graph.core.GraphScope;
import com.athena.graph.core.InterruptSignal;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeDefinition;
import com.athena.graph.core.NodeOutcome;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.core.NodeTaskAddress;
import com.athena.graph.core.SendBatch;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.core.SubgraphNodeDefinition;
import com.athena.graph.middleware.NodeInterceptorChain;
import com.athena.graph.middleware.NodeInvocation;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

final class SuperstepTaskExecutor {

    private static final long MIN_INTERRUPT_GRACE_MILLIS = 100L;
    private static final String GRACE_THREAD_NAME = "athena-graph-interrupt-grace";
    private static final String TASK_THREAD_NAME_PREFIX = "athena-graph-task-";

    private static final String ERROR_TASK_EXECUTION_FAILED = "task_execution_failed";
    private static final String ERROR_SUPERSTEP_TIMEOUT = "superstep_timeout";
    private static final String ERROR_UNKNOWN_NODE = "unknown_node";

    private static final ScheduledExecutorService GRACE_SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, GRACE_THREAD_NAME);
                thread.setDaemon(true);
                return thread;
            });

    private final PregelRunner runner;
    private final long interruptGraceMillis;
    private final NodeInterceptorChain nodeInterceptorChain;

    private record BatchExecutionContext(
            CompiledGraph graph,
            String checkpointNs,
            String targetCheckpointId,
            int superstep,
            Map<String, Object> currentValues,
            Map<String, Long> currentVersions,
            RunTrigger trigger,
            Checkpointer checkpointer,
            ExecutionRuntimeContext runtimeContext) {

        private CapabilityPolicy basePolicy() {
            return runtimeContext.security().rootPolicy();
        }
    }

    private record ScopeCoordination(
            Map<String, TaskExecutionOutput> completedInScope,
            InterruptGraceController graceController,
            AtomicReference<Throwable> firstFailure,
            CountDownLatch remaining,
            Thread ownerThread,
            List<Future<TaskExecutionOutput>> futures) {}

    private static final class InterruptGraceController implements AutoCloseable {
        private final Thread ownerThread;
        private final long graceMillis;
        private final int totalPendingTasks;
        private final Map<String, TaskExecutionOutput> completedInScope;
        private final AtomicBoolean started = new AtomicBoolean(false);
        private final AtomicBoolean timedOut = new AtomicBoolean(false);
        private final AtomicReference<ScheduledFuture<?>> scheduledFuture = new AtomicReference<>();

        private InterruptGraceController(
                Thread ownerThread,
                long graceMillis,
                int totalPendingTasks,
                Map<String, TaskExecutionOutput> completedInScope) {
            this.ownerThread = ownerThread;
            this.graceMillis = graceMillis;
            this.totalPendingTasks = totalPendingTasks;
            this.completedInScope = completedInScope;
        }

        private void startIfNeeded() {
            if (!started.compareAndSet(false, true)) {
                return;
            }
            ScheduledFuture<?> future =
                    GRACE_SCHEDULER.schedule(
                            this::interruptIfIncomplete, graceMillis, TimeUnit.MILLISECONDS);
            scheduledFuture.set(future);
        }

        private void interruptIfIncomplete() {
            if (completedInScope.size() < totalPendingTasks) {
                timedOut.set(true);
                ownerThread.interrupt();
            }
        }

        private boolean isTimedOut() {
            return timedOut.get();
        }

        @Override
        public void close() {
            ScheduledFuture<?> future = scheduledFuture.getAndSet(null);
            if (future != null) {
                future.cancel(false);
            }
        }
    }

    SuperstepTaskExecutor(
            PregelRunner runner,
            long interruptGraceMillis,
            NodeInterceptorChain nodeInterceptorChain) {
        this.runner = runner;
        this.interruptGraceMillis = Math.max(MIN_INTERRUPT_GRACE_MILLIS, interruptGraceMillis);
        this.nodeInterceptorChain =
                nodeInterceptorChain == null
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
            Checkpointer checkpointer) {
        ExecutionRuntimeContext runtimeContext = ExecutionRuntimeScope.requireCurrent();
        List<CheckpointWriteEntity> writeRows =
                loadCheckpointWrites(
                        checkpointer,
                        runtimeContext.identity().threadId(),
                        checkpointNs,
                        targetCheckpointId,
                        interruptedCheckpointId);

        Map<String, TaskExecutionOutput> cachedOutputs =
                TaskWriteCodec.reconstructCompleted(graph, tasks, writeRows);
        List<ScheduledTask> pendingTasks = new ArrayList<>();
        List<TaskExecutionOutput> results = new ArrayList<>();
        for (ScheduledTask task : tasks) {
            TaskExecutionOutput cached = cachedOutputs.get(task.taskId());
            if (cached != null) {
                results.add(cached);
            } else {
                pendingTasks.add(task);
            }
        }
        if (pendingTasks.isEmpty()) {
            return results;
        }

        BatchExecutionContext batchContext =
                new BatchExecutionContext(
                        graph,
                        checkpointNs,
                        targetCheckpointId,
                        superstep,
                        currentValues,
                        currentVersions,
                        trigger,
                        checkpointer,
                        runtimeContext);
        results.addAll(runWithStructuredScope(batchContext, pendingTasks));
        return results;
    }

    private static List<CheckpointWriteEntity> loadCheckpointWrites(
            Checkpointer checkpointer,
            String threadId,
            String checkpointNs,
            String targetCheckpointId,
            String interruptedCheckpointId) {
        List<CheckpointWriteEntity> writeRows =
                new ArrayList<>(
                        checkpointer.loadWrites(threadId, checkpointNs, targetCheckpointId));
        if (interruptedCheckpointId != null && !interruptedCheckpointId.isBlank()) {
            writeRows.addAll(
                    checkpointer.loadWrites(threadId, checkpointNs, interruptedCheckpointId));
        }
        return writeRows;
    }

    private List<TaskExecutionOutput> runWithStructuredScope(
            BatchExecutionContext batchContext, List<ScheduledTask> pendingTasks) {
        Map<String, TaskExecutionOutput> completedInScope = new ConcurrentHashMap<>();
        Duration scopeTimeout =
                resolveScopeTimeout(
                        batchContext.graph(), pendingTasks, batchContext.basePolicy());
        Thread ownerThread = Thread.currentThread();
        InterruptGraceController graceController =
                new InterruptGraceController(
                        ownerThread, interruptGraceMillis, pendingTasks.size(), completedInScope);
        ScopeCoordination coordination =
                new ScopeCoordination(
                        completedInScope,
                        graceController,
                        new AtomicReference<>(),
                        new CountDownLatch(pendingTasks.size()),
                        ownerThread,
                        new ArrayList<>(pendingTasks.size()));

        // 使用标准虚拟线程执行器替代预览版 StructuredTaskScope，显式透传 ScopedValue 并保持快速失败与取消收敛。
        try (graceController;
                AutoCloseable ignoredBind =
                        batchContext
                                .runtimeContext()
                                .lifecycle()
                                .cancellationToken()
                                .bind(ownerThread::interrupt);
                ExecutorService executor = newVirtualTaskExecutor(batchContext.superstep())) {
            for (ScheduledTask task : pendingTasks) {
                coordination
                        .futures()
                        .add(
                                executor.submit(() ->
                                        executeManagedTask(batchContext, coordination, task)));
            }
            awaitTasksOrFailFast(coordination, scopeTimeout, batchContext.runtimeContext());
            return new ArrayList<>(completedInScope.values());
        } catch (Exception exception) {
            cancelAll(coordination.futures());
            if (graceController.isTimedOut()) {
                Thread.interrupted();
                return new ArrayList<>(completedInScope.values());
            }
            throw unwrapScopeException(exception, batchContext.runtimeContext());
        }
    }

    private static ExecutorService newVirtualTaskExecutor(int superstep) {
        ThreadFactory factory =
                Thread.ofVirtual().name(TASK_THREAD_NAME_PREFIX + superstep + "-", 0).factory();
        return Executors.newThreadPerTaskExecutor(factory);
    }

    private TaskExecutionOutput executeManagedTask(
            BatchExecutionContext batchContext, ScopeCoordination coordination, ScheduledTask task)
            throws Exception {
        try {
            return ExecutionRuntimeScope.callWith(
                    batchContext.runtimeContext(),
                    () -> {
                        TaskExecutionOutput output = executeSingleTask(batchContext, task);
                        coordination.completedInScope().put(task.taskId(), output);
                        if (!output.interrupts().isEmpty()) {
                            coordination.graceController().startIfNeeded();
                        }
                        return output;
                    });
        } catch (Throwable throwable) {
            if (coordination.firstFailure().compareAndSet(null, throwable)) {
                coordination.ownerThread().interrupt();
            }
            throw throwable;
        } finally {
            coordination.remaining().countDown();
        }
    }

    private static void awaitTasksOrFailFast(
            ScopeCoordination coordination,
            Duration scopeTimeout,
            ExecutionRuntimeContext runtimeContext)
            throws InterruptedException {
        try {
            boolean completed =
                    coordination.remaining().await(scopeTimeout.toNanos(), TimeUnit.NANOSECONDS);
            Throwable failure = coordination.firstFailure().get();
            if (failure != null) {
                Thread.interrupted();
                cancelAll(coordination.futures());
                throw unwrapTaskFailure(failure, runtimeContext);
            }
            if (!completed) {
                cancelAll(coordination.futures());
                throw new GraphExecutionException(
                        ERROR_SUPERSTEP_TIMEOUT, "Superstep execution timed out");
            }
        } catch (InterruptedException exception) {
            cancelAll(coordination.futures());
            Throwable failure = coordination.firstFailure().get();
            if (failure != null) {
                throw unwrapTaskFailure(failure, runtimeContext);
            }
            if (coordination.graceController().isTimedOut()) {
                Thread.interrupted();
                return;
            }
            runtimeContext.lifecycle().cancellationToken().throwIfCancelled();
            throw exception;
        }
    }

    private static void cancelAll(List<Future<TaskExecutionOutput>> futures) {
        for (Future<TaskExecutionOutput> future : futures) {
            future.cancel(true);
        }
    }

    private static RuntimeException unwrapTaskFailure(
            Throwable cause, ExecutionRuntimeContext runtimeContext) {
        if (cause instanceof Error error) {
            throw error;
        }
        if (cause instanceof RuntimeException runtimeException) {
            return runtimeException;
        }
        runtimeContext.lifecycle().cancellationToken().throwIfCancelled();
        return new GraphExecutionException(ERROR_TASK_EXECUTION_FAILED, cause.getMessage(), cause);
    }

    private static RuntimeException unwrapScopeException(
            Exception exception, ExecutionRuntimeContext runtimeContext) {
        if (exception instanceof RuntimeException runtimeException) {
            return runtimeException;
        }
        runtimeContext.lifecycle().cancellationToken().throwIfCancelled();
        return new GraphExecutionException(
                ERROR_TASK_EXECUTION_FAILED, exception.getMessage(), exception);
    }

    private TaskExecutionOutput executeSingleTask(
            BatchExecutionContext batchContext, ScheduledTask task) {
        ExecutionRuntimeContext runtimeContext = batchContext.runtimeContext();
        runtimeContext.lifecycle().cancellationToken().throwIfCancelled();

        NodeDefinition nodeDefinition = batchContext.graph().nodes().get(task.nodeId());
        NodeStateView stateView =
                new DefaultNodeStateView(
                        batchContext.currentValues(),
                        batchContext.currentVersions(),
                        task.inputPayload());
        CapabilityPolicy basePolicy = batchContext.basePolicy();

        TaskExecutionOutput output =
                switch (nodeDefinition) {
                    case ActionNodeDefinition actionNode ->
                            executeActionNode(
                                    batchContext,
                                    task,
                                    actionNode,
                                    stateView,
                                    basePolicy);
                    case SubgraphNodeDefinition subgraphNode ->
                            SubgraphExecutor.execute(
                                    runner,
                                    batchContext.graph(),
                                    subgraphNode,
                                    task,
                                    batchContext.checkpointNs(),
                                    stateView,
                                    batchContext.trigger(),
                                    batchContext.checkpointer(),
                                    runtimeContext);
                    case DynamicSubgraphNodeDefinition dynamicNode ->
                            SubgraphExecutor.executeDynamic(
                                    runner,
                                    batchContext.graph(),
                                    dynamicNode,
                                    task,
                                    batchContext.checkpointNs(),
                                    batchContext.targetCheckpointId(),
                                    batchContext.superstep(),
                                    stateView,
                                    batchContext.trigger(),
                                    batchContext.checkpointer(),
                                    runtimeContext);
                    case null, default ->
                            throw new GraphExecutionException(
                                    ERROR_UNKNOWN_NODE,
                                    "Node not found in compiled graph: " + task.nodeId());
                };

        // 增量落盘在任务返回后立即提交；发生中断时不写 TASK_COMPLETED 哨兵以便恢复时重入。
        List<TaskWriteRecord> records =
                TaskWriteCodec.toRecords(
                        runtimeContext.identity().threadId(),
                        batchContext.checkpointNs(),
                        batchContext.targetCheckpointId(),
                        runtimeContext.identity().runId(),
                        batchContext.superstep(),
                        output);
        batchContext.checkpointer().appendWrites(records);
        return output;
    }

    private TaskExecutionOutput executeActionNode(
            BatchExecutionContext batchContext,
            ScheduledTask task,
            ActionNodeDefinition actionNode,
            NodeStateView stateView,
            CapabilityPolicy basePolicy) {
        ExecutionRuntimeContext runtimeContext = batchContext.runtimeContext();
        Map<String, Object> resumePayloads =
                batchContext.trigger() instanceof RunTrigger.ResumeInterruptTrigger resume
                        ? resume.resumePayloads()
                        : Map.of();
        CapabilityPolicy effectivePolicy =
                basePolicy
                        .intersect(batchContext.graph().defaultPolicy())
                        .intersect(actionNode.policy());
        NodeTaskAddress taskAddress =
                new NodeTaskAddress(
                        runtimeContext.identity().threadId(),
                        runtimeContext.identity().runId(),
                        batchContext.checkpointNs(),
                        batchContext.targetCheckpointId(),
                        task.taskId(),
                        batchContext.superstep());
        NodeContext nodeContext =
                NodeContext.fromRuntime(
                        runtimeContext, taskAddress, resumePayloads, effectivePolicy);
        NodeInvocation invocation =
                new NodeInvocation(
                        batchContext.graph(), actionNode, effectivePolicy, stateView, nodeContext);
        NodeOutcome outcome = nodeInterceptorChain.execute(invocation);
        return toTaskOutput(
                batchContext.checkpointNs(), batchContext.targetCheckpointId(), task, outcome);
    }

    private static TaskExecutionOutput toTaskOutput(
            String checkpointNs,
            String targetCheckpointId,
            ScheduledTask task,
            NodeOutcome outcome) {
        if (outcome == null) {
            return new TaskExecutionOutput(
                    task, true, Map.of(), List.of(), List.of(), List.of(), null, false);
        }
        return switch (outcome) {
            case StateUpdate update ->
                    new TaskExecutionOutput(
                            task,
                            true,
                            update.writes(),
                            List.of(),
                            List.of(),
                            List.of(),
                            null,
                            false);
            case Command command -> toCommandOutput(task, command);
            case SendBatch batch ->
                    new TaskExecutionOutput(
                            task,
                            true,
                            batch.update(),
                            batch.sends(),
                            List.of(),
                            List.of(),
                            null,
                            false);
            case InterruptSignal signal -> {
                List<BubbledInterrupt> interrupts =
                        signal.specs().stream()
                                .map(spec ->
                                        new BubbledInterrupt(
                                                checkpointNs,
                                                targetCheckpointId,
                                                task.taskId(),
                                                spec))
                                .toList();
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

    private static TaskExecutionOutput toCommandOutput(ScheduledTask task, Command command) {
        if (command.scope() == GraphScope.PARENT) {
            return new TaskExecutionOutput(
                    task, true, Map.of(), List.of(), List.of(), List.of(), command, false);
        }
        List<String> gotos =
                command.gotoTarget() == null || command.gotoTarget().isBlank()
                        ? List.of()
                        : List.of(command.gotoTarget());
        return new TaskExecutionOutput(
                task, true, command.update(), List.of(), gotos, List.of(), null, false);
    }

    private static Duration resolveScopeTimeout(
            CompiledGraph graph,
            List<ScheduledTask> pendingTasks,
            CapabilityPolicy inheritedPolicy) {
        CapabilityPolicy basePolicy =
                inheritedPolicy == null
                        ? graph.defaultPolicy()
                        : inheritedPolicy.intersect(graph.defaultPolicy());
        Duration minTimeout = basePolicy.budget().nodeTimeout();
        for (ScheduledTask task : pendingTasks) {
            NodeDefinition nodeDefinition = graph.nodes().get(task.nodeId());
            if (nodeDefinition != null) {
                Duration candidateTimeout =
                        basePolicy.intersect(nodeDefinition.policy()).budget().nodeTimeout();
                if (candidateTimeout.compareTo(minTimeout) < 0) {
                    minTimeout = candidateTimeout;
                }
            }
        }
        return minTimeout;
    }
}
