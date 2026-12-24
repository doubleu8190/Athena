package com.athena.org.mapper;

import com.athena.org.entity.UserDepartmentEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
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

    record DepartmentUserCount(String departmentId, long userCount) {}
}
