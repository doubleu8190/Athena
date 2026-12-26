package com.athena.graph.checkpoint.entity;

import com.athena.config.typehandler.JsonbListMapTypeHandler;
import com.athena.config.typehandler.JsonbMapTypeHandler;
import com.athena.graph.checkpoint.enums.GraphVersionStatus;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;
import java.util.List;
import java.util.Map;

@TableName(value = "graph_versions", autoResultMap = true)
public class GraphVersionEntity {

    @TableId
    private String id;
    private String graphId;
    private Integer versionNo;
    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> spec;
    private String irSha256;
    private GraphVersionStatus status;
    private String createdBy;
    private String changeSummary;
    @TableField(value = "ui_layout_json", typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> uiLayout;
    @TableField(value = "diagnostics_json", typeHandler = JsonbListMapTypeHandler.class)
    private List<Map<String, Object>> diagnostics;
    private Instant publishedAt;
    private Instant createdAt;
    private Instant updatedAt;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getGraphId() {
        return graphId;
    }

    public void setGraphId(String graphId) {
        this.graphId = graphId;
    }

    public Integer getVersionNo() {
        return versionNo;
    }

    public void setVersionNo(Integer versionNo) {
        this.versionNo = versionNo;
    }

    public Map<String, Object> getSpec() {
        return spec;
    }

    public void setSpec(Map<String, Object> spec) {
        this.spec = spec;
    }

    public String getIrSha256() {
        return irSha256;
    }

    public void setIrSha256(String irSha256) {
        this.irSha256 = irSha256;
    }

    public GraphVersionStatus getStatus() {
        return status;
    }

    public void setStatus(GraphVersionStatus status) {
        this.status = status;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public void setCreatedBy(String createdBy) {
        this.createdBy = createdBy;
    }

    public String getChangeSummary() {
        return changeSummary;
    }

    public void setChangeSummary(String changeSummary) {
        this.changeSummary = changeSummary;
    }

    public Map<String, Object> getUiLayout() {
        return uiLayout;
    }

    public void setUiLayout(Map<String, Object> uiLayout) {
        this.uiLayout = uiLayout;
    }

    public List<Map<String, Object>> getDiagnostics() {
        return diagnostics;
    }

    public void setDiagnostics(List<Map<String, Object>> diagnostics) {
        this.diagnostics = diagnostics;
    }

    public Instant getPublishedAt() {
        return publishedAt;
    }

    public void setPublishedAt(Instant publishedAt) {
        this.publishedAt = publishedAt;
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
