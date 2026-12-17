package com.athena.mcp.entity;

import com.athena.config.typehandler.JsonbMapTypeHandler;
import com.athena.config.typehandler.JsonbStringMapTypeHandler;
import com.athena.common.enums.ToolSideEffectLevel;
import com.baomidou.mybatisplus.annotation.FieldStrategy;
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
    private String functionName;
    private String description;

    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> inputSchema;

    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> outputSchema;

    private Boolean requiresApproval;
    private Boolean boundToMainAgent;
    private ToolSideEffectLevel sideEffectLevel;

    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String displayName;

    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String approvalSummaryTemplate;

    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String resultSummaryTemplate;

    @TableField(typeHandler = JsonbStringMapTypeHandler.class, updateStrategy = FieldStrategy.ALWAYS)
    private Map<String, String> parameterLabels;

    @TableField(typeHandler = JsonbStringMapTypeHandler.class, updateStrategy = FieldStrategy.ALWAYS)
    private Map<String, String> resultLabels;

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

    public String getFunctionName() {
        return functionName;
    }

    public void setFunctionName(String functionName) {
        this.functionName = functionName;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public Map<String, Object> getInputSchema() {
        return inputSchema;
    }

    public void setInputSchema(Map<String, Object> inputSchema) {
        this.inputSchema = inputSchema;
    }

    public Map<String, Object> getOutputSchema() {
        return outputSchema;
    }

    public void setOutputSchema(Map<String, Object> outputSchema) {
        this.outputSchema = outputSchema;
    }

    public Boolean getRequiresApproval() {
        return requiresApproval;
    }

    public void setRequiresApproval(Boolean requiresApproval) {
        this.requiresApproval = requiresApproval;
    }

    public Boolean getBoundToMainAgent() {
        return boundToMainAgent;
    }

    public void setBoundToMainAgent(Boolean boundToMainAgent) {
        this.boundToMainAgent = boundToMainAgent;
    }

    public ToolSideEffectLevel getSideEffectLevel() {
        return sideEffectLevel;
    }

    public void setSideEffectLevel(ToolSideEffectLevel sideEffectLevel) {
        this.sideEffectLevel = sideEffectLevel;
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

    public String getResultSummaryTemplate() {
        return resultSummaryTemplate;
    }

    public void setResultSummaryTemplate(String resultSummaryTemplate) {
        this.resultSummaryTemplate = resultSummaryTemplate;
    }

    public Map<String, String> getParameterLabels() {
        return parameterLabels;
    }

    public void setParameterLabels(Map<String, String> parameterLabels) {
        this.parameterLabels = parameterLabels;
    }

    public Map<String, String> getResultLabels() {
        return resultLabels;
    }

    public void setResultLabels(Map<String, String> resultLabels) {
        this.resultLabels = resultLabels;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}
