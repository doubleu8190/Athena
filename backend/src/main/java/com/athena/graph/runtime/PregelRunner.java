package com.athena.graph.runtime;

import com.athena.graph.checkpoint.Checkpointer;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.graph.core.CompiledGraph;
import com.athena.common.store.GraphStore;

public interface PregelRunner {

    RunExecutionResult execute(
            CompiledGraph graph,
            RunTrigger trigger,
            Checkpointer checkpointer);

    default RunExecutionResult execute(
            CompiledGraph graph,
            RunTrigger trigger,
            Checkpointer checkpointer,
            GraphStore store) {
        return executeInNamespace(graph, "", trigger, checkpointer, store, null);
    }

    RunExecutionResult executeInNamespace(
            CompiledGraph graph,
            String checkpointNs,
            RunTrigger trigger,
            Checkpointer checkpointer);

    default RunExecutionResult executeInNamespace(
            CompiledGraph graph,
            String checkpointNs,
            RunTrigger trigger,
            Checkpointer checkpointer,
            GraphStore store,
            CapabilityPolicy inheritedPolicy) {
        return executeInNamespace(graph, checkpointNs, trigger, checkpointer);
    }
}
