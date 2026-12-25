package com.athena.graph.checkpoint.entity;

import com.athena.config.typehandler.JsonbMapTypeHandler;
import com.athena.graph.checkpoint.enums.GraphVersionStatus;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;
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
    private Instant publishedAt;
    private Instant createdAt;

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
}
