package com.athena.graph.studio;

import com.athena.common.Hashes;
import com.athena.config.JacksonConfig;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.graph.checkpoint.entity.GraphDefinitionEntity;
import com.athena.graph.checkpoint.entity.GraphVersionEntity;
import com.athena.graph.checkpoint.enums.GraphKind;
import com.athena.graph.checkpoint.enums.GraphVersionStatus;
import com.athena.graph.checkpoint.mapper.GraphDefinitionMapper;
import com.athena.graph.checkpoint.mapper.GraphVersionMapper;
import com.athena.graph.core.BuiltInGraphIds;
import com.athena.graph.declarative.GraphSpecModels.GraphSpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Component
public class BuiltInCodeGraphBootstrap {

    private static final Logger log = LoggerFactory.getLogger(BuiltInCodeGraphBootstrap.class);
    public static final String CONVERSATION_GRAPH_SLUG = BuiltInGraphIds.CONVERSATION_GRAPH_SLUG;
    private static final String CONVERSATION_GRAPH_ID = BuiltInGraphIds.CONVERSATION_GRAPH_ID;
    private static final int MAX_VERSION_ID_LENGTH = 64;
    private static final int FINGERPRINT_PREFIX_LENGTH = 12;

    private final GraphDefinitionMapper graphDefinitionMapper;
    private final GraphVersionMapper graphVersionMapper;
    private final RunWorkerProperties workerProperties;

    public BuiltInCodeGraphBootstrap(
            GraphDefinitionMapper graphDefinitionMapper, GraphVersionMapper graphVersionMapper) {
        this(graphDefinitionMapper, graphVersionMapper, null);
    }

    @Autowired
    public BuiltInCodeGraphBootstrap(
            GraphDefinitionMapper graphDefinitionMapper,
            GraphVersionMapper graphVersionMapper,
            @Nullable RunWorkerProperties workerProperties) {
        this.graphDefinitionMapper = graphDefinitionMapper;
        this.graphVersionMapper = graphVersionMapper;
        this.workerProperties =
                workerProperties != null ? workerProperties : RunWorkerProperties.defaults();
    }

    @EventListener(ApplicationReadyEvent.class)
    @Transactional(rollbackFor = Exception.class)
    public void syncBuiltInCodeGraphs() {
        try {
            upsertCodeGraphSnapshot(
                    CONVERSATION_GRAPH_ID,
                    CONVERSATION_GRAPH_SLUG,
                    "Athena 主对话图",
                    "内置代码编排主对话图（只读快照）",
                    BuiltInGraphIds.CONVERSATION_GRAPH_VERSION_ID,
                    conversationSnapshotSpec());
        } catch (Exception e) {
            log.warn("builtin_code_graph_bootstrap_skipped err={}", e.getMessage());
        }
    }

    private String upsertCodeGraphSnapshot(
            String graphId,
            String slug,
            String name,
            String description,
            String baseVersionId,
            Map<String, Object> snapshotSpec) {
        String sha256 = computeSpecSha256(slug, snapshotSpec);
        Instant now = Instant.now();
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
        } else if (!Objects.equals(name, def.getName())
                || !Objects.equals(description, def.getDescription())) {
            def.setName(name);
            def.setDescription(description);
            def.setUpdatedAt(now);
            graphDefinitionMapper.updateById(def);
        }

        GraphVersionEntity activeVersion =
                def.getActiveVersionId() != null && !def.getActiveVersionId().isBlank()
                        ? graphVersionMapper.selectById(def.getActiveVersionId())
                        : graphVersionMapper.selectById(baseVersionId);
        if (activeVersion != null && sha256.equals(activeVersion.getIrSha256())) {
            return activeVersion.getId();
        }

        String targetVersionId;
        if (activeVersion == null && graphVersionMapper.selectById(baseVersionId) == null) {
            targetVersionId = baseVersionId;
        } else {
            targetVersionId = buildFingerprintedVersionId(baseVersionId, sha256);
        }

        GraphVersionEntity existingTarget = graphVersionMapper.selectById(targetVersionId);
        if (existingTarget == null) {
            GraphVersionEntity version = new GraphVersionEntity();
            version.setId(targetVersionId);
            version.setGraphId(def.getId());
            version.setVersionNo(
                    Math.max(1, graphVersionMapper.selectMaxVersionNo(def.getId()) + 1));
            version.setSpec(
                    JacksonConfig.sharedJsonMapper().convertValue(snapshotSpec, GraphSpec.class));
            version.setIrSha256(sha256);
            version.setStatus(GraphVersionStatus.PUBLISHED);
            version.setChangeSummary("Built-in code graph snapshot");
            version.setUiLayout(Map.of());
            version.setDiagnostics(List.of());
            version.setPublishedAt(now);
            version.setCreatedAt(now);
            version.setUpdatedAt(now);
            graphVersionMapper.insert(version);
        }

