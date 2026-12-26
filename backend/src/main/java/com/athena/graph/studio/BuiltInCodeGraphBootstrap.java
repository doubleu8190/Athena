package com.athena.graph.studio;

import com.athena.common.Hashes;
import com.athena.config.JacksonConfig;
import com.athena.graph.checkpoint.entity.GraphDefinitionEntity;
import com.athena.graph.checkpoint.entity.GraphVersionEntity;
import com.athena.graph.checkpoint.enums.GraphKind;
import com.athena.graph.checkpoint.enums.GraphVersionStatus;
import com.athena.graph.checkpoint.mapper.GraphDefinitionMapper;
import com.athena.graph.checkpoint.mapper.GraphVersionMapper;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.scheduler.GraphRegistry;
import com.athena.graph.topology.BuiltInTopologies;
import com.athena.run.graph.AthenaGraphRunRuntimeFactory;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class BuiltInCodeGraphBootstrap {

    private static final Logger log = LoggerFactory.getLogger(BuiltInCodeGraphBootstrap.class);
    private static final String CONVERSATION_GRAPH_ID = "grd_athena_conversation";
    private static final String CONVERSATION_GRAPH_SLUG = "athena_conversation";

    private final GraphDefinitionMapper graphDefinitionMapper;
    private final GraphVersionMapper graphVersionMapper;
    private final GraphRegistry graphRegistry;

    public BuiltInCodeGraphBootstrap(
            GraphDefinitionMapper graphDefinitionMapper,
            GraphVersionMapper graphVersionMapper) {
        this(graphDefinitionMapper, graphVersionMapper, null);
    }

    @Autowired
    public BuiltInCodeGraphBootstrap(
            GraphDefinitionMapper graphDefinitionMapper,
            GraphVersionMapper graphVersionMapper,
            @Nullable GraphRegistry graphRegistry) {
        this.graphDefinitionMapper = graphDefinitionMapper;
        this.graphVersionMapper = graphVersionMapper;
        this.graphRegistry = graphRegistry;
    }

    @EventListener(ApplicationReadyEvent.class)
    @Transactional(rollbackFor = Exception.class)
    public void syncBuiltInCodeGraphs() {
        registerBuiltInTopologies();
        try {
            upsertCodeGraphSnapshot(
                    CONVERSATION_GRAPH_ID,
                    CONVERSATION_GRAPH_SLUG,
                    "Athena 主对话图",
                    "内置代码编排主对话图（只读快照）",
                    AthenaGraphRunRuntimeFactory.CONVERSATION_GRAPH_VERSION_ID,
                    conversationSnapshotSpec());

            Map<String, CompiledGraph> templates = BuiltInTopologies.defaultTemplates();
            upsertTemplateSnapshot(
                    "grd_builtin_supervisor_map_reduce",
                    "builtin_supervisor_map_reduce",
                    "Supervisor Map-Reduce 模板",
                    "内置多专家扇出汇聚编排拓扑",
                    BuiltInTopologies.SUPERVISOR_MAP_REDUCE_VERSION_ID,
                    templates.get(BuiltInTopologies.SUPERVISOR_MAP_REDUCE_VERSION_ID));
            upsertTemplateSnapshot(
                    "grd_builtin_swarm_handoff",
                    "builtin_swarm_handoff",
                    "Swarm Handoff 模板",
                    "内置多智能体去中心化交接拓扑",
                    BuiltInTopologies.SWARM_HANDOFF_VERSION_ID,
                    templates.get(BuiltInTopologies.SWARM_HANDOFF_VERSION_ID));
            upsertTemplateSnapshot(
                    "grd_builtin_plan_and_execute",
                    "builtin_plan_and_execute",
                    "Plan-and-Execute 模板",
                    "内置规划审批与并行执行拓扑",
                    BuiltInTopologies.PLAN_AND_EXECUTE_VERSION_ID,
                    templates.get(BuiltInTopologies.PLAN_AND_EXECUTE_VERSION_ID));
            upsertTemplateSnapshot(
                    "grd_builtin_actor_critic",
                    "builtin_actor_critic",
                    "Actor-Critic 模板",
                    "内置生成评审迭代拓扑",
                    BuiltInTopologies.ACTOR_CRITIC_VERSION_ID,
                    templates.get(BuiltInTopologies.ACTOR_CRITIC_VERSION_ID));
        } catch (Exception e) {
            log.warn("builtin_code_graph_bootstrap_skipped err={}", e.getMessage());
        }
    }

    public void registerBuiltInTopologies() {
        if (graphRegistry == null) {
            return;
        }
        for (CompiledGraph graph : BuiltInTopologies.defaultTemplates().values()) {
            graphRegistry.register(graph);
        }
    }

    private void upsertTemplateSnapshot(
            String graphId,
            String slug,
            String name,
            String description,
            String versionId,
            CompiledGraph compiled) {
        if (compiled == null) {
            return;
        }
        upsertCodeGraphSnapshot(
                graphId, slug, name, description, versionId, toSnapshotSpec(slug, name, compiled));
    }

    private void upsertCodeGraphSnapshot(
            String graphId,
            String slug,
            String name,
            String description,
            String versionId,
            Map<String, Object> snapshotSpec) {
        String sha256 = computeSpecSha256(versionId, snapshotSpec);
        Instant now = Instant.now();
        GraphVersionEntity existingVersion = graphVersionMapper.selectById(versionId);
        if (existingVersion != null) {
            if (!sha256.equals(existingVersion.getIrSha256())) {
                existingVersion.setSpec(snapshotSpec);
                existingVersion.setIrSha256(sha256);
                existingVersion.setUpdatedAt(now);
                graphVersionMapper.updateById(existingVersion);
            }
            return;
        }
        GraphDefinitionEntity def = graphDefinitionMapper.selectBySlug(slug);
        if (def == null) {
            def = new GraphDefinitionEntity();
            def.setId(graphId);
            def.setSlug(slug);
            def.setName(name);
            def.setDescription(description);
            def.setKind(GraphKind.CODE);
            def.setActiveVersionId(null);
            def.setCreatedAt(now);
            def.setUpdatedAt(now);
            graphDefinitionMapper.insert(def);
        }
        GraphVersionEntity version = new GraphVersionEntity();
        version.setId(versionId);
        version.setGraphId(def.getId());
        version.setVersionNo(Math.max(1, graphVersionMapper.selectMaxVersionNo(def.getId()) + 1));
        version.setSpec(snapshotSpec);
        version.setIrSha256(sha256);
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
    }

    private String computeSpecSha256(String versionId, Map<String, Object> spec) {
        try {
            return Hashes.sha256Hex(versionId + ":" + JacksonConfig.sharedJsonMapper().writeValueAsString(spec));
        } catch (Exception e) {
            return Hashes.sha256Hex(versionId);
        }
    }

    private Map<String, Object> toSnapshotSpec(String slug, String name, CompiledGraph compiled) {
        Map<String, Object> channels = new LinkedHashMap<>();
        compiled.channels().forEach((chName, ch) -> channels.put(
                chName, Map.of("type", ch.isEphemeral() ? "ephemeral" : "last_value", "schema_version", ch.schemaVersion())));
        List<Map<String, Object>> nodes = new ArrayList<>();
        compiled.nodeDescriptors().values().forEach(desc -> nodes.add(Map.of(
                "id", desc.nodeId(),
                "type", desc.nodeType(),
                "label", desc.label(),
                "config", desc.configSummary())));
        List<Map<String, Object>> edges = new ArrayList<>();
        compiled.edgeDescriptors().forEach(edge -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", edge.id());
            item.put("from", edge.from());
            item.put("to", edge.to());
            item.put("kind", edge.kind());
            if (edge.label() != null) {
                item.put("label", edge.label());
            }
            edges.add(item);
        });
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("schema_version", 1);
        spec.put("slug", slug);
        spec.put("name", name);
        spec.put("entry_node", compiled.entryNode());
        spec.put("recursion_limit", compiled.recursionLimit());
        spec.put("channels", channels);
        spec.put("nodes", nodes);
        spec.put("edges", edges);
        return spec;
    }

    public Map<String, Object> conversationSnapshotSpec() {
        return Map.of(
                "schema_version", 1,
                "slug", CONVERSATION_GRAPH_SLUG,
                "name", "Athena 主对话图",
                "entry_node", "ingest_input",
                "recursion_limit", 48,
                "channels", Map.of(
                        "canonical_history", Map.of("type", "reducer", "reducer", "append_history", "schema_version", 1),
                        "working_context", Map.of("type", "last_value", "schema_version", 1),
                        "circuit_breaker", Map.of("type", "reducer", "reducer", "merge_map", "schema_version", 1),
                        "final_answer", Map.of("type", "last_value", "schema_version", 1),
                        "plan", Map.of("type", "last_value", "schema_version", 1)),
                "nodes", List.of(
                        Map.of("id", "ingest_input", "type", "code_node", "label", "输入摄入", "config", Map.of()),
                        Map.of("id", "compact_context", "type", "context_compact_node", "label", "上下文压缩", "config", Map.of()),
                        Map.of("id", "llm_node", "type", "llm_node", "label", "主模型推理", "config", Map.of("stream_enabled", true)),
                        Map.of("id", "tool_exec", "type", "tool_exec_node", "label", "工具执行", "config", Map.of()),
                        Map.of("id", "human_input", "type", "human_task_node", "label", "用户追问", "config", Map.of()),
                        Map.of("id", "plan_review", "type", "human_task_node", "label", "计划审阅", "config", Map.of()),
                        Map.of("id", "dispatch_subagent", "type", "subgraph_node", "label", "子智能体委派", "config", Map.of())),
                "edges", List.of(
                        Map.of("id", "e1", "from", "ingest_input", "to", "compact_context", "kind", "STATIC"),
                        Map.of("id", "e2", "from", "compact_context", "to", "llm_node", "kind", "STATIC"),
                        Map.of("id", "e3", "from", "llm_node", "to", "tool_exec", "kind", "CONDITIONAL", "label", "tool_call"),
                        Map.of("id", "e4", "from", "llm_node", "to", "human_input", "kind", "CONDITIONAL", "label", "human_input"),
                        Map.of("id", "e5", "from", "llm_node", "to", "plan_review", "kind", "CONDITIONAL", "label", "plan_review"),
                        Map.of("id", "e6", "from", "llm_node", "to", "dispatch_subagent", "kind", "CONDITIONAL", "label", "subagent"),
                        Map.of("id", "e7", "from", "llm_node", "to", "__END__", "kind", "CONDITIONAL", "label", "final"),
                        Map.of("id", "e8", "from", "tool_exec", "to", "compact_context", "kind", "STATIC"),
                        Map.of("id", "e9", "from", "human_input", "to", "compact_context", "kind", "STATIC"),
                        Map.of("id", "e10", "from", "plan_review", "to", "compact_context", "kind", "STATIC"),
                        Map.of("id", "e11", "from", "dispatch_subagent", "to", "compact_context", "kind", "STATIC")));
    }
}
