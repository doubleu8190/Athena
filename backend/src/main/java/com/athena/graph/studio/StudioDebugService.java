package com.athena.graph.studio;

import com.athena.config.JacksonConfig;
import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.graph.checkpoint.entity.CheckpointBlobEntity;
import com.athena.graph.checkpoint.entity.CheckpointEntity;
import com.athena.graph.checkpoint.entity.GraphArtifactEntity;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.entity.GraphVersionEntity;
import com.athena.graph.checkpoint.mapper.CheckpointBlobMapper;
import com.athena.graph.checkpoint.mapper.CheckpointMapper;
import com.athena.graph.checkpoint.mapper.GraphArtifactMapper;
import com.athena.graph.checkpoint.mapper.GraphRunMapper;
import com.athena.graph.checkpoint.mapper.GraphVersionMapper;
import com.athena.graph.projection.RunStepMetricEntity;
import com.athena.graph.projection.RunStepMetricMapper;
import com.athena.graph.timetravel.ForkReason;
import com.athena.graph.timetravel.TimeTravelModels.ForkRequest;
import com.athena.graph.timetravel.TimeTravelModels.ForkResult;
import com.athena.graph.timetravel.TimeTravelService;
import com.athena.web.DomainException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

@Service
public class StudioDebugService {

    private final GraphRunMapper graphRunMapper;
    private final GraphVersionMapper graphVersionMapper;
    private final CheckpointMapper checkpointMapper;
    private final CheckpointBlobMapper checkpointBlobMapper;
    private final RunStepMetricMapper stepMetricMapper;
    private final GraphArtifactMapper artifactMapper;
    private final GraphArtifactStore artifactStore;
    private final TimeTravelService timeTravelService;

    @Autowired
    public StudioDebugService(
            GraphRunMapper graphRunMapper,
            GraphVersionMapper graphVersionMapper,
            CheckpointMapper checkpointMapper,
            CheckpointBlobMapper checkpointBlobMapper,
            RunStepMetricMapper stepMetricMapper,
            GraphArtifactMapper artifactMapper,
            @Nullable GraphArtifactStore artifactStore,
            TimeTravelService timeTravelService) {
        this.graphRunMapper = graphRunMapper;
        this.graphVersionMapper = graphVersionMapper;
        this.checkpointMapper = checkpointMapper;
        this.checkpointBlobMapper = checkpointBlobMapper;
        this.stepMetricMapper = stepMetricMapper;
        this.artifactMapper = artifactMapper;
        this.artifactStore = artifactStore;
        this.timeTravelService = timeTravelService;
    }

