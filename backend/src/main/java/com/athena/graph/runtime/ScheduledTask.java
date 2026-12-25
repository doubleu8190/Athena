package com.athena.graph.runtime;

import java.util.Map;

public record ScheduledTask(
        String taskId,
        String nodeId,
        int taskOrdinal,
        Map<String, Object> inputPayload,
        String taskPath) {
}
