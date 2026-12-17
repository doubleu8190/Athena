package com.athena.org.mapper;

import com.athena.org.entity.UserDepartmentEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface UserDepartmentMapper extends BaseMapper<UserDepartmentEntity> {

    default void insertBatch(List<UserDepartmentEntity> rows) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        insertBatchInternal(rows);
    }

    @Insert({
            "<script>",
            "INSERT INTO user_departments (user_id, department_id, primary_department) VALUES ",
            "<foreach collection='rows' item='row' separator=','>",
            "(#{row.userId}, #{row.departmentId}, #{row.primaryDepartment})",
            "</foreach>",
            "</script>"
    })
    void insertBatchInternal(@Param("rows") List<UserDepartmentEntity> rows);
}
