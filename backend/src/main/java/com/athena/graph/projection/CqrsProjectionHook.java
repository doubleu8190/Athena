package com.athena.graph.projection;

import com.athena.graph.checkpoint.model.InterruptCommitRequest;
import com.athena.graph.checkpoint.model.SuperstepCommitRequest;
import com.athena.graph.runtime.ExecutionRuntimeContext;

public interface CqrsProjectionHook {

    CqrsProjectionHook NOOP = new CqrsProjectionHook() {
        @Override
        public void projectSuperstep(ExecutionRuntimeContext ctx, SuperstepCommitRequest request) {
        }

        @Override
        public void projectInterrupt(ExecutionRuntimeContext ctx, InterruptCommitRequest request) {
        }
    };

    void projectSuperstep(ExecutionRuntimeContext ctx, SuperstepCommitRequest request);

    void projectInterrupt(ExecutionRuntimeContext ctx, InterruptCommitRequest request);
}
