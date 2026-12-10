package com.athena.eval.entity;

import com.athena.config.typehandler.JsonbMapTypeHandler;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;
import java.util.Map;

/**
 * 评测实验 / 回归任务实体（映射 eval_runs）。
 */
@TableName(value = "eval_runs", autoResultMap = true)
public class EvalRunEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String name;
    private String datasetId;
    private String datasetVersionId;
    private String baselineRunId;
    private Boolean isBaseline;

    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> targetConfigJson;

    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> judgeConfigJson;

    private Integer trialsPerCase;
    private Integer concurrencyLimit;

    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> budgetConfigJson;

    private String status;

    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> summaryMetricsJson;

    private String triggerSource;
    private String gitCommit;
    private String triggeredBy;
    private Instant startedAt;
    private Instant finishedAt;
    private Instant createdAt;
    private Instant updatedAt;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getDatasetId() {
        return datasetId;
    }

    public void setDatasetId(String datasetId) {
        this.datasetId = datasetId;
    }

    public String getDatasetVersionId() {
        return datasetVersionId;
    }

    public void setDatasetVersionId(String datasetVersionId) {
        this.datasetVersionId = datasetVersionId;
    }

    public String getBaselineRunId() {
        return baselineRunId;
    }

    public void setBaselineRunId(String baselineRunId) {
        this.baselineRunId = baselineRunId;
    }

    public Boolean getIsBaseline() {
        return isBaseline;
    }

    public void setIsBaseline(Boolean isBaseline) {
        this.isBaseline = isBaseline;
    }

    public Map<String, Object> getTargetConfigJson() {
        return targetConfigJson;
    }

    public void setTargetConfigJson(Map<String, Object> targetConfigJson) {
        this.targetConfigJson = targetConfigJson;
    }

    public Map<String, Object> getJudgeConfigJson() {
        return judgeConfigJson;
    }

    public void setJudgeConfigJson(Map<String, Object> judgeConfigJson) {
        this.judgeConfigJson = judgeConfigJson;
    }

    public Integer getTrialsPerCase() {
        return trialsPerCase;
    }

    public void setTrialsPerCase(Integer trialsPerCase) {
        this.trialsPerCase = trialsPerCase;
    }

    public Integer getConcurrencyLimit() {
        return concurrencyLimit;
    }

    public void setConcurrencyLimit(Integer concurrencyLimit) {
        this.concurrencyLimit = concurrencyLimit;
    }

    public Map<String, Object> getBudgetConfigJson() {
        return budgetConfigJson;
    }

    public void setBudgetConfigJson(Map<String, Object> budgetConfigJson) {
        this.budgetConfigJson = budgetConfigJson;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Map<String, Object> getSummaryMetricsJson() {
        return summaryMetricsJson;
    }

    public void setSummaryMetricsJson(Map<String, Object> summaryMetricsJson) {
        this.summaryMetricsJson = summaryMetricsJson;
    }

    public String getTriggerSource() {
        return triggerSource;
    }

    public void setTriggerSource(String triggerSource) {
        this.triggerSource = triggerSource;
    }

    public String getGitCommit() {
        return gitCommit;
    }

    public void setGitCommit(String gitCommit) {
        this.gitCommit = gitCommit;
    }

    public String getTriggeredBy() {
        return triggeredBy;
    }

    public void setTriggeredBy(String triggeredBy) {
        this.triggeredBy = triggeredBy;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public void setStartedAt(Instant startedAt) {
        this.startedAt = startedAt;
    }

    public Instant getFinishedAt() {
        return finishedAt;
    }

    public void setFinishedAt(Instant finishedAt) {
        this.finishedAt = finishedAt;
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
