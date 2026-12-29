package com.athena.graph.runtime;

import com.athena.common.policy.CapabilityPolicy;
import com.athena.common.store.GraphStore;
import com.athena.config.properties.GraphWorkerProperties;
import com.athena.graph.checkpoint.Checkpointer;
import com.athena.graph.checkpoint.enums.CheckpointStatus;
import com.athena.graph.checkpoint.model.InterruptCommitRequest;
import com.athena.graph.checkpoint.model.LoadedCheckpoint;
import com.athena.graph.checkpoint.model.NextFrontier;
import com.athena.graph.checkpoint.model.SuperstepCommitRequest;
import com.athena.graph.core.Channel;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.GraphConstants;
import com.athena.graph.core.GraphRecursionLimitException;
import com.athena.graph.core.Send;
import com.athena.graph.middleware.NodeInterceptor;
import com.athena.graph.middleware.NodeInterceptorChain;
import com.athena.graph.middleware.NodeStepMetricRecord;
import com.athena.graph.middleware.StepTelemetryCollector;
import com.athena.graph.middleware.ToolAuditRecord;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executor;

public class DefaultPregelRunner implements PregelRunner {

    private static final Executor IMMEDIATE_EXECUTOR = Runnable::run;

    private final SuperstepTaskExecutor taskExecutor;
    private final Executor afterCommitExecutor;

    public DefaultPregelRunner(GraphWorkerProperties properties) {
        this(properties, NodeInterceptorChain.defaults(), IMMEDIATE_EXECUTOR);
    }

    public DefaultPregelRunner(
            GraphWorkerProperties properties, List<NodeInterceptor> interceptors) {
        this(properties, new NodeInterceptorChain(interceptors), IMMEDIATE_EXECUTOR);
    }

    public DefaultPregelRunner(
            GraphWorkerProperties properties, NodeInterceptorChain interceptorChain) {
        this(properties, interceptorChain, IMMEDIATE_EXECUTOR);
    }

    public DefaultPregelRunner(
            GraphWorkerProperties properties,
            NodeInterceptorChain interceptorChain,
            Executor afterCommitExecutor) {
        long graceMillis =
                properties != null
                        ? properties.interruptGraceMillis()
                        : GraphWorkerProperties.defaults().interruptGraceMillis();
        this.taskExecutor = new SuperstepTaskExecutor(this, graceMillis, interceptorChain);
        this.afterCommitExecutor =
                afterCommitExecutor != null ? afterCommitExecutor : IMMEDIATE_EXECUTOR;
    }

    @Override
    public RunExecutionResult execute(
            CompiledGraph graph, RunTrigger trigger, Checkpointer checkpointer) {
        return executeInNamespace(
                graph, resolveEntryNamespace(trigger), trigger, checkpointer, null, null);
    }

    @Override
    public RunExecutionResult execute(
            CompiledGraph graph, RunTrigger trigger, Checkpointer checkpointer, GraphStore store) {
        return executeInNamespace(
                graph, resolveEntryNamespace(trigger), trigger, checkpointer, store, null);
    }

    private static String resolveEntryNamespace(RunTrigger trigger) {
        if (trigger instanceof RunTrigger.ForkReplayTrigger fork
                && fork.checkpointNs() != null
                && !fork.checkpointNs().isBlank()) {
            return fork.checkpointNs();
        }
        return GraphConstants.ROOT_NAMESPACE;
    }

    @Override
    public RunExecutionResult executeInNamespace(
            CompiledGraph graph,
            String checkpointNs,
            RunTrigger trigger,
            Checkpointer checkpointer) {
        return executeInNamespace(graph, checkpointNs, trigger, checkpointer, null, null);
    }

