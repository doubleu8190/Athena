package com.athena.eval.entity;

import com.athena.config.typehandler.JsonbMapTypeHandler;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;

/**
 * 评测评分明细实体（映射 eval_grader_results）。
 */
@TableName(value = "eval_grader_results", autoResultMap = true)
public class EvalGraderResultEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String trialId;
    private String graderName;
    private String graderType;
    private BigDecimal score;
    private BigDecimal maxScore;
    private Boolean passed;
    private String reasoning;

    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> evidenceJson;

    private String judgeModelId;
    private String reviewerId;
    private Instant createdAt;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getTrialId() {
        return trialId;
    }

    public void setTrialId(String trialId) {
        this.trialId = trialId;
    }

    public String getGraderName() {
        return graderName;
    }

    public void setGraderName(String graderName) {
        this.graderName = graderName;
    }

    public String getGraderType() {
        return graderType;
    }

    public void setGraderType(String graderType) {
        this.graderType = graderType;
    }

    public BigDecimal getScore() {
        return score;
    }

    public void setScore(BigDecimal score) {
        this.score = score;
    }

    public BigDecimal getMaxScore() {
        return maxScore;
    }

    public void setMaxScore(BigDecimal maxScore) {
        this.maxScore = maxScore;
    }

    public Boolean getPassed() {
        return passed;
    }

    public void setPassed(Boolean passed) {
        this.passed = passed;
    }

    public String getReasoning() {
        return reasoning;
    }

    public void setReasoning(String reasoning) {
        this.reasoning = reasoning;
    }

    public Map<String, Object> getEvidenceJson() {
        return evidenceJson;
    }

    public void setEvidenceJson(Map<String, Object> evidenceJson) {
        this.evidenceJson = evidenceJson;
    }

    public String getJudgeModelId() {
        return judgeModelId;
    }

    public void setJudgeModelId(String judgeModelId) {
        this.judgeModelId = judgeModelId;
    }

    public String getReviewerId() {
        return reviewerId;
    }

    public void setReviewerId(String reviewerId) {
        this.reviewerId = reviewerId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}
