package com.athena.run.entity;

import com.athena.config.typehandler.JsonNodeTypeHandler;
import com.athena.config.typehandler.StringListJsonbTypeHandler;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.List;

/**
 * 会话上下文压缩不可变分块实体（对应 session_context_episodes 表）。
 */
@TableName(value = "session_context_episodes", autoResultMap = true)
public class SessionContextEpisodeEntity {

    @TableId
    private String id;

    private String sessionId;
    private String ownerId;
    private Integer level;
    private Long startSeq;
    private Long endSeq;

    @TableField(typeHandler = StringListJsonbTypeHandler.class)
    private List<String> childEpisodeIds;

    @TableField(typeHandler = JsonNodeTypeHandler.class)
    private JsonNode payloadJson;

    private Integer tokenCount;
    private String verificationStatus;
    private String foldedIntoEpisodeId;
    private String runId;
    private Instant createdAt;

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

    public Integer getLevel() {
        return level;
    }

    public void setLevel(Integer level) {
        this.level = level;
    }

    public Long getStartSeq() {
        return startSeq;
    }

    public void setStartSeq(Long startSeq) {
        this.startSeq = startSeq;
    }

    public Long getEndSeq() {
        return endSeq;
    }

    public void setEndSeq(Long endSeq) {
        this.endSeq = endSeq;
    }

    public List<String> getChildEpisodeIds() {
        return childEpisodeIds;
    }

    public void setChildEpisodeIds(List<String> childEpisodeIds) {
        this.childEpisodeIds = childEpisodeIds;
    }

    public JsonNode getPayloadJson() {
        return payloadJson;
    }

    public void setPayloadJson(JsonNode payloadJson) {
        this.payloadJson = payloadJson;
    }

    public Integer getTokenCount() {
        return tokenCount;
    }

    public void setTokenCount(Integer tokenCount) {
        this.tokenCount = tokenCount;
    }

    public String getVerificationStatus() {
        return verificationStatus;
    }

    public void setVerificationStatus(String verificationStatus) {
        this.verificationStatus = verificationStatus;
    }

    public String getFoldedIntoEpisodeId() {
        return foldedIntoEpisodeId;
    }

    public void setFoldedIntoEpisodeId(String foldedIntoEpisodeId) {
        this.foldedIntoEpisodeId = foldedIntoEpisodeId;
    }

    public String getRunId() {
        return runId;
    }

    public void setRunId(String runId) {
        this.runId = runId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}
