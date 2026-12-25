package com.athena.graph.checkpoint.model;

import com.athena.graph.core.InterruptSpec;

public record BubbledInterrupt(
                String checkpointNs,
                String checkpointId,
                String taskId,
                InterruptSpec spec) {
}
