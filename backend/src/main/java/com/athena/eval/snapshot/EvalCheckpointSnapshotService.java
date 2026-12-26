package com.athena.eval.snapshot;

import com.athena.common.Ids;
import com.athena.config.JacksonConfig;
import com.athena.eval.entity.EvalCaseDraftEntity;
import com.athena.eval.entity.EvalCheckpointSnapshotEntity;
import com.athena.eval.enums.EvalCaseKind;
import com.athena.eval.enums.EvalCaseSeverity;
import com.athena.eval.enums.EvalGraderRule;
import com.athena.eval.enums.EvalGraderType;
import com.athena.eval.mapper.EvalCaseDraftMapper;
import com.athena.eval.mapper.EvalCheckpointSnapshotMapper;
import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.athena.eval.model.EvalCaseModels.ContextSetup;
import com.athena.eval.model.EvalCaseModels.GraderSpec;
import com.athena.eval.model.EvalModels.RedactionHit;
import com.athena.eval.service.EvalAuthHelper;
import com.athena.eval.service.EvalPiiRedactor;
import com.athena.eval.snapshot.EvalSnapshotModels.ArtifactPreviewItem;
import com.athena.eval.snapshot.EvalSnapshotModels.CheckpointPreviewRequest;
import com.athena.eval.snapshot.EvalSnapshotModels.CheckpointPreviewResponse;
import com.athena.eval.snapshot.EvalSnapshotModels.CheckpointSnapshotCreateRequest;
import com.athena.eval.snapshot.EvalSnapshotModels.CheckpointSnapshotResponse;
import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.graph.checkpoint.entity.CheckpointBlobEntity;
import com.athena.graph.checkpoint.entity.CheckpointEntity;
import com.athena.graph.checkpoint.entity.GraphArtifactEntity;
import com.athena.graph.checkpoint.enums.CheckpointStatus;
import com.athena.graph.checkpoint.mapper.CheckpointBlobMapper;
import com.athena.graph.checkpoint.mapper.CheckpointMapper;
import com.athena.graph.checkpoint.mapper.GraphArtifactMapper;
import com.athena.graph.checkpoint.model.BlobKey;
import com.athena.graph.projection.RunStepMetricEntity;
import com.athena.graph.projection.RunStepMetricMapper;
import com.athena.graph.projection.ToolCallAuditEntity;
import com.athena.graph.projection.ToolCallAuditMapper;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class EvalCheckpointSnapshotService {

    private static final Pattern ARTIFACT_ID_PATTERN = Pattern.compile("art_[A-Za-z0-9_-]{8,}");

    private final CheckpointMapper checkpointMapper;
    private final CheckpointBlobMapper checkpointBlobMapper;
    private final GraphArtifactMapper graphArtifactMapper;
    private final GraphArtifactStore graphArtifactStore;
    private final RunStepMetricMapper stepMetricMapper;
    private final ToolCallAuditMapper toolCallAuditMapper;
    private final EvalCheckpointSnapshotMapper snapshotMapper;
    private final EvalCaseDraftMapper caseDraftMapper;
    private final Clock clock;
    private final ObjectMapper objectMapper = JacksonConfig.sharedJsonMapper();

    @Autowired
    public EvalCheckpointSnapshotService(
            CheckpointMapper checkpointMapper,
            CheckpointBlobMapper checkpointBlobMapper,
            GraphArtifactMapper graphArtifactMapper,
            @Nullable GraphArtifactStore graphArtifactStore,
            RunStepMetricMapper stepMetricMapper,
            ToolCallAuditMapper toolCallAuditMapper,
            EvalCheckpointSnapshotMapper snapshotMapper,
            EvalCaseDraftMapper caseDraftMapper,
            Clock clock) {
        this.checkpointMapper = checkpointMapper;
        this.checkpointBlobMapper = checkpointBlobMapper;
        this.graphArtifactMapper = graphArtifactMapper;
        this.graphArtifactStore = graphArtifactStore;
        this.stepMetricMapper = stepMetricMapper;
        this.toolCallAuditMapper = toolCallAuditMapper;
        this.snapshotMapper = snapshotMapper;
        this.caseDraftMapper = caseDraftMapper;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public CheckpointPreviewResponse previewCheckpoint(AuthContext actor, CheckpointPreviewRequest req) {
        EvalAuthHelper.requireSuperAdmin(actor);
        if (req == null || isBlank(req.threadId()) || isBlank(req.checkpointId())) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_checkpoint_ref_required");
        }
        String ns = req.checkpointNs() == null ? "" : req.checkpointNs().trim();
        boolean applyRedaction = !Boolean.FALSE.equals(req.applyRedaction());
        SnapshotBundle bundle = collectBundle(req.threadId().trim(), req.checkpointId().trim(), ns, applyRedaction, req.customStatePatch());

        List<ArtifactPreviewItem> artifactItems = bundle.artifacts().stream()
                .map(EvalCheckpointSnapshotService::toArtifactPreview)
                .toList();
        List<String> subNamespaces = bundle.subgraphSnapshots().stream()
                .map(m -> String.valueOf(m.getOrDefault("checkpoint_ns", "")))
                .filter(s -> !s.isBlank())
                .toList();
        List<GraderSpec> suggested = buildSuggestedGraders(bundle.checkpoint());

        return new CheckpointPreviewResponse(
                bundle.checkpoint().getThreadId(),
                bundle.checkpoint().getCheckpointId(),
                ns,
                bundle.checkpoint().getGraphVersionId(),
                bundle.checkpoint().getSuperstep(),
                applyRedaction,
                bundle.redactionHits(),
                bundle.decodedChannels(),
                artifactItems,
                subNamespaces,
                suggested);
    }

    @Transactional(rollbackFor = Exception.class)
    public CheckpointSnapshotResponse createSnapshot(AuthContext actor, CheckpointSnapshotCreateRequest req) {
        EvalAuthHelper.requireSuperAdmin(actor);
        return createSnapshotInternal(actor.user().id(), req);
    }

    @Transactional(rollbackFor = Exception.class)
    public CheckpointSnapshotResponse createSnapshotInternal(String actorId, CheckpointSnapshotCreateRequest req) {
        if (req == null || isBlank(req.threadId()) || isBlank(req.checkpointId())) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_checkpoint_ref_required");
        }
        String ns = req.checkpointNs() == null ? "" : req.checkpointNs().trim();
        boolean applyRedaction = !Boolean.FALSE.equals(req.applyRedaction());
        SnapshotBundle bundle = collectBundle(
                req.threadId().trim(), req.checkpointId().trim(), ns, applyRedaction, req.customStatePatch());
        CheckpointEntity ck = bundle.checkpoint();
        Instant now = clock.instant();

        Map<String, Object> nextFrontierMap = encodeNextFrontier(ck);
        Map<String, Object> channelVersionsMap = new LinkedHashMap<>();
        if (ck.getChannelVersions() != null) {
            ck.getChannelVersions().forEach(channelVersionsMap::put);
        }

        List<Map<String, Object>> redactionSummary = bundle.redactionHits().stream()
                .map(h -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("type", h.type());
                    m.put("placeholder", h.placeholder());
                    m.put("count", h.count());
                    return m;
                })
                .toList();

        EvalCheckpointSnapshotEntity entity = new EvalCheckpointSnapshotEntity();
        entity.setId(Ids.newId("esnap"));
        entity.setSourceThreadId(ck.getThreadId());
        entity.setSourceRunId(ck.getRunId());
        entity.setSourceCheckpointId(ck.getCheckpointId());
        entity.setSourceCheckpointNs(ns);
        entity.setSourceGraphVersionId(ck.getGraphVersionId());
        entity.setEntryNodeId(isBlank(req.targetNodeId()) ? null : req.targetNodeId().trim());
        entity.setSuperstep(ck.getSuperstep());
        entity.setRedactionApplied(applyRedaction);
        entity.setRedactionSummary(redactionSummary);
        entity.setChannelVersions(channelVersionsMap);
        entity.setCheckpointMetadata(bundle.redactedMetadata());
        entity.setNextFrontier(nextFrontierMap);
        entity.setBlobsBundle(bundle.blobsBundle());
        entity.setArtifactsBundle(bundle.artifacts());
        entity.setSubgraphSnapshots(bundle.subgraphSnapshots());
        entity.setCreatedBy(actorId);
        entity.setCreatedAt(now);
        snapshotMapper.insert(entity);

        String draftCaseId = null;
        if (!isBlank(req.datasetId())) {
            draftCaseId = createDraftCaseForSnapshot(entity, req, bundle, now);
        }
        return toResponse(entity, draftCaseId);
    }

    public CheckpointSnapshotResponse getSnapshot(AuthContext actor, String snapshotId) {
        EvalAuthHelper.requireSuperAdmin(actor);
        EvalCheckpointSnapshotEntity entity = requireSnapshot(snapshotId);
        return toResponse(entity, null);
    }

    public EvalCheckpointSnapshotEntity requireSnapshot(String snapshotId) {
        if (isBlank(snapshotId)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_checkpoint_snapshot_id_required");
        }
        EvalCheckpointSnapshotEntity entity = snapshotMapper.selectById(snapshotId.trim());
        if (entity == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "eval_checkpoint_snapshot_not_found");
        }
        return entity;
    }

    private String createDraftCaseForSnapshot(
            EvalCheckpointSnapshotEntity snapshot,
            CheckpointSnapshotCreateRequest req,
            SnapshotBundle bundle,
            Instant now) {
        EvalCaseDraftEntity draft = new EvalCaseDraftEntity();
        draft.setId(Ids.newId("ecd"));
        draft.setDatasetId(req.datasetId().trim());
        draft.setCaseKey(isBlank(req.caseKey()) ? "ckpt_" + snapshot.getId() : req.caseKey().trim());
        draft.setTitle(isBlank(req.title())
                ? "Checkpoint S" + snapshot.getSuperstep() + " (" + snapshot.getSourceCheckpointId() + ")"
                : req.title().trim());
        draft.setCategory(isBlank(req.category()) ? "checkpoint_fork" : req.category().trim());
        draft.setSeverity(req.severity() == null ? EvalCaseSeverity.NORMAL : req.severity());
        draft.setEnabled(true);
        draft.setCaseKind(EvalCaseKind.CHECKPOINT_FORK);
        draft.setCheckpointSnapshotId(snapshot.getId());
        draft.setSourceSessionId(null);
        draft.setContextSetup(ContextSetup.EMPTY);
        draft.setTurns(List.of());
        draft.setToolMocks(List.of());
        draft.setApprovalPolicy(ApprovalPolicy.EMPTY);
        draft.setGraders(req.graders() != null && !req.graders().isEmpty()
                ? req.graders()
                : buildSuggestedGraders(bundle.checkpoint()));
        draft.setSortOrder(0);
        draft.setCreatedAt(now);
        draft.setUpdatedAt(now);
        caseDraftMapper.insert(draft);
        return draft.getId();
    }

    private SnapshotBundle collectBundle(
            String threadId,
            String checkpointId,
            String ns,
            boolean applyRedaction,
            Map<String, Object> customStatePatch) {
        CheckpointEntity ck = checkpointMapper.selectByKey(threadId, ns, checkpointId);
        if (ck == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "checkpoint_not_found");
        }
        if (ck.getStatus() != CheckpointStatus.COMMITTED && ck.getStatus() != CheckpointStatus.INTERRUPTED) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_checkpoint_status_invalid");
        }

        List<RedactionHit> rawHits = new ArrayList<>();
        Map<String, Object> decodedChannels = new LinkedHashMap<>();
        Map<String, Object> blobsBundle = new LinkedHashMap<>();

        loadCheckpointBlobs(ck, threadId, ns, applyRedaction, rawHits, decodedChannels, blobsBundle);
        applyCustomStatePatch(customStatePatch, applyRedaction, rawHits, decodedChannels, blobsBundle);

        Map<String, Object> sourceMeta = ck.getMetadata() == null ? Map.of() : ck.getMetadata();
        Map<String, Object> redactedMetadata = applyRedaction
                ? castMap(EvalPiiRedactor.redactObject(sourceMeta, rawHits))
                : new LinkedHashMap<>(sourceMeta);

        List<Map<String, Object>> artifacts = collectArtifacts(threadId, decodedChannels, applyRedaction, rawHits);
        List<Map<String, Object>> subgraphSnapshots = collectSubgraphSnapshots(threadId, ns, applyRedaction, rawHits);
        @SuppressWarnings("unchecked")
        List<RedactionHit> mergedHits = EvalPiiRedactor.mergeHits(rawHits);

        return new SnapshotBundle(ck, decodedChannels, blobsBundle, redactedMetadata, artifacts, subgraphSnapshots, mergedHits);
    }

    private void loadCheckpointBlobs(
            CheckpointEntity ck,
            String threadId,
            String ns,
            boolean applyRedaction,
            List<RedactionHit> rawHits,
            Map<String, Object> decodedChannels,
            Map<String, Object> blobsBundle) {
        Map<String, Long> channelVersions = ck.getChannelVersions() == null ? Map.of() : ck.getChannelVersions();
        if (channelVersions.isEmpty()) {
            return;
        }
        List<BlobKey> keys = channelVersions.entrySet().stream()
                .map(e -> new BlobKey(e.getKey(), e.getValue()))
                .toList();
        for (CheckpointBlobEntity blob : checkpointBlobMapper.selectByKeys(threadId, ns, keys)) {
            Object decoded = decodeBlob(blob);
            Object processed = applyRedaction ? EvalPiiRedactor.redactObject(decoded, rawHits) : decoded;
            decodedChannels.put(blob.getChannelName(), processed);
            blobsBundle.put(blob.getChannelName(), buildBlobMeta(blob.getVersion(), blob.getCodec(), blob.getSchemaVersion(), processed));
        }
    }

    private void applyCustomStatePatch(
            Map<String, Object> customStatePatch,
            boolean applyRedaction,
            List<RedactionHit> rawHits,
            Map<String, Object> decodedChannels,
            Map<String, Object> blobsBundle) {
        if (customStatePatch == null || customStatePatch.isEmpty()) {
            return;
        }
        for (Map.Entry<String, Object> entry : customStatePatch.entrySet()) {
            Object processed = applyRedaction
                    ? EvalPiiRedactor.redactObject(entry.getValue(), rawHits)
                    : entry.getValue();
            decodedChannels.put(entry.getKey(), processed);
            blobsBundle.put(entry.getKey(), buildBlobMeta(1L, "json", 1, processed));
        }
    }

    private static Map<String, Object> buildBlobMeta(Long version, String codec, Integer schemaVersion, Object value) {
        Map<String, Object> blobMeta = new LinkedHashMap<>();
        blobMeta.put("version", version == null ? 1L : version);
        blobMeta.put("codec", codec == null ? "json" : codec);
        blobMeta.put("schema_version", schemaVersion == null ? 1 : schemaVersion);
        blobMeta.put("value", value);
        return blobMeta;
    }

    private List<Map<String, Object>> collectArtifacts(
            String threadId,
            Map<String, Object> decodedChannels,
            boolean applyRedaction,
            List<RedactionHit> rawHits) {
        Set<String> artifactIds = new LinkedHashSet<>();
        try {
            String serialized = objectMapper.writeValueAsString(decodedChannels);
            Matcher matcher = ARTIFACT_ID_PATTERN.matcher(serialized);
            while (matcher.find()) {
                artifactIds.add(matcher.group());
            }
        } catch (IOException ignored) {
            return List.of();
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (String artifactId : artifactIds) {
            GraphArtifactEntity entity = graphArtifactMapper.selectById(artifactId);
            if (entity == null || !threadId.equals(entity.getThreadId())) {
                continue;
            }
            String text = graphArtifactStore != null
                    ? graphArtifactStore.readText(threadId, artifactId).orElse(entity.getInlineText())
                    : entity.getInlineText();
            if (text == null) {
                text = "";
            }
            if (applyRedaction) {
                EvalPiiRedactor.RedactionResult res = EvalPiiRedactor.redact(text);
                text = res.redactedText();
                rawHits.addAll(res.hits());
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", entity.getId());
            item.put("mime_type", entity.getMimeType() == null ? "text/plain" : entity.getMimeType());
            item.put("byte_size", text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
            item.put("sha256", entity.getContentSha256() == null ? "" : entity.getContentSha256());
            item.put("text", text);
            result.add(item);
        }
        return result;
    }

    private List<Map<String, Object>> collectSubgraphSnapshots(
            String threadId,
            String rootNs,
            boolean applyRedaction,
            List<RedactionHit> rawHits) {
        String prefix = rootNs.isEmpty() ? "_%" : rootNs + "|%";
        List<CheckpointEntity> subCheckpoints = checkpointMapper.listByNamespacePrefix(threadId, prefix);
        if (subCheckpoints.isEmpty()) {
            return List.of();
        }
        Map<String, CheckpointEntity> latestByNs = new LinkedHashMap<>();
        for (CheckpointEntity sub : subCheckpoints) {
            if (!rootNs.equals(sub.getCheckpointNs())) {
                latestByNs.put(sub.getCheckpointNs(), sub);
            }
        }
        List<Map<String, Object>> snapshots = new ArrayList<>();
        for (CheckpointEntity sub : latestByNs.values()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("checkpoint_ns", sub.getCheckpointNs());
            entry.put("checkpoint_id", sub.getCheckpointId());
            entry.put("graph_version_id", sub.getGraphVersionId());
            entry.put("superstep", sub.getSuperstep());
            entry.put("status", sub.getStatus() == null ? null : sub.getStatus().value());
            Map<String, Object> subBlobs = new LinkedHashMap<>();
            if (sub.getChannelVersions() != null && !sub.getChannelVersions().isEmpty()) {
                List<BlobKey> keys = sub.getChannelVersions().entrySet().stream()
                        .map(e -> new BlobKey(e.getKey(), e.getValue()))
                        .toList();
                for (CheckpointBlobEntity blob : checkpointBlobMapper.selectByKeys(threadId, sub.getCheckpointNs(), keys)) {
                    Object decoded = decodeBlob(blob);
                    Object processed = applyRedaction ? EvalPiiRedactor.redactObject(decoded, rawHits) : decoded;
                    subBlobs.put(blob.getChannelName(), processed);
                }
            }
            entry.put("blobs", subBlobs);
            snapshots.add(entry);
        }
        return snapshots;
    }

    private List<GraderSpec> buildSuggestedGraders(CheckpointEntity ck) {
        List<GraderSpec> specs = new ArrayList<>();
        if (ck.getRunId() != null) {
            List<RunStepMetricEntity> metrics = stepMetricMapper.listByRunId(ck.getRunId());
            List<String> subsequentNodes = metrics.stream()
                    .filter(m -> m.getSuperstep() >= ck.getSuperstep())
                    .map(RunStepMetricEntity::getNodeId)
                    .distinct()
                    .toList();
            if (!subsequentNodes.isEmpty()) {
                specs.add(new GraderSpec(
                        EvalGraderType.RULE,
                        "suggested_visited_nodes",
                        1.0,
                        EvalGraderRule.NODE_VISITED,
                        Map.of("nodes", subsequentNodes, "match_mode", "ALL"),
                        null,
                        null,
                        null,
                        null,
                        null));
            }
            int maxSupersteps = Math.max(4, ck.getSuperstep() + 6);
            specs.add(new GraderSpec(
                    EvalGraderType.RULE,
                    "suggested_max_supersteps",
                    0.5,
                    EvalGraderRule.MAX_SUPERSTEPS,
                    Map.of("max_supersteps", maxSupersteps),
                    null,
                    null,
                    null,
                    null,
                    null));
        }
        List<ToolCallAuditEntity> audits = ck.getRunId() == null ? List.of() : toolCallAuditMapper.listByRunId(ck.getRunId());
        if (audits != null && !audits.isEmpty()) {
            List<String> toolNames = audits.stream()
                    .map(a -> a.getFunctionName() != null ? a.getFunctionName() : a.getToolId())
                    .filter(s -> s != null && !s.isBlank())
                    .distinct()
                    .limit(5)
                    .toList();
            if (!toolNames.isEmpty()) {
                specs.add(new GraderSpec(
                        EvalGraderType.RULE,
                        "suggested_tool_called",
                        1.0,
                        EvalGraderRule.TOOL_CALLED,
                        Map.of("tools", toolNames),
                        null,
                        null,
                        null,
                        null,
                        null));
            }
        }
        return specs;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> encodeNextFrontier(CheckpointEntity ck) {
        if (ck.getNextFrontier() == null) {
            return Map.of();
        }
        return objectMapper.convertValue(ck.getNextFrontier(), Map.class);
    }

    private Object decodeBlob(CheckpointBlobEntity blob) {
        if (blob == null || blob.getPayloadBytes() == null) {
            return null;
        }
        try {
            return objectMapper.readValue(blob.getPayloadBytes(), Object.class);
        } catch (IOException e) {
            return Map.of("codec", blob.getCodec() == null ? "binary" : blob.getCodec(), "byte_size", blob.getPayloadBytes().length);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object obj) {
        if (obj instanceof Map<?, ?> m) {
            return new LinkedHashMap<>((Map<String, Object>) m);
        }
        return new LinkedHashMap<>();
    }

    private static ArtifactPreviewItem toArtifactPreview(Map<String, Object> raw) {
        String id = String.valueOf(raw.getOrDefault("id", ""));
        String mimeType = String.valueOf(raw.getOrDefault("mime_type", "text/plain"));
        long byteSize = raw.get("byte_size") instanceof Number n ? n.longValue() : 0L;
        String sha256 = String.valueOf(raw.getOrDefault("sha256", ""));
        return new ArtifactPreviewItem(id, mimeType, byteSize, sha256);
    }

    private static CheckpointSnapshotResponse toResponse(EvalCheckpointSnapshotEntity e, String draftCaseId) {
        List<String> channelKeys = e.getBlobsBundle() == null ? List.of() : new ArrayList<>(e.getBlobsBundle().keySet());
        List<ArtifactPreviewItem> artifacts = e.getArtifactsBundle() == null
                ? List.of()
                : e.getArtifactsBundle().stream().map(EvalCheckpointSnapshotService::toArtifactPreview).toList();
        List<String> subNamespaces = e.getSubgraphSnapshots() == null
                ? List.of()
                : e.getSubgraphSnapshots().stream()
                        .map(m -> String.valueOf(m.getOrDefault("checkpoint_ns", "")))
                        .filter(s -> !s.isBlank())
                        .toList();
        return new CheckpointSnapshotResponse(
                e.getId(),
                e.getSourceThreadId(),
                e.getSourceRunId(),
                e.getSourceCheckpointId(),
                e.getSourceCheckpointNs(),
                e.getSourceGraphVersionId(),
                e.getEntryNodeId(),
                e.getSuperstep() == null ? 0 : e.getSuperstep(),
                Boolean.TRUE.equals(e.getRedactionApplied()),
                e.getRedactionSummary() == null ? List.of() : e.getRedactionSummary(),
                channelKeys,
                artifacts,
                subNamespaces,
                draftCaseId,
                e.getCreatedBy(),
                e.getCreatedAt());
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private record SnapshotBundle(
            CheckpointEntity checkpoint,
            Map<String, Object> decodedChannels,
            Map<String, Object> blobsBundle,
            Map<String, Object> redactedMetadata,
            List<Map<String, Object>> artifacts,
            List<Map<String, Object>> subgraphSnapshots,
            List<RedactionHit> redactionHits) {
    }
}
