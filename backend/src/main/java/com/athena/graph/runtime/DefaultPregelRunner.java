package com.athena.graph.runtime;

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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Component;

@Component
public class DefaultPregelRunner implements PregelRunner {

    private final SuperstepTaskExecutor taskExecutor;

    public DefaultPregelRunner(GraphWorkerProperties properties) {
        long graceMillis =
                properties != null
                        ? properties.interruptGraceMillis()
                        : GraphWorkerProperties.defaults().interruptGraceMillis();
        this.taskExecutor = new SuperstepTaskExecutor(this, graceMillis);
    }

    @Override
    public RunExecutionResult execute(
            CompiledGraph graph, RunTrigger trigger, Checkpointer checkpointer) {
        return executeInNamespace(graph, GraphConstants.ROOT_NAMESPACE, trigger, checkpointer);
    }

    @Override
    public RunExecutionResult executeInNamespace(
            CompiledGraph graph,
            String checkpointNs,
            RunTrigger trigger,
            Checkpointer checkpointer) {
        ExecutionRuntimeContext ctx = ExecutionRuntimeScope.requireCurrent();
        LoadedCheckpoint parent = resolveBaseCheckpoint(graph, checkpointNs, trigger, checkpointer);
        Map<String, Object> initialInput = resolveInitialInput(trigger, parent);

        boolean resumingInterrupt =
                parent != null && parent.status() == CheckpointStatus.INTERRUPTED;
        String interruptedCheckpointId = resumingInterrupt ? parent.checkpointId() : null;

        int superstep =
                parent == null
                        ? 0
                        : (resumingInterrupt ? parent.superstep() : parent.superstep() + 1);
        int executedSteps = 0;
        Map<String, Object> currentValues = initChannelValues(graph, parent, trigger);
        Map<String, Long> currentVersions =
                parent == null ? Map.of() : new LinkedHashMap<>(parent.channelVersions());
        Map<String, Map<String, Long>> currentSeen =
                parent == null ? Map.of() : parent.versionsSeen();
        String headCheckpointId = parent == null ? null : parent.checkpointId();

        while (true) {
            ctx.cancellationToken().throwIfCancelled();

            List<ScheduledTask> tasks =
                    SuperstepPlanner.plan(graph, checkpointNs, parent, superstep, initialInput);
            if (tasks.isEmpty()) {
                return RunExecutionResult.completed(headCheckpointId, executedSteps, currentValues);
            }
            if (superstep >= graph.recursionLimit()) {
                throw new GraphRecursionLimitException(
                        graph.graphVersionId(), graph.recursionLimit());
            }

            String targetCheckpointId =
                    DeterministicIds.checkpointId(ctx.runId(), checkpointNs, headCheckpointId, superstep);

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
                            trigger,
                            checkpointer);
            interruptedCheckpointId = null;

            ChannelReducerEngine.ReductionResult reduction =
                    ChannelReducerEngine.reduce(
                            graph, currentValues, currentVersions, currentSeen, outputs);

            if (!reduction.interrupts().isEmpty()) {
                return commitInterruptAndReturn(
                        graph,
                        checkpointNs,
                        targetCheckpointId,
                        headCheckpointId,
                        superstep,
                        executedSteps,
                        tasks,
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
            Map<String, Object> preStepValues,
            Map<String, Long> preStepVersions,
            Map<String, Map<String, Long>> preStepSeen,
            LoadedCheckpoint preStepParent,
            ChannelReducerEngine.ReductionResult reduction,
            Checkpointer checkpointer,
            ExecutionRuntimeContext ctx) {
        // 中断快照冻结进入本超步前的状态与本超步原始任务列表，避免恢复时兄弟增量被重复归约。
        List<Send> suspendedSends =
                plannedTasks.stream()
                        .map(task -> new Send(task.nodeId(), task.inputPayload()))
                        .toList();
        Map<String, Object> currentEphemeral =
                preStepParent == null || preStepParent.nextFrontier() == null
                        ? Map.of()
                        : preStepParent.nextFrontier().ephemeralValues();
        NextFrontier suspendedFrontier =
                new NextFrontier(suspendedSends, List.of(), currentEphemeral, Map.of());

        checkpointer.commitInterrupt(
                graph,
                new InterruptCommitRequest(
                        ctx.threadId(),
                        ctx.branchId(),
                        checkpointNs,
                        targetCheckpointId,
                        parentCheckpointId,
                        graph.graphVersionId(),
                        superstep,
                        preStepValues,
                        Set.of(),
                        preStepVersions,
                        preStepSeen,
                        suspendedFrontier,
                        Map.of("interrupt_count", reduction.interrupts().size()),
                        reduction.interrupts()));
        return RunExecutionResult.interrupted(
                targetCheckpointId,
                executedSteps + 1,
                preStepValues,
                reduction.interrupts());
    }

    private void commitStepAndNotify(
            CompiledGraph graph,
            String checkpointNs,
            String targetCheckpointId,
            String parentCheckpointId,
            int superstep,
            int taskCount,
            ChannelReducerEngine.ReductionResult reduction,
            Checkpointer checkpointer,
            ExecutionRuntimeContext ctx) {
        checkpointer.commitSuperstep(
                graph,
                new SuperstepCommitRequest(
                        ctx.threadId(),
                        ctx.branchId(),
                        checkpointNs,
                        targetCheckpointId,
                        parentCheckpointId,
                        graph.graphVersionId(),
                        superstep,
                        reduction.channelValues(),
                        reduction.changedChannels(),
                        reduction.channelVersions(),
                        reduction.versionsSeen(),
                        reduction.nextFrontier(),
                        Map.of("task_count", taskCount)));
        ctx.streamSink()
                .emit(
                        "superstep_completed",
                        checkpointNs,
                        superstep,
                        null,
                        Map.of("checkpoint_id", targetCheckpointId, "tasks", taskCount));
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
            Optional<LoadedCheckpoint> loaded =
                    checkpointer.loadCheckpoint(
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
}
