package com.athena.mcp.entity;

import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.model.ResourceType;
import com.athena.access.model.VisibilityScope;
import com.athena.mcp.model.McpModels.McpServerConfig;
import com.athena.mcp.model.McpModels.McpTransport;
import com.athena.mcp.typehandler.McpServerConfigTypeHandler;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;
import org.springframework.http.HttpStatus;

/**
 * MCP Server 持久化实体（对应 mcp_servers 表）。
 */
@TableName(value = "mcp_servers", autoResultMap = true)
public class McpServerEntity {

    @TableId
    private String id;

    private String name;
    private String transport;

    @TableField(value = "config_json", typeHandler = McpServerConfigTypeHandler.class)
    private McpServerConfig config;

    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private byte[] secretsCiphertext;

    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private byte[] secretsNonce;

    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Integer keyVersion;

    private Integer configVersion;
    private Boolean enabled;
    private String visibilityScope;

    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String ownerDepartmentId;
    private String createdBy;
    private Instant deletedAt;
    private Instant createdAt;
    private Instant updatedAt;
    private Instant toolsDiscoveredAt;

    public ResourceAccessTarget toAccessTarget() {
        return new ResourceAccessTarget(
                ResourceType.MCP_SERVER, id, VisibilityScope.fromValue(visibilityScope), null, ownerDepartmentId);
    }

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

    public String getTransport() {
        return transport;
    }

    public void setTransport(String transport) {
        this.transport = transport;
    }

    public McpServerConfig getConfig() {
        return config;
    }

    public void setConfig(McpServerConfig config) {
        this.config = config;
    }

    /**
     * 校验已落库连接配置非空且与 transport 列一致，不一致时抛出 500 mcp_config_invalid。
     */
    public McpServerConfig requireConfig() {
        if (transport == null || config == null) {
            throw new DomainException(HttpStatus.INTERNAL_SERVER_ERROR, "mcp_config_invalid");
        }
        McpTransport expected;
        try {
            expected = McpTransport.fromValue(transport);
        } catch (DomainException e) {
            throw new DomainException(HttpStatus.INTERNAL_SERVER_ERROR, "mcp_config_invalid");
        }
        if (config.transport() != expected) {
            throw new DomainException(HttpStatus.INTERNAL_SERVER_ERROR, "mcp_config_invalid");
        }
        return config;
    }

    public byte[] getSecretsCiphertext() {
        return secretsCiphertext;
    }

    public void setSecretsCiphertext(byte[] secretsCiphertext) {
        this.secretsCiphertext = secretsCiphertext;
    }

    public byte[] getSecretsNonce() {
        return secretsNonce;
    }

    public void setSecretsNonce(byte[] secretsNonce) {
        this.secretsNonce = secretsNonce;
    }

    public Integer getKeyVersion() {
        return keyVersion;
    }

    public void setKeyVersion(Integer keyVersion) {
        this.keyVersion = keyVersion;
    }

    public Integer getConfigVersion() {
        return configVersion;
    }

    public void setConfigVersion(Integer configVersion) {
        this.configVersion = configVersion;
    }

    public Boolean getEnabled() {
        return enabled;
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
    }

    public String getVisibilityScope() {
        return visibilityScope;
    }

    public void setVisibilityScope(String visibilityScope) {
        this.visibilityScope = visibilityScope;
    }

    public String getOwnerDepartmentId() {
        return ownerDepartmentId;
    }

    public void setOwnerDepartmentId(String ownerDepartmentId) {
        this.ownerDepartmentId = ownerDepartmentId;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public void setCreatedBy(String createdBy) {
        this.createdBy = createdBy;
    }

    public Instant getDeletedAt() {
        return deletedAt;
    }

    public void setDeletedAt(Instant deletedAt) {
        this.deletedAt = deletedAt;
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

    public Instant getToolsDiscoveredAt() {
        return toolsDiscoveredAt;
    }

    public void setToolsDiscoveredAt(Instant toolsDiscoveredAt) {
        this.toolsDiscoveredAt = toolsDiscoveredAt;
    }
}
