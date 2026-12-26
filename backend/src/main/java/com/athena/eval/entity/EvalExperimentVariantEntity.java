package com.athena.eval.entity;

import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;

@TableName(value = "eval_experiment_variants", autoResultMap = true)
public class EvalExperimentVariantEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String experimentId;
    private String variantKey;
    private String label;
    private Boolean isControl;
    private String evalRunId;
    private String overrideGraphVersionId;
    private String overrideModelProfileId;
    private String overridePromptVersionId;

    @TableField(value = "execution_overrides_json", typeHandler = JsonbTypeHandler.class)
    private ExecutionOverrides executionOverrides;

    private Instant createdAt;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getExperimentId() {
        return experimentId;
    }

    public void setExperimentId(String experimentId) {
        this.experimentId = experimentId;
    }

    public String getVariantKey() {
        return variantKey;
    }

    public void setVariantKey(String variantKey) {
        this.variantKey = variantKey;
    }

    public String getLabel() {
        return label;
    }

    public void setLabel(String label) {
        this.label = label;
    }

    public Boolean getIsControl() {
        return isControl;
    }

    public void setIsControl(Boolean isControl) {
        this.isControl = isControl;
    }

    public String getEvalRunId() {
        return evalRunId;
    }

    public void setEvalRunId(String evalRunId) {
        this.evalRunId = evalRunId;
    }

    public String getOverrideGraphVersionId() {
        return overrideGraphVersionId;
    }

    public void setOverrideGraphVersionId(String overrideGraphVersionId) {
        this.overrideGraphVersionId = overrideGraphVersionId;
    }

    public String getOverrideModelProfileId() {
        return overrideModelProfileId;
    }

    public void setOverrideModelProfileId(String overrideModelProfileId) {
        this.overrideModelProfileId = overrideModelProfileId;
    }

    public String getOverridePromptVersionId() {
        return overridePromptVersionId;
    }

    public void setOverridePromptVersionId(String overridePromptVersionId) {
        this.overridePromptVersionId = overridePromptVersionId;
    }

    public ExecutionOverrides getExecutionOverrides() {
        return executionOverrides;
    }

    public void setExecutionOverrides(ExecutionOverrides executionOverrides) {
        this.executionOverrides = executionOverrides;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}
