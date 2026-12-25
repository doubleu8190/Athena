package com.athena.graph.checkpoint.entity;

import com.athena.config.typehandler.JsonbMapTypeHandler;
import com.athena.graph.checkpoint.enums.CheckpointWriteKind;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;
import java.util.Map;

@TableName(value = "checkpoint_writes", autoResultMap = true)
public class CheckpointWriteEntity {

    private String threadId;
    private String checkpointNs;
    private String checkpointId;
    private String runId;
    private Integer superstep;
    private String taskId;
    private Integer writeIdx;
    private CheckpointWriteKind writeKind;
    private String channelName;
    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> value;
    private String taskPath;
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

    public String getTaskId() {
        return taskId;
    }

    public void setTaskId(String taskId) {
        this.taskId = taskId;
    }

    public Integer getWriteIdx() {
        return writeIdx;
    }

    public void setWriteIdx(Integer writeIdx) {
        this.writeIdx = writeIdx;
    }

    public CheckpointWriteKind getWriteKind() {
        return writeKind;
    }

    public void setWriteKind(CheckpointWriteKind writeKind) {
        this.writeKind = writeKind;
    }

    public String getChannelName() {
        return channelName;
    }

    public void setChannelName(String channelName) {
        this.channelName = channelName;
    }

    public Map<String, Object> getValue() {
        return value;
    }

    public void setValue(Map<String, Object> value) {
        this.value = value;
    }

    public String getTaskPath() {
        return taskPath;
    }

    public void setTaskPath(String taskPath) {
        this.taskPath = taskPath;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}
