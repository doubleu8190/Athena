package com.athena.graph.scheduler;

import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.core.CapabilityPolicy;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.runtime.GraphStreamSink;
import com.athena.graph.store.StoreAccessContext;
import java.util.Map;

@FunctionalInterface
public interface GraphRunRuntimeFactory {

    record ResolvedExecution(
            CompiledGraph graph,
            GraphStreamSink streamSink,
            CapabilityPolicy rootPolicy,
            StoreAccessContext storeAccessContext,
            String sessionId,
            boolean suppressRealtime) {

        public ResolvedExecution {
            streamSink = streamSink == null ? GraphStreamSink.NOOP : streamSink;
            rootPolicy = rootPolicy == null ? CapabilityPolicy.defaults() : rootPolicy;
        }
    }

    ResolvedExecution resolve(GraphRunEntity run, Map<String, Object> runtimeOptions);
}
