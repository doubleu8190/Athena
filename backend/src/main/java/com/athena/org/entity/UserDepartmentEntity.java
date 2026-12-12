package com.athena.org.entity;

import com.baomidou.mybatisplus.annotation.TableName;

/**
 * 用户与部门多对多归属关系实体（映射 user_departments 表）。
 */
@TableName("user_departments")
public class UserDepartmentEntity {

    private String userId;
    private String departmentId;
    private Boolean primaryDepartment;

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

    public Boolean getPrimaryDepartment() {
        return primaryDepartment;
    }

    public void setPrimaryDepartment(Boolean primaryDepartment) {
        this.primaryDepartment = primaryDepartment;
    }
}
