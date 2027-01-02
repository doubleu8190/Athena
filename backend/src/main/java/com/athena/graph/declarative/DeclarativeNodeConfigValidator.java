package com.athena.graph.declarative;

import com.athena.graph.declarative.GraphReferenceLookup.SubgraphRefInfo;
import com.athena.graph.declarative.GraphSpecModels.GraphDiagnostic;
import com.athena.graph.declarative.GraphSpecModels.GraphSpec;
import com.athena.graph.declarative.GraphSpecModels.NodeSpec;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

final class DeclarativeNodeConfigValidator {

    private final CelExpressionEngine celEngine;

    DeclarativeNodeConfigValidator(CelExpressionEngine celEngine) {
        this.celEngine = celEngine;
    }

    void validateNodeConfigsAndExpressions(
            GraphSpec spec,
            Map<String, NodeSpec> nodeMap,
            GraphReferenceLookup lookup,
            boolean strictPublishMode,
            List<GraphDiagnostic> diagnostics) {
        ValidationMode mode = strictPublishMode ? ValidationMode.STRICT_PUBLISH : ValidationMode.DRAFT;
        ValidationContext context = new ValidationContext(spec, lookup, mode, diagnostics);
        Set<String> channels = spec.channels() == null ? Set.of() : spec.channels().keySet();
        for (int i = 0; i < spec.nodes().size(); i++) {
            NodeSpec node = spec.nodes().get(i);
            String basePtr = "/nodes/" + i + "/config";
            Map<String, Object> cfg = node.config() == null ? Map.of() : node.config();
            validateChannelRef(node.id(), cfg, "output_channel", channels, basePtr, diagnostics);
            validateChannelRef(node.id(), cfg, "input_channel", channels, basePtr, diagnostics);
            validateNodeTypeSpecific(node, cfg, basePtr, context);
        }
    }

    private void validateNodeTypeSpecific(
            NodeSpec node,
            Map<String, Object> cfg,
            String basePtr,
            ValidationContext context) {
        switch (node.type()) {
            case "branch_router_node" -> validateBranchRouter(node, cfg, basePtr, context.diagnostics());
            case "subgraph_node" -> validateSubgraphNode(node, cfg, basePtr, context);
            case "human_task_node" -> validateHumanTaskNode(node, cfg, basePtr, context.lookup(), context.diagnostics());
            case "llm_node" -> validateLlmNode(node, cfg, basePtr, context.lookup(), context.diagnostics());
            case "store_io_node" -> validateStoreIoNode(node, cfg, basePtr, context.diagnostics());
            case "sandbox_script_node" -> validateSandboxNode(node, cfg, basePtr, context.diagnostics());
            case RagNodeContract.NODE_TYPE_KNOWLEDGE_RETRIEVE -> validateKnowledgeRetrieveNode(node, cfg, basePtr, context.spec(), context.diagnostics());
            case RagNodeContract.NODE_TYPE_KNOWLEDGE_RERANK -> validateKnowledgeRerankNode(node, cfg, basePtr, context.spec(), context.diagnostics());
            default -> {
            }
        }
    }

    private void validateBranchRouter(
            NodeSpec node, Map<String, Object> cfg, String basePtr, List<GraphDiagnostic> diagnostics) {
        String defaultTarget = DeclarativeGraphValidator.stringVal(cfg.get("default_target"));
        if (defaultTarget.isEmpty()) {
            diagnostics.add(GraphDiagnostic.error(
                    "ROUTER_DEFAULT_TARGET_REQUIRED",
                    "branch_router_node 必须声明 default_target",
                    node.id(),
                    null,
                    basePtr + "/default_target",
                    "default_target"));
        }
        if (!(cfg.get("cases") instanceof List<?> cases)) {
            return;
        }
        for (int idx = 0; idx < cases.size(); idx++) {
            if (!(cases.get(idx) instanceof Map<?, ?> item)) {
                continue;
            }
            String expr = DeclarativeGraphValidator.stringVal(item.get("expr"));
            var res = celEngine.validateBoolean(expr);
            if (!res.valid()) {
                diagnostics.add(GraphDiagnostic.error(
                        "CEL_BOOL_INVALID",
                        "路由条件表达式无效: " + res.errorMessage(),
                        node.id(),
                        null,
                        basePtr + "/cases/" + idx + "/expr",
                        "cases[" + idx + "].expr"));
            }
        }
    }

