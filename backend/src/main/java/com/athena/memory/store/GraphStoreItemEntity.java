package com.athena.memory.store;

import com.athena.config.typehandler.JsonbMapTypeHandler;
import com.athena.config.typehandler.JsonbTypeHandler;
import com.athena.config.typehandler.StringArrayTypeHandler;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;
import java.util.List;
import java.util.Map;

@TableName(value = "graph_store_items", autoResultMap = true)
public class GraphStoreItemEntity {

    @TableField(typeHandler = StringArrayTypeHandler.class)
    private List<String> namespace;
    private String namespacePath;
    private String itemKey;
    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> value;
    private String searchText;
    @TableField(typeHandler = JsonbMapTypeHandler.class)
    private Map<String, Object> metadata;
    @TableField(typeHandler = JsonbTypeHandler.class)
    private StoreItemAcl acl;
    private String embeddingRef;
    private Long version;
    private Instant createdAt;
    private Instant updatedAt;

    public List<String> getNamespace() {
        return namespace;
    }

    public void setNamespace(List<String> namespace) {
        this.namespace = namespace;
    }

    public String getNamespacePath() {
        return namespacePath;
    }

    public void setNamespacePath(String namespacePath) {
        this.namespacePath = namespacePath;
    }

    public String getItemKey() {
        return itemKey;
    }

    public void setItemKey(String itemKey) {
        this.itemKey = itemKey;
    }

    public Map<String, Object> getValue() {
        return value;
    }

    public void setValue(Map<String, Object> value) {
        this.value = value;
    }

    public String getSearchText() {
        return searchText;
    }

    public void setSearchText(String searchText) {
        this.searchText = searchText;
    }

    public Map<String, Object> getMetadata() {
        return metadata;
    }

    public void setMetadata(Map<String, Object> metadata) {
        this.metadata = metadata;
    }

    public StoreItemAcl getAcl() {
        return acl;
    }

    public void setAcl(StoreItemAcl acl) {
        this.acl = acl;
    }

    public String getEmbeddingRef() {
        return embeddingRef;
    }

    public void setEmbeddingRef(String embeddingRef) {
        this.embeddingRef = embeddingRef;
    }

    public Long getVersion() {
        return version;
    }

    public void setVersion(Long version) {
        this.version = version;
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
