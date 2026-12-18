package com.athena.org.mapper;

import com.athena.org.entity.UserDepartmentEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface UserDepartmentMapper extends BaseMapper<UserDepartmentEntity> {

    @Select({
            "SELECT ud.department_id AS department_id, COUNT(*) AS user_count",
            "FROM user_departments ud",
            "JOIN users u ON u.id = ud.user_id",
            "WHERE u.status = 'active' AND u.deleted_at IS NULL",
            "GROUP BY ud.department_id"
    })
    List<DepartmentUserCount> countActiveUsersByDepartment();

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

    class DepartmentUserCount {

        private String departmentId;
        private long userCount;

        public String getDepartmentId() {
            return departmentId;
        }

        public void setDepartmentId(String departmentId) {
            this.departmentId = departmentId;
        }

        public long getUserCount() {
            return userCount;
        }

        public void setUserCount(long userCount) {
            this.userCount = userCount;
        }
    }
}
