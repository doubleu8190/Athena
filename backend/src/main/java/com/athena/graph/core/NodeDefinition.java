package com.athena.graph.core;

import java.util.Set;

public sealed interface NodeDefinition
        permits ActionNodeDefinition, SubgraphNodeDefinition {

    String id();

    Set<String> triggers();

    CapabilityPolicy policy();
}
