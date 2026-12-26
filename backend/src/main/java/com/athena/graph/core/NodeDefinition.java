package com.athena.graph.core;

import com.athena.common.policy.CapabilityPolicy;

import java.util.Set;

public sealed interface NodeDefinition
        permits ActionNodeDefinition, SubgraphNodeDefinition, DynamicSubgraphNodeDefinition {

    String id();

    Set<String> triggers();

    CapabilityPolicy policy();
}
