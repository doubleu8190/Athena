package com.athena.graph.checkpoint;

import com.athena.graph.checkpoint.entity.CheckpointWriteEntity;
import com.athena.graph.checkpoint.model.InterruptCommitRequest;
import com.athena.graph.checkpoint.model.LoadedCheckpoint;
import com.athena.graph.checkpoint.model.SuperstepCommitRequest;
import com.athena.graph.checkpoint.model.TaskWriteRecord;
import com.athena.graph.core.CompiledGraph;
import java.util.List;
import java.util.Optional;

public interface Checkpointer {

    void appendWrites(List<TaskWriteRecord> writes);

    void commitSuperstep(CompiledGraph graph, SuperstepCommitRequest request);

    void commitInterrupt(CompiledGraph graph, InterruptCommitRequest request);

    Optional<LoadedCheckpoint> loadCheckpoint(
            CompiledGraph graph, String threadId, String checkpointNs, String checkpointId);

    Optional<LoadedCheckpoint> loadLatestCheckpoint(
            CompiledGraph graph, String threadId, String checkpointNs);

    List<CheckpointWriteEntity> loadWrites(
            String threadId, String checkpointNs, String targetCheckpointId);

    List<CheckpointWriteEntity> loadWritesByRunAndSuperstep(
            String runId, String checkpointNs, int superstep);
}
