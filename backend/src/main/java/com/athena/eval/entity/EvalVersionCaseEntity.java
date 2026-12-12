package com.athena.eval.entity;

import com.athena.eval.enums.EvalCaseSeverity;
import com.athena.eval.model.EvalCaseModels.EvalCasePayload;
import com.athena.eval.typehandler.EvalCasePayloadTypeHandler;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

/**
 * 评测集版本冻结用例快照实体（映射 eval_version_cases）。
 */
@TableName(value = "eval_version_cases", autoResultMap = true)
public class EvalVersionCaseEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    private String datasetVersionId;
    private String draftCaseId;
    private String caseKey;
    private String title;
    private String category;
    private EvalCaseSeverity severity;
    private Integer sortOrder;

    @TableField(typeHandler = EvalCasePayloadTypeHandler.class)
    private EvalCasePayload payload;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getDatasetVersionId() {
        return datasetVersionId;
    }

    public void setDatasetVersionId(String datasetVersionId) {
        this.datasetVersionId = datasetVersionId;
    }

    public String getDraftCaseId() {
        return draftCaseId;
    }

    public void setDraftCaseId(String draftCaseId) {
        this.draftCaseId = draftCaseId;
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

    public Integer getSortOrder() {
        return sortOrder;
    }

    public void setSortOrder(Integer sortOrder) {
        this.sortOrder = sortOrder;
    }

    public EvalCasePayload getPayload() {
        return payload;
    }

    public void setPayload(EvalCasePayload payloadJson) {
        this.payload = payloadJson;
    }
}
