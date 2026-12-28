package com.athena.graph.checkpoint.entity;

import com.athena.config.typehandler.JsonbMapTypeHandler;
import com.athena.graph.checkpoint.enums.ThreadBranchStatus;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;
import java.util.Map;

@TableName(value = "thread_branches", autoResultMap = true)
public class ThreadBranchEntity {

    @TableId
    private String id;
    private String threadId;
    private String name;
    private String forkCheckpointId;
    private String headCheckpointId;
    private String createdFromBranchId;
    private Long forkAfterSequence;
    private String forkReason;
    private String graphVersionId;
    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> metadata;
    private ThreadBranchStatus status;
    private Instant createdAt;
    private Instant updatedAt;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getThreadId() {
        return threadId;
    }

    public void setThreadId(String threadId) {
        this.threadId = threadId;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getForkCheckpointId() {
        return forkCheckpointId;
    }

    public void setForkCheckpointId(String forkCheckpointId) {
        this.forkCheckpointId = forkCheckpointId;
    }

    public String getHeadCheckpointId() {
        return headCheckpointId;
    }

    public void setHeadCheckpointId(String headCheckpointId) {
        this.headCheckpointId = headCheckpointId;
    }

    public String getCreatedFromBranchId() {
        return createdFromBranchId;
    }

    public void setCreatedFromBranchId(String createdFromBranchId) {
        this.createdFromBranchId = createdFromBranchId;
    }

    public Long getForkAfterSequence() {
        return forkAfterSequence;
    }

    public void setForkAfterSequence(Long forkAfterSequence) {
        this.forkAfterSequence = forkAfterSequence;
    }

    public String getForkReason() {
        return forkReason;
    }

    public void setForkReason(String forkReason) {
        this.forkReason = forkReason;
    }

    public String getGraphVersionId() {
        return graphVersionId;
    }

    public void setGraphVersionId(String graphVersionId) {
        this.graphVersionId = graphVersionId;
    }

    public Map<String, Object> getMetadata() {
        return metadata;
    }

    public void setMetadata(Map<String, Object> metadata) {
        this.metadata = metadata;
    }

    public ThreadBranchStatus getStatus() {
        return status;
    }

    public void setStatus(ThreadBranchStatus status) {
        this.status = status;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }
}