    @Override
    public RunExecutionResult executeInNamespace(
            CompiledGraph graph,
            String checkpointNs,
            RunTrigger trigger,
            Checkpointer checkpointer,
            GraphStore store,
            CapabilityPolicy inheritedPolicy) {
        ExecutionRuntimeContext ctx = ExecutionRuntimeScope.requireCurrent();
        SuperstepContext stepCtx =
                new SuperstepContext(
                        graph,
                        checkpointNs,
                        checkpointer,
                        ctx,
                        store != null ? store : ctx.graphStore(),
                        inheritedPolicy != null ? inheritedPolicy : ctx.rootPolicy());
        LoadedCheckpoint currentCheckpoint =
                loadInitialCheckpoint(graph, checkpointNs, trigger, checkpointer);

        boolean resumingInterrupt =
                currentCheckpoint != null
                        && currentCheckpoint.status() == CheckpointStatus.INTERRUPTED;
        String interruptedCheckpointId =
                resumingInterrupt ? currentCheckpoint.checkpointId() : null;

        int superstep = computeInitialSuperstep(currentCheckpoint, resumingInterrupt);
        int executedSteps = 0;
        Map<String, Object> currentValues = initChannelValues(graph, currentCheckpoint, trigger);
        Map<String, Long> currentVersions =
                currentCheckpoint == null
                        ? Map.of()
                        : new LinkedHashMap<>(currentCheckpoint.channelVersions());
        Map<String, Map<String, Long>> currentSeen =
                currentCheckpoint == null ? Map.of() : currentCheckpoint.versionsSeen();

        RunTrigger activeTrigger = trigger;
        while (true) {
            ctx.cancellationToken().throwIfCancelled();

            List<ScheduledTask> tasks =
                    planNextTasks(
                            stepCtx,
                            new StepPlanningInput(
                                    currentCheckpoint, superstep, executedSteps, activeTrigger));
            if (tasks.isEmpty()) {
                String currentCheckpointId = checkpointIdOf(currentCheckpoint);
                emitRunCompletedTrace(
                        ctx, checkpointNs, superstep, currentCheckpointId, executedSteps);
                return RunExecutionResult.completed(
                        currentCheckpointId, executedSteps, currentValues, collectTotalUsage(ctx));
            }
            if (superstep >= graph.recursionLimit()) {
                throw new GraphRecursionLimitException(
                        graph.graphVersionId(), graph.recursionLimit());
            }

            String targetCheckpointId =
                    DeterministicIds.checkpointId(
                            ctx.runId(),
                            checkpointNs,
                            checkpointIdOf(currentCheckpoint),
                            superstep);
            emitSuperstepStartedTrace(ctx, checkpointNs, superstep, tasks);

            List<TaskExecutionOutput> outputs =
                    taskExecutor.executeBatch(
                            graph,
                            checkpointNs,
                            targetCheckpointId,
                            interruptedCheckpointId,
                            superstep,
                            tasks,
                            currentValues,
                            currentVersions,
                            activeTrigger,
                            checkpointer,
                            stepCtx.store(),
                            stepCtx.inheritedPolicy());
            interruptedCheckpointId = null;

            ChannelReducerEngine.ReductionResult reduction =
                    ChannelReducerEngine.reduce(
                            graph, currentValues, currentVersions, currentSeen, outputs);
            StepSnapshot snapshot =
                    new StepSnapshot(
                            targetCheckpointId,
                            superstep,
                            executedSteps,
                            currentValues,
                            currentVersions,
                            currentSeen,
                            currentCheckpoint);

            if (!reduction.interrupts().isEmpty()) {
                return commitInterruptAndReturn(stepCtx, snapshot, tasks, outputs, reduction);
            }

            commitStepAndNotify(stepCtx, snapshot, tasks.size(), reduction);
            // 中断恢复载荷仅作用于被恢复的当前 superstep，避免后续回流节点误消费陈旧载荷。
            if (activeTrigger instanceof RunTrigger.ResumeInterruptTrigger resume
                    && (!resume.resumePayloads().isEmpty()
                            || !resume.interruptNamespaces().isEmpty())) {
                activeTrigger =
                        new RunTrigger.ResumeInterruptTrigger(
                                resume.threadId(),
                                resume.branchId(),
                                resume.startCheckpointId(),
                                Map.of(),
                                Map.of());
            }

            currentValues = reduction.channelValues();
            currentVersions = reduction.channelVersions();
            currentSeen = reduction.versionsSeen();
            currentCheckpoint =
                    buildCommittedCheckpoint(
                            ctx,
                            checkpointNs,
                            targetCheckpointId,
                            currentCheckpoint,
                            graph,
                            superstep,
                            reduction);
            superstep++;
            executedSteps++;

            if (reduction.parentCommand() != null) {
                return RunExecutionResult.parentCommand(
                        checkpointIdOf(currentCheckpoint),
                        executedSteps,
                        reduction.parentCommand());
            }
        }
    }

