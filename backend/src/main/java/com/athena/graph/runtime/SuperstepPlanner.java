package com.athena.graph.runtime;

import com.athena.config.JacksonConfig;
import com.athena.graph.checkpoint.enums.CheckpointStatus;
import com.athena.graph.checkpoint.model.LoadedCheckpoint;
import com.athena.graph.checkpoint.model.NextFrontier;
import com.athena.graph.core.BarrierChannel;
import com.athena.graph.core.BarrierState;
import com.athena.graph.core.Channel;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.GraphConstants;
import com.athena.graph.core.NodeDefinition;
import com.athena.graph.core.Send;
import com.fasterxml.jackson.core.JsonProcessingException;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public final class SuperstepPlanner {

    private SuperstepPlanner() {}

    /**
     * 超步任务规划上下文。
     *
     * @param graph 已编译图定义
     * @param threadId 所属线程标识
     * @param checkpointNs 检查点命名空间
     * @param superstep 当前或目标超步序号
     */
    public record PlanContext(
            CompiledGraph graph, String threadId, String checkpointNs, int superstep) {}

    public static List<ScheduledTask> planEntry(PlanContext context, Map<String, Object> input) {
        Objects.requireNonNull(context, "context must not be null");
        String entryNode = context.graph().entryNode();
        String taskId =
                DeterministicIds.taskId(
                        context.threadId(), context.checkpointNs(), context.superstep(), entryNode, 0);
        Map<String, Object> effectiveInput = input == null ? Map.of() : input;
        return List.of(new ScheduledTask(taskId, entryNode, 0, effectiveInput, entryNode));
    }

    public static List<ScheduledTask> planContinuation(
            PlanContext context, LoadedCheckpoint parent) {
        Objects.requireNonNull(context, "context must not be null");
        Objects.requireNonNull(parent, "parent must not be null");
        if (parent.status() == CheckpointStatus.INTERRUPTED) {
            return planFromFrontier(context, parent.nextFrontier(), Map.of());
        }

        List<ScheduledTask> tasks = new ArrayList<>();
        NextFrontier frontier =
                parent.nextFrontier() == null ? NextFrontier.empty() : parent.nextFrontier();
        tasks.addAll(
                planFromFrontier(context, frontier, findTriggeredNodes(context.graph(), parent)));
        return tasks;
    }

    private static List<ScheduledTask> planFromFrontier(
            PlanContext context,
            NextFrontier frontier,
            Map<String, Map<String, Object>> triggeredNodePayloads) {
        CompiledGraph graph = context.graph();
        NextFrontier effective = frontier == null ? NextFrontier.empty() : frontier;
        List<PendingItem> items = new ArrayList<>();
        Set<String> regularNodes = new LinkedHashSet<>();

        for (String target : effective.gotos()) {
            if (isRunnableNode(graph, target) && regularNodes.add(target)) {
                Map<String, Object> payload =
                        effective.pendingInputPayloads().getOrDefault(target, Map.of());
                items.add(new PendingItem(target, payload, ""));
            }
        }
        for (String nodeId : triggeredNodePayloads.keySet()) {
            if (isRunnableNode(graph, nodeId) && regularNodes.add(nodeId)) {
                Map<String, Object> payload = triggeredNodePayloads.getOrDefault(nodeId, Map.of());
                items.add(new PendingItem(nodeId, payload, ""));
            }
        }
        for (Send send : effective.sends()) {
            if (isRunnableNode(graph, send.targetNode())) {
                items.add(
                        new PendingItem(
                                send.targetNode(),
                                send.payload(),
                                canonicalPayloadKey(send.payload())));
            }
        }

        items.sort(Comparator.comparing(PendingItem::nodeId).thenComparing(PendingItem::sortKey));

        List<ScheduledTask> result = new ArrayList<>(items.size());
        for (int ordinal = 0; ordinal < items.size(); ordinal++) {
            PendingItem item = items.get(ordinal);
            String taskId =
                    DeterministicIds.taskId(
                            context.threadId(),
                            context.checkpointNs(),
                            context.superstep(),
                            item.nodeId(),
                            ordinal);
            result.add(
                    new ScheduledTask(
                            taskId, item.nodeId(), ordinal, item.payload(), item.nodeId()));
        }
        return result;
    }

    private static Map<String, Map<String, Object>> findTriggeredNodes(
            CompiledGraph graph, LoadedCheckpoint parent) {
        Map<String, Map<String, Object>> triggered = new java.util.LinkedHashMap<>();
        Map<String, Long> versions =
                parent.channelVersions() == null ? Map.of() : parent.channelVersions();
        Map<String, Map<String, Long>> seenByNode =
                parent.versionsSeen() == null ? Map.of() : parent.versionsSeen();
        Map<String, Object> ephemeral =
                parent.nextFrontier() == null ? Map.of() : parent.nextFrontier().ephemeralValues();

        for (NodeDefinition node : graph.nodes().values()) {
            if (node.triggers().isEmpty()) {
                continue;
            }
            if (shouldTriggerNode(
                    graph, node, versions, seenByNode, ephemeral, parent.channelValues())) {
                triggered.put(node.id(), Map.of());
            }
        }
        return triggered;
    }

    private static boolean shouldTriggerNode(
            CompiledGraph graph,
            NodeDefinition node,
            Map<String, Long> versions,
            Map<String, Map<String, Long>> seenByNode,
            Map<String, Object> ephemeralValues,
            Map<String, Object> channelValues) {
        Map<String, Long> seen = seenByNode.getOrDefault(node.id(), Map.of());
        for (String channelName : node.triggers()) {
            Channel<?, ?> channel = graph.channels().get(channelName);
            if (channel == null) {
                continue;
            }
            long currentVersion = versions.getOrDefault(channelName, 0L);
            long lastSeen = seen.getOrDefault(channelName, 0L);
            if (channel instanceof BarrierChannel) {
                Object state = channelValues.get(channelName);
                boolean ready = state instanceof BarrierState barrier && barrier.ready();
                if (ready && currentVersion > lastSeen) {
                    return true;
                }
                continue;
            }
            if (channel.isEphemeral() && ephemeralValues.containsKey(channelName)) {
                return true;
            }
            if (currentVersion > lastSeen) {
                return true;
            }
        }
        return false;
    }

    private static boolean isRunnableNode(CompiledGraph graph, String target) {
        return target != null
                && !target.isBlank()
                && !GraphConstants.END.equals(target)
                && graph.nodes().containsKey(target);
    }

    private static String canonicalPayloadKey(Map<String, Object> payload) {
        try {
            return JacksonConfig.sharedJsonMapper()
                    .writeValueAsString(payload == null ? Map.of() : payload);
        } catch (JsonProcessingException e) {
            return String.valueOf(payload);
        }
    }

    private record PendingItem(String nodeId, Map<String, Object> payload, String sortKey) {}
}
