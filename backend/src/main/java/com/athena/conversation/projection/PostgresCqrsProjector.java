package com.athena.conversation.projection;

import com.athena.graph.projection.ConversationMessageViewMapper;
import com.athena.graph.projection.CqrsProjectionHook;
import com.athena.graph.projection.RunStepMetricMapper;
import com.athena.graph.projection.StepMetricProjector;
import com.athena.graph.projection.ToolAuditProjector;
import com.athena.graph.projection.ToolCallAuditMapper;

import com.athena.graph.checkpoint.mapper.ThreadBranchMapper;
import com.athena.graph.checkpoint.model.InterruptCommitRequest;
import com.athena.graph.checkpoint.model.SuperstepCommitRequest;
import com.athena.graph.runtime.ExecutionRuntimeContext;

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
    public void projectSuperstep(ExecutionRuntimeContext ctx, SuperstepCommitRequest request) {
        stepMetricProjector.onSuperstepCommitted(ctx, request);
        toolAuditProjector.onSuperstepCommitted(ctx, request);
        conversationMessageProjector.onSuperstepCommitted(ctx, request);
    }

    @Override
    public void projectInterrupt(ExecutionRuntimeContext ctx, InterruptCommitRequest request) {
        stepMetricProjector.onInterruptCommitted(ctx, request);
        toolAuditProjector.onInterruptCommitted(ctx, request);
        conversationMessageProjector.onInterruptCommitted(ctx, request);
    }
}