    private RunExecutionResult commitInterruptAndReturn(
            SuperstepContext stepCtx,
            StepSnapshot snapshot,
            List<ScheduledTask> plannedTasks,
            List<TaskExecutionOutput> outputs,
            ChannelReducerEngine.ReductionResult reduction) {
        CompiledGraph graph = stepCtx.graph();
        ExecutionRuntimeContext ctx = stepCtx.runtime();
        // 中断快照冻结进入本超步前的状态与原始任务列表，同时应用中断任务显式提交的 partialWrites。
        ChannelReducerEngine.PartialWriteReduction partial =
                ChannelReducerEngine.reduceInterruptPartialWrites(
                        graph, snapshot.values(), snapshot.versions(), outputs);
        List<Send> suspendedSends =
                plannedTasks.stream()
                        .map(task -> new Send(task.nodeId(), task.inputPayload()))
                        .toList();
        Map<String, Object> currentEphemeral = new LinkedHashMap<>();
        if (snapshot.currentCheckpoint() != null
                && snapshot.currentCheckpoint().nextFrontier() != null) {
            currentEphemeral.putAll(snapshot.currentCheckpoint().nextFrontier().ephemeralValues());
        }
        currentEphemeral.putAll(partial.ephemeralValues());
        NextFrontier suspendedFrontier =
                new NextFrontier(suspendedSends, List.of(), currentEphemeral, Map.of());
        StepTelemetryCollector collector = ctx.telemetryCollector();
        List<NodeStepMetricRecord> metrics =
                collector == null ? List.of() : collector.drainStepMetrics();
        List<ToolAuditRecord> audits = collector == null ? List.of() : collector.drainToolAudits();

        String persistedGraphVersionId = resolvePersistedGraphVersionId(ctx, graph);
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("interrupt_count", reduction.interrupts().size());
        if (!persistedGraphVersionId.equals(graph.graphVersionId())) {
            metadata.put("subgraph_version_id", graph.graphVersionId());
        }
        String parentCheckpointId = checkpointIdOf(snapshot.currentCheckpoint());

        stepCtx.checkpointer()
                .commitInterrupt(
                        graph,
                        new InterruptCommitRequest(
                                ctx.threadId(),
                                ctx.branchId(),
                                stepCtx.checkpointNs(),
                                snapshot.targetCheckpointId(),
                                parentCheckpointId,
                                persistedGraphVersionId,
                                snapshot.superstep(),
                                partial.channelValues(),
                                partial.changedChannels(),
                                partial.channelVersions(),
                                snapshot.versionsSeen(),
                                suspendedFrontier,
                                metadata,
                                reduction.interrupts(),
                                metrics,
                                audits,
                                List.of()));
        Map<String, Object> usage = collector == null ? Map.of() : collector.totalUsageSummary();
        emitAfterCommit(
                ctx,
                StreamMode.UPDATES,
                "interrupt_raised",
                stepCtx.checkpointNs(),
                snapshot.superstep(),
                null,
                Map.of(
                        "checkpoint_id", snapshot.targetCheckpointId(),
                        "interrupt_count", reduction.interrupts().size()));
        emitAfterCommit(
                ctx,
                StreamMode.TRACE,
                "interrupt_raised",
                stepCtx.checkpointNs(),
                snapshot.superstep(),
                null,
                Map.of(
                        "checkpoint_id", snapshot.targetCheckpointId(),
                        "interrupt_count", reduction.interrupts().size(),
                        "interrupt_types",
                                reduction.interrupts().stream()
                                        .map(i -> i.spec().type().name())
                                        .toList()));
        return RunExecutionResult.interrupted(
                snapshot.targetCheckpointId(),
                snapshot.executedSteps() + 1,
                partial.channelValues(),
                reduction.interrupts(),
                usage);
    }

