package com.athena.eval.entity;

import com.athena.config.typehandler.JsonbTypeHandler;

import java.time.Instant;
import java.util.List;

import com.athena.eval.enums.EvalCaseKind;
import com.athena.eval.enums.EvalCaseSeverity;
import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.athena.eval.model.EvalCaseModels.ContextSetup;
import com.athena.eval.model.EvalCaseModels.EvalTurn;
import com.athena.eval.model.EvalCaseModels.GraderSpec;
import com.athena.eval.model.EvalCaseModels.ToolMockRule;
import com.athena.eval.typehandler.EvalTurnListTypeHandler;
import com.athena.eval.typehandler.GraderSpecListTypeHandler;
import com.athena.eval.typehandler.ToolMockRuleListTypeHandler;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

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
    private EvalCaseSeverity severity;
    private Boolean enabled;

    @TableField(typeHandler = JsonbTypeHandler.class)
    private ContextSetup contextSetup;

    @TableField(typeHandler = EvalTurnListTypeHandler.class)
    private List<EvalTurn> turns;

    @TableField(typeHandler = ToolMockRuleListTypeHandler.class)
    private List<ToolMockRule> toolMocks;

    @TableField(typeHandler = JsonbTypeHandler.class)
    private ApprovalPolicy approvalPolicy;

    @TableField(typeHandler = GraderSpecListTypeHandler.class)
    private List<GraderSpec> graders;

    private String sourceSessionId;
    private EvalCaseKind caseKind;
    private String checkpointSnapshotId;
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

    public EvalCaseSeverity getSeverity() {
        return severity;
    }

    public void setSeverity(EvalCaseSeverity severity) {
        this.severity = severity;
    }

    public Boolean getEnabled() {
        return enabled;
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
    }

    public ContextSetup getContextSetup() {
        return contextSetup;
    }

    public void setContextSetup(ContextSetup contextSetupJson) {
        this.contextSetup = contextSetupJson;
    }

    public List<EvalTurn> getTurns() {
        return turns;
    }

    public void setTurns(List<EvalTurn> turnsJson) {
        this.turns = turnsJson;
    }

    public List<ToolMockRule> getToolMocks() {
        return toolMocks;
    }

    public void setToolMocks(List<ToolMockRule> toolMocksJson) {
        this.toolMocks = toolMocksJson;
    }

    public ApprovalPolicy getApprovalPolicy() {
        return approvalPolicy;
    }

    public void setApprovalPolicy(ApprovalPolicy approvalPolicyJson) {
        this.approvalPolicy = approvalPolicyJson;
    }

    public List<GraderSpec> getGraders() {
        return graders;
    }

    public void setGraders(List<GraderSpec> gradersJson) {
        this.graders = gradersJson;
    }

    public String getSourceSessionId() {
        return sourceSessionId;
    }

    public void setSourceSessionId(String sourceSessionId) {
        this.sourceSessionId = sourceSessionId;
    }

    public EvalCaseKind getCaseKind() {
        return caseKind == null ? EvalCaseKind.CONVERSATION : caseKind;
    }

    public void setCaseKind(EvalCaseKind caseKind) {
        this.caseKind = caseKind;
    }

    public String getCheckpointSnapshotId() {
        return checkpointSnapshotId;
    }

    public void setCheckpointSnapshotId(String checkpointSnapshotId) {
        this.checkpointSnapshotId = checkpointSnapshotId;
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
