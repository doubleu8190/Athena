package com.athena.graph.scheduler;

import com.athena.graph.core.CompiledGraph;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

@Component
public class GraphRegistry {

    private final ConcurrentHashMap<String, CompiledGraph> graphs = new ConcurrentHashMap<>();

    public void register(CompiledGraph graph) {
        graphs.put(graph.graphVersionId(), graph);
    }

    public Optional<CompiledGraph> find(String graphVersionId) {
        return Optional.ofNullable(graphs.get(graphVersionId));
    }

    public CompiledGraph require(String graphVersionId) {
        CompiledGraph graph = graphs.get(graphVersionId);
        if (graph == null) {
            throw new IllegalStateException("No CompiledGraph registered for version " + graphVersionId);
        }
        return graph;
    }
}
