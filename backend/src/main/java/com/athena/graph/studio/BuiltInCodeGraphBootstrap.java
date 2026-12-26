package com.athena.graph.studio;

import com.athena.common.Hashes;
import com.athena.graph.checkpoint.entity.GraphDefinitionEntity;
import com.athena.graph.checkpoint.entity.GraphVersionEntity;
import com.athena.graph.checkpoint.enums.GraphKind;
import com.athena.graph.checkpoint.enums.GraphVersionStatus;
import com.athena.graph.checkpoint.mapper.GraphDefinitionMapper;
import com.athena.graph.checkpoint.mapper.GraphVersionMapper;
import com.athena.run.graph.AthenaGraphRunRuntimeFactory;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class BuiltInCodeGraphBootstrap {

    private static final Logger log = LoggerFactory.getLogger(BuiltInCodeGraphBootstrap.class);
    private static final String CONVERSATION_GRAPH_ID = "grd_athena_conversation";
    private static final String CONVERSATION_GRAPH_SLUG = "athena_conversation";

    private final GraphDefinitionMapper graphDefinitionMapper;
    private final GraphVersionMapper graphVersionMapper;

    public BuiltInCodeGraphBootstrap(
            GraphDefinitionMapper graphDefinitionMapper,
            GraphVersionMapper graphVersionMapper) {
        this.graphDefinitionMapper = graphDefinitionMapper;
        this.graphVersionMapper = graphVersionMapper;
    }

    @EventListener(ApplicationReadyEvent.class)
    @Transactional(rollbackFor = Exception.class)
    public void syncBuiltInCodeGraphs() {
        try {
            GraphVersionEntity existingVersion = graphVersionMapper.selectById(
                    AthenaGraphRunRuntimeFactory.CONVERSATION_GRAPH_VERSION_ID);
            if (existingVersion != null) {
                return;
            }
            Instant now = Instant.now();
            GraphDefinitionEntity def = graphDefinitionMapper.selectBySlug(CONVERSATION_GRAPH_SLUG);
            if (def == null) {
                def = new GraphDefinitionEntity();
                def.setId(CONVERSATION_GRAPH_ID);
                def.setSlug(CONVERSATION_GRAPH_SLUG);
                def.setName("Athena 主对话图");
                def.setDescription("内置代码编排主对话图（只读快照）");
                def.setKind(GraphKind.CODE);
                def.setActiveVersionId(null);
                def.setCreatedAt(now);
                def.setUpdatedAt(now);
                graphDefinitionMapper.insert(def);
            }
            Map<String, Object> snapshotSpec = conversationSnapshotSpec();
            GraphVersionEntity version = new GraphVersionEntity();
            version.setId(AthenaGraphRunRuntimeFactory.CONVERSATION_GRAPH_VERSION_ID);
            version.setGraphId(def.getId());
            version.setVersionNo(Math.max(1, graphVersionMapper.selectMaxVersionNo(def.getId()) + 1));
            version.setSpec(snapshotSpec);
            version.setIrSha256(Hashes.sha256Hex(AthenaGraphRunRuntimeFactory.CONVERSATION_GRAPH_VERSION_ID));
            version.setStatus(GraphVersionStatus.PUBLISHED);
            version.setChangeSummary("Built-in code graph snapshot");
            version.setUiLayout(Map.of());
            version.setDiagnostics(List.of());
            version.setPublishedAt(now);
            version.setCreatedAt(now);
            version.setUpdatedAt(now);
            graphVersionMapper.insert(version);

            def.setActiveVersionId(version.getId());
            def.setUpdatedAt(now);
            graphDefinitionMapper.updateById(def);
        } catch (Exception e) {
            log.warn("builtin_code_graph_bootstrap_skipped err={}", e.getMessage());
        }
    }

    private Map<String, Object> conversationSnapshotSpec() {
        return Map.of(
                "schema_version", 1,
                "slug", CONVERSATION_GRAPH_SLUG,
                "name", "Athena 主对话图",
                "entry_node", "compact_context",
                "recursion_limit", 48,
                "channels", Map.of(
                        "canonical_history", Map.of("type", "reducer", "reducer", "append_history", "schema_version", 1),
                        "working_context", Map.of("type", "last_value", "schema_version", 1),
                        "pending_tool_calls", Map.of("type", "ephemeral", "schema_version", 1)),
                "nodes", List.of(
                        Map.of("id", "compact_context", "type", "context_compact_node", "label", "上下文压缩", "config", Map.of()),
                        Map.of("id", "llm_turn", "type", "llm_node", "label", "主模型推理", "config", Map.of("stream_enabled", true)),
                        Map.of("id", "tool_router", "type", "tool_router_node", "label", "工具扇出路由", "config", Map.of()),
                        Map.of("id", "tool_exec", "type", "tool_exec_node", "label", "工具执行", "config", Map.of()),
                        Map.of("id", "subagent_exec", "type", "subgraph_node", "label", "子智能体执行", "config", Map.of())),
                "edges", List.of(
                        Map.of("id", "e1", "from", "compact_context", "to", "llm_turn", "kind", "STATIC"),
                        Map.of("id", "e2", "from", "llm_turn", "to", "tool_router", "kind", "CONDITIONAL", "label", "has_tools"),
                        Map.of("id", "e3", "from", "llm_turn", "to", "__END__", "kind", "CONDITIONAL", "label", "final"),
                        Map.of("id", "e4", "from", "tool_router", "to", "tool_exec", "kind", "STATIC"),
                        Map.of("id", "e5", "from", "tool_router", "to", "subagent_exec", "kind", "STATIC"),
                        Map.of("id", "e6", "from", "tool_exec", "to", "compact_context", "kind", "STATIC"),
                        Map.of("id", "e7", "from", "subagent_exec", "to", "compact_context", "kind", "STATIC")));
    }
}
