package com.athena.org.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import com.athena.org.entity.UserEntity;

@Mapper
public interface UserMapper extends BaseMapper<UserEntity> {

    /**
     * 锁定指定用户行（用于并发安全的角色变更、停用或配额写入）。
     */
    @Select("SELECT * FROM users WHERE id = #{userId} AND deleted_time IS NULL FOR UPDATE")
    UserEntity selectByIdForUpdate(@Param("userId") String userId);

    /**
     * 统计当前活跃的超级管理员数量（带行锁防止并发降级/停用突破最后一名超管保护）。
     */
    @Select("SELECT COUNT(*) FROM (SELECT id FROM users WHERE role = 'super_admin' AND status = 'active' AND deleted_time IS NULL FOR UPDATE) t")
    long countActiveSuperAdminsForUpdate();
}
