package com.athena.graph.nodes;

import com.athena.graph.declarative.BuiltInReducers;

import java.util.List;
import java.util.Map;

public final class StandardNodeCatalog {

    public record NodeCatalogEntry(
            String type,
            String label,
            String category,
            String description,
            Map<String, Object> defaultConfig,
            List<String> configFields) {}

    private StandardNodeCatalog() {}

    public static List<NodeCatalogEntry> entries() {
        return List.of(
                new NodeCatalogEntry(
                        "llm_node",
                        "LLM 推理节点",
                        "MODEL",
                        "调用多厂商 LLM 网关，支持流式输出与结构化响应",
                        Map.of("output_channel", "assistant_output", "stream_enabled", true),
                        List.of(
                                "model_profile_id",
                                "prompt_version_id",
                                "system_prompt_inline",
                                "input_channel",
                                "output_channel",
                                "stream_enabled")),
                new NodeCatalogEntry(
                        "tool_router_node",
                        "工具扇出路由",
                        "TOOL",
                        "将待调用工具列表展开为并发 SendBatch",
                        Map.of("input_channel", "pending_tool_calls", "target_node", "tool_exec"),
                        List.of("input_channel", "target_node", "max_parallelism")),
                new NodeCatalogEntry(
                        "tool_exec_node",
                        "工具执行节点",
                        "TOOL",
                        "经由统一拦截器链执行工具并落盘幂等账本",
                        Map.of("output_channel", "tool_results"),
                        List.of("allowed_tools", "output_channel", "max_parallelism")),
                new NodeCatalogEntry(
                        "subgraph_node",
                        "子图/子智能体节点",
                        "ORCHESTRATION",
                        "嵌套调用已发布 GraphVersion，支持 fan_out_expr 并发扇出",
                        Map.of("output_channel", "subgraph_results"),
                        List.of(
                                "graph_slug",
                                "graph_version_id",
                                "fan_out_expr",
                                "input_mapping",
                                "output_mapping",
                                "output_channel")),
                new NodeCatalogEntry(
                        "human_task_node",
                        "人工审批/任务节点",
                        "HITL",
                        "触发 InterruptTicket 并支持改参恢复与驳回回流",
                        Map.of("interrupt_type", "HUMAN_TASK"),
                        List.of(
                                "interrupt_type",
                                "title_expr",
                                "editable_schema",
                                "on_reject_target",
                                "output_channel")),
                new NodeCatalogEntry(
                        "context_compact_node",
                        "上下文压缩节点",
                        "MEMORY",
                        "按水位执行 micro -> auto -> fallback 压缩并输出工作上下文",
                        Map.of("trigger_ratio", 0.75, "target_ratio", 0.5, "output_channel", "working_context"),
                        List.of("trigger_ratio", "target_ratio", "preserve_recent_turns", "output_channel")),
                new NodeCatalogEntry(
                        "store_io_node",
                        "GraphStore 读写节点",
                        "MEMORY",
                        "读写跨线程命名空间 KV 与向量混合检索",
                        Map.of("operation", "search", "namespace_template", "memories", "top_k", 5, "output_channel", "store_results"),
                        List.of("operation", "namespace_template", "key_expr", "query_expr", "value_expr", "top_k", "output_channel")),
                new NodeCatalogEntry(
                        "branch_router_node",
                        "条件路由节点",
                        "FLOW",
                        "基于受限 CEL 表达式按序匹配并跳转目标节点",
                        Map.of("cases", List.of(), "default_target", "__END__"),
                        List.of("cases", "default_target")),
                new NodeCatalogEntry(
                        "sandbox_script_node",
                        "沙盒脚本节点",
                        "TOOL",
                        "调用受限 Python/Node 沙盒执行数据处理脚本",
                        Map.of(
                                "runtime",
                                "python",
                                "timeout_seconds",
                                15,
                                "memory_limit_mb",
                                256,
                                "output_channel",
                                "script_output"),
                        List.of(
                                "runtime",
                                "script_inline",
                                "input_channel",
                                "output_channel",
                                "timeout_seconds",
                                "memory_limit_mb")));
    }

    public static Map<String, Object> catalogPayload() {
        return Map.of(
                "nodes", entries(),
                "reducers", BuiltInReducers.reducerNames(),
                "channel_types", List.of("last_value", "reducer", "ephemeral", "barrier"));
    }
}
