package com.athena.graph.runtime;

import com.athena.config.JacksonConfig;
import com.athena.graph.checkpoint.entity.CheckpointWriteEntity;
import com.athena.graph.checkpoint.enums.CheckpointWriteKind;
import com.athena.graph.checkpoint.model.BubbledInterrupt;
import com.athena.graph.checkpoint.model.TaskWriteRecord;
import com.athena.graph.core.Channel;
import com.athena.graph.core.Command;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.GraphConstants;
import com.athena.graph.core.GraphScope;
import com.athena.graph.core.InterruptSpec;
import com.athena.graph.core.InterruptType;
import com.athena.graph.core.JacksonJsonStateCodec;
import com.athena.graph.core.Send;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class TaskWriteCodec {

    private static final ObjectMapper MAPPER = JacksonConfig.sharedJsonMapper();

    private TaskWriteCodec() {}

    static List<TaskWriteRecord> toRecords(
            String threadId,
            String checkpointNs,
            String targetCheckpointId,
            String runId,
            int superstep,
            TaskExecutionOutput output) {
        List<TaskWriteRecord> records = new ArrayList<>();
        int idx = 0;
        String taskId = output.task().taskId();
        String taskPath = output.task().taskPath();

        for (Map.Entry<String, Object> entry : output.channelWrites().entrySet()) {
            records.add(
                    newWrite(
                            threadId,
                            checkpointNs,
                            targetCheckpointId,
                            runId,
                            superstep,
                            taskId,
                            idx++,
                            CheckpointWriteKind.CHANNEL_WRITE,
                            entry.getKey(),
                            wrapData(entry.getValue()),
                            taskPath));
        }
        for (Send send : output.sends()) {
            Map<String, Object> wrapped = new LinkedHashMap<>();
            wrapped.put("target_node", send.targetNode());
            wrapped.put("payload", send.payload());
            records.add(
                    newWrite(
                            threadId,
                            checkpointNs,
                            targetCheckpointId,
                            runId,
                            superstep,
                            taskId,
                            idx++,
                            CheckpointWriteKind.SEND,
                            GraphConstants.SEND_CHANNEL,
                            wrapped,
                            taskPath));
        }
        for (String target : output.gotos()) {
            records.add(
                    newWrite(
                            threadId,
                            checkpointNs,
                            targetCheckpointId,
                            runId,
                            superstep,
                            taskId,
                            idx++,
                            CheckpointWriteKind.GOTO,
                            GraphConstants.GOTO_CHANNEL,
                            Map.of("target", target),
                            taskPath));
        }
        if (output.parentCommand() != null) {
            records.add(
                    newWrite(
                            threadId,
                            checkpointNs,
                            targetCheckpointId,
                            runId,
                            superstep,
                            taskId,
                            idx++,
                            CheckpointWriteKind.PARENT_COMMAND,
                            GraphConstants.PARENT_COMMAND_CHANNEL,
                            encodeParentCommand(output.parentCommand()),
                            taskPath));
        }
        for (BubbledInterrupt interrupt : output.interrupts()) {
            records.add(
                    newWrite(
                            threadId,
                            checkpointNs,
                            targetCheckpointId,
                            runId,
                            superstep,
                            taskId,
                            idx++,
                            CheckpointWriteKind.INTERRUPT,
                            GraphConstants.INTERRUPT_CHANNEL,
                            encodeInterrupt(interrupt),
                            taskPath));
        }
        if (output.completed()) {
            records.add(
                    newWrite(
                            threadId,
                            checkpointNs,
                            targetCheckpointId,
                            runId,
                            superstep,
                            taskId,
                            idx,
                            CheckpointWriteKind.TASK_COMPLETED,
                            GraphConstants.TASK_COMPLETED_CHANNEL,
                            Map.of("completed", true),
                            taskPath));
        }
        return records;
    }

    private static TaskWriteRecord newWrite(
            String threadId,
            String checkpointNs,
            String targetCheckpointId,
            String runId,
            int superstep,
            String taskId,
            int writeIdx,
            CheckpointWriteKind kind,
            String channelName,
            Map<String, Object> value,
            String taskPath) {
        return new TaskWriteRecord(
                threadId,
                checkpointNs,
                targetCheckpointId,
                runId,
                superstep,
                taskId,
                writeIdx,
                kind,
                channelName,
                value,
                taskPath);
    }

    private static Map<String, Object> wrapData(Object data) {
        Map<String, Object> wrapped = new LinkedHashMap<>();
        wrapped.put("data", data);
        return wrapped;
    }

    private static Map<String, Object> encodeParentCommand(Command cmd) {
        Map<String, Object> wrapped = new LinkedHashMap<>();
        wrapped.put("goto_target", cmd.gotoTarget());
        wrapped.put("update", cmd.update());
        wrapped.put("scope", cmd.scope().name());
        return wrapped;
    }

    private static Map<String, Object> encodeInterrupt(BubbledInterrupt interrupt) {
        Map<String, Object> wrapped = new LinkedHashMap<>();
        wrapped.put("checkpoint_ns", interrupt.checkpointNs());
        wrapped.put("checkpoint_id", interrupt.checkpointId());
        wrapped.put("task_id", interrupt.taskId());
        wrapped.put("interrupt_id", interrupt.spec().interruptId());
        wrapped.put("type", interrupt.spec().type().value());
        wrapped.put("payload", interrupt.spec().payload());
        wrapped.put("editable_schema", interrupt.spec().editableSchema());
        return wrapped;
    }

    static Map<String, TaskExecutionOutput> reconstructCompleted(
            CompiledGraph graph,
            List<ScheduledTask> plannedTasks,
            List<CheckpointWriteEntity> writeRows) {
        Map<String, ScheduledTask> taskById = new LinkedHashMap<>();
        for (ScheduledTask task : plannedTasks) {
            taskById.put(task.taskId(), task);
        }

        Map<String, List<CheckpointWriteEntity>> rowsByTask = new LinkedHashMap<>();
        for (CheckpointWriteEntity row : writeRows) {
            if (taskById.containsKey(row.getTaskId())) {
                rowsByTask.computeIfAbsent(row.getTaskId(), ignored -> new ArrayList<>()).add(row);
            }
        }

        Map<String, TaskExecutionOutput> cached = new LinkedHashMap<>();
        for (Map.Entry<String, List<CheckpointWriteEntity>> entry : rowsByTask.entrySet()) {
            List<CheckpointWriteEntity> rows = entry.getValue();
            boolean hasCompleted =
                    rows.stream()
                            .anyMatch(r -> r.getWriteKind() == CheckpointWriteKind.TASK_COMPLETED);
            boolean hasInterrupt =
                    rows.stream().anyMatch(r -> r.getWriteKind() == CheckpointWriteKind.INTERRUPT);
            if (!hasCompleted || hasInterrupt) {
                continue;
            }
            cached.put(entry.getKey(), decodeRows(graph, taskById.get(entry.getKey()), rows));
        }
        return cached;
    }

    @SuppressWarnings("unchecked")
    private static TaskExecutionOutput decodeRows(
            CompiledGraph graph, ScheduledTask task, List<CheckpointWriteEntity> rows) {
        Map<String, Object> channelWrites = new LinkedHashMap<>();
        List<Send> sends = new ArrayList<>();
        List<String> gotos = new ArrayList<>();
        List<BubbledInterrupt> interrupts = new ArrayList<>();
        Command parentCommand = null;

        for (CheckpointWriteEntity row : rows) {
            Map<String, Object> value = row.getValue() == null ? Map.of() : row.getValue();
            switch (row.getWriteKind()) {
                case CHANNEL_WRITE -> {
                    Object raw = value.get("data");
                    Channel<?, ?> channel = graph.channels().get(row.getChannelName());
                    Object converted = convertChannelValue(channel, raw);
                    channelWrites.put(row.getChannelName(), converted);
                }
                case SEND -> {
                    String target = String.valueOf(value.get("target_node"));
                    Map<String, Object> payload = asMap(value.get("payload"));
                    sends.add(new Send(target, payload));
                }
                case GOTO -> gotos.add(String.valueOf(value.get("target")));
                case PARENT_COMMAND ->
                        parentCommand =
                                new Command(
                                        asMap(value.get("update")),
                                        (String) value.get("goto_target"),
                                        GraphScope.valueOf(String.valueOf(value.get("scope"))));
                case INTERRUPT -> interrupts.add(decodeInterrupt(value));
                case TASK_COMPLETED -> {}
            }
        }
        return new TaskExecutionOutput(
                task, true, channelWrites, sends, gotos, interrupts, parentCommand, true);
    }

    private static Object convertChannelValue(Channel<?, ?> channel, Object raw) {
        if (channel == null || raw == null) {
            return raw;
        }
        if (channel.codecId() != null
                && channel.codecId().startsWith(JacksonJsonStateCodec.LIST_CODEC_PREFIX)) {
            return convertListElementValue(channel.codecId(), raw);
        }
        Class<?> targetType =
                channel.deltaType() != null ? channel.deltaType() : channel.stateType();
        if (targetType.isInstance(raw)) {
            return raw;
        }
        if (List.class.isAssignableFrom(targetType)) {
            return raw;
        }
        return MAPPER.convertValue(raw, targetType);
    }

    private static Object convertListElementValue(String codecId, Object raw) {
        String elementClassName =
                codecId.substring(JacksonJsonStateCodec.LIST_CODEC_PREFIX.length());
        try {
            Class<?> elementClass = Class.forName(elementClassName);
            if (raw instanceof List<?> list) {
                List<Object> converted = new ArrayList<>(list.size());
                for (Object item : list) {
                    converted.add(item == null ? null : MAPPER.convertValue(item, elementClass));
                }
                return List.copyOf(converted);
            }
            return MAPPER.convertValue(raw, elementClass);
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException(
                    "Cannot resolve list element class: " + elementClassName, e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object raw) {
        if (raw instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        return Map.of();
    }

    private static BubbledInterrupt decodeInterrupt(Map<String, Object> value) {
        InterruptSpec spec =
                new InterruptSpec(
                        String.valueOf(value.get("interrupt_id")),
                        InterruptType.fromValue(String.valueOf(value.get("type"))),
                        asMap(value.get("payload")),
                        asMap(value.get("editable_schema")));
        return new BubbledInterrupt(
                String.valueOf(value.get("checkpoint_ns")),
                String.valueOf(value.get("checkpoint_id")),
                String.valueOf(value.get("task_id")),
                spec);
    }
}
