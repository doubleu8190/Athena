package com.athena.graph.checkpoint.entity;

import com.athena.config.typehandler.JsonbMapTypeHandler;
import com.athena.graph.checkpoint.enums.CheckpointStatus;
import com.athena.graph.checkpoint.model.NextFrontier;
import com.athena.graph.checkpoint.typehandler.ChannelVersionsTypeHandler;
import com.athena.graph.checkpoint.typehandler.NextFrontierTypeHandler;
import com.athena.graph.checkpoint.typehandler.VersionsSeenTypeHandler;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;
import java.util.Map;

@TableName(value = "checkpoints", autoResultMap = true)
public class CheckpointEntity {

    private String threadId;
    private String checkpointNs;
    private String checkpointId;
    private String parentCheckpointId;
    private String graphVersionId;
    private String runId;
    private Integer superstep;
    private CheckpointStatus status;
    @TableField(typeHandler = ChannelVersionsTypeHandler.class)
    private Map<String, Long> channelVersions;
    @TableField(typeHandler = VersionsSeenTypeHandler.class)
    private Map<String, Map<String, Long>> versionsSeen;
    @TableField(typeHandler = NextFrontierTypeHandler.class)
    private NextFrontier nextFrontier;
    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> metadata;
    private Instant createdAt;

    public String getThreadId() {
        return threadId;
    }

    public void setThreadId(String threadId) {
        this.threadId = threadId;
    }

    public String getCheckpointNs() {
        return checkpointNs;
    }

    public void setCheckpointNs(String checkpointNs) {
        this.checkpointNs = checkpointNs;
    }

    public String getCheckpointId() {
        return checkpointId;
    }

    public void setCheckpointId(String checkpointId) {
        this.checkpointId = checkpointId;
    }

    public String getParentCheckpointId() {
        return parentCheckpointId;
    }

    public void setParentCheckpointId(String parentCheckpointId) {
        this.parentCheckpointId = parentCheckpointId;
    }

    public String getGraphVersionId() {
        return graphVersionId;
    }

    public void setGraphVersionId(String graphVersionId) {
        this.graphVersionId = graphVersionId;
    }

    public String getRunId() {
        return runId;
    }

    public void setRunId(String runId) {
        this.runId = runId;
    }

    public Integer getSuperstep() {
        return superstep;
    }

    public void setSuperstep(Integer superstep) {
        this.superstep = superstep;
    }

    public CheckpointStatus getStatus() {
        return status;
    }

    public void setStatus(CheckpointStatus status) {
        this.status = status;
    }

    public Map<String, Long> getChannelVersions() {
        return channelVersions;
    }

    public void setChannelVersions(Map<String, Long> channelVersions) {
        this.channelVersions = channelVersions;
    }

    public Map<String, Map<String, Long>> getVersionsSeen() {
        return versionsSeen;
    }

    public void setVersionsSeen(Map<String, Map<String, Long>> versionsSeen) {
        this.versionsSeen = versionsSeen;
    }

    public NextFrontier getNextFrontier() {
        return nextFrontier;
    }

    public void setNextFrontier(NextFrontier nextFrontier) {
        this.nextFrontier = nextFrontier;
    }

    public Map<String, Object> getMetadata() {
        return metadata;
    }

    public void setMetadata(Map<String, Object> metadata) {
        this.metadata = metadata;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}
