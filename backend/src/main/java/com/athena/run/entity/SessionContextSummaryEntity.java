package com.athena.run.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;

/**
 * 会话上下文压缩摘要实体（对应 session_context_summaries 表）。
 */
@TableName("session_context_summaries")
public class SessionContextSummaryEntity {

    @TableId
    private String id;

    private String sessionId;
    private String ownerId;
    private Long coveredThroughSequence;
    private String parentSummaryId;
    private String content;
    private String runId;
    private Long executionEpoch;
    private String idempotencyKey;
    private String policyVersionId;
    private String compressionModelProfileId;
    private String compressionPromptVersionId;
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

    public String getParentSummaryId() {
        return parentSummaryId;
    }

    public void setParentSummaryId(String parentSummaryId) {
        this.parentSummaryId = parentSummaryId;
    }

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content;
    }

    public String getRunId() {
        return runId;
    }

    public void setRunId(String runId) {
        this.runId = runId;
    }

    public Long getExecutionEpoch() {
        return executionEpoch;
    }

    public void setExecutionEpoch(Long executionEpoch) {
        this.executionEpoch = executionEpoch;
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

    public String getCompressionModelProfileId() {
        return compressionModelProfileId;
    }

    public void setCompressionModelProfileId(String compressionModelProfileId) {
        this.compressionModelProfileId = compressionModelProfileId;
    }

    public String getCompressionPromptVersionId() {
        return compressionPromptVersionId;
    }

    public void setCompressionPromptVersionId(String compressionPromptVersionId) {
        this.compressionPromptVersionId = compressionPromptVersionId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}
