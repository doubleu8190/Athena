package com.athena.graph.core;

import java.util.List;
import java.util.function.Function;

@FunctionalInterface
public interface EdgeRouter {

    List<String> route(NodeStateView state);

    static EdgeRouter single(Function<NodeStateView, String> targetFunction) {
        return state -> {
            String target = targetFunction.apply(state);
            if (target == null || target.isBlank()) {
                return List.of();
            }
            return List.of(target);
        };
    }
}