    private void commitStepAndNotify(
            SuperstepContext stepCtx,
            StepSnapshot snapshot,
            int taskCount,
            ChannelReducerEngine.ReductionResult reduction) {
        CompiledGraph graph = stepCtx.graph();
        ExecutionRuntimeContext ctx = stepCtx.runtime();
        StepTelemetryCollector collector = ctx.telemetryCollector();
        List<NodeStepMetricRecord> metrics =
                collector == null ? List.of() : collector.drainStepMetrics();
        List<ToolAuditRecord> audits = collector == null ? List.of() : collector.drainToolAudits();
        String persistedGraphVersionId = resolvePersistedGraphVersionId(ctx, graph);
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("task_count", taskCount);
        if (!persistedGraphVersionId.equals(graph.graphVersionId())) {
            metadata.put("subgraph_version_id", graph.graphVersionId());
        }
        String parentCheckpointId = checkpointIdOf(snapshot.currentCheckpoint());
        stepCtx.checkpointer()
                .commitSuperstep(
                        graph,
                        new SuperstepCommitRequest(
                                ctx.threadId(),
                                ctx.branchId(),
                                stepCtx.checkpointNs(),
                                snapshot.targetCheckpointId(),
                                parentCheckpointId,
                                persistedGraphVersionId,
                                snapshot.superstep(),
                                reduction.channelValues(),
                                reduction.changedChannels(),
                                reduction.channelVersions(),
                                reduction.versionsSeen(),
                                reduction.nextFrontier(),
                                metadata,
                                metrics,
                                audits,
                                List.of(),
                                snapshot.values()));
        emitAfterCommit(
                ctx,
                StreamMode.UPDATES,
                "superstep_completed",
                stepCtx.checkpointNs(),
                snapshot.superstep(),
                null,
                Map.of("checkpoint_id", snapshot.targetCheckpointId(), "tasks", taskCount));
        emitAfterCommit(
                ctx,
                StreamMode.TRACE,
                "checkpoint_saved",
                stepCtx.checkpointNs(),
                snapshot.superstep(),
                null,
                Map.of(
                        "checkpoint_id",
                        snapshot.targetCheckpointId(),
                        "parent_checkpoint_id",
                        parentCheckpointId == null ? "" : parentCheckpointId,
                        "changed_channels",
                        List.copyOf(reduction.changedChannels()),
                        "channel_versions",
                        reduction.channelVersions()));
    }

    private void emitRunCompletedTrace(
            ExecutionRuntimeContext ctx,
            String checkpointNs,
            int superstep,
            String headCheckpointId,
            int executedSteps) {
        emitTrace(
                ctx,
                "run_terminal",
                checkpointNs,
                superstep,
                null,
                Map.of(
                        "status",
                        "COMPLETED",
                        "head_checkpoint_id",
                        headCheckpointId == null ? "" : headCheckpointId,
                        "executed_steps",
                        executedSteps,
                        "total_usage",
                        collectTotalUsage(ctx)));
    }

    private void emitSuperstepStartedTrace(
            ExecutionRuntimeContext ctx,
            String checkpointNs,
            int superstep,
            List<ScheduledTask> tasks) {
        List<Map<String, Object>> plannedMeta =
                tasks.stream()
                        .map(t -> {
                            Map<String, Object> item = new LinkedHashMap<>();
                            item.put("task_id", t.taskId());
                            item.put("node_id", t.nodeId());
                            item.put("checkpoint_ns", checkpointNs);
                            return item;
                        })
                        .toList();
        emitTrace(
                ctx,
                "superstep_started",
                checkpointNs,
                superstep,
                null,
                Map.of("superstep", superstep, "planned_tasks", plannedMeta));
    }

    private void emitTrace(
            ExecutionRuntimeContext ctx,
            String event,
            String checkpointNs,
            int superstep,
            String nodeId,
            Map<String, Object> payload) {
        emitAfterCommit(ctx, StreamMode.TRACE, event, checkpointNs, superstep, nodeId, payload);
    }

    private void emitAfterCommit(
            ExecutionRuntimeContext ctx,
            StreamMode mode,
            String event,
            String checkpointNs,
            int superstep,
            String nodeId,
            Map<String, Object> payload) {
        afterCommitExecutor.execute(
                () -> ctx.streamSink().emit(mode, event, checkpointNs, superstep, nodeId, payload));
    }

    private List<ScheduledTask> planNextTasks(SuperstepContext stepCtx, StepPlanningInput input) {
        CompiledGraph graph = stepCtx.graph();
        String checkpointNs = stepCtx.checkpointNs();
        LoadedCheckpoint currentCheckpoint = input.currentCheckpoint();
        int superstep = input.superstep();
        RunTrigger trigger = input.trigger();

        if (currentCheckpoint == null) {
            Map<String, Object> entryInput =
                    trigger instanceof RunTrigger.InitialInputTrigger init
                            ? init.input()
                            : Map.of();
            return SuperstepPlanner.planEntry(graph, checkpointNs, superstep, entryInput);
        }

        boolean isNewTurnFirstStep =
                input.executedSteps() == 0
                        && !stepCtx.runtime().runId().equals(currentCheckpoint.runId())
                        && currentCheckpoint.status() != CheckpointStatus.INTERRUPTED;
        if (isNewTurnFirstStep) {
            if (trigger instanceof RunTrigger.InitialInputTrigger init) {
                return SuperstepPlanner.planEntry(graph, checkpointNs, superstep, init.input());
            }
            if (trigger instanceof RunTrigger.ForkReplayTrigger fork) {
                List<ScheduledTask> planned =
                        SuperstepPlanner.planContinuation(
                                graph, checkpointNs, currentCheckpoint, superstep);
                if (!planned.isEmpty()) {
                    return planned;
                }
                return SuperstepPlanner.planEntry(
                        graph, checkpointNs, superstep, fork.statePatch());
            }
        }
        return SuperstepPlanner.planContinuation(graph, checkpointNs, currentCheckpoint, superstep);
    }

