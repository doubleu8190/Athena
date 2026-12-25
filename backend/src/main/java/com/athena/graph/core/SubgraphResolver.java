package com.athena.graph.core;

@FunctionalInterface
public interface SubgraphResolver {

    ResolvedSubgraph resolve(NodeStateView parentState, NodeContext context);
}