    private void validateSubgraphNode(
            NodeSpec node,
            Map<String, Object> cfg,
            String basePtr,
            ValidationContext context) {
        GraphSpec rootSpec = context.spec();
        GraphReferenceLookup lookup = context.lookup();
        List<GraphDiagnostic> diagnostics = context.diagnostics();
        String fanOutExpr = DeclarativeGraphValidator.stringVal(cfg.get("fan_out_expr"));
        if (!fanOutExpr.isEmpty()) {
            var res = celEngine.validateList(fanOutExpr);
            if (!res.valid()) {
                diagnostics.add(GraphDiagnostic.error(
                        "CEL_LIST_INVALID",
                        "fan_out_expr 必须返回 list: " + res.errorMessage(),
                        node.id(),
                        null,
                        basePtr + "/fan_out_expr",
                        "fan_out_expr"));
            }
        }
        validateCelMapping(
                node.id(), cfg.get("input_mapping"), basePtr + "/input_mapping", "input_mapping", diagnostics);
        validateCelMapping(
                node.id(), cfg.get("output_mapping"), basePtr + "/output_mapping", "output_mapping", diagnostics);
        String versionId = DeclarativeGraphValidator.stringVal(cfg.get("graph_version_id"));
        String slug = DeclarativeGraphValidator.stringVal(cfg.get("graph_slug"));
        if (versionId.isEmpty() && slug.isEmpty()) {
            diagnostics.add(GraphDiagnostic.error(
                    "SUBGRAPH_REF_REQUIRED",
                    "subgraph_node 必须指定 graph_slug 或 graph_version_id",
                    node.id(),
                    null,
                    basePtr,
                    "graph_slug"));
            return;
        }
        Optional<SubgraphRefInfo> ref = !versionId.isEmpty()
                ? lookup.findSubgraphByVersionId(versionId)
                : lookup.findLatestPublishedSubgraphBySlug(slug);
        if (ref.isEmpty()) {
            String target = versionId.isEmpty() ? slug : versionId;
            boolean strict = context.mode() == ValidationMode.STRICT_PUBLISH;
            diagnostics.add(strict
                    ? GraphDiagnostic.error("SUBGRAPH_NOT_PUBLISHED", "引用的子图不存在或未发布: " + target,
                            node.id(), null, basePtr, "graph_slug")
                    : GraphDiagnostic.warning("SUBGRAPH_NOT_PUBLISHED", "引用的子图尚未发布: " + target,
                            node.id(), null, basePtr, "graph_slug"));
            return;
        }
        Set<String> visiting = new HashSet<>();
        if (rootSpec.slug() != null) {
            visiting.add(rootSpec.slug());
        }
        if (detectSubgraphCycle(ref.get().spec(), lookup, visiting)) {
            diagnostics.add(GraphDiagnostic.error(
                    "SUBGRAPH_CYCLE_DETECTED",
                    "检测到子图循环引用: " + (slug.isEmpty() ? versionId : slug),
                    node.id(),
                    null,
                    basePtr,
                    "graph_slug"));
        }
    }

    private boolean detectSubgraphCycle(
            GraphSpec subSpec, GraphReferenceLookup lookup, Set<String> visiting) {
        if (subSpec == null || subSpec.slug() == null) {
            return false;
        }
        if (!visiting.add(subSpec.slug())) {
            return true;
        }
        try {
            if (subSpec.nodes() == null) {
                return false;
            }
            for (NodeSpec child : subSpec.nodes()) {
                if (!"subgraph_node".equals(child.type()) || child.config() == null) {
                    continue;
                }
                String childVer = DeclarativeGraphValidator.stringVal(child.config().get("graph_version_id"));
                String childSlug = DeclarativeGraphValidator.stringVal(child.config().get("graph_slug"));
                if (!childSlug.isEmpty() && visiting.contains(childSlug)) {
                    return true;
                }
                Optional<SubgraphRefInfo> next = !childVer.isEmpty()
                        ? lookup.findSubgraphByVersionId(childVer)
                        : lookup.findLatestPublishedSubgraphBySlug(childSlug);
                if (next.map(ref -> detectSubgraphCycle(ref.spec(), lookup, visiting)).orElse(false)) {
                    return true;
                }
            }
            return false;
        } finally {
            visiting.remove(subSpec.slug());
        }
    }

    private void validateHumanTaskNode(
            NodeSpec node,
            Map<String, Object> cfg,
            String basePtr,
            GraphReferenceLookup lookup,
            List<GraphDiagnostic> diagnostics) {
        Set<String> protectedParams = lookup.identityBoundParams();
        if (cfg.get("editable_schema") instanceof Map<?, ?> schema
                && schema.get("properties") instanceof Map<?, ?> props) {
            for (Object key : props.keySet()) {
                String fieldName = String.valueOf(key);
                if (protectedParams.contains(fieldName)) {
                    diagnostics.add(GraphDiagnostic.error(
                            "IDENTITY_PARAM_EDITABLE_FORBIDDEN",
                            "editable_schema 禁止包含受保护的身份字段: " + fieldName,
                            node.id(),
                            null,
                            basePtr + "/editable_schema/properties/" + fieldName,
                            fieldName));
                }
            }
        }
    }

