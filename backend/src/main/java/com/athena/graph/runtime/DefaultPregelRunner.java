package com.athena.graph.runtime;

import com.athena.config.properties.GraphWorkerProperties;
import com.athena.graph.checkpoint.Checkpointer;
import com.athena.graph.checkpoint.enums.CheckpointStatus;
import com.athena.graph.checkpoint.model.InterruptCommitRequest;
import com.athena.graph.checkpoint.model.LoadedCheckpoint;
import com.athena.graph.checkpoint.model.NextFrontier;
import com.athena.graph.checkpoint.model.SuperstepCommitRequest;
import com.athena.graph.context.CanonicalHistoryChannel;
import com.athena.graph.context.CanonicalHistoryEntry;
import com.athena.common.policy.CapabilityPolicy;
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
import com.athena.common.store.GraphStore;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class DefaultPregelRunner implements PregelRunner {

    private final SuperstepTaskExecutor taskExecutor;

    @Autowired
    public DefaultPregelRunner(GraphWorkerProperties properties) {
        this(properties, NodeInterceptorChain.defaults());
    }

    public DefaultPregelRunner(
            GraphWorkerProperties properties, List<NodeInterceptor> interceptors) {
        this(properties, new NodeInterceptorChain(interceptors));
    }

    public DefaultPregelRunner(
            GraphWorkerProperties properties, NodeInterceptorChain interceptorChain) {
        long graceMillis = properties != null
                ? properties.interruptGraceMillis()
                : GraphWorkerProperties.defaults().interruptGraceMillis();
        this.taskExecutor = new SuperstepTaskExecutor(this, graceMillis, interceptorChain);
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
        CapabilityPolicy effectiveInherited = inheritedPolicy != null ? inheritedPolicy : ctx.rootPolicy();
        GraphStore effectiveStore = store != null ? store : ctx.graphStore();
        LoadedCheckpoint parent = resolveBaseCheckpoint(graph, checkpointNs, trigger, checkpointer);
        Map<String, Object> initialInput = resolveInitialInput(trigger, parent);

        boolean resumingInterrupt = parent != null && parent.status() == CheckpointStatus.INTERRUPTED;
        String interruptedCheckpointId = resumingInterrupt ? parent.checkpointId() : null;

        int superstep = computeInitialSuperstep(parent, resumingInterrupt);
        int executedSteps = 0;
        Map<String, Object> currentValues = initChannelValues(graph, parent, trigger);
        Map<String, Long> currentVersions = parent == null ? Map.of() : new LinkedHashMap<>(parent.channelVersions());
        Map<String, Map<String, Long>> currentSeen = parent == null ? Map.of() : parent.versionsSeen();
        String headCheckpointId = parent == null ? null : parent.checkpointId();

        while (true) {
            ctx.cancellationToken().throwIfCancelled();

            List<ScheduledTask> tasks = planNextTasks(
                    graph, checkpointNs, parent, superstep, executedSteps, trigger, initialInput, ctx.runId());
            if (tasks.isEmpty()) {
                emitRunCompletedTrace(ctx, checkpointNs, superstep, headCheckpointId, executedSteps);
                return RunExecutionResult.completed(
                        headCheckpointId, executedSteps, currentValues, collectTotalUsage(ctx));
            }
            if (superstep >= graph.recursionLimit()) {
                throw new GraphRecursionLimitException(
                        graph.graphVersionId(), graph.recursionLimit());
            }

            String targetCheckpointId = DeterministicIds.checkpointId(ctx.runId(), checkpointNs, headCheckpointId,
                    superstep);
            emitSuperstepStartedTrace(ctx, checkpointNs, superstep, tasks);

            List<TaskExecutionOutput> outputs = taskExecutor.executeBatch(
                    graph,
                    checkpointNs,
                    targetCheckpointId,
                    interruptedCheckpointId,
                    superstep,
                    tasks,
                    currentValues,
                    currentVersions,
                    trigger,
                    checkpointer,
                    effectiveStore,
                    effectiveInherited);
            interruptedCheckpointId = null;

            ChannelReducerEngine.ReductionResult reduction = ChannelReducerEngine.reduce(
                    graph, currentValues, currentVersions, currentSeen, outputs);
            List<CanonicalHistoryEntry> newProjected = extractNewProjectedMessages(currentValues,
                    reduction.channelValues());

            if (!reduction.interrupts().isEmpty()) {
                return commitInterruptAndReturn(
                        graph,
                        checkpointNs,
                        targetCheckpointId,
                        headCheckpointId,
                        superstep,
                        executedSteps,
                        tasks,
                        outputs,
                        currentValues,
                        currentVersions,
                        currentSeen,
                        parent,
                        reduction,
                        checkpointer,
                        ctx);
            }

            commitStepAndNotify(
                    graph,
                    checkpointNs,
                    targetCheckpointId,
                    headCheckpointId,
                    superstep,
                    tasks.size(),
                    reduction,
                    newProjected,
                    checkpointer,
                    ctx);

            headCheckpointId = targetCheckpointId;
            currentValues = reduction.channelValues();
            currentVersions = reduction.channelVersions();
            currentSeen = reduction.versionsSeen();
            parent = buildCommittedParent(ctx, checkpointNs, targetCheckpointId, parent, graph, superstep, reduction);
            initialInput = Map.of();
            superstep++;
            executedSteps++;

            if (reduction.parentCommand() != null) {
                return RunExecutionResult.parentCommand(
                        headCheckpointId, executedSteps, reduction.parentCommand());
            }
        }
    }

    private RunExecutionResult commitInterruptAndReturn(
            CompiledGraph graph,
            String checkpointNs,
            String targetCheckpointId,
            String parentCheckpointId,
            int superstep,
            int executedSteps,
            List<ScheduledTask> plannedTasks,
            List<TaskExecutionOutput> outputs,
            Map<String, Object> preStepValues,
            Map<String, Long> preStepVersions,
            Map<String, Map<String, Long>> preStepSeen,
            LoadedCheckpoint preStepParent,
            ChannelReducerEngine.ReductionResult reduction,
            Checkpointer checkpointer,
            ExecutionRuntimeContext ctx) {
        // 中断快照冻结进入本超步前的状态与原始任务列表，同时应用中断任务显式提交的 partialWrites。
        ChannelReducerEngine.PartialWriteReduction partial =
                ChannelReducerEngine.reduceInterruptPartialWrites(
                        graph, preStepValues, preStepVersions, outputs);
        List<Send> suspendedSends = plannedTasks.stream()
                .map(task -> new Send(task.nodeId(), task.inputPayload()))
                .toList();
        Map<String, Object> currentEphemeral = new LinkedHashMap<>();
        if (preStepParent != null && preStepParent.nextFrontier() != null) {
            currentEphemeral.putAll(preStepParent.nextFrontier().ephemeralValues());
        }
        currentEphemeral.putAll(partial.ephemeralValues());
        NextFrontier suspendedFrontier = new NextFrontier(suspendedSends, List.of(), currentEphemeral, Map.of());
        StepTelemetryCollector collector = ctx.telemetryCollector();
        List<NodeStepMetricRecord> metrics = collector == null ? List.of() : collector.drainStepMetrics();
        List<ToolAuditRecord> audits = collector == null ? List.of() : collector.drainToolAudits();

        String persistedGraphVersionId = resolvePersistedGraphVersionId(ctx, graph);
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("interrupt_count", reduction.interrupts().size());
        if (!persistedGraphVersionId.equals(graph.graphVersionId())) {
            metadata.put("subgraph_version_id", graph.graphVersionId());
        }

        checkpointer.commitInterrupt(
                graph,
                new InterruptCommitRequest(
                        ctx.threadId(),
                        ctx.branchId(),
                        checkpointNs,
                        targetCheckpointId,
                        parentCheckpointId,
                        persistedGraphVersionId,
                        superstep,
                        partial.channelValues(),
                        partial.changedChannels(),
                        partial.channelVersions(),
                        preStepSeen,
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
                checkpointNs,
                superstep,
                null,
                Map.of(
                        "checkpoint_id", targetCheckpointId,
                        "interrupt_count", reduction.interrupts().size()));
        emitAfterCommit(
                ctx,
                StreamMode.TRACE,
                "interrupt_raised",
                checkpointNs,
                superstep,
                null,
                Map.of(
                        "checkpoint_id", targetCheckpointId,
                        "interrupt_count", reduction.interrupts().size(),
                        "interrupt_types", reduction.interrupts().stream()
                                .map(i -> i.spec().type().name())
                                .toList()));
        return RunExecutionResult.interrupted(
                targetCheckpointId,
                executedSteps + 1,
                partial.channelValues(),
                reduction.interrupts(),
                usage);
    }

    private void commitStepAndNotify(
            CompiledGraph graph,
            String checkpointNs,
            String targetCheckpointId,
            String parentCheckpointId,
            int superstep,
            int taskCount,
            ChannelReducerEngine.ReductionResult reduction,
            List<CanonicalHistoryEntry> newProjected,
            Checkpointer checkpointer,
            ExecutionRuntimeContext ctx) {
        StepTelemetryCollector collector = ctx.telemetryCollector();
        List<NodeStepMetricRecord> metrics = collector == null ? List.of() : collector.drainStepMetrics();
        List<ToolAuditRecord> audits = collector == null ? List.of() : collector.drainToolAudits();
        String persistedGraphVersionId = resolvePersistedGraphVersionId(ctx, graph);
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("task_count", taskCount);
        if (!persistedGraphVersionId.equals(graph.graphVersionId())) {
            metadata.put("subgraph_version_id", graph.graphVersionId());
        }
        checkpointer.commitSuperstep(
                graph,
                new SuperstepCommitRequest(
                        ctx.threadId(),
                        ctx.branchId(),
                        checkpointNs,
                        targetCheckpointId,
                        parentCheckpointId,
                        persistedGraphVersionId,
                        superstep,
                        reduction.channelValues(),
                        reduction.changedChannels(),
                        reduction.channelVersions(),
                        reduction.versionsSeen(),
                        reduction.nextFrontier(),
                        metadata,
                        metrics,
                        audits,
                        newProjected));
        emitAfterCommit(
                ctx,
                StreamMode.UPDATES,
                "superstep_completed",
                checkpointNs,
                superstep,
                null,
                Map.of("checkpoint_id", targetCheckpointId, "tasks", taskCount));
        emitAfterCommit(
                ctx,
                StreamMode.TRACE,
                "checkpoint_saved",
                checkpointNs,
                superstep,
                null,
                Map.of(
                        "checkpoint_id", targetCheckpointId,
                        "parent_checkpoint_id", parentCheckpointId == null ? "" : parentCheckpointId,
                        "changed_channels", List.copyOf(reduction.changedChannels()),
                        "channel_versions", reduction.channelVersions()));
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
                        "status", "COMPLETED",
                        "head_checkpoint_id", headCheckpointId == null ? "" : headCheckpointId,
                        "executed_steps", executedSteps,
                        "total_usage", collectTotalUsage(ctx)));
    }

    private void emitSuperstepStartedTrace(
            ExecutionRuntimeContext ctx,
            String checkpointNs,
            int superstep,
            List<ScheduledTask> tasks) {
        List<Map<String, Object>> plannedMeta = tasks.stream()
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
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            ctx.streamSink().emit(mode, event, checkpointNs, superstep, nodeId, payload);
                        }
                    });
            return;
        }
        ctx.streamSink().emit(mode, event, checkpointNs, superstep, nodeId, payload);
    }

    private List<ScheduledTask> planNextTasks(
            CompiledGraph graph,
            String checkpointNs,
            LoadedCheckpoint parent,
            int superstep,
            int executedSteps,
            RunTrigger trigger,
            Map<String, Object> initialInput,
            String currentRunId) {
        boolean isNewTurn = parent == null || !currentRunId.equals(parent.runId());
        if (executedSteps == 0 && isNewTurn && (parent == null || parent.status() != CheckpointStatus.INTERRUPTED)) {
            if (trigger instanceof RunTrigger.InitialInputTrigger init) {
                return SuperstepPlanner.planEntry(graph, checkpointNs, superstep, init.input());
            }
            if (trigger instanceof RunTrigger.ForkReplayTrigger fork) {
                List<ScheduledTask> planned = SuperstepPlanner.plan(graph, checkpointNs, parent, superstep,
                        initialInput);
                if (!planned.isEmpty()) {
                    return planned;
                }
                return SuperstepPlanner.planEntry(graph, checkpointNs, superstep, fork.statePatch());
            }
        }
        return SuperstepPlanner.plan(graph, checkpointNs, parent, superstep, initialInput);
    }

    private List<CanonicalHistoryEntry> extractNewProjectedMessages(
            Map<String, Object> before, Map<String, Object> after) {
        Object afterRaw = after.get(CanonicalHistoryChannel.DEFAULT_NAME);
        if (!(afterRaw instanceof List<?> afterList) || afterList.isEmpty()) {
            return List.of();
        }
        Set<Long> beforeSeqs = new HashSet<>();
        Object beforeRaw = before.get(CanonicalHistoryChannel.DEFAULT_NAME);
        if (beforeRaw instanceof List<?> beforeList) {
            for (Object item : beforeList) {
                if (item instanceof CanonicalHistoryEntry entry) {
                    beforeSeqs.add(entry.seq());
                }
            }
        }
        List<CanonicalHistoryEntry> added = new ArrayList<>();
        for (Object item : afterList) {
            if (item instanceof CanonicalHistoryEntry entry && !beforeSeqs.contains(entry.seq())) {
                added.add(entry);
            }
        }
        return added;
    }

    private LoadedCheckpoint buildCommittedParent(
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
                previous == null ? null : previous.checkpointId(),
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

    private LoadedCheckpoint resolveBaseCheckpoint(
            CompiledGraph graph, String checkpointNs, RunTrigger trigger, Checkpointer checkpointer) {
        if (trigger.baseCheckpointId() != null && !trigger.baseCheckpointId().isBlank()) {
            Optional<LoadedCheckpoint> loaded = checkpointer.loadCheckpoint(
                    graph, trigger.threadId(), checkpointNs, trigger.baseCheckpointId());
            if (loaded.isPresent()) {
                return loaded.get();
            }
        }
        return checkpointer.loadLatestCheckpoint(graph, trigger.threadId(), checkpointNs).orElse(null);
    }

    private Map<String, Object> resolveInitialInput(RunTrigger trigger, LoadedCheckpoint parent) {
        if (parent != null) {
            return Map.of();
        }
        if (trigger instanceof RunTrigger.InitialInputTrigger init && init.input() != null) {
            return init.input();
        }
        return Map.of();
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
}