        if (!targetVersionId.equals(def.getActiveVersionId())) {
            def.setActiveVersionId(targetVersionId);
            def.setUpdatedAt(now);
            graphDefinitionMapper.updateById(def);
        }
        return targetVersionId;
    }

    static String buildFingerprintedVersionId(String baseVersionId, String sha256) {
        String suffix =
                "_" + sha256.substring(0, Math.min(FINGERPRINT_PREFIX_LENGTH, sha256.length()));
        int maxBaseLen = MAX_VERSION_ID_LENGTH - suffix.length();
        String prefix =
                baseVersionId.length() > maxBaseLen
                        ? baseVersionId.substring(0, maxBaseLen)
                        : baseVersionId;
        return prefix + suffix;
    }

    private String computeSpecSha256(String slug, Map<String, Object> spec) {
        try {
            Object canonical = canonicalizeForHash(spec);
            return Hashes.sha256Hex(
                    slug + ":" + JacksonConfig.sharedJsonMapper().writeValueAsString(canonical));
        } catch (Exception e) {
            return Hashes.sha256Hex(slug);
        }
    }

    private static Object canonicalizeForHash(Object value) {
        if (value instanceof Map<?, ?> map) {
            java.util.TreeMap<String, Object> sorted = new java.util.TreeMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                sorted.put(String.valueOf(entry.getKey()), canonicalizeForHash(entry.getValue()));
            }
            return sorted;
        }
        if (value instanceof List<?> list) {
            List<Object> items = new ArrayList<>(list.size());
            for (Object item : list) {
                items.add(canonicalizeForHash(item));
            }
            return items;
        }
        return value;
    }

    public Map<String, Object> conversationSnapshotSpec() {
        return Map.of(
                "schema_version",
                1,
                "slug",
                CONVERSATION_GRAPH_SLUG,
                "name",
                "Athena 主对话图",
                "entry_node",
                "ingest_input",
                "recursion_limit",
                BuiltInGraphIds.computeConversationRecursionLimit(
                        workerProperties.subagentDefaultMaxLlmRequests()),
                "channels",
                conversationChannels(),
                "nodes",
                conversationNodes(),
                "edges",
                conversationEdges());
    }

    private static Map<String, Object> conversationChannels() {
        return Map.of(
                "canonical_history",
                Map.of("type", "reducer", "reducer", "append_history", "schema_version", 1),
                "working_context",
                Map.of("type", "last_value", "schema_version", 1),
                "circuit_breaker",
                Map.of("type", "reducer", "reducer", "merge_map", "schema_version", 1),
                BuiltInGraphIds.CONVERSATION_FINAL_ANSWER_CHANNEL,
                Map.of("type", "last_value", "schema_version", 1),
                BuiltInGraphIds.CONVERSATION_PLAN_CHANNEL,
                Map.of("type", "last_value", "schema_version", 1));
    }

    private static List<Map<String, Object>> conversationNodes() {
        return List.of(
                Map.of(
                        "id",
                        "ingest_input",
                        "type",
                        "code_node",
                        "label",
                        "输入摄入",
                        "config",
                        Map.of()),
                Map.of(
                        "id",
                        "compact_context",
                        "type",
                        "context_compact_node",
                        "label",
                        "上下文压缩",
                        "config",
                        Map.of()),
                Map.of(
                        "id",
                        "llm_node",
                        "type",
                        "llm_node",
                        "label",
                        "主模型推理",
                        "config",
                        Map.of("stream_enabled", true)),
                Map.of(
                        "id",
                        "tool_exec",
                        "type",
                        "tool_exec_node",
                        "label",
                        "工具执行",
                        "config",
                        Map.of()),
                Map.of(
                        "id",
                        "human_input",
                        "type",
                        "human_task_node",
                        "label",
                        "用户追问",
                        "config",
                        Map.of()),
                Map.of(
                        "id",
                        "plan_review",
                        "type",
                        "human_task_node",
                        "label",
                        "计划审阅",
                        "config",
                        Map.of()),
                Map.of(
                        "id",
                        "dispatch_subagent",
                        "type",
                        "subgraph_node",
                        "label",
                        "子智能体委派",
                        "config",
                        Map.of()));
    }

    private static List<Map<String, Object>> conversationEdges() {
        return List.of(
                Map.of(
                        "id",
                        "e1",
                        "from",
                        "ingest_input",
                        "to",
                        "compact_context",
                        "kind",
                        "STATIC"),
                Map.of("id", "e2", "from", "compact_context", "to", "llm_node", "kind", "STATIC"),
                Map.of(
                        "id",
                        "e3",
                        "from",
                        "llm_node",
                        "to",
                        "tool_exec",
                        "kind",
                        "CONDITIONAL",
                        "label",
                        "tool_call"),
                Map.of(
                        "id",
                        "e4",
                        "from",
                        "llm_node",
                        "to",
                        "human_input",
                        "kind",
                        "CONDITIONAL",
                        "label",
                        "human_input"),
                Map.of(
                        "id",
                        "e5",
                        "from",
                        "llm_node",
                        "to",
                        "plan_review",
                        "kind",
                        "CONDITIONAL",
                        "label",
                        "plan_review"),
                Map.of(
                        "id",
                        "e6",
                        "from",
                        "llm_node",
                        "to",
                        "dispatch_subagent",
                        "kind",
                        "CONDITIONAL",
                        "label",
                        "subagent"),
                Map.of(
                        "id",
                        "e7",
                        "from",
                        "llm_node",
                        "to",
                        "__END__",
                        "kind",
                        "CONDITIONAL",
                        "label",
                        "final"),
                Map.of("id", "e8", "from", "tool_exec", "to", "compact_context", "kind", "STATIC"),
                Map.of(
                        "id",
                        "e9",
                        "from",
                        "human_input",
                        "to",
                        "compact_context",
                        "kind",
                        "STATIC"),
                Map.of(
                        "id",
                        "e10",
                        "from",
                        "plan_review",
                        "to",
                        "compact_context",
                        "kind",
                        "STATIC"),
                Map.of(
                        "id",
                        "e11",
                        "from",
                        "dispatch_subagent",
                        "to",
                        "compact_context",
                        "kind",
                        "STATIC"));
    }
}
