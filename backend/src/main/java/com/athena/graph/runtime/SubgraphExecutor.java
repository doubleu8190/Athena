package com.athena.graph.runtime;

import com.athena.graph.checkpoint.Checkpointer;
import com.athena.graph.checkpoint.model.BubbledInterrupt;
import com.athena.graph.core.Command;
import com.athena.graph.core.GraphScope;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.core.SubgraphNodeDefinition;
import java.util.List;
import java.util.Map;

final class SubgraphExecutor {

    private SubgraphExecutor() {
    }

    static TaskExecutionOutput execute(
            PregelRunner runner,
            SubgraphNodeDefinition node,
            ScheduledTask task,
            String parentNs,
            NodeStateView parentState,
            RunTrigger parentTrigger,
            Checkpointer checkpointer) {
        String childNs = DeterministicIds.childNamespace(parentNs, node.id(), task.taskId());
        Map<String, Object> mappedInput = node.inputMapper().apply(parentState);
        RunTrigger childTrigger = buildChildTrigger(childNs, parentTrigger, mappedInput);

        RunExecutionResult childResult =
                runner.executeInNamespace(node.compiledSubgraph(), childNs, childTrigger, checkpointer);

        if (childResult.parentCommand() != null) {
            Command parentCmd = childResult.parentCommand();
            if (parentCmd.scope() == GraphScope.PARENT) {
                return new TaskExecutionOutput(
                        task,
                        true,
                        parentCmd.update(),
                        List.of(),
                        parentCmd.gotoTarget() == null ? List.of() : List.of(parentCmd.gotoTarget()),
                        List.of(),
                        null,
                        false);
            }
        }

        if (!childResult.interrupts().isEmpty()) {
            List<BubbledInterrupt> bubbled = childResult.interrupts();
            return new TaskExecutionOutput(
                    task, false, Map.of(), List.of(), List.of(), bubbled, null, false);
        }

        Map<String, Object> mappedOutput =
                node.outputMapper().apply(parentState, childResult.finalState());
        return new TaskExecutionOutput(
                task,
                true,
                mappedOutput == null ? Map.of() : mappedOutput,
                List.of(),
                List.of(),
                List.of(),
                null,
                false);
    }

    private static RunTrigger buildChildTrigger(
            String childNs, RunTrigger parentTrigger, Map<String, Object> mappedInput) {
        if (parentTrigger instanceof RunTrigger.ResumeInterruptTrigger resume) {
            boolean hasChildInterrupt =
                    resume.interruptNamespaces().values().stream()
                            .anyMatch(ns -> childNs.equals(ns) || ns.startsWith(childNs + "|"));
            if (hasChildInterrupt) {
                return new RunTrigger.ResumeInterruptTrigger(
                        resume.threadId(),
                        resume.branchId(),
                        null,
                        resume.resumePayloads(),
                        resume.interruptNamespaces());
            }
        }
        return new RunTrigger.InitialInputTrigger(
                parentTrigger.threadId(),
                parentTrigger.branchId(),
                null,
                mappedInput == null ? Map.of() : mappedInput);
    }
}
