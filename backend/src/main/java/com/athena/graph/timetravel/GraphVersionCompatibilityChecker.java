package com.athena.graph.timetravel;

import com.athena.graph.checkpoint.entity.CheckpointEntity;
import com.athena.graph.checkpoint.entity.GraphDefinitionEntity;
import com.athena.graph.checkpoint.entity.GraphVersionEntity;
import com.athena.graph.checkpoint.enums.GraphKind;
import com.athena.graph.checkpoint.enums.GraphVersionStatus;
import com.athena.graph.checkpoint.mapper.GraphDefinitionMapper;
import com.athena.graph.checkpoint.mapper.GraphVersionMapper;
import com.athena.graph.core.Channel;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.Send;
import com.athena.graph.declarative.GraphSpecModels.ChannelSpec;
import com.athena.graph.declarative.GraphSpecModels.GraphSpec;
import com.athena.graph.declarative.GraphSpecModels.NodeSpec;
import com.athena.graph.declarative.GraphVersionResolver;
import com.athena.web.DomainException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
public class GraphVersionCompatibilityChecker {

    public enum MigrationMode {
        MESSAGE_BOUNDARY,
        MID_GRAPH_RESUME
    }

    public record CompatibilityIssue(String code, String severity, String detail) {
    }

    public record CompatibilityResult(
            boolean compatible,
            boolean requiresConfirmation,
            List<CompatibilityIssue> issues) {

        public static CompatibilityResult ok() {
            return new CompatibilityResult(true, false, List.of());
        }
    }

    private record ChannelSignature(String typeOrCodec, int schemaVersion, boolean ephemeral) {
    }

    private final GraphVersionMapper graphVersionMapper;
    private final GraphDefinitionMapper graphDefinitionMapper;
    private final GraphVersionResolver graphVersionResolver;

    @Autowired
    public GraphVersionCompatibilityChecker(
            GraphVersionMapper graphVersionMapper,
            GraphDefinitionMapper graphDefinitionMapper,
            GraphVersionResolver graphVersionResolver) {
        this.graphVersionMapper = graphVersionMapper;
        this.graphDefinitionMapper = graphDefinitionMapper;
        this.graphVersionResolver = graphVersionResolver;
    }

    public CompatibilityResult check(
            CheckpointEntity sourceCheckpoint,
            String sourceGraphVersionId,
            String targetGraphVersionId,
            MigrationMode mode,
            String targetNodeOverride) {
        if (targetGraphVersionId == null || targetGraphVersionId.isBlank()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "target_graph_version_id_required");
        }
        String targetId = targetGraphVersionId.trim();
        GraphVersionEntity targetEntity = requirePublishedVersion(targetId);
        CompiledGraph targetCompiled = resolveCompiledIfDeclarative(targetEntity, true);

        if (sourceGraphVersionId != null && sourceGraphVersionId.trim().equals(targetId)) {
            return CompatibilityResult.ok();
        }

        GraphVersionEntity sourceEntity = sourceGraphVersionId == null || sourceGraphVersionId.isBlank()
                ? null
                : graphVersionMapper.selectById(sourceGraphVersionId.trim());
        CompiledGraph sourceCompiled = sourceEntity == null
                ? null
                : resolveCompiledIfDeclarative(sourceEntity, false);

        Map<String, ChannelSignature> sourceChannels = extractChannels(sourceCompiled, sourceEntity);
        Map<String, ChannelSignature> targetChannels = extractChannels(targetCompiled, targetEntity);

        List<CompatibilityIssue> issues = new ArrayList<>();
        checkMissingCheckpointChannels(sourceCheckpoint, targetChannels.keySet(), issues);
        checkChannelContractChanges(sourceChannels, targetChannels, issues);
        if (mode == MigrationMode.MID_GRAPH_RESUME) {
            checkResumeNodeReachability(sourceCheckpoint, targetCompiled, targetEntity, targetNodeOverride, issues);
        }
        checkSubgraphVersionDrift(sourceEntity, targetEntity, issues);

