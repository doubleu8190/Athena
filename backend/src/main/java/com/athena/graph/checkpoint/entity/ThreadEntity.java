package com.athena.graph.checkpoint.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;

@TableName("threads")
public class ThreadEntity {

    @TableId
    private String id;
    private String sessionId;
    private String ownerId;
    private String activeBranchId;
    private String defaultGraphVersionId;
    private Instant createdAt;
    private Instant updatedAt;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getSessionId() {
        return sessionId;
    }

    public void setSessionId(String sessionId) {
        this.sessionId = sessionId;
    }

    public String getOwnerId() {
        return ownerId;
    }

    public void setOwnerId(String ownerId) {
        this.ownerId = ownerId;
    }

    public String getActiveBranchId() {
        return activeBranchId;
    }

    public void setActiveBranchId(String activeBranchId) {
        this.activeBranchId = activeBranchId;
    }

    public String getDefaultGraphVersionId() {
        return defaultGraphVersionId;
    }

    public void setDefaultGraphVersionId(String defaultGraphVersionId) {
        this.defaultGraphVersionId = defaultGraphVersionId;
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
