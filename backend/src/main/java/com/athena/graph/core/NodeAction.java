package com.athena.graph.core;

@FunctionalInterface
public interface NodeAction {
    NodeOutcome execute(NodeStateView state, NodeContext context);
}