        boolean requiresConfirmation = !issues.isEmpty();
        return new CompatibilityResult(issues.isEmpty(), requiresConfirmation, List.copyOf(issues));
    }

    private GraphVersionEntity requirePublishedVersion(String versionId) {
        GraphVersionEntity version = graphVersionMapper.selectById(versionId);
        if (version == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "target_graph_version_not_found");
        }
        if (version.getStatus() != GraphVersionStatus.PUBLISHED) {
            throw new DomainException(HttpStatus.CONFLICT, "target_graph_version_not_published");
        }
        return version;
    }

    private CompiledGraph resolveCompiledIfDeclarative(GraphVersionEntity version, boolean failIfInvalid) {
        if (graphVersionResolver == null) {
            return null;
        }
        boolean isCodeGraph = isCodeGraph(version);
        if (isCodeGraph) {
            return null;
        }
        Optional<CompiledGraph> compiled = graphVersionResolver.resolveByVersionId(version.getId());
        if (compiled.isEmpty() && failIfInvalid) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "target_graph_version_compile_failed");
        }
        return compiled.orElse(null);
    }

    private boolean isCodeGraph(GraphVersionEntity version) {
        if (graphDefinitionMapper == null || version == null || version.getGraphId() == null) {
            return false;
        }
        GraphDefinitionEntity def = graphDefinitionMapper.selectById(version.getGraphId());
        return def != null && def.getKind() == GraphKind.CODE;
    }

    private static Map<String, ChannelSignature> extractChannels(
            CompiledGraph compiled, GraphVersionEntity entity) {
        Map<String, ChannelSignature> result = new LinkedHashMap<>();
        if (compiled != null && compiled.channels() != null) {
            for (Map.Entry<String, Channel<?, ?>> entry : compiled.channels().entrySet()) {
                Channel<?, ?> ch = entry.getValue();
                String sig = ch.stateType().getName() + ":" + ch.codecId();
                result.put(entry.getKey(), new ChannelSignature(sig, ch.schemaVersion(), ch.isEphemeral()));
            }
            return result;
        }
        if (entity != null && entity.getSpec() != null && entity.getSpec().channels() != null) {
            for (Map.Entry<String, ChannelSpec> entry : entity.getSpec().channels().entrySet()) {
                ChannelSpec spec = entry.getValue();
                String type = spec.type() == null ? "last_value" : spec.type();
                String reducer = spec.reducer() == null ? "" : spec.reducer();
                int schemaVer = spec.schemaVersion() == null ? 1 : spec.schemaVersion();
                boolean ephemeral = "ephemeral".equalsIgnoreCase(type);
                result.put(entry.getKey(), new ChannelSignature(type + ":" + reducer, schemaVer, ephemeral));
            }
        }
        return result;
    }

    private static void checkMissingCheckpointChannels(
            CheckpointEntity sourceCheckpoint,
            Set<String> targetChannelNames,
            List<CompatibilityIssue> issues) {
        if (sourceCheckpoint == null || sourceCheckpoint.getChannelVersions() == null
                || targetChannelNames.isEmpty()) {
            return;
        }
        for (String channelName : sourceCheckpoint.getChannelVersions().keySet()) {
            if (!targetChannelNames.contains(channelName)) {
                issues.add(new CompatibilityIssue(
                        "missing_channel_in_target",
                        "WARNING",
                        "channel '" + channelName + "' exists in checkpoint but is missing in target graph"));
            }
        }
    }

    private static void checkChannelContractChanges(
            Map<String, ChannelSignature> sourceChannels,
            Map<String, ChannelSignature> targetChannels,
            List<CompatibilityIssue> issues) {
        if (sourceChannels.isEmpty() || targetChannels.isEmpty()) {
            return;
        }
        for (Map.Entry<String, ChannelSignature> entry : sourceChannels.entrySet()) {
            ChannelSignature targetSig = targetChannels.get(entry.getKey());
            if (targetSig == null) {
                continue;
            }
            ChannelSignature sourceSig = entry.getValue();
            if (!Objects.equals(sourceSig.typeOrCodec(), targetSig.typeOrCodec())
                    || sourceSig.schemaVersion() != targetSig.schemaVersion()
                    || sourceSig.ephemeral() != targetSig.ephemeral()) {
                issues.add(new CompatibilityIssue(
                        "channel_contract_changed",
                        "WARNING",
                        "channel '" + entry.getKey() + "' contract changed from "
                                + sourceSig + " to " + targetSig));
            }
        }
    }

    private static void checkResumeNodeReachability(
            CheckpointEntity sourceCheckpoint,
            CompiledGraph targetCompiled,
            GraphVersionEntity targetEntity,
            String targetNodeOverride,
            List<CompatibilityIssue> issues) {
        Set<String> targetNodes = extractNodeIds(targetCompiled, targetEntity);
        if (targetNodes.isEmpty()) {
            return;
        }
        if (targetNodeOverride != null && !targetNodeOverride.isBlank()
                && !targetNodes.contains(targetNodeOverride.trim())) {
            issues.add(new CompatibilityIssue(
                    "frontier_node_missing_in_target",
                    "WARNING",
                    "target node override '" + targetNodeOverride.trim() + "' is missing in target graph"));
        }
        if (sourceCheckpoint != null && sourceCheckpoint.getNextFrontier() != null
                && sourceCheckpoint.getNextFrontier().sends() != null) {
            for (Send send : sourceCheckpoint.getNextFrontier().sends()) {
                if (send.targetNode() != null && !targetNodes.contains(send.targetNode())) {
                    issues.add(new CompatibilityIssue(
                            "frontier_node_missing_in_target",
                            "WARNING",
                            "frontier node '" + send.targetNode() + "' is missing in target graph"));
                }
            }
        }
    }

    private static Set<String> extractNodeIds(CompiledGraph compiled, GraphVersionEntity entity) {
        if (compiled != null && compiled.nodes() != null) {
            return compiled.nodes().keySet();
        }
        if (entity != null && entity.getSpec() != null && entity.getSpec().nodes() != null) {
            Set<String> ids = new java.util.LinkedHashSet<>();
            for (NodeSpec node : entity.getSpec().nodes()) {
                if (node != null && node.id() != null) {
                    ids.add(node.id());
                }
            }
            return ids;
        }
        return Set.of();
    }

    private static void checkSubgraphVersionDrift(
            GraphVersionEntity sourceEntity,
            GraphVersionEntity targetEntity,
            List<CompatibilityIssue> issues) {
        Map<String, String> sourceSubgraphs = extractSubgraphVersions(sourceEntity == null ? null : sourceEntity.getSpec());
        Map<String, String> targetSubgraphs = extractSubgraphVersions(targetEntity == null ? null : targetEntity.getSpec());
        for (Map.Entry<String, String> entry : sourceSubgraphs.entrySet()) {
            String targetSubVer = targetSubgraphs.get(entry.getKey());
            if (targetSubVer != null && !targetSubVer.equals(entry.getValue())) {
                issues.add(new CompatibilityIssue(
                        "subgraph_version_changed",
                        "WARNING",
                        "subgraph node '" + entry.getKey() + "' version changed from "
                                + entry.getValue() + " to " + targetSubVer));
            }
        }
    }

    private static Map<String, String> extractSubgraphVersions(GraphSpec spec) {
        Map<String, String> map = new LinkedHashMap<>();
        if (spec == null || spec.nodes() == null) {
            return map;
        }
        for (NodeSpec node : spec.nodes()) {
            if (node == null || !"subgraph_node".equals(node.type()) || node.config() == null) {
                continue;
            }
            Object rawVer = node.config().get("graph_version_id");
            if (rawVer instanceof String ver && !ver.isBlank()) {
                map.put(node.id(), ver.trim());
            }
        }
        return map;
    }
}
