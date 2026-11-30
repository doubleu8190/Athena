package com.athena.org.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;

/**
 * 部门管理员管辖范围实体（映射 dept_admin_scopes 表）。
 */
@TableName("dept_admin_scopes")
public class DeptAdminScopeEntity {

    private String userId;
    private String departmentId;
    private Boolean includeSubdepartments;
    private String grantedBy;
    private Instant createdAt;

    public String getUserId() {
        return userId;
    }

    public void setUserId(String userId) {
        this.userId = userId;
    }

    public String getDepartmentId() {
        return departmentId;
    }

    public void setDepartmentId(String departmentId) {
        this.departmentId = departmentId;
    }

    public Boolean getIncludeSubdepartments() {
        return includeSubdepartments;
    }

    public void setIncludeSubdepartments(Boolean includeSubdepartments) {
        this.includeSubdepartments = includeSubdepartments;
    }

    public String getGrantedBy() {
        return grantedBy;
    }

    public void setGrantedBy(String grantedBy) {
        this.grantedBy = grantedBy;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}
