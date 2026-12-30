package com.athena.graph.runtime;

import com.athena.graph.checkpoint.model.BubbledInterrupt;
import com.athena.graph.checkpoint.model.NextFrontier;
import com.athena.graph.core.Channel;
import com.athena.graph.core.Command;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.ConditionalEdge;
import com.athena.graph.core.DefaultNodeStateView;
import com.athena.graph.core.EdgeDefinition;
import com.athena.graph.core.GraphConstants;
import com.athena.graph.core.NodeDefinition;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.core.Send;
import com.athena.graph.core.StaticEdge;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class ChannelReducerEngine {

    private ChannelReducerEngine() {}

    public record ReductionResult(
            Map<String, Object> channelValues,
            Set<String> changedChannels,
            Map<String, Long> channelVersions,
            Map<String, Map<String, Long>> versionsSeen,
            NextFrontier nextFrontier,
            List<BubbledInterrupt> interrupts,
            Command parentCommand) {}

    public record PartialWriteReduction(
            Map<String, Object> channelValues,
            Set<String> changedChannels,
            Map<String, Long> channelVersions,
            Map<String, Object> ephemeralValues) {}

    public static PartialWriteReduction reduceInterruptPartialWrites(
            CompiledGraph graph,
            Map<String, Object> currentValues,
            Map<String, Long> currentVersions,
            List<TaskExecutionOutput> outputs) {
        List<TaskExecutionOutput> sorted =
                outputs.stream()
                        .filter(o ->
                                !o.completed()
                                        && !o.interrupts().isEmpty()
                                        && !o.channelWrites().isEmpty())
                        .sorted(Comparator.comparingInt(o -> o.task().taskOrdinal()))
                        .toList();
        if (sorted.isEmpty()) {
            return new PartialWriteReduction(
                    new LinkedHashMap<>(currentValues),
                    Set.of(),
                    new LinkedHashMap<>(currentVersions),
                    Map.of());
        }
        Map<String, List<Object>> deltasByChannel = new LinkedHashMap<>();
        for (TaskExecutionOutput output : sorted) {
            for (Map.Entry<String, Object> write : output.channelWrites().entrySet()) {
                deltasByChannel
                        .computeIfAbsent(write.getKey(), ignored -> new ArrayList<>())
                        .add(write.getValue());
            }
        }
        Map<String, Object> nextValues = new LinkedHashMap<>(currentValues);
        Map<String, Long> nextVersions = new LinkedHashMap<>(currentVersions);
        Set<String> changedChannels = new LinkedHashSet<>();
        Map<String, Object> ephemeralValues = new LinkedHashMap<>();
        applyChannelDeltas(
                graph, deltasByChannel, nextValues, nextVersions, changedChannels, ephemeralValues);
        return new PartialWriteReduction(
                nextValues, changedChannels, nextVersions, ephemeralValues);
    }

    public static ReductionResult reduce(
            CompiledGraph graph,
            Map<String, Object> currentValues,
            Map<String, Long> currentVersions,
            Map<String, Map<String, Long>> currentSeen,
            List<TaskExecutionOutput> outputs) {
        List<TaskExecutionOutput> sorted =
                outputs.stream()
                        .sorted(Comparator.comparingInt(o -> o.task().taskOrdinal()))
                        .toList();

        Map<String, List<Object>> deltasByChannel = new LinkedHashMap<>();
        List<Send> nextSends = new ArrayList<>();
        Set<String> nextGotos = new LinkedHashSet<>();
        List<BubbledInterrupt> allInterrupts = new ArrayList<>();
        Command parentCommand = null;

        for (TaskExecutionOutput output : sorted) {
            for (Map.Entry<String, Object> write : output.channelWrites().entrySet()) {
                deltasByChannel
                        .computeIfAbsent(write.getKey(), ignored -> new ArrayList<>())
                        .add(write.getValue());
            }
            nextSends.addAll(output.sends());
            nextGotos.addAll(output.gotos());
            allInterrupts.addAll(output.interrupts());
            if (output.parentCommand() != null && parentCommand == null) {
                parentCommand = output.parentCommand();
            }
        }

        Map<String, Object> nextValues = new LinkedHashMap<>(currentValues);
        Map<String, Long> nextVersions = new LinkedHashMap<>(currentVersions);
        Set<String> changedChannels = new LinkedHashSet<>();
        Map<String, Object> ephemeralValues = new LinkedHashMap<>();

        applyChannelDeltas(
                graph, deltasByChannel, nextValues, nextVersions, changedChannels, ephemeralValues);

        Map<String, Map<String, Long>> nextSeen =
                updateVersionsSeen(graph, currentSeen, currentVersions, sorted);

        if (allInterrupts.isEmpty() && parentCommand == null) {
            collectNextTargetsFromOutputs(graph, nextValues, nextVersions, sorted, nextGotos);
        }

        NextFrontier nextFrontier =
                new NextFrontier(nextSends, List.copyOf(nextGotos), ephemeralValues, Map.of());
        return new ReductionResult(
                nextValues,
                changedChannels,
                nextVersions,
                nextSeen,
                nextFrontier,
                allInterrupts,
                parentCommand);
    }

    @SuppressWarnings("unchecked")
    private static void applyChannelDeltas(
            CompiledGraph graph,
            Map<String, List<Object>> deltasByChannel,
            Map<String, Object> nextValues,
            Map<String, Long> nextVersions,
            Set<String> changedChannels,
            Map<String, Object> ephemeralValues) {
        for (Channel<?, ?> rawChannel : graph.channels().values()) {
            Channel<Object, Object> channel = (Channel<Object, Object>) rawChannel;
            String name = channel.name();
            List<Object> deltas = deltasByChannel.get(name);
            if (deltas == null || deltas.isEmpty()) {
                if (channel.isEphemeral()) {
                    nextValues.remove(name);
                }
                continue;
            }
            Object updated = channel.apply(nextValues.get(name), deltas);
            nextValues.put(name, updated);
            if (!channel.isEphemeral()) {
                nextVersions.put(name, nextVersions.getOrDefault(name, 0L) + 1L);
                changedChannels.add(name);
            } else if (updated != null) {
                ephemeralValues.put(name, updated);
            }
        }
    }

    private static void collectNextTargetsFromOutputs(
            CompiledGraph graph,
            Map<String, Object> nextValues,
            Map<String, Long> nextVersions,
            List<TaskExecutionOutput> sorted,
            Set<String> nextGotos) {
        NodeStateView stateView = new DefaultNodeStateView(nextValues, nextVersions, Map.of());
        for (TaskExecutionOutput output : sorted) {
            if (output.completed() && output.gotos().isEmpty() && output.sends().isEmpty()) {
                collectOutgoingTargets(graph, output.task().nodeId(), stateView, nextGotos);
            }
        }
    }

    private static Map<String, Map<String, Long>> updateVersionsSeen(
            CompiledGraph graph,
            Map<String, Map<String, Long>> currentSeen,
            Map<String, Long> previousVersions,
            List<TaskExecutionOutput> sortedOutputs) {
        Map<String, Map<String, Long>> nextSeen = new LinkedHashMap<>();
        if (currentSeen != null) {
            for (Map.Entry<String, Map<String, Long>> entry : currentSeen.entrySet()) {
                nextSeen.put(entry.getKey(), new LinkedHashMap<>(entry.getValue()));
            }
        }
        for (TaskExecutionOutput output : sortedOutputs) {
            if (!output.completed()) {
                continue;
            }
            String nodeId = output.task().nodeId();
            NodeDefinition def = graph.nodes().get(nodeId);
            if (def == null) {
                continue;
            }
            Map<String, Long> nodeSeen =
                    nextSeen.computeIfAbsent(nodeId, ignored -> new LinkedHashMap<>());
            for (String channelName : def.triggers()) {
                nodeSeen.put(channelName, previousVersions.getOrDefault(channelName, 0L));
            }
        }
        return nextSeen;
    }

    private static void collectOutgoingTargets(
            CompiledGraph graph, String fromNode, NodeStateView stateView, Set<String> targets) {
        for (EdgeDefinition edge : graph.outgoingEdges(fromNode)) {
            if (edge instanceof StaticEdge staticEdge) {
                addIfRunnable(staticEdge.to(), targets);
            } else if (edge instanceof ConditionalEdge conditionalEdge) {
                List<String> routed = conditionalEdge.router().route(stateView);
                if (routed != null) {
                    routed.forEach(target -> addIfRunnable(target, targets));
                }
            }
        }
    }

    private static void addIfRunnable(String target, Set<String> targets) {
        if (target != null && !target.isBlank() && !GraphConstants.END.equals(target)) {
            targets.add(target);
        }
    }
}
