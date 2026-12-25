package com.athena.graph.checkpoint.entity;

import com.athena.graph.checkpoint.enums.ThreadBranchStatus;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;

@TableName("thread_branches")
public class ThreadBranchEntity {

    @TableId
    private String id;
    private String threadId;
    private String name;
    private String baseCheckpointId;
    private String headCheckpointId;
    private String createdFromBranchId;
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

    public String getBaseCheckpointId() {
        return baseCheckpointId;
    }

    public void setBaseCheckpointId(String baseCheckpointId) {
        this.baseCheckpointId = baseCheckpointId;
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