    private LoadedCheckpoint buildCommittedCheckpoint(
            ExecutionRuntimeContext ctx,
            String checkpointNs,
            String targetCheckpointId,
            LoadedCheckpoint previous,
            CompiledGraph graph,
            int superstep,
            ChannelReducerEngine.ReductionResult reduction) {
        return new LoadedCheckpoint(
                ctx.threadId(),
                checkpointNs,
                targetCheckpointId,
                checkpointIdOf(previous),
                graph.graphVersionId(),
                ctx.runId(),
                superstep,
                CheckpointStatus.COMMITTED,
                reduction.channelValues(),
                reduction.channelVersions(),
                reduction.versionsSeen(),
                reduction.nextFrontier(),
                Map.of());
    }

    private LoadedCheckpoint loadInitialCheckpoint(
            CompiledGraph graph,
            String checkpointNs,
            RunTrigger trigger,
            Checkpointer checkpointer) {
        Optional<LoadedCheckpoint> base =
                trigger.startCheckpointId() != null && !trigger.startCheckpointId().isBlank()
                        ? checkpointer.loadCheckpoint(
                                graph,
                                trigger.threadId(),
                                checkpointNs,
                                trigger.startCheckpointId())
                        : Optional.empty();
        return base.orElseGet(() ->
                checkpointer
                        .loadLatestCheckpoint(graph, trigger.threadId(), checkpointNs)
                        .orElse(null));
    }

    private static String checkpointIdOf(LoadedCheckpoint checkpoint) {
        return checkpoint == null ? null : checkpoint.checkpointId();
    }

    private Map<String, Object> initChannelValues(
            CompiledGraph graph, LoadedCheckpoint parent, RunTrigger trigger) {
        Map<String, Object> values = new LinkedHashMap<>();
        if (parent != null) {
            values.putAll(parent.channelValues());
        } else {
            for (Channel<?, ?> channel : graph.channels().values()) {
                values.put(channel.name(), channel.initialValue());
            }
        }
        if (trigger instanceof RunTrigger.ForkReplayTrigger fork && fork.statePatch() != null) {
            values.putAll(fork.statePatch());
        }
        return values;
    }

    private static int computeInitialSuperstep(LoadedCheckpoint parent, boolean resumingInterrupt) {
        if (parent == null) {
            return 0;
        }
        return resumingInterrupt ? parent.superstep() : parent.superstep() + 1;
    }

    private static String resolvePersistedGraphVersionId(
            ExecutionRuntimeContext ctx, CompiledGraph graph) {
        return ctx.rootGraphVersionId() != null && !ctx.rootGraphVersionId().isBlank()
                ? ctx.rootGraphVersionId()
                : graph.graphVersionId();
    }

    private static Map<String, Object> collectTotalUsage(ExecutionRuntimeContext ctx) {
        return ctx.telemetryCollector() == null
                ? Map.of()
                : ctx.telemetryCollector().totalUsageSummary();
    }

    private record SuperstepContext(
            CompiledGraph graph,
            String checkpointNs,
            Checkpointer checkpointer,
            ExecutionRuntimeContext runtime,
            GraphStore store,
            CapabilityPolicy inheritedPolicy) {}

    private record StepSnapshot(
            String targetCheckpointId,
            int superstep,
            int executedSteps,
            Map<String, Object> values,
            Map<String, Long> versions,
            Map<String, Map<String, Long>> versionsSeen,
            LoadedCheckpoint currentCheckpoint) {}

    private record StepPlanningInput(
            LoadedCheckpoint currentCheckpoint,
            int superstep,
            int executedSteps,
            RunTrigger trigger) {}
}
