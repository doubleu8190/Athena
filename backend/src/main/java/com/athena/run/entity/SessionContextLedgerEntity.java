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
 * 会话上下文工作状态账本实体（对应 session_context_ledgers 表）。
 */
@TableName(value = "session_context_ledgers", autoResultMap = true)
public class SessionContextLedgerEntity {

    @TableId
    private String id;

    private String sessionId;
    private String ownerId;
    private Long coveredThroughSequence;
    private String parentLedgerId;

    @TableField(typeHandler = JsonNodeTypeHandler.class)
    private JsonNode ledgerJson;

    @TableField(typeHandler = StringListJsonbTypeHandler.class)
    private List<String> activeEpisodeIds;

    private Integer tokenCount;
    private String runId;
    private String idempotencyKey;
    private String policyVersionId;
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

    public Long getCoveredThroughSequence() {
        return coveredThroughSequence;
    }

    public void setCoveredThroughSequence(Long coveredThroughSequence) {
        this.coveredThroughSequence = coveredThroughSequence;
    }

    public String getParentLedgerId() {
        return parentLedgerId;
    }

    public void setParentLedgerId(String parentLedgerId) {
        this.parentLedgerId = parentLedgerId;
    }

    public JsonNode getLedgerJson() {
        return ledgerJson;
    }

    public void setLedgerJson(JsonNode ledgerJson) {
        this.ledgerJson = ledgerJson;
    }

    public List<String> getActiveEpisodeIds() {
        return activeEpisodeIds;
    }

    public void setActiveEpisodeIds(List<String> activeEpisodeIds) {
        this.activeEpisodeIds = activeEpisodeIds;
    }

    public Integer getTokenCount() {
        return tokenCount;
    }

    public void setTokenCount(Integer tokenCount) {
        this.tokenCount = tokenCount;
    }

    public String getRunId() {
        return runId;
    }

    public void setRunId(String runId) {
        this.runId = runId;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public void setIdempotencyKey(String idempotencyKey) {
        this.idempotencyKey = idempotencyKey;
    }

    public String getPolicyVersionId() {
        return policyVersionId;
    }

    public void setPolicyVersionId(String policyVersionId) {
        this.policyVersionId = policyVersionId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}
