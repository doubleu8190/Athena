package com.athena.knowledge.entity;

import com.athena.knowledge.enums.KnowledgeJobKind;
import com.athena.knowledge.enums.KnowledgeJobState;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;

/**
 * 知识库后台处理任务实体（映射 knowledge_jobs 表，含租约与 fencing_token 防脑裂）。
 */
@TableName("knowledge_jobs")
public class KnowledgeJobEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String ownerId;
    private KnowledgeJobKind kind;
    private String targetId;
    private KnowledgeJobState state;
    private Integer attempt;
    private Instant leaseUntil;
    private Integer fencingToken;
    private Instant nextAttemptAt;
    private String errorCode;
    private Instant createdAt;
    private Instant updatedAt;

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

    public KnowledgeJobKind getKind() {
        return kind;
    }

    public void setKind(KnowledgeJobKind kind) {
        this.kind = kind;
    }

    public String getTargetId() {
        return targetId;
    }

    public void setTargetId(String targetId) {
        this.targetId = targetId;
    }

    public KnowledgeJobState getState() {
        return state;
    }

    public void setState(KnowledgeJobState state) {
        this.state = state;
    }

    public Integer getAttempt() {
        return attempt;
    }

    public void setAttempt(Integer attempt) {
        this.attempt = attempt;
    }

    public Instant getLeaseUntil() {
        return leaseUntil;
    }

    public void setLeaseUntil(Instant leaseUntil) {
        this.leaseUntil = leaseUntil;
    }

    public Integer getFencingToken() {
        return fencingToken;
    }

    public void setFencingToken(Integer fencingToken) {
        this.fencingToken = fencingToken;
    }

    public Instant getNextAttemptAt() {
        return nextAttemptAt;
    }

    public void setNextAttemptAt(Instant nextAttemptAt) {
        this.nextAttemptAt = nextAttemptAt;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public void setErrorCode(String errorCode) {
        this.errorCode = errorCode;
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
