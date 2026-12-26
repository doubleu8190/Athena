package com.athena.graph.middleware;

import com.athena.graph.core.ActionNodeDefinition;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeStateView;

public record NodeInvocation(
                CompiledGraph graph,
                ActionNodeDefinition node,
                CapabilityPolicy effectivePolicy,
                NodeStateView state,
                NodeContext context) {
}
