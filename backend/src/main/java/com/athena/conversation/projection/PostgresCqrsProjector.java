package com.athena.conversation.projection;

import com.athena.graph.checkpoint.mapper.ThreadBranchMapper;
import com.athena.graph.checkpoint.model.InterruptCommitRequest;
import com.athena.graph.checkpoint.model.SuperstepCommitRequest;
import com.athena.graph.projection.ConversationMessageViewMapper;
import com.athena.graph.projection.CqrsProjectionHook;
import com.athena.graph.projection.RunStepMetricMapper;
import com.athena.graph.projection.StepMetricProjector;
import com.athena.graph.projection.ToolAuditProjector;
import com.athena.graph.projection.ToolCallAuditMapper;
import com.athena.graph.runtime.ExecutionIdentity;

public class PostgresCqrsProjector implements CqrsProjectionHook {

    private final StepMetricProjector stepMetricProjector;
    private final ToolAuditProjector toolAuditProjector;
    private final ConversationMessageProjector conversationMessageProjector;

    public PostgresCqrsProjector(
            ConversationMessageViewMapper messageViewMapper,
            ToolCallAuditMapper toolCallAuditMapper,
            RunStepMetricMapper runStepMetricMapper,
            ThreadBranchMapper threadBranchMapper) {
        this.stepMetricProjector = new StepMetricProjector(runStepMetricMapper);
        this.toolAuditProjector = new ToolAuditProjector(toolCallAuditMapper);
        this.conversationMessageProjector =
                new ConversationMessageProjector(messageViewMapper, threadBranchMapper);
    }

    @Override
    public void projectSuperstep(ExecutionIdentity identity, SuperstepCommitRequest request) {
        stepMetricProjector.onSuperstepCommitted(identity, request);
        toolAuditProjector.onSuperstepCommitted(identity, request);
        conversationMessageProjector.onSuperstepCommitted(identity, request);
    }

    @Override
    public void projectInterrupt(ExecutionIdentity identity, InterruptCommitRequest request) {
        stepMetricProjector.onInterruptCommitted(identity, request);
        toolAuditProjector.onInterruptCommitted(identity, request);
        conversationMessageProjector.onInterruptCommitted(identity, request);
    }
}
