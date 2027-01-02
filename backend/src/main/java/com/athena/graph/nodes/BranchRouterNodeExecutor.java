package com.athena.graph.nodes;

import com.athena.graph.core.Command;
import com.athena.graph.core.GraphCancelledException;
import com.athena.graph.core.GraphShutdownException;
import com.athena.graph.core.GraphScope;
import com.athena.graph.core.NodeAction;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeOutcome;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.declarative.CelExpressionEngine;
import com.athena.graph.declarative.GraphSpecModels.NodeSpec;
import com.athena.graph.runtime.StreamMode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class BranchRouterNodeExecutor {

    private static final Logger log = LoggerFactory.getLogger(BranchRouterNodeExecutor.class);

    private BranchRouterNodeExecutor() {
    }

    public static NodeAction create(NodeSpec spec, CelExpressionEngine celEngine) {
        Map<String, Object> cfg = spec.config() == null ? Map.of() : spec.config();
        String defaultTarget = cfg.get("default_target") instanceof String s && !s.isBlank()
                ? s.trim()
                : "__END__";
        List<?> rawCases = cfg.get("cases") instanceof List<?> list ? list : List.of();
        return (state, ctx) -> execute(spec.id(), rawCases, defaultTarget, state, ctx, celEngine);
    }

    private static NodeOutcome execute(
            String nodeId,
            List<?> rawCases,
            String defaultTarget,
            NodeStateView state,
            NodeContext ctx,
            CelExpressionEngine celEngine) {
        Map<String, Object> stateSnapshot = state.snapshot();
        Map<String, Object> input = state.inputPayload();
        Map<String, Object> meta = buildMeta(ctx);

        for (int i = 0; i < rawCases.size(); i++) {
            if (!(rawCases.get(i) instanceof Map<?, ?> item)) {
                continue;
            }
            String expr = item.get("expr") instanceof String s ? s.trim() : "";
            String target = item.get("target") instanceof String s ? s.trim() : "";
            String caseId = item.get("id") instanceof String s ? s : "case_" + i;
            if (expr.isEmpty() || target.isEmpty()) {
                continue;
            }
            boolean matched;
            try {
                matched = celEngine.evalBoolean(expr, stateSnapshot, input, meta);
            } catch (GraphCancelledException | GraphShutdownException e) {
                throw e;
            } catch (RuntimeException e) {
                log.warn(
                        "branch_router_case_eval_failed run_id={} node_id={} case_id={} err_type={}",
                        ctx.runId(),
                        nodeId,
                        caseId,
                        e.getClass().getSimpleName(),
                        e);
                continue;
            }
            if (matched) {
                emitRouteTrace(ctx, nodeId, caseId, expr, target);
                return new Command(Map.of(), target, GraphScope.CURRENT);
            }
        }
        emitRouteTrace(ctx, nodeId, "default", "", defaultTarget);
        return new Command(Map.of(), defaultTarget, GraphScope.CURRENT);
    }

    private static Map<String, Object> buildMeta(NodeContext ctx) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("thread_id", ctx.threadId() == null ? "" : ctx.threadId());
        meta.put("run_id", ctx.runId() == null ? "" : ctx.runId());
        meta.put("superstep", ctx.superstep());
        meta.put("checkpoint_ns", ctx.checkpointNs() == null ? "" : ctx.checkpointNs());
        return meta;
    }

    private static void emitRouteTrace(
            NodeContext ctx, String nodeId, String caseId, String expr, String target) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("matched_case_id", caseId);
        payload.put("expr", expr);
        payload.put("target_node", target);
        ctx.streamSink().emit(
                StreamMode.TRACE,
                "route_evaluated",
                ctx.checkpointNs(),
                ctx.superstep(),
                nodeId,
                payload);
    }
}
