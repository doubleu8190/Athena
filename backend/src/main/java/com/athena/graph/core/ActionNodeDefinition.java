package com.athena.graph.core;

import com.athena.common.policy.CapabilityPolicy;

import java.util.Objects;
import java.util.Set;

public record ActionNodeDefinition(
        String id, NodeAction action, Set<String> triggers, CapabilityPolicy policy)
        implements NodeDefinition {

    public ActionNodeDefinition {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(action, "action");
        triggers = triggers == null ? Set.of() : Set.copyOf(triggers);
        policy = policy == null ? CapabilityPolicy.defaults() : policy;
    }
}