    private void validateLlmNode(
            NodeSpec node,
            Map<String, Object> cfg,
            String basePtr,
            GraphReferenceLookup lookup,
            List<GraphDiagnostic> diagnostics) {
        String modelProfileId = DeclarativeGraphValidator.stringVal(cfg.get("model_profile_id"));
        if (!modelProfileId.isEmpty() && !lookup.modelProfileExists(modelProfileId)) {
            diagnostics.add(GraphDiagnostic.error(
                    "MODEL_PROFILE_NOT_FOUND",
                    "引用的模型配置不存在: " + modelProfileId,
                    node.id(),
                    null,
                    basePtr + "/model_profile_id",
                    "model_profile_id"));
        }
        String promptVersionId = DeclarativeGraphValidator.stringVal(cfg.get("prompt_version_id"));
        if (!promptVersionId.isEmpty() && !lookup.promptVersionExists(promptVersionId)) {
            diagnostics.add(GraphDiagnostic.error(
                    "PROMPT_VERSION_NOT_FOUND",
                    "引用的 Prompt 版本不存在: " + promptVersionId,
                    node.id(),
                    null,
                    basePtr + "/prompt_version_id",
                    "prompt_version_id"));
        }
        validateOptionalIntRange(
                new NodeValidationContext(node.id(), cfg, basePtr, diagnostics),
                LlmNodeContract.CFG_MAX_INPUT_CHARS,
                new IntRange(1, Integer.MAX_VALUE));
    }

    private void validateStoreIoNode(
            NodeSpec node, Map<String, Object> cfg, String basePtr, List<GraphDiagnostic> diagnostics) {
        String op = DeclarativeGraphValidator.stringVal(cfg.get("operation")).toLowerCase();
        if (!Set.of("get", "put", "delete", "search").contains(op)) {
            diagnostics.add(GraphDiagnostic.error(
                    "STORE_OPERATION_INVALID",
                    "store_io_node operation 必须为 get/put/delete/search",
                    node.id(),
                    null,
                    basePtr + "/operation",
                    "operation"));
        }
        validateOptionalCelExpr(node.id(), cfg, "key_expr", basePtr, diagnostics);
        validateOptionalCelExpr(node.id(), cfg, "value_expr", basePtr, diagnostics);
        validateOptionalCelExpr(node.id(), cfg, "query_expr", basePtr, diagnostics);
    }

    private void validateKnowledgeRetrieveNode(
            NodeSpec node,
            Map<String, Object> cfg,
            String basePtr,
            GraphSpec spec,
            List<GraphDiagnostic> diagnostics) {
        Set<String> channels = spec.channels() == null ? Set.of() : spec.channels().keySet();
        validateChannelRef(
                node.id(),
                cfg,
                RagNodeContract.CFG_INCREMENT_CHANNEL,
                channels,
                basePtr,
                diagnostics);
        validateOptionalCelExpr(
                node.id(), cfg, RagNodeContract.CFG_QUERIES_EXPR, basePtr, diagnostics);
        validateOptionalCelExpr(
                node.id(), cfg, RagNodeContract.CFG_BASE_IDS_EXPR, basePtr, diagnostics);
        NodeValidationContext ctx = new NodeValidationContext(node.id(), cfg, basePtr, diagnostics);
        validateOptionalIntRange(
                ctx,
                RagNodeContract.CFG_CANDIDATE_LIMIT_PER_QUERY,
                new IntRange(
                        RagNodeContract.MIN_CANDIDATE_LIMIT_PER_QUERY,
                        RagNodeContract.MAX_CANDIDATE_LIMIT_PER_QUERY));
        validateOptionalIntRange(
                ctx,
                RagNodeContract.CFG_MAX_PARALLEL_QUERIES,
                new IntRange(
                        RagNodeContract.MIN_PARALLEL_QUERIES,
                        RagNodeContract.MAX_PARALLEL_QUERIES));
    }

    private void validateKnowledgeRerankNode(
            NodeSpec node,
            Map<String, Object> cfg,
            String basePtr,
            GraphSpec spec,
            List<GraphDiagnostic> diagnostics) {
        Set<String> channels = spec.channels() == null ? Set.of() : spec.channels().keySet();
        validateChannelRef(
                node.id(),
                cfg,
                RagNodeContract.CFG_CANDIDATES_CHANNEL,
                channels,
                basePtr,
                diagnostics);
        validateChannelRef(
                node.id(),
                cfg,
                RagNodeContract.CFG_HISTORY_CHANNEL,
                channels,
                basePtr,
                diagnostics);
        validateOptionalCelExpr(
                node.id(), cfg, RagNodeContract.CFG_QUERY_EXPR, basePtr, diagnostics);
        NodeValidationContext ctx = new NodeValidationContext(node.id(), cfg, basePtr, diagnostics);
        validateOptionalIntRange(
                ctx,
                RagNodeContract.OPT_TOP_K,
                new IntRange(RagNodeContract.MIN_TOP_K, RagNodeContract.MAX_TOP_K));
        validateOptionalIntRange(
                ctx,
                RagNodeContract.OPT_CONTEXT_BUDGET_TOKENS,
                new IntRange(
                        RagNodeContract.MIN_CONTEXT_BUDGET_TOKENS,
                        RagNodeContract.MAX_CONTEXT_BUDGET_TOKENS));
    }

