package com.athena.graph.nodes;

import com.athena.graph.core.NodeAction;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.declarative.CelExpressionEngine;
import com.athena.graph.declarative.DeclarativeGraphCompiler.DeclarativeNodeActionFactory;
import com.athena.graph.declarative.DeclarativeNodeHandlerProvider;
import com.athena.graph.declarative.GraphSpecModels.NodeSpec;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class DeclarativeNodeActionRegistry implements DeclarativeNodeActionFactory {

    private final Map<String, DeclarativeNodeHandlerProvider> providers;

    @Autowired
    public DeclarativeNodeActionRegistry(List<DeclarativeNodeHandlerProvider> providerList) {
        Map<String, DeclarativeNodeHandlerProvider> map = new LinkedHashMap<>();
        if (providerList != null) {
            for (DeclarativeNodeHandlerProvider provider : providerList) {
                if (provider != null && provider.nodeType() != null && !provider.nodeType().isBlank()) {
                    map.put(provider.nodeType(), provider);
                }
            }
        }
        this.providers = Map.copyOf(map);
    }

    @Override
    public NodeAction create(NodeSpec spec, CelExpressionEngine celEngine) {
        DeclarativeNodeHandlerProvider provider = providers.get(spec.type());
        if (provider != null) {
            return provider.create(spec, celEngine);
        }
        return switch (spec.type()) {
            case "tool_router_node" -> ToolRouterNodeExecutor.create(spec);
            case "human_task_node" -> HumanTaskNodeExecutor.create(spec, celEngine);
            case "store_io_node" -> StoreIoNodeExecutor.create(spec, celEngine);
            case "branch_router_node" -> BranchRouterNodeExecutor.create(spec, celEngine);
            default -> (state, ctx) -> new StateUpdate(Map.of());
        };
    }
}
