package com.athena.run.scheduler;

import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.runtime.GraphStreamSink;
import com.athena.common.store.StoreAccessContext;
import java.util.Collections;
import java.util.LinkedHashMap;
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
            Map<Class<?>, Object> nodeExtensions) {

        public ResolvedExecution {
            streamSink = streamSink == null ? GraphStreamSink.NOOP : streamSink;
            rootPolicy = rootPolicy == null ? CapabilityPolicy.defaults() : rootPolicy;
            nodeExtensions = nodeExtensions == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(nodeExtensions));
        }

        public ResolvedExecution(
                CompiledGraph graph,
                GraphStreamSink streamSink,
                CapabilityPolicy rootPolicy,
                StoreAccessContext storeAccessContext,
                String sessionId,
                boolean suppressRealtime) {
            this(graph, streamSink, rootPolicy, storeAccessContext, sessionId, suppressRealtime, Map.of());
        }
    }

    ResolvedExecution resolve(GraphRunEntity run, Map<String, Object> runtimeOptions);
}
