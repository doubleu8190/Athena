package com.athena.knowledge.service;

import com.athena.graph.checkpoint.Checkpointer;
import com.athena.graph.checkpoint.entity.CheckpointWriteEntity;
import com.athena.graph.checkpoint.enums.CheckpointStatus;
import com.athena.graph.checkpoint.model.InterruptCommitRequest;
import com.athena.graph.checkpoint.model.LoadedCheckpoint;
import com.athena.graph.checkpoint.model.SuperstepCommitRequest;
import com.athena.graph.checkpoint.model.TaskWriteRecord;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.middleware.NodeStepMetricRecord;

import org.springframework.lang.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 内存态检查点存储，仅用于单次内联图执行，禁止作为单例或跨请求复用。
 */
final class InMemoryCheckpointer implements Checkpointer {

    private static final int MAX_CHECKPOINTS = 256;
    private static final int MAX_WRITES_PER_CHECKPOINT = 1024;

    private final Map<CheckpointKey, LoadedCheckpoint> checkpoints = new ConcurrentHashMap<>();
    private final Map<ThreadNsKey, String> latestByThreadNs = new ConcurrentHashMap<>();
    private final Map<CheckpointKey, List<CheckpointWriteEntity>> writesByCheckpoint =
            new ConcurrentHashMap<>();
    private final List<NodeStepMetricRecord> committedStepMetrics = new CopyOnWriteArrayList<>();

    @Override
    public void appendWrites(@Nullable List<TaskWriteRecord> records) {
        if (records == null || records.isEmpty()) {
            return;
        }
        for (TaskWriteRecord record : records) {
            CheckpointWriteEntity entity = new CheckpointWriteEntity();
            entity.setThreadId(record.threadId());
            entity.setCheckpointNs(record.checkpointNs());
            entity.setCheckpointId(record.targetCheckpointId());
            entity.setRunId(record.runId());
            entity.setSuperstep(record.superstep());
            entity.setTaskId(record.taskId());
            entity.setWriteIdx(record.writeIdx());
            entity.setWriteKind(record.writeKind());
            entity.setChannelName(record.channelName());
            entity.setValue(record.value());
            entity.setTaskPath(record.taskPath());
            CheckpointKey key =
                    new CheckpointKey(
                            record.threadId(), record.checkpointNs(), record.targetCheckpointId());
            List<CheckpointWriteEntity> bucket =
                    writesByCheckpoint.computeIfAbsent(
                            key, ignored -> new CopyOnWriteArrayList<>());
            if (bucket.size() >= MAX_WRITES_PER_CHECKPOINT) {
                throw new IllegalStateException(
                        "in_memory_checkpointer_writes_limit_exceeded limit="
                                + MAX_WRITES_PER_CHECKPOINT);
            }
            bucket.add(entity);
        }
    }

    @Override
    public void commitSuperstep(CompiledGraph graph, SuperstepCommitRequest request) {
        LoadedCheckpoint checkpoint =
                new LoadedCheckpoint(
                        request.threadId(),
                        request.checkpointNs(),
                        request.checkpointId(),
                        request.parentCheckpointId(),
                        request.graphVersionId(),
                        null,
                        request.superstep(),
                        CheckpointStatus.COMMITTED,
                        new LinkedHashMap<>(request.channelValues()),
                        new LinkedHashMap<>(request.channelVersions()),
                        new LinkedHashMap<>(request.versionsSeen()),
                        request.nextFrontier(),
                        request.metadata() == null
                                ? Map.of()
                                : new LinkedHashMap<>(request.metadata()));
        CheckpointKey key =
                new CheckpointKey(
                        request.threadId(), request.checkpointNs(), request.checkpointId());
        if (!checkpoints.containsKey(key) && checkpoints.size() >= MAX_CHECKPOINTS) {
            throw new IllegalStateException(
                    "in_memory_checkpointer_checkpoint_limit_exceeded limit=" + MAX_CHECKPOINTS);
        }
        checkpoints.put(key, checkpoint);
        latestByThreadNs.put(
                new ThreadNsKey(request.threadId(), request.checkpointNs()),
                request.checkpointId());
        if (request.stepMetrics() != null && !request.stepMetrics().isEmpty()) {
            committedStepMetrics.addAll(request.stepMetrics());
        }
    }

    @Override
    public void commitInterrupt(CompiledGraph graph, InterruptCommitRequest request) {
        if (request.stepMetrics() != null && !request.stepMetrics().isEmpty()) {
            committedStepMetrics.addAll(request.stepMetrics());
        }
    }

    List<NodeStepMetricRecord> committedStepMetrics() {
        return List.copyOf(committedStepMetrics);
    }

    @Override
    public Optional<LoadedCheckpoint> loadCheckpoint(
            CompiledGraph graph,
            @Nullable String threadId,
            @Nullable String checkpointNs,
            @Nullable String checkpointId) {
        if (threadId == null || checkpointNs == null || checkpointId == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(
                checkpoints.get(new CheckpointKey(threadId, checkpointNs, checkpointId)));
    }

    @Override
    public Optional<LoadedCheckpoint> loadLatestCheckpoint(
            CompiledGraph graph, @Nullable String threadId, @Nullable String checkpointNs) {
        if (threadId == null || checkpointNs == null) {
            return Optional.empty();
        }
        String checkpointId = latestByThreadNs.get(new ThreadNsKey(threadId, checkpointNs));
        if (checkpointId == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(
                checkpoints.get(new CheckpointKey(threadId, checkpointNs, checkpointId)));
    }

    @Override
    public List<CheckpointWriteEntity> loadWrites(
            @Nullable String threadId,
            @Nullable String checkpointNs,
            @Nullable String targetCheckpointId) {
        if (threadId == null || checkpointNs == null || targetCheckpointId == null) {
            return List.of();
        }
        List<CheckpointWriteEntity> found =
                writesByCheckpoint.get(
                        new CheckpointKey(threadId, checkpointNs, targetCheckpointId));
        return found == null ? List.of() : new ArrayList<>(found);
    }

    @Override
    public List<CheckpointWriteEntity> loadWritesByRunAndSuperstep(
            String runId, String checkpointNs, int superstep) {
        return List.of();
    }

    private record CheckpointKey(String threadId, String checkpointNs, String checkpointId) {}

    private record ThreadNsKey(String threadId, String checkpointNs) {}
}
