package com.athena.eval.entity;

import com.athena.config.typehandler.JsonbListMapTypeHandler;
import com.athena.config.typehandler.JsonbMapTypeHandler;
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

    @TableField(value = "redaction_summary_json", typeHandler = JsonbListMapTypeHandler.class)
    private List<Map<String, Object>> redactionSummary;

    @TableField(value = "channel_versions_json", typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> channelVersions;

    @TableField(value = "checkpoint_metadata_json", typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> checkpointMetadata;

    @TableField(value = "next_frontier_json", typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> nextFrontier;

    @TableField(value = "blobs_bundle_json", typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> blobsBundle;

    @TableField(value = "artifacts_bundle_json", typeHandler = JsonbListMapTypeHandler.class)
    private List<Map<String, Object>> artifactsBundle;

    @TableField(value = "subgraph_snapshots_json", typeHandler = JsonbListMapTypeHandler.class)
    private List<Map<String, Object>> subgraphSnapshots;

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

    public List<Map<String, Object>> getRedactionSummary() {
        return redactionSummary;
    }

    public void setRedactionSummary(List<Map<String, Object>> redactionSummary) {
        this.redactionSummary = redactionSummary;
    }

    public Map<String, Object> getChannelVersions() {
        return channelVersions;
    }

    public void setChannelVersions(Map<String, Object> channelVersions) {
        this.channelVersions = channelVersions;
    }

    public Map<String, Object> getCheckpointMetadata() {
        return checkpointMetadata;
    }

    public void setCheckpointMetadata(Map<String, Object> checkpointMetadata) {
        this.checkpointMetadata = checkpointMetadata;
    }

    public Map<String, Object> getNextFrontier() {
        return nextFrontier;
    }

    public void setNextFrontier(Map<String, Object> nextFrontier) {
        this.nextFrontier = nextFrontier;
    }

    public Map<String, Object> getBlobsBundle() {
        return blobsBundle;
    }

    public void setBlobsBundle(Map<String, Object> blobsBundle) {
        this.blobsBundle = blobsBundle;
    }

    public List<Map<String, Object>> getArtifactsBundle() {
        return artifactsBundle;
    }

    public void setArtifactsBundle(List<Map<String, Object>> artifactsBundle) {
        this.artifactsBundle = artifactsBundle;
    }

    public List<Map<String, Object>> getSubgraphSnapshots() {
        return subgraphSnapshots;
    }

    public void setSubgraphSnapshots(List<Map<String, Object>> subgraphSnapshots) {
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
