package com.athena.mcp.entity;

import com.athena.config.typehandler.JsonbMapTypeHandler;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;
import java.util.Map;

/**
 * MCP 工具持久化实体（对应 mcp_tools 表）。
 */
@TableName(value = "mcp_tools", autoResultMap = true)
public class McpToolEntity {

    @TableId
    private String id;

    private String serverId;
    private String remoteName;
    private String modelName;
    private String description;

    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> inputSchemaJson;

    private Boolean requiresApproval;
    private String displayName;
    private String approvalSummaryTemplate;

    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> parameterLabelsJson;

    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> resultLabelsJson;

    private Instant createdAt;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getServerId() {
        return serverId;
    }

    public void setServerId(String serverId) {
        this.serverId = serverId;
    }

    public String getRemoteName() {
        return remoteName;
    }

    public void setRemoteName(String remoteName) {
        this.remoteName = remoteName;
    }

    public String getModelName() {
        return modelName;
    }

    public void setModelName(String modelName) {
        this.modelName = modelName;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public Map<String, Object> getInputSchemaJson() {
        return inputSchemaJson;
    }

    public void setInputSchemaJson(Map<String, Object> inputSchemaJson) {
        this.inputSchemaJson = inputSchemaJson;
    }

    public Boolean getRequiresApproval() {
        return requiresApproval;
    }

    public void setRequiresApproval(Boolean requiresApproval) {
        this.requiresApproval = requiresApproval;
    }

    public String getDisplayName() {
        return displayName;
    }

    public void setDisplayName(String displayName) {
        this.displayName = displayName;
    }

    public String getApprovalSummaryTemplate() {
        return approvalSummaryTemplate;
    }

    public void setApprovalSummaryTemplate(String approvalSummaryTemplate) {
        this.approvalSummaryTemplate = approvalSummaryTemplate;
    }

    public Map<String, Object> getParameterLabelsJson() {
        return parameterLabelsJson;
    }

    public void setParameterLabelsJson(Map<String, Object> parameterLabelsJson) {
        this.parameterLabelsJson = parameterLabelsJson;
    }

    public Map<String, Object> getResultLabelsJson() {
        return resultLabelsJson;
    }

    public void setResultLabelsJson(Map<String, Object> resultLabelsJson) {
        this.resultLabelsJson = resultLabelsJson;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}
