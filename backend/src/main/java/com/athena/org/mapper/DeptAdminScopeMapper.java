package com.athena.org.mapper;

import com.athena.org.entity.DeptAdminScopeEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface DeptAdminScopeMapper extends BaseMapper<DeptAdminScopeEntity> {

    default void insertBatch(List<DeptAdminScopeEntity> rows) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        insertBatchInternal(rows);
    }

    @Insert({
            "<script>",
            "INSERT INTO dept_admin_scopes (user_id, department_id, include_subdepartments, granted_by, created_at) VALUES ",
            "<foreach collection='rows' item='row' separator=','>",
            "(#{row.userId}, #{row.departmentId}, #{row.includeSubdepartments}, #{row.grantedBy}, #{row.createdAt})",
            "</foreach>",
            "</script>"
    })
    void insertBatchInternal(@Param("rows") List<DeptAdminScopeEntity> rows);
}
