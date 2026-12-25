package com.athena.graph.runtime;

import com.athena.graph.checkpoint.Checkpointer;
import com.athena.graph.core.CompiledGraph;

public interface PregelRunner {

    RunExecutionResult execute(
            CompiledGraph graph,
            RunTrigger trigger,
            Checkpointer checkpointer);

    RunExecutionResult executeInNamespace(
            CompiledGraph graph,
            String checkpointNs,
            RunTrigger trigger,
            Checkpointer checkpointer);
}
