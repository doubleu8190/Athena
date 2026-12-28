package com.athena.graph.runtime;

import java.util.Map;

public sealed interface RunTrigger {

    String threadId();

    String branchId();

    String startCheckpointId();

    record InitialInputTrigger(
            String threadId,
            String branchId,
            String startCheckpointId,
            Map<String, Object> input)
            implements RunTrigger {
    }

    record ResumeInterruptTrigger(
            String threadId,
            String branchId,
            String startCheckpointId,
            Map<String, Object> resumePayloads,
            Map<String, String> interruptNamespaces)
            implements RunTrigger {
    }

    record ForkReplayTrigger(
            String threadId,
            String branchId,
            String startCheckpointId,
            Map<String, Object> statePatch,
            String checkpointNs)
            implements RunTrigger {

        public ForkReplayTrigger {
            checkpointNs = checkpointNs == null ? "" : checkpointNs;
        }

        public ForkReplayTrigger(
                String threadId,
                String branchId,
                String startCheckpointId,
                Map<String, Object> statePatch) {
            this(threadId, branchId, startCheckpointId, statePatch, "");
        }
    }
}
