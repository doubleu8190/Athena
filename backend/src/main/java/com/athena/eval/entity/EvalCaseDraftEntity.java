package com.athena.eval.entity;

import com.athena.config.typehandler.JsonbListTypeHandler;
import com.athena.config.typehandler.JsonbMapTypeHandler;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 可编辑评测用例草稿实体（映射 eval_case_drafts）。
 */
@TableName(value = "eval_case_drafts", autoResultMap = true)
public class EvalCaseDraftEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String datasetId;
    private String caseKey;
    private String title;
    private String category;
    private String severity;
    private Boolean enabled;

    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> contextSetupJson;

    @TableField(typeHandler = JsonbListTypeHandler.class)
    private List<Object> turnsJson;

    @TableField(typeHandler = JsonbListTypeHandler.class)
    private List<Object> toolMocksJson;

    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> approvalPolicyJson;

    @TableField(typeHandler = JsonbListTypeHandler.class)
    private List<Object> gradersJson;

    private String sourceSessionId;
    private Integer sortOrder;
    private Instant createdAt;
    private Instant updatedAt;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getDatasetId() {
        return datasetId;
    }

    public void setDatasetId(String datasetId) {
        this.datasetId = datasetId;
    }

    public String getCaseKey() {
        return caseKey;
    }

    public void setCaseKey(String caseKey) {
        this.caseKey = caseKey;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public String getCategory() {
        return category;
    }

    public void setCategory(String category) {
        this.category = category;
    }

    public String getSeverity() {
        return severity;
    }

    public void setSeverity(String severity) {
        this.severity = severity;
    }

    public Boolean getEnabled() {
        return enabled;
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
    }

    public Map<String, Object> getContextSetupJson() {
        return contextSetupJson;
    }

    public void setContextSetupJson(Map<String, Object> contextSetupJson) {
        this.contextSetupJson = contextSetupJson;
    }

    public List<Object> getTurnsJson() {
        return turnsJson;
    }

    public void setTurnsJson(List<Object> turnsJson) {
        this.turnsJson = turnsJson;
    }

    public List<Object> getToolMocksJson() {
        return toolMocksJson;
    }

    public void setToolMocksJson(List<Object> toolMocksJson) {
        this.toolMocksJson = toolMocksJson;
    }

    public Map<String, Object> getApprovalPolicyJson() {
        return approvalPolicyJson;
    }

    public void setApprovalPolicyJson(Map<String, Object> approvalPolicyJson) {
        this.approvalPolicyJson = approvalPolicyJson;
    }

    public List<Object> getGradersJson() {
        return gradersJson;
    }

    public void setGradersJson(List<Object> gradersJson) {
        this.gradersJson = gradersJson;
    }

    public String getSourceSessionId() {
        return sourceSessionId;
    }

    public void setSourceSessionId(String sourceSessionId) {
        this.sourceSessionId = sourceSessionId;
    }

    public Integer getSortOrder() {
        return sortOrder;
    }

    public void setSortOrder(Integer sortOrder) {
        this.sortOrder = sortOrder;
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
