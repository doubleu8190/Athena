package com.athena.eval.entity;

import java.time.Instant;

import com.athena.eval.enums.EvalRunStatus;
import com.athena.eval.enums.EvalTriggerSource;
import com.athena.eval.model.EvalRunModels.BudgetConfig;
import com.athena.eval.model.EvalRunModels.JudgeConfig;
import com.athena.eval.model.EvalRunModels.RunSummaryMetrics;
import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.athena.eval.typehandler.BudgetConfigTypeHandler;
import com.athena.eval.typehandler.JudgeConfigTypeHandler;
import com.athena.eval.typehandler.RunSummaryMetricsTypeHandler;
import com.athena.eval.typehandler.ExecutionOverridesTypeHandler;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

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

    @TableField(value = "execution_overrides_json", typeHandler = ExecutionOverridesTypeHandler.class)
    private ExecutionOverrides executionOverrides;

    @TableField(value = "judge_config_json", typeHandler = JudgeConfigTypeHandler.class)
    private JudgeConfig judgeConfig;

    private Integer trialsPerCase;

    @TableField(value = "budget_config_json", typeHandler = BudgetConfigTypeHandler.class)
    private BudgetConfig budgetConfig;

    private EvalRunStatus status;

    @TableField(value = "summary_metrics_json", typeHandler = RunSummaryMetricsTypeHandler.class)
    private RunSummaryMetrics summaryMetrics;

    private EvalTriggerSource triggerSource;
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

    public ExecutionOverrides getExecutionOverrides() {
        return executionOverrides;
    }

    public void setExecutionOverrides(ExecutionOverrides executionOverrides) {
        this.executionOverrides = executionOverrides;
    }

    public JudgeConfig getJudgeConfig() {
        return judgeConfig;
    }

    public void setJudgeConfig(JudgeConfig judgeConfigJson) {
        this.judgeConfig = judgeConfigJson;
    }

    public Integer getTrialsPerCase() {
        return trialsPerCase;
    }

    public void setTrialsPerCase(Integer trialsPerCase) {
        this.trialsPerCase = trialsPerCase;
    }

    public BudgetConfig getBudgetConfig() {
        return budgetConfig;
    }

    public void setBudgetConfig(BudgetConfig budgetConfigJson) {
        this.budgetConfig = budgetConfigJson;
    }

    public EvalRunStatus getStatus() {
        return status;
    }

    public void setStatus(EvalRunStatus status) {
        this.status = status;
    }

    public RunSummaryMetrics getSummaryMetrics() {
        return summaryMetrics;
    }

    public void setSummaryMetrics(RunSummaryMetrics summaryMetricsJson) {
        this.summaryMetrics = summaryMetricsJson;
    }

    public EvalTriggerSource getTriggerSource() {
        return triggerSource;
    }

    public void setTriggerSource(EvalTriggerSource triggerSource) {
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
