package com.athena.graph.runtime;

import com.athena.graph.checkpoint.model.BubbledInterrupt;
import com.athena.graph.core.Command;
import com.athena.graph.core.Send;
import java.util.List;
import java.util.Map;

public record TaskExecutionOutput(
        ScheduledTask task,
        boolean completed,
        Map<String, Object> channelWrites,
        List<Send> sends,
        List<String> gotos,
        List<BubbledInterrupt> interrupts,
        Command parentCommand,
        boolean fromCache) {
}
