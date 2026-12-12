package com.athena.eval.entity;

import com.athena.eval.enums.EvalGraderType;
import com.athena.eval.model.GraderEvidence;
import com.athena.eval.typehandler.GraderEvidenceTypeHandler;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.math.BigDecimal;
import java.time.Instant;

/**
 * 评测评分明细实体（映射 eval_grader_results）。
 */
@TableName(value = "eval_grader_results", autoResultMap = true)
public class EvalGraderResultEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String trialId;
    private String graderName;
    private EvalGraderType graderType;
    private BigDecimal score;
    private BigDecimal maxScore;
    private Boolean passed;
    private String reasoning;

    @TableField(typeHandler = GraderEvidenceTypeHandler.class)
    private GraderEvidence evidence;

    private String judgeModelProfileId;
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

    public EvalGraderType getGraderType() {
        return graderType;
    }

    public void setGraderType(EvalGraderType graderType) {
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

    public GraderEvidence getEvidence() {
        return evidence;
    }

    public void setEvidence(GraderEvidence evidence) {
        this.evidence = evidence;
    }

    public String getJudgeModelProfileId() {
        return judgeModelProfileId;
    }

    public void setJudgeModelProfileId(String judgeModelProfileId) {
        this.judgeModelProfileId = judgeModelProfileId;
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
