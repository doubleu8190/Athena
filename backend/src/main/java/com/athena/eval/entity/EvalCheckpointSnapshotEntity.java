package com.athena.eval.entity;

import com.athena.config.typehandler.JsonbMapTypeHandler;
import com.athena.eval.model.EvalModels.RedactionHit;
import com.athena.eval.typehandler.RedactionHitListTypeHandler;
import com.athena.eval.typehandler.SnapshotArtifactListTypeHandler;
import com.athena.eval.typehandler.SubgraphSnapshotListTypeHandler;
import com.athena.graph.checkpoint.model.NextFrontier;
import com.athena.graph.checkpoint.typehandler.ChannelVersionsTypeHandler;
import com.athena.graph.checkpoint.typehandler.NextFrontierTypeHandler;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;
import java.util.List;
import java.util.Map;

@TableName(value = "eval_checkpoint_snapshots", autoResultMap = true)
public class EvalCheckpointSnapshotEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String sourceThreadId;
    private String sourceRunId;
    private String sourceCheckpointId;
    private String sourceCheckpointNs;
    private String sourceGraphVersionId;
    private String entryNodeId;
    private Integer superstep;
    private Boolean redactionApplied;

    @TableField(value = "redaction_summary_json", typeHandler = RedactionHitListTypeHandler.class)
    private List<RedactionHit> redactionSummary;

    @TableField(value = "channel_versions_json", typeHandler = ChannelVersionsTypeHandler.class)
    private Map<String, Long> channelVersions;

    @TableField(value = "checkpoint_metadata_json", typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> checkpointMetadata;

    @TableField(value = "next_frontier_json", typeHandler = NextFrontierTypeHandler.class)
    private NextFrontier nextFrontier;

    @TableField(value = "blobs_bundle_json", typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> blobsBundle;

    @TableField(value = "artifacts_bundle_json", typeHandler = SnapshotArtifactListTypeHandler.class)
    private List<SnapshotArtifactItem> artifactsBundle;

    @TableField(value = "subgraph_snapshots_json", typeHandler = SubgraphSnapshotListTypeHandler.class)
    private List<SubgraphSnapshotItem> subgraphSnapshots;

    private String createdBy;
    private Instant createdAt;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getSourceThreadId() {
        return sourceThreadId;
    }

    public void setSourceThreadId(String sourceThreadId) {
        this.sourceThreadId = sourceThreadId;
    }

    public String getSourceRunId() {
        return sourceRunId;
    }

    public void setSourceRunId(String sourceRunId) {
        this.sourceRunId = sourceRunId;
    }

    public String getSourceCheckpointId() {
        return sourceCheckpointId;
    }

    public void setSourceCheckpointId(String sourceCheckpointId) {
        this.sourceCheckpointId = sourceCheckpointId;
    }

    public String getSourceCheckpointNs() {
        return sourceCheckpointNs;
    }

    public void setSourceCheckpointNs(String sourceCheckpointNs) {
        this.sourceCheckpointNs = sourceCheckpointNs;
    }

    public String getSourceGraphVersionId() {
        return sourceGraphVersionId;
    }

    public void setSourceGraphVersionId(String sourceGraphVersionId) {
        this.sourceGraphVersionId = sourceGraphVersionId;
    }

    public String getEntryNodeId() {
        return entryNodeId;
    }

    public void setEntryNodeId(String entryNodeId) {
        this.entryNodeId = entryNodeId;
    }

    public Integer getSuperstep() {
        return superstep;
    }

    public void setSuperstep(Integer superstep) {
        this.superstep = superstep;
    }

    public Boolean getRedactionApplied() {
        return redactionApplied;
    }

    public void setRedactionApplied(Boolean redactionApplied) {
        this.redactionApplied = redactionApplied;
    }

    public List<RedactionHit> getRedactionSummary() {
        return redactionSummary;
    }

    public void setRedactionSummary(List<RedactionHit> redactionSummary) {
        this.redactionSummary = redactionSummary;
    }

    public Map<String, Long> getChannelVersions() {
        return channelVersions;
    }

    public void setChannelVersions(Map<String, Long> channelVersions) {
        this.channelVersions = channelVersions;
    }

    public Map<String, Object> getCheckpointMetadata() {
        return checkpointMetadata;
    }

    public void setCheckpointMetadata(Map<String, Object> checkpointMetadata) {
        this.checkpointMetadata = checkpointMetadata;
    }

    public NextFrontier getNextFrontier() {
        return nextFrontier;
    }

    public void setNextFrontier(NextFrontier nextFrontier) {
        this.nextFrontier = nextFrontier;
    }

    public Map<String, Object> getBlobsBundle() {
        return blobsBundle;
    }

    public void setBlobsBundle(Map<String, Object> blobsBundle) {
        this.blobsBundle = blobsBundle;
    }

    public List<SnapshotArtifactItem> getArtifactsBundle() {
        return artifactsBundle;
    }

    public void setArtifactsBundle(List<SnapshotArtifactItem> artifactsBundle) {
        this.artifactsBundle = artifactsBundle;
    }

    public List<SubgraphSnapshotItem> getSubgraphSnapshots() {
        return subgraphSnapshots;
    }

    public void setSubgraphSnapshots(List<SubgraphSnapshotItem> subgraphSnapshots) {
        this.subgraphSnapshots = subgraphSnapshots;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public void setCreatedBy(String createdBy) {
        this.createdBy = createdBy;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}