    public Map<String, Object> listRuns(
            String graphId, String graphVersionId, String status, String threadId, int limit, int offset) {
        int safeLimit = Math.min(Math.max(1, limit), 100);
        int safeOffset = Math.max(0, offset);
        List<GraphRunEntity> runs = graphRunMapper.listStudioRuns(
                blankToNull(graphId),
                blankToNull(graphVersionId),
                blankToNull(status),
                blankToNull(threadId),
                safeLimit,
                safeOffset);
        List<Map<String, Object>> items = new ArrayList<>(runs.size());
        for (GraphRunEntity run : runs) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", run.getId());
            row.put("thread_id", run.getThreadId());
            row.put("branch_id", run.getBranchId());
            row.put("graph_version_id", run.getGraphVersionId());
            row.put("trigger_type", run.getTriggerType() == null ? null : run.getTriggerType().name());
            row.put("status", run.getStatus() == null ? null : run.getStatus().value());
            row.put("execution_epoch", run.getExecutionEpoch());
            row.put("owner_id", run.getOwnerId());
            row.put("head_checkpoint_id", run.getHeadCheckpointId());
            row.put("error_code", run.getErrorCode());
            row.put("usage", run.getUsage() == null ? Map.of() : run.getUsage());
            row.put("created_at", run.getCreatedAt());
            row.put("finished_at", run.getFinishedAt());
            items.add(row);
        }
        return Map.of("items", items, "limit", safeLimit, "offset", safeOffset);
    }

    public Map<String, Object> getTraceSnapshot(String runId) {
        GraphRunEntity run = graphRunMapper.selectById(runId);
        if (run == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "run_not_found");
        }
        GraphVersionEntity version = graphVersionMapper.selectById(run.getGraphVersionId());
        List<CheckpointEntity> checkpoints = checkpointMapper.listByRunId(runId);
        List<RunStepMetricEntity> metrics = stepMetricMapper.listByRunId(runId);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("run_id", run.getId());
        out.put("thread_id", run.getThreadId());
        out.put("branch_id", run.getBranchId());
        out.put("status", run.getStatus() == null ? null : run.getStatus().value());
        out.put("graph_version_id", run.getGraphVersionId());
        out.put("execution_epoch", run.getExecutionEpoch());
        out.put("spec", version == null || version.getSpec() == null ? Map.of() : version.getSpec());
        out.put("ui_layout", version == null || version.getUiLayout() == null ? Map.of() : version.getUiLayout());
        out.put("checkpoints", checkpoints.stream().map(this::toCheckpointSummary).toList());
        out.put("step_metrics", metrics.stream().map(this::toMetricSummary).toList());
        return out;
    }

    public Map<String, Object> getCheckpointDiff(
            String checkpointId, String checkpointNs, String compareToId) {
        String ns = checkpointNs == null ? "" : checkpointNs;
        CheckpointEntity target = checkpointMapper.selectByCheckpointIdAndNs(checkpointId, ns);
        if (target == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "checkpoint_not_found");
        }
        String baseId = compareToId != null && !compareToId.isBlank()
                ? compareToId.trim()
                : target.getParentCheckpointId();
        CheckpointEntity base = baseId == null || baseId.isBlank()
                ? null
                : checkpointMapper.selectByKey(target.getThreadId(), ns, baseId);

        Map<String, Long> baseVersions = base == null || base.getChannelVersions() == null
                ? Map.of()
                : base.getChannelVersions();
        Map<String, Long> targetVersions = target.getChannelVersions() == null
                ? Map.of()
                : target.getChannelVersions();

        Set<String> allChannels = new LinkedHashSet<>();
        allChannels.addAll(baseVersions.keySet());
        allChannels.addAll(targetVersions.keySet());

        List<Map<String, Object>> diffs = new ArrayList<>();
        for (String channel : allChannels) {
            diffs.add(buildChannelDiff(
                    target.getThreadId(), ns, channel, baseVersions.get(channel), targetVersions.get(channel)));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("checkpoint_id", target.getCheckpointId());
        out.put("compare_to_checkpoint_id", base == null ? null : base.getCheckpointId());
        out.put("checkpoint_ns", ns);
        out.put("thread_id", target.getThreadId());
        out.put("superstep", target.getSuperstep());
        out.put("diffs", diffs);
        return out;
    }

    private Map<String, Object> buildChannelDiff(
            String threadId, String ns, String channel, Long bv, Long tv) {
        if (Objects.equals(bv, tv)) {
            return Map.of(
                    "channel", channel,
                    "status", "UNCHANGED",
                    "before_version", bv == null ? 0L : bv,
                    "after_version", tv == null ? 0L : tv);
        }
        Object beforeVal = bv == null ? null : readBlobValue(threadId, ns, channel, bv);
        Object afterVal = tv == null ? null : readBlobValue(threadId, ns, channel, tv);
        String changeKind = bv == null ? "ADDED" : (tv == null ? "REMOVED" : "MODIFIED");
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("channel", channel);
        entry.put("status", changeKind);
        entry.put("before_version", bv);
        entry.put("after_version", tv);
        entry.put("before", beforeVal);
        entry.put("after", afterVal);
        return entry;
    }

    public Map<String, Object> getVersionSpec(String versionId) {
        GraphVersionEntity version = graphVersionMapper.selectById(versionId);
        if (version == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "graph_version_not_found");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("version_id", version.getId());
        out.put("graph_id", version.getGraphId());
        out.put("version_no", version.getVersionNo());
        out.put("status", version.getStatus() == null ? null : version.getStatus().value());
        out.put("spec", version.getSpec() == null ? Map.of() : version.getSpec());
        out.put("ui_layout", version.getUiLayout() == null ? Map.of() : version.getUiLayout());
        return out;
    }

    public Map<String, Object> getArtifactContent(String artifactId) {
        GraphArtifactEntity entity = artifactMapper.selectById(artifactId);
        if (entity == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "artifact_not_found");
        }
        String text = artifactStore != null
                ? artifactStore.readText(entity.getThreadId(), artifactId).orElse(entity.getInlineText())
                : entity.getInlineText();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", entity.getId());
        out.put("thread_id", entity.getThreadId());
        out.put("content_type", entity.getMimeType());
        out.put("byte_size", entity.getByteSize());
        out.put("sha256", entity.getContentSha256());
        out.put("text", text == null ? "" : text);
        return out;
    }

    public ForkResult forkForDebug(
            String actorId,
            String threadId,
            String targetCheckpointId,
            String sourceBranchId,
            String branchName,
            Map<String, Object> statePatch,
            String overrideModelProfileId,
            String overrideGraphVersionId,
            boolean resumeImmediately) {
        return forkForDebug(
                actorId,
                threadId,
                targetCheckpointId,
                "",
                sourceBranchId,
                branchName,
                statePatch,
                overrideModelProfileId,
                null,
                overrideGraphVersionId,
                resumeImmediately);
    }

    public ForkResult forkForDebug(
            String actorId,
            String threadId,
            String targetCheckpointId,
            String checkpointNs,
            String sourceBranchId,
            String branchName,
            Map<String, Object> statePatch,
            String overrideModelProfileId,
            String overridePromptVersionId,
            String overrideGraphVersionId,
            boolean resumeImmediately) {
        return timeTravelService.forkAndResume(
                actorId,
                true,
                new ForkRequest(
                        threadId,
                        targetCheckpointId,
                        sourceBranchId,
                        branchName == null || branchName.isBlank() ? "studio-debug" : branchName,
                        ForkReason.ADMIN_DEBUG,
                        statePatch,
                        overrideModelProfileId,
                        overrideGraphVersionId,
                        resumeImmediately,
                        null,
                        false,
                        null,
                        Map.of("source", "graph_studio"),
                        checkpointNs == null ? "" : checkpointNs,
                        overridePromptVersionId));
    }

    private Map<String, Object> toCheckpointSummary(CheckpointEntity ck) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("checkpoint_id", ck.getCheckpointId());
        map.put("parent_checkpoint_id", ck.getParentCheckpointId());
        map.put("checkpoint_ns", ck.getCheckpointNs());
        map.put("run_id", ck.getRunId());
        map.put("superstep", ck.getSuperstep());
        map.put("status", ck.getStatus() == null ? null : ck.getStatus().name());
        map.put("graph_version_id", ck.getGraphVersionId());
        map.put("channel_versions", ck.getChannelVersions() == null ? Map.of() : ck.getChannelVersions());
        map.put("metadata", ck.getMetadata() == null ? Map.of() : ck.getMetadata());
        map.put("created_at", ck.getCreatedAt());
        return map;
    }

    private Map<String, Object> toMetricSummary(RunStepMetricEntity m) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", m.getId());
        map.put("checkpoint_ns", m.getCheckpointNs());
        map.put("superstep", m.getSuperstep());
        map.put("node_id", m.getNodeId());
        map.put("duration_ms", m.getDurationMs());
        map.put("ttft_ms", m.getTtftMs());
        map.put("input_tokens", m.getInputTokens());
        map.put("cached_input_tokens", m.getCachedInputTokens());
        map.put("output_tokens", m.getOutputTokens());
        map.put("error_code", m.getErrorCode());
        map.put("execution_epoch", m.getExecutionEpoch());
        map.put("created_at", m.getCreatedAt());
        return map;
    }

    private Object readBlobValue(String threadId, String ns, String channel, long version) {
        List<CheckpointBlobEntity> blobs = checkpointBlobMapper.selectByKeys(
                threadId, ns, List.of(new com.athena.graph.checkpoint.model.BlobKey(channel, version)));
        CheckpointBlobEntity blob = blobs.isEmpty() ? null : blobs.getFirst();
        if (blob == null || blob.getPayloadBytes() == null) {
            return null;
        }
        try {
            return JacksonConfig.sharedJsonMapper().readValue(blob.getPayloadBytes(), Object.class);
        } catch (IOException e) {
            return Map.of("codec", blob.getCodec(), "byte_size", blob.getPayloadBytes().length);
        }
    }

    private Map<String, Long> toLongMap(Map<String, Object> raw) {
        Map<String, Long> result = new LinkedHashMap<>();
        if (raw == null) {
            return result;
        }
        raw.forEach((k, v) -> {
            if (v instanceof Number n) {
                result.put(k, n.longValue());
            }
        });
        return result;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
