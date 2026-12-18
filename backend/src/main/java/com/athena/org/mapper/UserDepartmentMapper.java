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

    default void deletePairsBatch(List<UserDepartmentPair> pairs) {
        if (pairs == null || pairs.isEmpty()) {
            return;
        }
        deletePairsBatchInternal(pairs);
    }

    @org.apache.ibatis.annotations.Delete({
            "<script>",
            "DELETE FROM user_departments WHERE (user_id, department_id) IN ",
            "<foreach collection='pairs' item='pair' open='(' separator=',' close=')'>",
            "(#{pair.userId}, #{pair.departmentId})",
            "</foreach>",
            "</script>"
    })
    void deletePairsBatchInternal(@Param("pairs") List<UserDepartmentPair> pairs);

    record DepartmentUserCount(String departmentId, long userCount) {}

    record UserDepartmentPair(String userId, String departmentId) {}
}
