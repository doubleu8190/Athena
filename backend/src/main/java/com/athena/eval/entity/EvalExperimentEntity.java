package com.athena.eval.entity;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.eval.enums.EvalExperimentMode;
import com.athena.eval.enums.EvalExperimentStatus;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;

@TableName(value = "eval_experiments", autoResultMap = true)
public class EvalExperimentEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String name;
    private String description;
    private EvalExperimentMode mode;
    private String datasetId;
    private String datasetVersionId;
    private String controlVariantId;
    private EvalExperimentStatus status;

    @TableField(value = "summary_diff_json", typeHandler = JsonbTypeHandler.class)
    private ExperimentSummaryDiff summaryDiff;

    private String createdBy;
    private Instant createdAt;
    private Instant finishedAt;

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

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public EvalExperimentMode getMode() {
        return mode;
    }

    public void setMode(EvalExperimentMode mode) {
        this.mode = mode;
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

    public String getControlVariantId() {
        return controlVariantId;
    }

    public void setControlVariantId(String controlVariantId) {
        this.controlVariantId = controlVariantId;
    }

    public EvalExperimentStatus getStatus() {
        return status;
    }

    public void setStatus(EvalExperimentStatus status) {
        this.status = status;
    }

    public ExperimentSummaryDiff getSummaryDiff() {
        return summaryDiff;
    }

    public void setSummaryDiff(ExperimentSummaryDiff summaryDiff) {
        this.summaryDiff = summaryDiff;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public void setCreatedBy(String createdBy) {
        this.createdBy = createdBy;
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
