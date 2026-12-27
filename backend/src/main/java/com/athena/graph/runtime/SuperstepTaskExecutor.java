package com.athena.graph.runtime;

import com.athena.graph.checkpoint.Checkpointer;
import com.athena.graph.checkpoint.entity.CheckpointWriteEntity;
import com.athena.graph.checkpoint.model.BubbledInterrupt;
import com.athena.graph.checkpoint.model.TaskWriteRecord;
import com.athena.graph.core.ActionNodeDefinition;
import com.athena.common.policy.CapabilityPolicy;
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
import com.athena.graph.core.SendBatch;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.core.SubgraphNodeDefinition;
import com.athena.graph.middleware.NodeInterceptorChain;
import com.athena.graph.middleware.NodeInvocation;
import com.athena.common.store.GraphStore;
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

    private static final long MIN_INTERRUPT_GRACE_MILLIS = 100L;
    private static final String GRACE_THREAD_NAME = "athena-graph-interrupt-grace";
    private static final String SCOPE_NAME_PREFIX = "pregel-step-";
    private static final String TASK_THREAD_NAME_PREFIX = "athena-graph-task-";

    private static final String ERROR_TASK_EXECUTION_FAILED = "task_execution_failed";
    private static final String ERROR_SUPERSTEP_TIMEOUT = "superstep_timeout";
    private static final String ERROR_UNKNOWN_NODE = "unknown_node";

    private static final ScheduledExecutorService GRACE_SCHEDULER = Executors.newSingleThreadScheduledExecutor(
            runnable -> {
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
            GraphStore store,
            CapabilityPolicy inheritedPolicy,
            ExecutionRuntimeContext runtimeContext) {

        private CapabilityPolicy basePolicy() {
            return inheritedPolicy == null ? runtimeContext.rootPolicy() : inheritedPolicy;
        }

        private GraphStore effectiveStore() {
            return store != null ? store : runtimeContext.graphStore();
        }
    }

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
            ScheduledFuture<?> future = GRACE_SCHEDULER.schedule(
                    this::interruptIfIncomplete,
                    graceMillis,
                    TimeUnit.MILLISECONDS);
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
            PregelRunner runner, long interruptGraceMillis, NodeInterceptorChain nodeInterceptorChain) {
        this.runner = runner;
        this.interruptGraceMillis = Math.max(MIN_INTERRUPT_GRACE_MILLIS, interruptGraceMillis);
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
        ExecutionRuntimeContext runtimeContext = ExecutionRuntimeScope.requireCurrent();
        List<CheckpointWriteEntity> writeRows = loadCheckpointWrites(
                checkpointer, runtimeContext.threadId(), checkpointNs, targetCheckpointId, interruptedCheckpointId);

        Map<String, TaskExecutionOutput> cachedOutputs = TaskWriteCodec.reconstructCompleted(graph, tasks, writeRows);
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

        BatchExecutionContext batchContext = new BatchExecutionContext(
                graph,
                checkpointNs,
                targetCheckpointId,
                superstep,
                currentValues,
                currentVersions,
                trigger,
                checkpointer,
                store,
                inheritedPolicy,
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
        List<CheckpointWriteEntity> writeRows = new ArrayList<>(
                checkpointer.loadWrites(threadId, checkpointNs, targetCheckpointId));
        if (interruptedCheckpointId != null && !interruptedCheckpointId.isBlank()) {
            writeRows.addAll(checkpointer.loadWrites(threadId, checkpointNs, interruptedCheckpointId));
        }
        return writeRows;
    }

    private List<TaskExecutionOutput> runWithStructuredScope(
            BatchExecutionContext batchContext,
            List<ScheduledTask> pendingTasks) {
        Map<String, TaskExecutionOutput> completedInScope = new ConcurrentHashMap<>();
        Duration scopeTimeout = resolveScopeTimeout(
                batchContext.graph(), pendingTasks, batchContext.inheritedPolicy());
        Thread ownerThread = Thread.currentThread();
        InterruptGraceController graceController = new InterruptGraceController(
                ownerThread, interruptGraceMillis, pendingTasks.size(), completedInScope);

        // StructuredTaskScope.open(Joiner) 在 owner 线程被中断或任一子任务抛出异常时取消剩余虚拟线程。
        try (graceController;
                AutoCloseable ignoredBind = batchContext.runtimeContext().cancellationToken()
                        .bind(ownerThread::interrupt);
                StructuredTaskScope<TaskExecutionOutput, Void> scope = openStructuredScope(
                        batchContext.superstep(), scopeTimeout)) {
            for (ScheduledTask task : pendingTasks) {
                scope.fork(() -> executeTaskInScope(batchContext, task, completedInScope, graceController));
            }
            joinScope(scope, batchContext.runtimeContext(), graceController);
            return new ArrayList<>(completedInScope.values());
        } catch (Exception exception) {
            if (graceController.isTimedOut()) {
                Thread.interrupted();
                return new ArrayList<>(completedInScope.values());
            }
            throw unwrapScopeException(exception, batchContext.runtimeContext());
        }
    }

    private static StructuredTaskScope<TaskExecutionOutput, Void> openStructuredScope(
            int superstep, Duration scopeTimeout) {
        return StructuredTaskScope.open(
                StructuredTaskScope.Joiner.awaitAllSuccessfulOrThrow(),
                configuration -> configuration
                        .withName(SCOPE_NAME_PREFIX + superstep)
                        .withThreadFactory(Thread.ofVirtual().name(TASK_THREAD_NAME_PREFIX, 0).factory())
                        .withTimeout(scopeTimeout));
    }

    private TaskExecutionOutput executeTaskInScope(
            BatchExecutionContext batchContext,
            ScheduledTask task,
            Map<String, TaskExecutionOutput> completedInScope,
            InterruptGraceController graceController) {
        TaskExecutionOutput output = executeSingleTask(batchContext, task);
        completedInScope.put(task.taskId(), output);
        if (!output.interrupts().isEmpty()) {
            graceController.startIfNeeded();
        }
        return output;
    }

    private static void joinScope(
            StructuredTaskScope<TaskExecutionOutput, Void> scope,
            ExecutionRuntimeContext runtimeContext,
            InterruptGraceController graceController)
            throws InterruptedException {
        try {
            scope.join();
        } catch (InterruptedException exception) {
            if (graceController.isTimedOut()) {
                Thread.interrupted();
                return;
            }
            runtimeContext.cancellationToken().throwIfCancelled();
            throw exception;
        }
    }

    private static RuntimeException unwrapScopeException(
            Exception exception, ExecutionRuntimeContext runtimeContext) {
        if (exception instanceof StructuredTaskScope.FailedException failed && failed.getCause() != null) {
            Throwable cause = failed.getCause();
            if (cause instanceof RuntimeException runtimeException) {
                return runtimeException;
            }
            return new GraphExecutionException(ERROR_TASK_EXECUTION_FAILED, cause.getMessage(), cause);
        }
        if (exception instanceof StructuredTaskScope.TimeoutException) {
            return new GraphExecutionException(
                    ERROR_SUPERSTEP_TIMEOUT, "Superstep execution timed out", exception);
        }
        if (exception instanceof RuntimeException runtimeException) {
            return runtimeException;
        }
        runtimeContext.cancellationToken().throwIfCancelled();
        return new GraphExecutionException(ERROR_TASK_EXECUTION_FAILED, exception.getMessage(), exception);
    }

    private TaskExecutionOutput executeSingleTask(
            BatchExecutionContext batchContext, ScheduledTask task) {
        ExecutionRuntimeContext runtimeContext = batchContext.runtimeContext();
        runtimeContext.cancellationToken().throwIfCancelled();

        NodeDefinition nodeDefinition = batchContext.graph().nodes().get(task.nodeId());
        NodeStateView stateView = new DefaultNodeStateView(
                batchContext.currentValues(), batchContext.currentVersions(), task.inputPayload());
        CapabilityPolicy basePolicy = batchContext.basePolicy();
        GraphStore effectiveStore = batchContext.effectiveStore();

        TaskExecutionOutput output = switch (nodeDefinition) {
            case ActionNodeDefinition actionNode ->
                executeActionNode(batchContext, task, actionNode, stateView, basePolicy, effectiveStore);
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
                        effectiveStore,
                        basePolicy);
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
                        effectiveStore,
                        basePolicy,
                        runtimeContext);
            case null, default ->
                throw new GraphExecutionException(
                        ERROR_UNKNOWN_NODE, "Node not found in compiled graph: " + task.nodeId());
        };

        // 增量落盘在任务返回后立即提交；发生中断时不写 TASK_COMPLETED 哨兵以便恢复时重入。
        List<TaskWriteRecord> records = TaskWriteCodec.toRecords(
                runtimeContext.threadId(),
                batchContext.checkpointNs(),
                batchContext.targetCheckpointId(),
                runtimeContext.runId(),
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
            CapabilityPolicy basePolicy,
            GraphStore effectiveStore) {
        ExecutionRuntimeContext runtimeContext = batchContext.runtimeContext();
        Map<String, Object> resumePayloads = batchContext.trigger() instanceof RunTrigger.ResumeInterruptTrigger resume
                ? resume.resumePayloads()
                : Map.of();
        CapabilityPolicy effectivePolicy = basePolicy
                .intersect(batchContext.graph().defaultPolicy())
                .intersect(actionNode.policy());
        NodeContext nodeContext = new NodeContext(
                runtimeContext.threadId(),
                runtimeContext.runId(),
                batchContext.checkpointNs(),
                batchContext.targetCheckpointId(),
                task.taskId(),
                batchContext.superstep(),
                resumePayloads,
                () -> runtimeContext.cancellationToken().isCancelled(),
                effectivePolicy,
                effectiveStore,
                runtimeContext.storeAccessContext(),
                runtimeContext.artifactStore(),
                runtimeContext.telemetryCollector(),
                runtimeContext.streamSink());
        NodeInvocation invocation = new NodeInvocation(
                batchContext.graph(), actionNode, effectivePolicy, stateView, nodeContext);
        NodeOutcome outcome = nodeInterceptorChain.execute(invocation);
        return toTaskOutput(batchContext.checkpointNs(), batchContext.targetCheckpointId(), task, outcome);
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
            case StateUpdate update -> new TaskExecutionOutput(
                    task, true, update.writes(), List.of(), List.of(), List.of(), null, false);
            case Command command -> toCommandOutput(task, command);
            case SendBatch batch -> new TaskExecutionOutput(
                    task, true, batch.update(), batch.sends(), List.of(), List.of(), null, false);
            case InterruptSignal signal -> {
                List<BubbledInterrupt> interrupts = signal.specs().stream()
                        .map(spec -> new BubbledInterrupt(checkpointNs, targetCheckpointId, task.taskId(), spec))
                        .toList();
                yield new TaskExecutionOutput(
                        task, false, signal.partialWrites(), List.of(), List.of(), interrupts, null, false);
            }
        };
    }

    private static TaskExecutionOutput toCommandOutput(ScheduledTask task, Command command) {
        if (command.scope() == GraphScope.PARENT) {
            return new TaskExecutionOutput(
                    task, true, Map.of(), List.of(), List.of(), List.of(), command, false);
        }
        List<String> gotos = command.gotoTarget() == null || command.gotoTarget().isBlank()
                ? List.of()
                : List.of(command.gotoTarget());
        return new TaskExecutionOutput(
                task, true, command.update(), List.of(), gotos, List.of(), null, false);
    }

    private static Duration resolveScopeTimeout(
            CompiledGraph graph, List<ScheduledTask> pendingTasks, CapabilityPolicy inheritedPolicy) {
        CapabilityPolicy basePolicy = inheritedPolicy == null
                ? graph.defaultPolicy()
                : inheritedPolicy.intersect(graph.defaultPolicy());
        Duration minTimeout = basePolicy.budget().nodeTimeout();
        for (ScheduledTask task : pendingTasks) {
            NodeDefinition nodeDefinition = graph.nodes().get(task.nodeId());
            if (nodeDefinition != null) {
                Duration candidateTimeout = basePolicy.intersect(nodeDefinition.policy()).budget().nodeTimeout();
                if (candidateTimeout.compareTo(minTimeout) < 0) {
                    minTimeout = candidateTimeout;
                }
            }
        }
        return minTimeout;
    }
}
