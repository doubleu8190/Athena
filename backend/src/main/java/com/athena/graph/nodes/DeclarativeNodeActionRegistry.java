package com.athena.graph.nodes;

import com.athena.graph.core.NodeAction;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.declarative.CelExpressionEngine;
import com.athena.graph.declarative.DeclarativeGraphCompiler.DeclarativeNodeActionFactory;
import com.athena.graph.declarative.GraphSpecModels.NodeSpec;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
public class DeclarativeNodeActionRegistry implements DeclarativeNodeActionFactory {

    @Override
    public NodeAction create(NodeSpec spec, CelExpressionEngine celEngine) {
        return switch (spec.type()) {
            case "llm_node" -> LlmNodeExecutor.create(spec);
            case "tool_router_node" -> ToolRouterNodeExecutor.create(spec);
            case "tool_exec_node" -> ToolExecNodeExecutor.create(spec);
            case "human_task_node" -> HumanTaskNodeExecutor.create(spec, celEngine);
            case "context_compact_node" -> ContextCompactNodeExecutor.create(spec);
            case "store_io_node" -> StoreIoNodeExecutor.create(spec, celEngine);
            case "branch_router_node" -> BranchRouterNodeExecutor.create(spec, celEngine);
            case "sandbox_script_node" -> SandboxScriptNodeExecutor.create(spec);
            default -> (state, ctx) -> new StateUpdate(Map.of());
        };
    }
}
