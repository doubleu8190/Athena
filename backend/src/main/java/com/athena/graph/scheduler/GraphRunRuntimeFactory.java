package com.athena.graph.scheduler;

import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.nodes.NodeExecutionServices;
import com.athena.graph.runtime.GraphStreamSink;
import com.athena.common.store.StoreAccessContext;
import java.util.Map;

@FunctionalInterface
public interface GraphRunRuntimeFactory {

    record ResolvedExecution(
            CompiledGraph graph,
            GraphStreamSink streamSink,
            CapabilityPolicy rootPolicy,
            StoreAccessContext storeAccessContext,
            String sessionId,
            boolean suppressRealtime,
            NodeExecutionServices nodeServices) {

        public ResolvedExecution {
            streamSink = streamSink == null ? GraphStreamSink.NOOP : streamSink;
            rootPolicy = rootPolicy == null ? CapabilityPolicy.defaults() : rootPolicy;
        }

        public ResolvedExecution(
                CompiledGraph graph,
                GraphStreamSink streamSink,
                CapabilityPolicy rootPolicy,
                StoreAccessContext storeAccessContext,
                String sessionId,
                boolean suppressRealtime) {
            this(graph, streamSink, rootPolicy, storeAccessContext, sessionId, suppressRealtime, null);
        }
    }

    ResolvedExecution resolve(GraphRunEntity run, Map<String, Object> runtimeOptions);
}
