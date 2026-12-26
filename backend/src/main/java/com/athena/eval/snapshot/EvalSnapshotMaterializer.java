package com.athena.eval.snapshot;

import com.athena.common.Hashes;
import com.athena.common.Ids;
import com.athena.config.JacksonConfig;
import com.athena.eval.entity.EvalCheckpointSnapshotEntity;
import com.athena.eval.mapper.EvalCheckpointSnapshotMapper;
import com.athena.eval.snapshot.EvalSnapshotModels.MaterializedCheckpoint;
import com.athena.graph.checkpoint.entity.CheckpointBlobEntity;
import com.athena.graph.checkpoint.entity.CheckpointEntity;
import com.athena.graph.checkpoint.entity.GraphArtifactEntity;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.entity.ThreadBranchEntity;
import com.athena.graph.checkpoint.entity.ThreadEntity;
import com.athena.graph.checkpoint.enums.CheckpointStatus;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.checkpoint.enums.GraphRunTriggerType;
import com.athena.graph.checkpoint.enums.ThreadBranchStatus;
import com.athena.graph.checkpoint.mapper.CheckpointBlobMapper;
import com.athena.graph.checkpoint.mapper.CheckpointMapper;
import com.athena.graph.checkpoint.mapper.GraphArtifactMapper;
import com.athena.graph.checkpoint.mapper.GraphRunMapper;
import com.athena.graph.checkpoint.mapper.ThreadBranchMapper;
import com.athena.graph.checkpoint.mapper.ThreadMapper;
import com.athena.graph.checkpoint.model.NextFrontier;
import com.athena.graph.timetravel.ForkReason;
import com.athena.session.entity.SessionEntity;
import com.athena.session.enums.SessionOrigin;
import com.athena.session.mapper.SessionMapper;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class EvalSnapshotMaterializer {

    private final EvalCheckpointSnapshotMapper snapshotMapper;
    private final SessionMapper sessionMapper;
    private final ThreadMapper threadMapper;
    private final ThreadBranchMapper threadBranchMapper;
    private final CheckpointMapper checkpointMapper;
    private final CheckpointBlobMapper checkpointBlobMapper;
    private final GraphArtifactMapper graphArtifactMapper;
    private final GraphRunMapper graphRunMapper;
    private final Clock clock;
    private final ObjectMapper objectMapper = JacksonConfig.sharedJsonMapper();

    @Autowired
    public EvalSnapshotMaterializer(
            EvalCheckpointSnapshotMapper snapshotMapper,
            @Nullable SessionMapper sessionMapper,
            ThreadMapper threadMapper,
            ThreadBranchMapper threadBranchMapper,
            CheckpointMapper checkpointMapper,
            CheckpointBlobMapper checkpointBlobMapper,
            GraphArtifactMapper graphArtifactMapper,
            GraphRunMapper graphRunMapper,
            Clock clock) {
        this.snapshotMapper = snapshotMapper;
        this.sessionMapper = sessionMapper;
        this.threadMapper = threadMapper;
        this.threadBranchMapper = threadBranchMapper;
        this.checkpointMapper = checkpointMapper;
        this.checkpointBlobMapper = checkpointBlobMapper;
        this.graphArtifactMapper = graphArtifactMapper;
        this.graphRunMapper = graphRunMapper;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    @Transactional(rollbackFor = Exception.class)
    public MaterializedCheckpoint materialize(
            String snapshotId,
            String ownerId,
            String evalTrialId,
            String targetNodeOverride) {
        EvalCheckpointSnapshotEntity snapshot = snapshotMapper.selectById(snapshotId);
        if (snapshot == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "eval_checkpoint_snapshot_not_found");
        }
        Instant now = clock.instant();
        String sessionId = createEvalSessionIfAvailable(ownerId, evalTrialId, now);
        String threadId = Ids.newId("ethr");
        String branchId = Ids.newId("ebr");
        String baseCheckpointId = Ids.newId("eckpt");

        ThreadEntity thread = new ThreadEntity();
        thread.setId(threadId);
        thread.setSessionId(sessionId);
        thread.setOwnerId(ownerId);
        thread.setActiveBranchId(null);
        thread.setDefaultGraphVersionId(snapshot.getSourceGraphVersionId());
        thread.setCreatedAt(now);
        thread.setUpdatedAt(now);
        threadMapper.insert(thread);

        ThreadBranchEntity rootBranch = new ThreadBranchEntity();
        rootBranch.setId(branchId);
        rootBranch.setThreadId(threadId);
        rootBranch.setName("snapshot-base");
        rootBranch.setBaseCheckpointId(baseCheckpointId);
        rootBranch.setHeadCheckpointId(baseCheckpointId);
        rootBranch.setForkAfterSequence(0L);
        rootBranch.setForkReason(ForkReason.EVAL_REPLAY.value());
        rootBranch.setMetadata(Map.of("eval_trial_id", evalTrialId, "snapshot_id", snapshotId));
        rootBranch.setStatus(ThreadBranchStatus.EVAL);
        rootBranch.setCreatedAt(now);
        rootBranch.setUpdatedAt(now);
        threadBranchMapper.insert(rootBranch);

        thread.setActiveBranchId(branchId);
        threadMapper.updateById(thread);

        Map<String, String> artifactIdMap = materializeArtifacts(threadId, snapshot.getArtifactsBundle(), now);
        String ns = snapshot.getSourceCheckpointNs() == null ? "" : snapshot.getSourceCheckpointNs();
        Map<String, Long> channelVersions = materializeBlobs(
                threadId, ns, snapshot.getBlobsBundle(), artifactIdMap, now);

        String seedRunId = Ids.newId("esrun");
        GraphRunEntity seedRun = new GraphRunEntity();
        seedRun.setId(seedRunId);
        seedRun.setThreadId(threadId);
        seedRun.setBranchId(branchId);
        seedRun.setSessionId(sessionId);
        seedRun.setOwnerId(ownerId);
        seedRun.setGraphVersionId(snapshot.getSourceGraphVersionId());
        seedRun.setTriggerType(GraphRunTriggerType.EVAL_REPLAY);
        seedRun.setTriggerPayload(Map.of("snapshot_id", snapshotId, "eval_trial_id", evalTrialId));
        seedRun.setStatus(GraphRunStatus.COMPLETED);
        seedRun.setExecutionEpoch(1L);
        seedRun.setMaxAttempts(1);
        seedRun.setQueuedAt(now);
        seedRun.setCreatedAt(now);
        seedRun.setUpdatedAt(now);
        seedRun.setStartedAt(now);
        seedRun.setFinishedAt(now);
        graphRunMapper.insert(seedRun);

        NextFrontier nextFrontier = resolveNextFrontier(snapshot, targetNodeOverride);
        CheckpointEntity baseCk = new CheckpointEntity();
        baseCk.setThreadId(threadId);
        baseCk.setCheckpointNs(ns);
        baseCk.setCheckpointId(baseCheckpointId);
        baseCk.setParentCheckpointId(null);
        baseCk.setGraphVersionId(snapshot.getSourceGraphVersionId());
        baseCk.setRunId(seedRunId);
        baseCk.setSuperstep(snapshot.getSuperstep() == null ? 0 : snapshot.getSuperstep());
        baseCk.setStatus(CheckpointStatus.COMMITTED);
        baseCk.setChannelVersions(channelVersions);
        baseCk.setVersionsSeen(Map.of());
        baseCk.setNextFrontier(nextFrontier);
        baseCk.setMetadata(snapshot.getCheckpointMetadata() == null ? Map.of() : new LinkedHashMap<>(snapshot.getCheckpointMetadata()));
        baseCk.setCreatedAt(now);
        checkpointMapper.insert(baseCk);

        materializeSubgraphSnapshots(threadId, seedRunId, snapshot.getSubgraphSnapshots(), artifactIdMap, now);

        return new MaterializedCheckpoint(
                sessionId, threadId, branchId, baseCheckpointId, snapshot.getSourceGraphVersionId());
    }

    private String createEvalSessionIfAvailable(String ownerId, String evalTrialId, Instant now) {
        String sessionId = Ids.newId("esess");
        if (sessionMapper == null) {
            return sessionId;
        }
        SessionEntity session = new SessionEntity();
        session.setId(sessionId);
        session.setOwnerId(ownerId);
        session.setTitle("Eval Checkpoint Replay " + evalTrialId);
        session.setOrigin(SessionOrigin.EVAL);
        session.setEvalTrialId(evalTrialId);
        session.setCreatedAt(now);
        session.setUpdatedAt(now);
        sessionMapper.insert(session);
        return sessionId;
    }

    private Map<String, String> materializeArtifacts(
            String threadId, List<Map<String, Object>> artifacts, Instant now) {
        Map<String, String> idMap = new LinkedHashMap<>();
        if (artifacts == null || artifacts.isEmpty()) {
            return idMap;
        }
        for (Map<String, Object> raw : artifacts) {
            String text = String.valueOf(raw.getOrDefault("text", ""));
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            String sha = Hashes.sha256Hex(bytes);
            String newId = Ids.newId("eart");
            Object oldIdRaw = raw.get("artifact_id") != null ? raw.get("artifact_id") : raw.get("id");
            if (oldIdRaw instanceof String oldId && !oldId.isBlank()) {
                idMap.put(oldId.trim(), newId);
            }
            GraphArtifactEntity entity = new GraphArtifactEntity();
            entity.setId(newId);
            entity.setThreadId(threadId);
            entity.setContentSha256(sha);
            entity.setMimeType(String.valueOf(raw.getOrDefault("mime_type", "text/plain")));
            entity.setByteSize((long) bytes.length);
            entity.setInlineText(text);
            entity.setObjectKey(null);
            entity.setCreatedAt(now);
            graphArtifactMapper.insert(entity);
        }
        return idMap;
    }

    private Map<String, Long> materializeBlobs(
            String threadId,
            String ns,
            Map<String, Object> blobsBundle,
            Map<String, String> artifactIdMap,
            Instant now) {
        Map<String, Long> channelVersions = new LinkedHashMap<>();
        if (blobsBundle == null || blobsBundle.isEmpty()) {
            return channelVersions;
        }
        for (Map.Entry<String, Object> entry : blobsBundle.entrySet()) {
            String channelName = entry.getKey();
            long version = checkpointBlobMapper.nextBlobVersion();
            String codec = "json";
            int schemaVersion = 1;
            Object value = entry.getValue();
            if (value instanceof Map<?, ?> meta && meta.containsKey("value")) {
                Object c = meta.get("codec");
                if (c != null) {
                    codec = String.valueOf(c);
                }
                Object sv = meta.get("schema_version");
                if (sv instanceof Number n) {
                    schemaVersion = n.intValue();
                }
                value = meta.get("value");
            }
            Object rewritten = rewriteArtifactRefs(value, artifactIdMap);
            byte[] payloadBytes;
            try {
                payloadBytes = objectMapper.writeValueAsBytes(rewritten);
            } catch (IOException e) {
                throw new IllegalStateException("Failed to serialize snapshot blob for channel " + channelName, e);
            }
            CheckpointBlobEntity blob = new CheckpointBlobEntity();
            blob.setThreadId(threadId);
            blob.setCheckpointNs(ns);
            blob.setChannelName(channelName);
            blob.setVersion(version);
            blob.setCodec(codec);
            blob.setSchemaVersion(schemaVersion);
            blob.setPayloadSha256(Hashes.sha256Hex(payloadBytes));
            blob.setByteSize((long) payloadBytes.length);
            blob.setPayloadBytes(payloadBytes);
            blob.setCreatedAt(now);
            checkpointBlobMapper.insert(blob);
            channelVersions.put(channelName, version);
        }
        return channelVersions;
    }

    private static Object rewriteArtifactRefs(Object value, Map<String, String> artifactIdMap) {
        if (value == null || artifactIdMap == null || artifactIdMap.isEmpty()) {
            return value;
        }
        if (value instanceof String str) {
            String direct = artifactIdMap.get(str);
            if (direct != null) {
                return direct;
            }
            String updated = str;
            List<Map.Entry<String, String>> ordered = artifactIdMap.entrySet().stream()
                    .sorted((a, b) -> Integer.compare(b.getKey().length(), a.getKey().length()))
                    .toList();
            for (Map.Entry<String, String> e : ordered) {
                if (updated.contains(e.getKey())) {
                    updated = updated.replace(e.getKey(), e.getValue());
                }
            }
            return updated;
        }
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                copy.put(e.getKey(), rewriteArtifactRefs(e.getValue(), artifactIdMap));
            }
            return copy;
        }
        if (value instanceof List<?> list) {
            return list.stream().map(item -> rewriteArtifactRefs(item, artifactIdMap)).toList();
        }
        return value;
    }

    @SuppressWarnings("unchecked")
    private void materializeSubgraphSnapshots(
            String threadId,
            String seedRunId,
            List<Map<String, Object>> subgraphs,
            Map<String, String> artifactIdMap,
            Instant now) {
        if (subgraphs == null || subgraphs.isEmpty()) {
            return;
        }
        for (Map<String, Object> sub : subgraphs) {
            String subNs = String.valueOf(sub.getOrDefault("checkpoint_ns", ""));
            if (subNs.isBlank()) {
                continue;
            }
            String subCkId = Ids.newId("esck");
            Map<String, Object> rawBlobs = sub.get("blobs") instanceof Map<?, ?> m
                    ? (Map<String, Object>) m
                    : Map.of();
            Map<String, Long> versions = materializeBlobs(threadId, subNs, rawBlobs, artifactIdMap, now);
            CheckpointEntity ck = new CheckpointEntity();
            ck.setThreadId(threadId);
            ck.setCheckpointNs(subNs);
            ck.setCheckpointId(subCkId);
            ck.setParentCheckpointId(null);
            ck.setGraphVersionId(String.valueOf(sub.getOrDefault("graph_version_id", "")));
            ck.setRunId(seedRunId);
            ck.setSuperstep(sub.get("superstep") instanceof Number n ? n.intValue() : 0);
            ck.setStatus(CheckpointStatus.COMMITTED);
            ck.setChannelVersions(versions);
            ck.setVersionsSeen(Map.of());
            ck.setNextFrontier(NextFrontier.empty());
            ck.setMetadata(Map.of());
            ck.setCreatedAt(now);
            checkpointMapper.insert(ck);
        }
    }

    private NextFrontier resolveNextFrontier(EvalCheckpointSnapshotEntity snapshot, String targetNodeOverride) {
        String effectiveNode = targetNodeOverride != null && !targetNodeOverride.isBlank()
                ? targetNodeOverride.trim()
                : snapshot.getEntryNodeId();
        if (effectiveNode != null && !effectiveNode.isBlank()) {
            return new NextFrontier(List.of(), List.of(effectiveNode), Map.of(), Map.of());
        }
        if (snapshot.getNextFrontier() != null && !snapshot.getNextFrontier().isEmpty()) {
            try {
                return objectMapper.convertValue(snapshot.getNextFrontier(), NextFrontier.class);
            } catch (IllegalArgumentException ignored) {
                return NextFrontier.empty();
            }
        }
        return NextFrontier.empty();
    }
}
