package com.athena.llm.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;

/**
 * 上下文压缩策略版本持久化实体（对应 llm_compression_policy_versions 表）。
 */
@TableName("llm_compression_policy_versions")
public class LlmCompressionPolicyVersionEntity {

    @TableId
    private String id;

    private String compressionModelProfileId;
    private Long triggerTokens;
    private Double triggerRatio;
    private Double targetRatio;
    private Double recentRatio;
    private Long recentTokenCap;
    private Double summaryRatio;
    private Long summaryTokenCap;
    private Instant createdAt;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getCompressionModelProfileId() {
        return compressionModelProfileId;
    }

    public void setCompressionModelProfileId(String compressionModelProfileId) {
        this.compressionModelProfileId = compressionModelProfileId;
    }

    public Long getTriggerTokens() {
        return triggerTokens;
    }

    public void setTriggerTokens(Long triggerTokens) {
        this.triggerTokens = triggerTokens;
    }

    public Double getTriggerRatio() {
        return triggerRatio;
    }

    public void setTriggerRatio(Double triggerRatio) {
        this.triggerRatio = triggerRatio;
    }

    public Double getTargetRatio() {
        return targetRatio;
    }

    public void setTargetRatio(Double targetRatio) {
        this.targetRatio = targetRatio;
    }

    public Double getRecentRatio() {
        return recentRatio;
    }

    public void setRecentRatio(Double recentRatio) {
        this.recentRatio = recentRatio;
    }

    public Long getRecentTokenCap() {
        return recentTokenCap;
    }

    public void setRecentTokenCap(Long recentTokenCap) {
        this.recentTokenCap = recentTokenCap;
    }

    public Double getSummaryRatio() {
        return summaryRatio;
    }

    public void setSummaryRatio(Double summaryRatio) {
        this.summaryRatio = summaryRatio;
    }

    public Long getSummaryTokenCap() {
        return summaryTokenCap;
    }

    public void setSummaryTokenCap(Long summaryTokenCap) {
        this.summaryTokenCap = summaryTokenCap;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}
