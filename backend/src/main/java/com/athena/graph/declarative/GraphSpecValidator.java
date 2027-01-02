package com.athena.graph.declarative;

import com.athena.graph.core.GraphConstants;
import com.athena.graph.declarative.GraphSpecModels.ChannelSpec;
import com.athena.graph.declarative.GraphSpecModels.EdgeSpec;
import com.athena.graph.declarative.GraphSpecModels.GraphDiagnostic;
import com.athena.graph.declarative.GraphSpecModels.GraphSpec;
import com.athena.graph.declarative.GraphSpecModels.NodeSpec;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class GraphSpecValidator {

    public static final int SUPPORTED_SCHEMA_VERSION = 1;
    public static final Set<String> SUPPORTED_NODE_TYPES = Set.of(
            "llm_node",
            "tool_router_node",
            "tool_exec_node",
            "subgraph_node",
            "human_task_node",
            "context_compact_node",
            "store_io_node",
            "branch_router_node",
            "sandbox_script_node",
            RagNodeContract.NODE_TYPE_KNOWLEDGE_RETRIEVE,
            RagNodeContract.NODE_TYPE_KNOWLEDGE_RERANK);

    public static final Set<String> SUPPORTED_CHANNEL_TYPES = Set.of(
            "last_value",
            "reducer",
            "ephemeral",
            "barrier");

    private GraphSpecValidator() {
    }

    public static void validateStructure(GraphSpec spec, List<GraphDiagnostic> diagnostics) {
        if (spec == null) {
            diagnostics.add(GraphDiagnostic.error("SPEC_NULL", "GraphSpec 不能为空", null, null, "/", null));
            return;
        }
        if (spec.schemaVersion() == null || spec.schemaVersion() != SUPPORTED_SCHEMA_VERSION) {
            diagnostics.add(GraphDiagnostic.error(
                    "SCHEMA_VERSION_UNSUPPORTED",
                    "仅支持 schema_version = " + SUPPORTED_SCHEMA_VERSION,
                    null,
                    null,
                    "/schema_version",
                    "schema_version"));
        }
        if (isBlank(spec.slug())) {
            diagnostics.add(GraphDiagnostic.error("SLUG_REQUIRED", "图 slug 不能为空", null, null, "/slug", "slug"));
        }
        if (spec.recursionLimit() != null && spec.recursionLimit() < 1) {
            diagnostics.add(GraphDiagnostic.error(
                    "INVALID_RECURSION_LIMIT", "recursion_limit 必须 >= 1", null, null, "/recursion_limit", "recursion_limit"));
        }
        validateChannels(spec.channels(), diagnostics);
        Set<String> nodeIds = validateNodes(spec.nodes(), diagnostics);
        validateEdges(spec.edges(), diagnostics);
        if (isBlank(spec.entryNode())) {
            diagnostics.add(GraphDiagnostic.error(
                    "ENTRY_NODE_REQUIRED", "entry_node 不能为空", null, null, "/entry_node", "entry_node"));
        } else if (!nodeIds.isEmpty() && !nodeIds.contains(spec.entryNode())) {
            diagnostics.add(GraphDiagnostic.error(
                    "ENTRY_NODE_NOT_FOUND",
                    "入口节点不存在: " + spec.entryNode(),
                    spec.entryNode(),
                    null,
                    "/entry_node",
                    "entry_node"));
        }
    }

    private static void validateChannels(Map<String, ChannelSpec> channels, List<GraphDiagnostic> diagnostics) {
        if (channels == null || channels.isEmpty()) {
            return;
        }
        channels.forEach((name, spec) -> validateSingleChannel(name, spec, diagnostics));
    }

    private static void validateSingleChannel(
            String name, ChannelSpec spec, List<GraphDiagnostic> diagnostics) {
        String pointer = "/channels/" + name;
        if (isBlank(name)) {
            diagnostics.add(GraphDiagnostic.error("CHANNEL_NAME_BLANK", "Channel 名称不能为空", null, null, pointer, name));
            return;
        }
        if (spec == null || isBlank(spec.type())) {
            diagnostics.add(GraphDiagnostic.error(
                    "CHANNEL_TYPE_REQUIRED", "Channel 缺少 type: " + name, null, null, pointer + "/type", name));
            return;
        }
        String type = spec.type().trim().toLowerCase();
        if (!SUPPORTED_CHANNEL_TYPES.contains(type)) {
            diagnostics.add(GraphDiagnostic.error(
                    "CHANNEL_TYPE_UNSUPPORTED",
                    "不支持的 Channel 类型: " + type,
                    null,
                    null,
                    pointer + "/type",
                    name));
            return;
        }
        if ("reducer".equals(type) && !isBlank(spec.reducer())
                && !BuiltInReducers.SUPPORTED_REDUCERS.contains(spec.reducer().trim().toLowerCase())) {
            diagnostics.add(GraphDiagnostic.error(
                    "REDUCER_UNSUPPORTED",
                    "不支持的 reducer: " + spec.reducer(),
                    null,
                    null,
                    pointer + "/reducer",
                    name));
        }
        if ("barrier".equals(type) && (spec.waitFor() == null || spec.waitFor().isEmpty())) {
            diagnostics.add(GraphDiagnostic.error(
                    "BARRIER_WAIT_FOR_REQUIRED",
                    "BarrierChannel 必须声明 wait_for",
                    null,
                    null,
                    pointer + "/wait_for",
                    name));
        }
    }

    private static Set<String> validateNodes(List<NodeSpec> nodes, List<GraphDiagnostic> diagnostics) {
        Set<String> seenIds = new HashSet<>();
        if (nodes == null || nodes.isEmpty()) {
            diagnostics.add(GraphDiagnostic.error("NODES_EMPTY", "图必须至少包含一个节点", null, null, "/nodes", "nodes"));
            return seenIds;
        }
        for (int i = 0; i < nodes.size(); i++) {
            validateSingleNode(i, nodes.get(i), seenIds, diagnostics);
        }
        return seenIds;
    }

    private static void validateSingleNode(
            int index, NodeSpec node, Set<String> seenIds, List<GraphDiagnostic> diagnostics) {
        String pointer = "/nodes/" + index;
        if (node == null || isBlank(node.id())) {
            diagnostics.add(GraphDiagnostic.error("NODE_ID_REQUIRED", "节点 id 不能为空", null, null, pointer + "/id", "id"));
            return;
        }
        String nodeId = node.id();
        if (nodeId.contains("|") || nodeId.contains(":")) {
            diagnostics.add(GraphDiagnostic.error(
                    "NODE_ID_INVALID_CHAR",
                    "节点 id 不得包含 '|' 或 ':'",
                    nodeId,
                    null,
                    pointer + "/id",
                    "id"));
        }
        if (GraphConstants.START.equals(nodeId) || GraphConstants.END.equals(nodeId)) {
            diagnostics.add(GraphDiagnostic.error(
                    "NODE_ID_RESERVED", "节点 id 为保留字: " + nodeId, nodeId, null, pointer + "/id", "id"));
        }
        if (!seenIds.add(nodeId)) {
            diagnostics.add(GraphDiagnostic.error(
                    "NODE_ID_DUPLICATE", "节点 id 重复: " + nodeId, nodeId, null, pointer + "/id", "id"));
        }
        if (isBlank(node.type()) || !SUPPORTED_NODE_TYPES.contains(node.type().trim())) {
            diagnostics.add(GraphDiagnostic.error(
                    "NODE_TYPE_UNSUPPORTED",
                    "不支持的节点类型: " + node.type(),
                    nodeId,
                    null,
                    pointer + "/type",
                    "type"));
        }
    }

    private static void validateEdges(List<EdgeSpec> edges, List<GraphDiagnostic> diagnostics) {
        if (edges == null) {
            return;
        }
        Set<String> seenEdgeIds = new HashSet<>();
        for (int i = 0; i < edges.size(); i++) {
            EdgeSpec edge = edges.get(i);
            String pointer = "/edges/" + i;
            if (edge == null) {
                diagnostics.add(GraphDiagnostic.error("EDGE_NULL", "边定义不能为空", null, null, pointer, null));
                continue;
            }
            if (!isBlank(edge.id()) && !seenEdgeIds.add(edge.id())) {
                diagnostics.add(GraphDiagnostic.error(
                        "EDGE_ID_DUPLICATE", "边 id 重复: " + edge.id(), null, edge.id(), pointer + "/id", "id"));
            }
            if (isBlank(edge.from())) {
                diagnostics.add(GraphDiagnostic.error(
                        "EDGE_FROM_REQUIRED", "边起点 from 不能为空", null, edge.id(), pointer + "/from", "from"));
            }
            if (isBlank(edge.to())) {
                diagnostics.add(GraphDiagnostic.error(
                        "EDGE_TO_REQUIRED", "边终点 to 不能为空", null, edge.id(), pointer + "/to", "to"));
            }
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