    private void validateOptionalIntRange(
            NodeValidationContext ctx, String field, IntRange range) {
        Object raw = ctx.cfg().get(field);
        if (raw == null) {
            return;
        }
        if (!(raw instanceof Number num) || num instanceof Double || num instanceof Float) {
            ctx.diagnostics()
                    .add(
                            GraphDiagnostic.error(
                                    "NODE_CONFIG_INVALID",
                                    field + " 必须是整数",
                                    ctx.nodeId(),
                                    null,
                                    ctx.basePtr() + "/" + field,
                                    field));
            return;
        }
        long val = num.longValue();
        if (val < range.min() || val > range.max()) {
            ctx.diagnostics()
                    .add(
                            GraphDiagnostic.error(
                                    "NODE_CONFIG_OUT_OF_RANGE",
                                    field + " 必须在 [" + range.min() + ", " + range.max() + "] 范围内",
                                    ctx.nodeId(),
                                    null,
                                    ctx.basePtr() + "/" + field,
                                    field));
        }
    }

    private void validateCelMapping(
            String nodeId,
            Object rawMap,
            String pointer,
            String fieldName,
            List<GraphDiagnostic> diagnostics) {
        if (!(rawMap instanceof Map<?, ?> map)) {
            return;
        }
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String key = String.valueOf(entry.getKey());
            String expr = DeclarativeGraphValidator.stringVal(entry.getValue());
            if (expr.isEmpty()) {
                continue;
            }
            var res = celEngine.validateAny(expr);
            if (!res.valid()) {
                diagnostics.add(GraphDiagnostic.error(
                        "CEL_EXPR_INVALID",
                        fieldName + "." + key + " 表达式无效: " + res.errorMessage(),
                        nodeId,
                        null,
                        pointer + "/" + key,
                        fieldName + "." + key));
            }
        }
    }

    private void validateOptionalCelExpr(
            String nodeId,
            Map<String, Object> cfg,
            String field,
            String basePtr,
            List<GraphDiagnostic> diagnostics) {
        String expr = DeclarativeGraphValidator.stringVal(cfg.get(field));
        if (expr.isEmpty()) {
            return;
        }
        var res = celEngine.validateAny(expr);
        if (!res.valid()) {
            diagnostics.add(GraphDiagnostic.error(
                    "CEL_EXPR_INVALID",
                    field + " 表达式无效: " + res.errorMessage(),
                    nodeId,
                    null,
                    basePtr + "/" + field,
                    field));
        }
    }

    private void validateSandboxNode(
            NodeSpec node, Map<String, Object> cfg, String basePtr, List<GraphDiagnostic> diagnostics) {
        String runtime = DeclarativeGraphValidator.stringVal(cfg.get("runtime")).toLowerCase();
        if (!Set.of("python", "node", "javascript").contains(runtime)) {
            diagnostics.add(GraphDiagnostic.error(
                    "SANDBOX_RUNTIME_INVALID",
                    "sandbox_script_node runtime 必须为 python/node",
                    node.id(),
                    null,
                    basePtr + "/runtime",
                    "runtime"));
        }
    }

    private void validateChannelRef(
            String nodeId,
            Map<String, Object> cfg,
            String field,
            Set<String> channels,
            String basePtr,
            List<GraphDiagnostic> diagnostics) {
        String ch = DeclarativeGraphValidator.stringVal(cfg.get(field));
        if (!ch.isEmpty() && !channels.contains(ch)) {
            diagnostics.add(GraphDiagnostic.error(
                    "CHANNEL_NOT_FOUND",
                    "节点引用了未声明的 Channel: " + ch,
                    nodeId,
                    null,
                    basePtr + "/" + field,
                    ch));
        }
    }

    private enum ValidationMode {
        DRAFT,
        STRICT_PUBLISH
    }

    private record ValidationContext(
            GraphSpec spec,
            GraphReferenceLookup lookup,
            ValidationMode mode,
            List<GraphDiagnostic> diagnostics) {
    }

    private record IntRange(int min, int max) {}

    private record NodeValidationContext(
            String nodeId,
            Map<String, Object> cfg,
            String basePtr,
            List<GraphDiagnostic> diagnostics) {}
}
