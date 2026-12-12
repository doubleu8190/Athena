package com.athena.session.entity;

import com.athena.session.enums.SessionOrigin;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;

/**
 * 会话目录持久化实体（对应 sessions 表）。
 */
@TableName("sessions")
public class SessionEntity {

    @TableId
    private String id;

    private String ownerId;
    private String title;
    private String projectId;
    private Long lastMessageSequence;
    private Instant createdAt;
    private Instant updatedAt;
    private Instant deletedAt;
    private SessionOrigin origin;
    private String evalTrialId;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getOwnerId() {
        return ownerId;
    }

    public void setOwnerId(String ownerId) {
        this.ownerId = ownerId;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public String getProjectId() {
        return projectId;
    }

    public void setProjectId(String projectId) {
        this.projectId = projectId;
    }

    public Long getLastMessageSequence() {
        return lastMessageSequence;
    }

    public void setLastMessageSequence(Long lastMessageSequence) {
        this.lastMessageSequence = lastMessageSequence;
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

    public Instant getDeletedAt() {
        return deletedAt;
    }

    public void setDeletedAt(Instant deletedAt) {
        this.deletedAt = deletedAt;
    }

    public SessionOrigin getOrigin() {
        return origin;
    }

    public void setOrigin(SessionOrigin origin) {
        this.origin = origin;
    }

    public String getEvalTrialId() {
        return evalTrialId;
    }

    public void setEvalTrialId(String evalTrialId) {
        this.evalTrialId = evalTrialId;
    }
}
