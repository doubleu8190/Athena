package com.athena.org.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import com.athena.org.entity.UserEntity;

@Mapper
public interface UserMapper extends BaseMapper<UserEntity> {

    /**
     * 锁定指定用户行（用于并发安全的角色变更、停用或配额写入）。
     */
    @Select("SELECT * FROM users WHERE id = #{userId} AND deleted_at IS NULL FOR UPDATE")
    UserEntity selectByIdForUpdate(@Param("userId") String userId);

    /**
     * 统计当前活跃的超级管理员数量（带行锁防止并发降级/停用突破最后一名超管保护）。
     */
    @Select("SELECT COUNT(*) FROM (SELECT id FROM users WHERE role = 'super_admin' AND status = 'active' AND deleted_at IS NULL FOR UPDATE) t")
    long countActiveSuperAdminsForUpdate();

    /**
     * 单次联表校验活跃会话与活跃未删除用户，返回对应用户行。
     */
    @Select(
            "SELECT u.* FROM auth_sessions s JOIN users u ON u.id = s.user_id "
                    + "WHERE s.id = #{sessionId} AND s.user_id = #{userId} "
                    + "AND s.revoked_at IS NULL AND s.expires_at > #{now} "
                    + "AND u.status = 'active' AND u.deleted_at IS NULL")
    UserEntity selectActiveUserBySession(
            @Param("userId") String userId,
            @Param("sessionId") String sessionId,
            @Param("now") Instant now);

    default void upsertBatch(List<UserEntity> rows) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        upsertBatchInternal(rows);
    }

    @Insert({
            "<script>",
            "INSERT INTO users (id, email, display_name, status, role, auth_provider,",
            "external_union_id, external_open_id, employee_no, avatar_url, job_title,",
            "last_synced_at, created_at, updated_at) VALUES",
            "<foreach collection='rows' item='row' separator=','>",
            "(#{row.id}, #{row.email}, #{row.displayName}, #{row.status}, #{row.role},",
            "#{row.authProvider}, #{row.externalUnionId}, #{row.externalOpenId},",
            "#{row.employeeNo}, #{row.avatarUrl}, #{row.jobTitle}, #{row.lastSyncedAt},",
            "#{row.createdAt}, #{row.updatedAt})",
            "</foreach>",
            "ON CONFLICT (id) DO UPDATE SET",
            "email = EXCLUDED.email,",
            "display_name = EXCLUDED.display_name,",
            "status = EXCLUDED.status,",
            "external_union_id = EXCLUDED.external_union_id,",
            "external_open_id = EXCLUDED.external_open_id,",
            "employee_no = COALESCE(EXCLUDED.employee_no, users.employee_no),",
            "avatar_url = COALESCE(EXCLUDED.avatar_url, users.avatar_url),",
            "job_title = COALESCE(EXCLUDED.job_title, users.job_title),",
            "last_synced_at = EXCLUDED.last_synced_at,",
            "updated_at = EXCLUDED.updated_at",
            "</script>"
    })
    void upsertBatchInternal(@Param("rows") List<UserEntity> rows);
}
