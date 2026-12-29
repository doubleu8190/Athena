package com.athena.eval.entity;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.config.typehandler.StringListJsonbTypeHandler;
import com.athena.eval.enums.EvalTrialStatus;
import com.athena.eval.model.EvalTrialModels.TrajectorySummary;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/** 单条评测用例的单次采样执行实体（映射 eval_trials）。 */
@TableName(value = "eval_trials", autoResultMap = true)
public class EvalTrialEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String evalRunId;
    private String draftCaseId;
    private String versionCaseId;
    private Integer trialIndex;
    private String sessionId;
    private String threadId;
    private String branchId;
    private String baseCheckpointId;
    private String headCheckpointId;
    private String graphVersionId;
    private Integer superstepCount;

    @TableField(value = "visited_nodes_json", typeHandler = StringListJsonbTypeHandler.class)
    private List<String> visitedNodes;

    @TableField(value = "visited_subgraphs_json", typeHandler = StringListJsonbTypeHandler.class)
    private List<String> visitedSubgraphs;

    @TableField(typeHandler = StringListJsonbTypeHandler.class)
    private List<String> runIds;

    private EvalTrialStatus status;
    private Long latencyMs;
    private Long gradingLatencyMs;
    private Integer inputTokens;
    private Integer outputTokens;
    private BigDecimal totalCostUsd;

    @TableField(typeHandler = JsonbTypeHandler.class)
    private TrajectorySummary trajectorySummary;

    private BigDecimal autoScore;
    private Boolean autoPassed;
    private BigDecimal humanOverrideScore;
    private Boolean humanOverridePassed;
    private Boolean finalPassed;
    private String errorMessage;
    private Instant createdAt;
    private Instant finishedAt;
    private Instant claimedAt;
    private Instant leaseExpiresAt;
    private String workerId;
    private Integer attemptCount;

    public String getId() {
        return id;
    }

    public Instant getClaimedAt() {
        return claimedAt;
    }

    public void setClaimedAt(Instant claimedAt) {
        this.claimedAt = claimedAt;
    }

    public Instant getLeaseExpiresAt() {
        return leaseExpiresAt;
    }

    public void setLeaseExpiresAt(Instant leaseExpiresAt) {
        this.leaseExpiresAt = leaseExpiresAt;
    }

    public String getWorkerId() {
        return workerId;
    }

    public void setWorkerId(String workerId) {
        this.workerId = workerId;
    }

    public Integer getAttemptCount() {
        return attemptCount;
    }

    public void setAttemptCount(Integer attemptCount) {
        this.attemptCount = attemptCount;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getEvalRunId() {
        return evalRunId;
    }

    public void setEvalRunId(String evalRunId) {
        this.evalRunId = evalRunId;
    }

    public String getDraftCaseId() {
        return draftCaseId;
    }

    public void setDraftCaseId(String draftCaseId) {
        this.draftCaseId = draftCaseId;
    }

    public String getVersionCaseId() {
        return versionCaseId;
    }

    public void setVersionCaseId(String versionCaseId) {
        this.versionCaseId = versionCaseId;
    }

    public Integer getTrialIndex() {
        return trialIndex;
    }

    public void setTrialIndex(Integer trialIndex) {
        this.trialIndex = trialIndex;
    }

    public String getSessionId() {
        return sessionId;
    }

    public void setSessionId(String sessionId) {
        this.sessionId = sessionId;
    }

    public String getThreadId() {
        return threadId;
    }

    public void setThreadId(String threadId) {
        this.threadId = threadId;
    }

    public String getBranchId() {
        return branchId;
    }

    public void setBranchId(String branchId) {
        this.branchId = branchId;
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

    public String getGraphVersionId() {
        return graphVersionId;
    }

    public void setGraphVersionId(String graphVersionId) {
        this.graphVersionId = graphVersionId;
    }

    public Integer getSuperstepCount() {
        return superstepCount;
    }

    public void setSuperstepCount(Integer superstepCount) {
        this.superstepCount = superstepCount;
    }

    public List<String> getVisitedNodes() {
        return visitedNodes;
    }

    public void setVisitedNodes(List<String> visitedNodes) {
        this.visitedNodes = visitedNodes;
    }

    public List<String> getVisitedSubgraphs() {
        return visitedSubgraphs;
    }

    public void setVisitedSubgraphs(List<String> visitedSubgraphs) {
        this.visitedSubgraphs = visitedSubgraphs;
    }

    public List<String> getRunIds() {
        return runIds;
    }

    public void setRunIds(List<String> runIds) {
        this.runIds = runIds;
    }

    public EvalTrialStatus getStatus() {
        return status;
    }

    public void setStatus(EvalTrialStatus status) {
        this.status = status;
    }

    public Long getLatencyMs() {
        return latencyMs;
    }

    public void setLatencyMs(Long latencyMs) {
        this.latencyMs = latencyMs;
    }

    public Long getGradingLatencyMs() {
        return gradingLatencyMs;
    }

    public void setGradingLatencyMs(Long gradingLatencyMs) {
        this.gradingLatencyMs = gradingLatencyMs;
    }

    public Integer getInputTokens() {
        return inputTokens;
    }

    public void setInputTokens(Integer inputTokens) {
        this.inputTokens = inputTokens;
    }

    public Integer getOutputTokens() {
        return outputTokens;
    }

    public void setOutputTokens(Integer outputTokens) {
        this.outputTokens = outputTokens;
    }

    public BigDecimal getTotalCostUsd() {
        return totalCostUsd;
    }

    public void setTotalCostUsd(BigDecimal totalCostUsd) {
        this.totalCostUsd = totalCostUsd;
    }

    public TrajectorySummary getTrajectorySummary() {
        return trajectorySummary;
    }

    public void setTrajectorySummary(TrajectorySummary trajectorySummary) {
        this.trajectorySummary = trajectorySummary;
    }

    public BigDecimal getAutoScore() {
        return autoScore;
    }

    public void setAutoScore(BigDecimal autoScore) {
        this.autoScore = autoScore;
    }

    public Boolean getAutoPassed() {
        return autoPassed;
    }

    public void setAutoPassed(Boolean autoPassed) {
        this.autoPassed = autoPassed;
    }

    public BigDecimal getHumanOverrideScore() {
        return humanOverrideScore;
    }

    public void setHumanOverrideScore(BigDecimal humanOverrideScore) {
        this.humanOverrideScore = humanOverrideScore;
    }

    public Boolean getHumanOverridePassed() {
        return humanOverridePassed;
    }

    public void setHumanOverridePassed(Boolean humanOverridePassed) {
        this.humanOverridePassed = humanOverridePassed;
    }

    public Boolean getFinalPassed() {
        return finalPassed;
    }

    public void setFinalPassed(Boolean finalPassed) {
        this.finalPassed = finalPassed;
    }

    public String getErrorMessage() {
        return errorMessage;
    }

    public void setErrorMessage(String errorMessage) {
        this.errorMessage = errorMessage;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getFinishedAt() {
        return finishedAt;
    }

    public void setFinishedAt(Instant finishedAt) {
        this.finishedAt = finishedAt;
    }
}
