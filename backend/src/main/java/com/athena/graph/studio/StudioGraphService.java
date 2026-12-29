package com.athena.graph.studio;

import com.athena.common.Hashes;
import com.athena.common.Ids;
import com.athena.graph.checkpoint.entity.GraphDefinitionEntity;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.entity.GraphVersionEntity;
import com.athena.graph.checkpoint.entity.ThreadBranchEntity;
import com.athena.graph.checkpoint.entity.ThreadEntity;
import com.athena.graph.checkpoint.enums.GraphKind;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.checkpoint.enums.GraphRunTriggerType;
import com.athena.graph.checkpoint.enums.GraphVersionStatus;
import com.athena.graph.checkpoint.enums.ThreadBranchStatus;
import com.athena.graph.checkpoint.mapper.GraphDefinitionMapper;
import com.athena.graph.checkpoint.mapper.GraphRunMapper;
import com.athena.graph.checkpoint.mapper.GraphVersionMapper;
import com.athena.graph.checkpoint.mapper.ThreadBranchMapper;
import com.athena.graph.checkpoint.mapper.ThreadMapper;
import com.athena.graph.declarative.CelExpressionEngine;
import com.athena.graph.declarative.DeclarativeGraphCompiler;
import com.athena.graph.declarative.GraphReferenceLookup;
import com.athena.graph.declarative.GraphSpecModels.CompileResult;
import com.athena.graph.declarative.GraphSpecModels.GraphDiagnostic;
import com.athena.graph.declarative.GraphSpecModels.GraphSpec;
import com.athena.graph.nodes.DeclarativeNodeActionRegistry;
import com.athena.graph.nodes.StandardNodeCatalog;
import com.athena.graph.declarative.GraphVersionResolver;
import com.athena.graph.studio.PublishedWorkflowModels.PublishedWorkflowListResponse;
import com.athena.graph.studio.PublishedWorkflowModels.PublishedWorkflowSummary;
import com.athena.web.DomainException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class StudioGraphService {

    private static final String HUMAN_TASK_NODE_TYPE = "human_task_node";

    private final GraphDefinitionMapper graphDefinitionMapper;
    private final GraphVersionMapper graphVersionMapper;
    private final ThreadMapper threadMapper;
    private final ThreadBranchMapper threadBranchMapper;
    private final GraphRunMapper graphRunMapper;
    private final DeclarativeGraphCompiler compiler;
    private final GraphReferenceLookup referenceLookup;
    private final GraphVersionResolver graphVersionResolver;
    private final StudioResourceCatalogPort resourceCatalogPort;

    @Autowired
    public StudioGraphService(
            GraphDefinitionMapper graphDefinitionMapper,
            GraphVersionMapper graphVersionMapper,
            ThreadMapper threadMapper,
            ThreadBranchMapper threadBranchMapper,
            GraphRunMapper graphRunMapper,
            CelExpressionEngine celEngine,
            DeclarativeNodeActionRegistry nodeActionRegistry,
            GraphReferenceLookup referenceLookup,
            GraphVersionResolver graphVersionResolver,
            StudioResourceCatalogPort resourceCatalogPort) {
        this.graphDefinitionMapper = graphDefinitionMapper;
        this.graphVersionMapper = graphVersionMapper;
        this.threadMapper = threadMapper;
        this.threadBranchMapper = threadBranchMapper;
        this.graphRunMapper = graphRunMapper;
        this.compiler = new DeclarativeGraphCompiler(celEngine, nodeActionRegistry);
        this.referenceLookup = referenceLookup;
        this.graphVersionResolver = graphVersionResolver;
        this.resourceCatalogPort = resourceCatalogPort;
    }

    public Map<String, Object> getCatalog() {
        Map<String, Object> result = new LinkedHashMap<>(StandardNodeCatalog.catalogPayload());
        List<GraphDefinitionEntity> defs = graphDefinitionMapper.listDefinitions(null, null, 200, 0);
        List<Map<String, Object>> publishedGraphs = new ArrayList<>();
        for (GraphDefinitionEntity def : defs) {
            if (def.getActiveVersionId() == null) {
                continue;
            }
            publishedGraphs.add(Map.of(
                    "id", def.getId(),
                    "slug", def.getSlug(),
                    "name", def.getName(),
                    "kind", def.getKind().name(),
                    "active_version_id", def.getActiveVersionId()));
        }
        result.put("published_graphs", publishedGraphs);
        result.put("templates", BuiltInDeclarativeTemplateCatalog.catalogPayload());
        result.put("model_profiles", resourceCatalogPort.listModelProfiles());
        result.put("prompt_versions", resourceCatalogPort.listPromptVersions());
        result.put("tools", resourceCatalogPort.listTools());
        return result;
    }

    public PublishedWorkflowListResponse listPublishedDeclarativeWorkflows() {
        List<GraphDefinitionEntity> defs =
                graphDefinitionMapper.listPublishedDeclarativeDefinitions();
        if (defs.isEmpty()) {
            return new PublishedWorkflowListResponse(List.of());
        }
        List<String> versionIds = defs.stream()
                .map(GraphDefinitionEntity::getActiveVersionId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        Map<String, GraphVersionEntity> versionsById = graphVersionMapper.selectBatchIds(versionIds)
                .stream()
                .collect(Collectors.toMap(GraphVersionEntity::getId, v -> v));
        List<PublishedWorkflowSummary> items = new ArrayList<>(defs.size());
        for (GraphDefinitionEntity def : defs) {
            GraphVersionEntity active = versionsById.get(def.getActiveVersionId());
            if (active == null || active.getStatus() != GraphVersionStatus.PUBLISHED) {
                continue;
            }
            items.add(toPublishedWorkflowSummary(def, active));
        }
        return new PublishedWorkflowListResponse(items);
    }

    private static PublishedWorkflowSummary toPublishedWorkflowSummary(
            GraphDefinitionEntity def, GraphVersionEntity active) {
        GraphSpec spec = active.getSpec();
        int nodeCount = spec != null && spec.nodes() != null ? spec.nodes().size() : 0;
        boolean hasHumanTask = spec != null
                && spec.nodes() != null
                && spec.nodes().stream().anyMatch(n -> HUMAN_TASK_NODE_TYPE.equals(n.type()));
        return new PublishedWorkflowSummary(
                def.getId(),
                def.getSlug(),
                def.getName(),
                def.getDescription() == null ? "" : def.getDescription(),
                active.getId(),
                nodeCount,
                hasHumanTask);
    }

    public Map<String, Object> listGraphs(String kind, String keyword, int limit, int offset) {
        int safeLimit = Math.min(Math.max(1, limit), 100);
        int safeOffset = Math.max(0, offset);
        List<GraphDefinitionEntity> items = graphDefinitionMapper.listDefinitions(kind, keyword, safeLimit, safeOffset);
        long total = graphDefinitionMapper.countDefinitions(kind, keyword);
        List<Map<String, Object>> summaries = new ArrayList<>(items.size());
        for (GraphDefinitionEntity def : items) {
            GraphVersionEntity draft = graphVersionMapper.selectLatestDraft(def.getId());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", def.getId());
            row.put("slug", def.getSlug());
            row.put("name", def.getName());
            row.put("description", def.getDescription() == null ? "" : def.getDescription());
            row.put("kind", def.getKind().name());
            row.put("active_version_id", def.getActiveVersionId());
            row.put("has_draft", draft != null);
            row.put("draft_version_id", draft == null ? null : draft.getId());
            row.put("updated_at", def.getUpdatedAt());
            summaries.add(row);
        }
        return Map.of("items", summaries, "total", total, "limit", safeLimit, "offset", safeOffset);
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> createGraph(
            String actorId, String slug, String name, String description, Map<String, Object> initialSpec) {
        if (slug == null || slug.isBlank() || name == null || name.isBlank()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "slug_and_name_required");
        }
        String normalizedSlug = slug.trim();
        if (graphDefinitionMapper.selectBySlug(normalizedSlug) != null) {
            throw new DomainException(HttpStatus.CONFLICT, "graph_slug_exists");
        }
        Instant now = Instant.now();
        GraphDefinitionEntity def = new GraphDefinitionEntity();
        def.setId(Ids.newId("grd"));
        def.setSlug(normalizedSlug);
        def.setName(name.trim());
        def.setDescription(description == null ? "" : description.trim());
        def.setKind(GraphKind.DECLARATIVE);
        def.setActiveVersionId(null);
        def.setCreatedBy(actorId);
        def.setCreatedAt(now);
        def.setUpdatedAt(now);
        graphDefinitionMapper.insert(def);

        Map<String, Object> specMap;
        if (initialSpec != null && !initialSpec.isEmpty()) {
            specMap = new LinkedHashMap<>(initialSpec);
            specMap.put("slug", normalizedSlug);
            specMap.put("name", name.trim());
        } else {
            specMap = defaultBlankSpec(normalizedSlug, name.trim());
        }
        GraphSpec parsed = compiler.fromMap(specMap);
        CompileResult compileResult = compiler.compile("draft", parsed, referenceLookup, false);
        String hash = compileResult.irSha256() == null || compileResult.irSha256().isBlank()
                ? Hashes.sha256Hex(normalizedSlug + ":v1")
                : compileResult.irSha256();

        GraphVersionEntity version = new GraphVersionEntity();
        version.setId(Ids.newId("grv"));
        version.setGraphId(def.getId());
        version.setVersionNo(1);
        version.setSpec(parsed);
        version.setIrSha256(hash);
        version.setStatus(GraphVersionStatus.DRAFT);
        version.setCreatedBy(actorId);
        version.setChangeSummary("Initial draft");
        version.setUiLayout(extractUiLayout(specMap));
        version.setDiagnostics(compileResult.diagnostics());
        version.setCreatedAt(now);
        version.setUpdatedAt(now);
        graphVersionMapper.insert(version);
        return getGraphDetail(def.getId(), version.getId());
    }

    public Map<String, Object> getGraphDetail(String graphId, String versionId) {
        GraphDefinitionEntity def = requireGraph(graphId);
        List<GraphVersionEntity> versions = graphVersionMapper.listByGraphId(graphId);
        GraphVersionEntity selected = selectVersion(versions, versionId, def.getActiveVersionId());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", def.getId());
        out.put("slug", def.getSlug());
        out.put("name", def.getName());
        out.put("description", def.getDescription() == null ? "" : def.getDescription());
        out.put("kind", def.getKind().name());
        out.put("active_version_id", def.getActiveVersionId());
        out.put("versions", versions.stream().map(this::toVersionSummary).toList());
        out.put("selected_version", selected == null ? null : toVersionDetail(selected));
        return out;
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> saveDraft(
            String actorId,
            String graphId,
            Map<String, Object> specMap,
            Map<String, Object> uiLayout,
            String changeSummary) {
        GraphDefinitionEntity def = requireGraph(graphId);
        if (def.getKind() == GraphKind.CODE) {
            throw new DomainException(HttpStatus.CONFLICT, "code_graph_read_only");
        }
        GraphSpec parsed = compiler.fromMap(specMap);
        CompileResult compileResult = compiler.compile("draft", parsed, referenceLookup, false);
        String hash = compileResult.irSha256() == null || compileResult.irSha256().isBlank()
                ? Hashes.sha256Hex(graphId + ":" + System.currentTimeMillis())
                : compileResult.irSha256();
        List<GraphDiagnostic> diagnostics = compileResult.diagnostics();
        Instant now = Instant.now();
        GraphVersionEntity draft = graphVersionMapper.selectLatestDraft(graphId);
        if (draft == null) {
            draft = new GraphVersionEntity();
            draft.setId(Ids.newId("grv"));
            draft.setGraphId(graphId);
            draft.setVersionNo(graphVersionMapper.selectMaxVersionNo(graphId) + 1);
            draft.setStatus(GraphVersionStatus.DRAFT);
            draft.setCreatedBy(actorId);
            draft.setCreatedAt(now);
            draft.setSpec(parsed);
            draft.setIrSha256(hash);
            draft.setUiLayout(uiLayout == null ? Map.of() : uiLayout);
            draft.setDiagnostics(diagnostics);
            draft.setChangeSummary(changeSummary == null ? "" : changeSummary);
            draft.setUpdatedAt(now);
            graphVersionMapper.insert(draft);
        } else {
            draft.setSpec(parsed);
            draft.setIrSha256(hash);
            draft.setUiLayout(uiLayout == null ? Map.of() : uiLayout);
            draft.setDiagnostics(diagnostics);
            draft.setChangeSummary(changeSummary == null ? draft.getChangeSummary() : changeSummary);
            draft.setUpdatedAt(now);
            graphVersionMapper.updateById(draft);
        }
        def.setUpdatedAt(now);
        graphDefinitionMapper.updateById(def);
        return Map.of(
                "version_id", draft.getId(),
                "version_no", draft.getVersionNo(),
                "valid", compileResult.valid(),
                "diagnostics", diagnostics);
    }

    public Map<String, Object> validateSpec(String graphId, Map<String, Object> specMap) {
        requireGraph(graphId);
        GraphSpec parsed = compiler.fromMap(specMap);
        CompileResult result = compiler.compile("validate", parsed, referenceLookup, true);
        return Map.of(
                "valid", result.valid(),
                "ir_sha256", result.irSha256() == null ? "" : result.irSha256(),
                "diagnostics", result.diagnostics());
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> publishDraft(String actorId, String graphId, String changeSummary) {
        GraphDefinitionEntity def = requireGraph(graphId);
        if (def.getKind() == GraphKind.CODE) {
            throw new DomainException(HttpStatus.CONFLICT, "code_graph_read_only");
        }
        GraphVersionEntity draft = graphVersionMapper.selectLatestDraft(graphId);
        if (draft == null) {
            throw new DomainException(HttpStatus.CONFLICT, "no_draft_to_publish");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> draftSpecMap = draft.getSpec() == null
                ? Map.of()
                : com.athena.config.JacksonConfig.sharedJsonMapper().convertValue(draft.getSpec(), Map.class);
        Map<String, Object> lockedSpec = lockSubgraphVersions(draftSpecMap);
        GraphSpec parsed = compiler.fromMap(lockedSpec);
        CompileResult result = compiler.compile(draft.getId(), parsed, referenceLookup, true);
        List<GraphDiagnostic> diagnostics = result.diagnostics();
        if (!result.valid()) {
            draft.setDiagnostics(diagnostics);
            draft.setUpdatedAt(Instant.now());
            graphVersionMapper.updateById(draft);
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "graph_compile_failed");
        }
        Instant now = Instant.now();
        draft.setSpec(parsed);
        draft.setIrSha256(result.irSha256());
        draft.setStatus(GraphVersionStatus.PUBLISHED);
        draft.setPublishedAt(now);
        draft.setChangeSummary(changeSummary == null ? draft.getChangeSummary() : changeSummary);
        draft.setDiagnostics(diagnostics);
        draft.setUpdatedAt(now);
        graphVersionMapper.updateById(draft);

        def.setActiveVersionId(draft.getId());
        def.setUpdatedAt(now);
        graphDefinitionMapper.updateById(def);
        graphVersionResolver.evict(draft.getId());
        return Map.of(
                "graph_id", def.getId(),
                "version_id", draft.getId(),
                "version_no", draft.getVersionNo(),
                "ir_sha256", draft.getIrSha256(),
                "status", draft.getStatus().name(),
                "diagnostics", diagnostics);
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> activateVersion(String graphId, String versionId) {
        GraphDefinitionEntity def = requireGraph(graphId);
        GraphVersionEntity version = graphVersionMapper.selectById(versionId);
        if (version == null || !graphId.equals(version.getGraphId())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "graph_version_not_found");
        }
        if (version.getStatus() != GraphVersionStatus.PUBLISHED) {
            throw new DomainException(HttpStatus.CONFLICT, "only_published_version_can_be_activated");
        }
        def.setActiveVersionId(version.getId());
        def.setUpdatedAt(Instant.now());
        graphDefinitionMapper.updateById(def);
        return Map.of("graph_id", def.getId(), "active_version_id", version.getId());
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> createTestRun(
            String actorId,
            String graphId,
            String versionId,
            String modelProfileId,
            Map<String, Object> inputPayload) {
        GraphDefinitionEntity def = requireGraph(graphId);
        String effectiveVersionId = versionId != null && !versionId.isBlank()
                ? versionId.trim()
                : def.getActiveVersionId();
        if (effectiveVersionId == null || effectiveVersionId.isBlank()) {
            throw new DomainException(HttpStatus.CONFLICT, "graph_has_no_published_version");
        }
        Instant now = Instant.now();
        ThreadEntity thread = new ThreadEntity();
        thread.setId(Ids.newId("thr"));
        thread.setSessionId(null);
        thread.setOwnerId(actorId);
        thread.setDefaultGraphVersionId(effectiveVersionId);
        thread.setCreatedAt(now);
        thread.setUpdatedAt(now);
        threadMapper.insert(thread);

        ThreadBranchEntity branch = new ThreadBranchEntity();
        branch.setId(Ids.newId("br"));
        branch.setThreadId(thread.getId());
        branch.setName("studio-test");
        branch.setGraphVersionId(effectiveVersionId);
        branch.setStatus(ThreadBranchStatus.ACTIVE);
        branch.setCreatedAt(now);
        branch.setUpdatedAt(now);
        threadBranchMapper.insert(branch);

        thread.setActiveBranchId(branch.getId());
        threadMapper.updateById(thread);

        GraphRunEntity run = new GraphRunEntity();
        run.setId(Ids.newId("grn"));
        run.setThreadId(thread.getId());
        run.setBranchId(branch.getId());
        run.setGraphVersionId(effectiveVersionId);
        run.setTriggerType(GraphRunTriggerType.USER_MESSAGE);
        run.setTriggerPayload(inputPayload == null ? Map.of() : inputPayload);
        run.setStatus(GraphRunStatus.QUEUED);
        run.setOrigin("user");
        run.setOwnerId(actorId);
        run.setModelProfileId(modelProfileId);
        run.setExecutionEpoch(0L);
        run.setMaxAttempts(3);
        run.setQueuedAt(now);
        run.setCreatedAt(now);
        run.setUpdatedAt(now);
        graphRunMapper.insert(run);

        return Map.of(
                "thread_id", thread.getId(),
                "branch_id", branch.getId(),
                "run_id", run.getId(),
                "graph_version_id", effectiveVersionId,
                "status", run.getStatus().value());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> lockSubgraphVersions(Map<String, Object> rawSpec) {
        if (rawSpec == null) {
            return Map.of();
        }
        Map<String, Object> copy = new LinkedHashMap<>(rawSpec);
        if (!(copy.get("nodes") instanceof List<?> nodes)) {
            return copy;
        }
        List<Map<String, Object>> lockedNodes = new ArrayList<>(nodes.size());
        for (Object obj : nodes) {
            if (!(obj instanceof Map<?, ?> nodeMap)) {
                continue;
            }
            Map<String, Object> nodeCopy = new LinkedHashMap<>((Map<String, Object>) nodeMap);
            if ("subgraph_node".equals(nodeCopy.get("type"))
                    && nodeCopy.get("config") instanceof Map<?, ?> cfgMap) {
                Map<String, Object> cfgCopy = new LinkedHashMap<>((Map<String, Object>) cfgMap);
                Object ver = cfgCopy.get("graph_version_id");
                Object slug = cfgCopy.get("graph_slug");
                if ((ver == null || String.valueOf(ver).isBlank()) && slug instanceof String s && !s.isBlank()) {
                    referenceLookup.findLatestPublishedSubgraphBySlug(s.trim())
                            .ifPresent(ref -> cfgCopy.put("graph_version_id", ref.versionId()));
                }
                nodeCopy.put("config", cfgCopy);
            }
            lockedNodes.add(nodeCopy);
        }
        copy.put("nodes", lockedNodes);
        return copy;
    }

    private GraphDefinitionEntity requireGraph(String graphId) {
        GraphDefinitionEntity def = graphDefinitionMapper.selectById(graphId);
        if (def == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "graph_not_found");
        }
        return def;
    }

    private GraphVersionEntity selectVersion(
            List<GraphVersionEntity> versions, String requestedId, String activeVersionId) {
        if (versions.isEmpty()) {
            return null;
        }
        String target = requestedId != null && !requestedId.isBlank() ? requestedId : activeVersionId;
        if (target != null) {
            for (GraphVersionEntity v : versions) {
                if (target.equals(v.getId())) {
                    return v;
                }
            }
        }
        return versions.getFirst();
    }

    private Map<String, Object> toVersionSummary(GraphVersionEntity v) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", v.getId());
        map.put("version_no", v.getVersionNo());
        map.put("status", v.getStatus().name());
        map.put("ir_sha256", v.getIrSha256());
        map.put("change_summary", v.getChangeSummary() == null ? "" : v.getChangeSummary());
        map.put("published_at", v.getPublishedAt());
        map.put("updated_at", v.getUpdatedAt());
        return map;
    }

    private Map<String, Object> toVersionDetail(GraphVersionEntity v) {
        Map<String, Object> map = new LinkedHashMap<>(toVersionSummary(v));
        map.put("spec", v.getSpec() == null ? Map.of() : v.getSpec());
        map.put("ui_layout", v.getUiLayout() == null ? Map.of() : v.getUiLayout());
        map.put("diagnostics", v.getDiagnostics() == null ? List.of() : v.getDiagnostics());
        return map;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> extractUiLayout(Map<String, Object> specMap) {
        Object raw = specMap.get("ui_layout");
        return raw instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    private Map<String, Object> defaultBlankSpec(String slug, String name) {
        return Map.of(
                "schema_version", 1,
                "slug", slug,
                "name", name,
                "entry_node", "start_compact",
                "recursion_limit", 24,
                "channels", Map.of(
                        "working_context", Map.of("type", "last_value", "schema_version", 1),
                        "risk_level", Map.of("type", "last_value", "schema_version", 1)),
                "nodes", List.of(
                        Map.of(
                                "id", "start_compact",
                                "type", "context_compact_node",
                                "label", "上下文压缩",
                                "config", Map.of("trigger_ratio", 0.75, "target_ratio", 0.5, "output_channel", "working_context"))),
                "edges", List.of(
                        Map.of("id", "e1", "from", "start_compact", "to", "__END__", "kind", "STATIC")));
    }
}
