package com.athena.graph.runtime;

import com.athena.graph.checkpoint.Checkpointer;
import com.athena.graph.checkpoint.model.BubbledInterrupt;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.graph.core.Command;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.DynamicSubgraphNodeDefinition;
import com.athena.graph.core.GraphScope;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.core.ResolvedSubgraph;
import com.athena.graph.core.SubgraphNodeDefinition;
import com.athena.common.store.GraphStore;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

final class SubgraphExecutor {

    private SubgraphExecutor() {
    }

    static TaskExecutionOutput execute(
            PregelRunner runner,
            CompiledGraph parentGraph,
            SubgraphNodeDefinition node,
            ScheduledTask task,
            String parentNs,
            NodeStateView parentState,
            RunTrigger parentTrigger,
            Checkpointer checkpointer,
            GraphStore store,
            CapabilityPolicy inheritedPolicy) {
        String childNs = DeterministicIds.childNamespace(parentNs, node.id(), task.taskId());
        Map<String, Object> mappedInput = node.inputMapper().apply(parentState);
        CapabilityPolicy basePolicy = inheritedPolicy == null ? CapabilityPolicy.defaults() : inheritedPolicy;
        CapabilityPolicy childPolicy = basePolicy
                .intersect(parentGraph.defaultPolicy())
                .intersect(node.policy());

        return runChildGraph(
                new RuntimeDeps(runner, checkpointer, store),
                new ParentContext(task, parentState, parentTrigger),
                new ChildTarget(node.compiledSubgraph(), childNs, mappedInput, childPolicy, node.outputMapper()));
    }

    static TaskExecutionOutput executeDynamic(
            PregelRunner runner,
            CompiledGraph parentGraph,
            DynamicSubgraphNodeDefinition node,
            ScheduledTask task,
            String parentNs,
            String targetCheckpointId,
            int superstep,
            NodeStateView parentState,
            RunTrigger parentTrigger,
            Checkpointer checkpointer,
            GraphStore store,
            CapabilityPolicy inheritedPolicy,
            ExecutionRuntimeContext ctx) {
        String childNs = DeterministicIds.childNamespace(parentNs, node.id(), task.taskId());
        CapabilityPolicy basePolicy = inheritedPolicy == null ? CapabilityPolicy.defaults() : inheritedPolicy;
        CapabilityPolicy effectivePolicy = basePolicy
                .intersect(parentGraph.defaultPolicy())
                .intersect(node.policy());

        Map<String, Object> resumePayloads =
                parentTrigger instanceof RunTrigger.ResumeInterruptTrigger resume
                        ? resume.resumePayloads()
                        : Map.of();
        NodeContext resolverCtx = new NodeContext(
                ctx.threadId(),
                ctx.runId(),
                parentNs,
                targetCheckpointId,
                task.taskId(),
                superstep,
                resumePayloads,
                () -> ctx.cancellationToken().isCancelled(),
                effectivePolicy,
                store,
                ctx.storeAccessContext(),
                ctx.artifactStore(),
                ctx.telemetryCollector(),
                ctx.streamSink(),
                ctx.nodeExtensions());

        ResolvedSubgraph resolved = node.resolver().resolve(parentState, resolverCtx);
        if (resolved == null || resolved.graph() == null) {
            Map<String, Object> fallbackOutput =
                    node.outputMapper().apply(parentState, Map.of("error_code", "subagent_not_found"));
            return new TaskExecutionOutput(
                    task,
                    true,
                    fallbackOutput == null ? Map.of() : fallbackOutput,
                    List.of(),
                    List.of(),
                    List.of(),
                    null,
                    false);
        }

        CapabilityPolicy childPolicy = effectivePolicy.intersect(resolved.policy());
        long startedAt = System.currentTimeMillis();
        ctx.streamSink().emit(
                StreamMode.TRACE,
                "subgraph_entered",
                parentNs,
                superstep,
                node.id(),
                Map.of(
                        "child_checkpoint_ns", childNs,
                        "child_graph_version_id", resolved.graph().graphVersionId(),
                        "status", "RUNNING"));
        TaskExecutionOutput output = executeResolvedSubgraph(
                new RuntimeDeps(runner, checkpointer, store),
                new ParentContext(task, parentState, parentTrigger),
                new ChildTarget(resolved.graph(), childNs, resolved.input(), childPolicy, node.outputMapper()),
                ctx,
                resolved.nodeExtensions());
        long durationMs = Math.max(0L, System.currentTimeMillis() - startedAt);
        ctx.streamSink().emit(
                StreamMode.TRACE,
                "subgraph_exited",
                parentNs,
                superstep,
                node.id(),
                Map.of(
                        "child_checkpoint_ns", childNs,
                        "child_graph_version_id", resolved.graph().graphVersionId(),
                        "status", output.interrupts().isEmpty() ? "COMPLETED" : "INTERRUPTED",
                        "duration_ms", durationMs));
        return output;
    }

    private static TaskExecutionOutput executeResolvedSubgraph(
            RuntimeDeps runtime,
            ParentContext parent,
            ChildTarget target,
            ExecutionRuntimeContext ctx,
            Map<Class<?>, Object> childExtensions) {
        if (childExtensions == null || childExtensions.isEmpty()) {
            return runChildGraph(runtime, parent, target);
        }
        Map<Class<?>, Object> merged = new LinkedHashMap<>(ctx.nodeExtensions());
        merged.putAll(childExtensions);
        return ExecutionRuntimeScope.supplyWith(
                ctx.withNodeExtensions(merged),
                () -> runChildGraph(runtime, parent, target));
    }

    private static TaskExecutionOutput runChildGraph(
            RuntimeDeps runtime, ParentContext parent, ChildTarget target) {
        RunTrigger childTrigger = buildChildTrigger(target.namespace(), parent.trigger(), target.input());
        RunExecutionResult childResult =
                runtime.runner().executeInNamespace(
                        target.graph(),
                        target.namespace(),
                        childTrigger,
                        runtime.checkpointer(),
                        runtime.store(),
                        target.policy());

        if (childResult.parentCommand() != null) {
            Command parentCmd = childResult.parentCommand();
            if (parentCmd.scope() == GraphScope.PARENT) {
                return new TaskExecutionOutput(
                        parent.task(),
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
                    parent.task(), false, Map.of(), List.of(), List.of(), bubbled, null, false);
        }

        Map<String, Object> mappedOutput =
                target.outputMapper().apply(parent.state(), childResult.finalState());
        return new TaskExecutionOutput(
                parent.task(),
                true,
                mappedOutput == null ? Map.of() : mappedOutput,
                List.of(),
                List.of(),
                List.of(),
                null,
                false);
    }

    private record RuntimeDeps(PregelRunner runner, Checkpointer checkpointer, GraphStore store) {}

    private record ParentContext(ScheduledTask task, NodeStateView state, RunTrigger trigger) {}

    private record ChildTarget(
            CompiledGraph graph,
            String namespace,
            Map<String, Object> input,
            CapabilityPolicy policy,
            BiFunction<NodeStateView, Map<String, Object>, Map<String, Object>> outputMapper) {}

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
