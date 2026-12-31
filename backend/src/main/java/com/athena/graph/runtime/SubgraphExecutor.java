package com.athena.graph.runtime;

import com.athena.common.policy.ApprovalOverrideRule;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.common.policy.ToolPolicy;
import com.athena.graph.checkpoint.Checkpointer;
import com.athena.graph.checkpoint.model.BubbledInterrupt;
import com.athena.graph.core.Command;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.DynamicSubgraphNodeDefinition;
import com.athena.graph.core.GraphScope;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.core.NodeTaskAddress;
import com.athena.graph.core.ResolvedSubgraph;
import com.athena.graph.core.SubgraphNodeDefinition;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;

final class SubgraphExecutor {

    private SubgraphExecutor() {}

    static TaskExecutionOutput execute(
            PregelRunner runner,
            CompiledGraph parentGraph,
            SubgraphNodeDefinition node,
            ScheduledTask task,
            String parentNs,
            NodeStateView parentState,
            RunTrigger parentTrigger,
            Checkpointer checkpointer,
            ExecutionRuntimeContext ctx) {
        String childNs = DeterministicIds.childNamespace(parentNs, node.id(), task.taskId());
        Map<String, Object> mappedInput = node.inputMapper().apply(parentState);
        CapabilityPolicy childPolicy =
                ctx.security()
                        .rootPolicy()
                        .intersect(parentGraph.defaultPolicy())
                        .intersect(node.policy());

        return ExecutionRuntimeScope.supplyWith(
                ctx.withRootPolicy(childPolicy),
                () ->
                        runChildGraph(
                                new RuntimeDeps(runner, checkpointer),
                                new ParentContext(task, parentState, parentTrigger),
                                new ChildTarget(
                                        node.compiledSubgraph(),
                                        childNs,
                                        mappedInput,
                                        node.outputMapper())));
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
            ExecutionRuntimeContext ctx) {
        String childNs = DeterministicIds.childNamespace(parentNs, node.id(), task.taskId());
        CapabilityPolicy effectivePolicy =
                ctx.security()
                        .rootPolicy()
                        .intersect(parentGraph.defaultPolicy())
                        .intersect(node.policy());

        Map<String, Object> resumePayloads =
                parentTrigger instanceof RunTrigger.ResumeInterruptTrigger resume
                        ? resume.resumePayloads()
                        : Map.of();
        NodeTaskAddress taskAddress =
                new NodeTaskAddress(
                        ctx.identity().threadId(),
                        ctx.identity().runId(),
                        parentNs,
                        targetCheckpointId,
                        task.taskId(),
                        superstep);
        NodeContext resolverCtx =
                NodeContext.fromRuntime(ctx, taskAddress, resumePayloads, effectivePolicy);

        ResolvedSubgraph resolved = node.resolver().resolve(parentState, resolverCtx);
        if (resolved == null || resolved.graph() == null) {
            Map<String, Object> fallbackOutput =
                    node.outputMapper()
                            .apply(parentState, Map.of("error_code", "subagent_not_found"));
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

        CapabilityPolicy childPolicy = mergeChildPolicy(effectivePolicy, resolved);
        long startedAt = System.currentTimeMillis();
        ctx.observability()
                .streamSink()
                .emit(
                        StreamMode.TRACE,
                        "subgraph_entered",
                        parentNs,
                        superstep,
                        node.id(),
                        Map.of(
                                "child_checkpoint_ns",
                                childNs,
                                "child_graph_version_id",
                                resolved.graph().graphVersionId(),
                                "status",
                                "RUNNING"));
        TaskExecutionOutput output =
                executeResolvedSubgraph(
                        new RuntimeDeps(runner, checkpointer),
                        new ParentContext(task, parentState, parentTrigger),
                        new ChildTarget(
                                resolved.graph(), childNs, resolved.input(), node.outputMapper()),
                        ctx,
                        childPolicy,
                        resolved.nodeExtensions());
        long durationMs = Math.max(0L, System.currentTimeMillis() - startedAt);
        ctx.observability()
                .streamSink()
                .emit(
                        StreamMode.TRACE,
                        "subgraph_exited",
                        parentNs,
                        superstep,
                        node.id(),
                        Map.of(
                                "child_checkpoint_ns",
                                childNs,
                                "child_graph_version_id",
                                resolved.graph().graphVersionId(),
                                "status",
                                output.interrupts().isEmpty() ? "COMPLETED" : "INTERRUPTED",
                                "duration_ms",
                                durationMs));
        return output;
    }

    private static TaskExecutionOutput executeResolvedSubgraph(
            RuntimeDeps runtime,
            ParentContext parent,
            ChildTarget target,
            ExecutionRuntimeContext ctx,
            CapabilityPolicy childPolicy,
            Map<Class<?>, Object> childExtensions) {
        ExecutionRuntimeContext childCtx = ctx.withRootPolicy(childPolicy);
        if (childExtensions != null && !childExtensions.isEmpty()) {
            Map<Class<?>, Object> merged = new LinkedHashMap<>(childCtx.nodeExtensions());
            merged.putAll(childExtensions);
            childCtx = childCtx.withNodeExtensions(merged);
        }
        return ExecutionRuntimeScope.supplyWith(
                childCtx, () -> runChildGraph(runtime, parent, target));
    }

    private static TaskExecutionOutput runChildGraph(
            RuntimeDeps runtime, ParentContext parent, ChildTarget target) {
        RunTrigger childTrigger =
                buildChildTrigger(target.namespace(), parent.trigger(), target.input());
        RunExecutionResult childResult =
                runtime.runner()
                        .executeInNamespace(
                                target.graph(),
                                target.namespace(),
                                childTrigger,
                                runtime.checkpointer());

        if (childResult.parentCommand() != null) {
            Command parentCmd = childResult.parentCommand();
            if (parentCmd.scope() == GraphScope.PARENT) {
                return new TaskExecutionOutput(
                        parent.task(),
                        true,
                        parentCmd.update(),
                        List.of(),
                        parentCmd.gotoTarget() == null
                                ? List.of()
                                : List.of(parentCmd.gotoTarget()),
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

    private static CapabilityPolicy mergeChildPolicy(
            CapabilityPolicy parentPolicy, ResolvedSubgraph resolved) {
        if (!resolved.independentToolAllowlist()) {
            return parentPolicy.intersect(resolved.policy());
        }
        CapabilityPolicy child = resolved.policy();
        ToolPolicy parentTools = parentPolicy.toolPolicy();
        ToolPolicy childTools = child.toolPolicy();
        Set<String> deniedTools = new LinkedHashSet<>(parentTools.deniedTools());
        deniedTools.addAll(childTools.deniedTools());
        List<ApprovalOverrideRule> overrides = new ArrayList<>(parentTools.approvalOverrides());
        overrides.addAll(childTools.approvalOverrides());
        // 动态子代理携带独立工具白名单时，仅继承父级预算、模型、数据边界、禁用项与审批约束。
        return new CapabilityPolicy(
                parentPolicy.budget().intersect(child.budget()),
                new ToolPolicy(
                        childTools.allowedTools(),
                        deniedTools,
                        parentTools.allowApprovalTools() && childTools.allowApprovalTools(),
                        overrides),
                parentPolicy.modelPolicy().intersect(child.modelPolicy()),
                parentPolicy.dataBoundary().intersect(child.dataBoundary()));
    }

    private record RuntimeDeps(PregelRunner runner, Checkpointer checkpointer) {}

    private record ParentContext(ScheduledTask task, NodeStateView state, RunTrigger trigger) {}

    private record ChildTarget(
            CompiledGraph graph,
            String namespace,
            Map<String, Object> input,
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
