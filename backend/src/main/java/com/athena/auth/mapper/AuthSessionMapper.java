package com.athena.auth.mapper;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.time.Instant;
import java.util.Collection;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;
import com.athena.auth.entity.AuthSessionUserEntity;
import com.athena.auth.entity.AuthSessionEntity;

@Mapper
public interface AuthSessionMapper extends BaseMapper<AuthSessionEntity> {

    /**
     * 批量吊销指定用户的全部未撤销会话（用于账号停用、离职同步或应急重置）。
     */
    @Update(
            "UPDATE auth_sessions SET revoked_at = #{now} "
                    + "WHERE user_id = #{userId} AND revoked_at IS NULL")
    int revokeAllByUserId(@Param("userId") String userId, @Param("now") Instant now);

    /**
     * 按用户 ID 集合批量吊销全部未撤销会话，返回被吊销的会话总数。
     */
    default int revokeAllByUserIds(Collection<String> userIds, Instant now) {
        if (userIds == null || userIds.isEmpty()) {
            return 0;
        }
        return revokeAllByUserIdsInternal(userIds, now);
    }

    @Update({
            "<script>",
            "UPDATE auth_sessions SET revoked_at = #{now}",
            "WHERE revoked_at IS NULL AND user_id IN",
            "<foreach collection='userIds' item='userId' open='(' separator=',' close=')'>",
            "#{userId}",
            "</foreach>",
            "</script>"
    })
    int revokeAllByUserIdsInternal(
            @Param("userIds") Collection<String> userIds, @Param("now") Instant now);

    /**
     * 撤销指定用户除当前会话以外的其他全部活跃会话（用于修改密码后踢出其他设备）。
     */
    @Update(
            "UPDATE auth_sessions SET revoked_at = #{now} "
                    + "WHERE user_id = #{userId} AND id != #{keepSessionId} AND revoked_at IS NULL")
    int revokeOtherSessions(
            @Param("userId") String userId,
            @Param("keepSessionId") String keepSessionId,
            @Param("now") Instant now);

    /**
     * 撤销指定 token_sha256 对应的会话（登出保持幂等）。
     */
    @Update(
            "UPDATE auth_sessions SET revoked_at = #{now} "
                    + "WHERE token_sha256 = #{tokenSha256} AND revoked_at IS NULL")
    int revokeByTokenSha256(@Param("tokenSha256") String tokenSha256, @Param("now") Instant now);

    /**
     * 滑动续期会话过期时间。
     */
    @Update(
            "UPDATE auth_sessions SET expires_at = #{newExpiresAt} "
                    + "WHERE id = #{sessionId} AND revoked_at IS NULL")
    int extendExpiry(@Param("sessionId") String sessionId, @Param("newExpiresAt") Instant newExpiresAt);

    /**
     * 查询指定用户与会话 ID 对应的未撤销且未过期活跃会话。
     */
    @SuppressWarnings("null")
    default AuthSessionEntity findActiveSession(String userId, String sessionId, Instant now) {
        if (userId == null || sessionId == null || now == null) {
            return null;
        }
        return selectOne(
                new LambdaQueryWrapper<AuthSessionEntity>()
                        .eq(AuthSessionEntity::getId, sessionId)
                        .eq(AuthSessionEntity::getUserId, userId)
                        .isNull(AuthSessionEntity::getRevokedAt)
                        .gt(AuthSessionEntity::getExpiresAt, now));
    }

    /**
     * 按 token 哈希单次联表查询未撤销、未过期会话及活跃用户。
     */
    @Select(
            "SELECT s.id AS session_id, s.expires_at, u.id AS user_id, u.email, "
                    + "u.display_name, u.status, u.role, u.auth_provider, u.avatar_url, "
                    + "u.job_title, u.created_at, u.updated_at "
                    + "FROM auth_sessions s JOIN users u ON u.id = s.user_id "
                    + "WHERE s.token_sha256 = #{tokenHash} AND s.revoked_at IS NULL "
                    + "AND s.expires_at > #{now} AND u.status = 'active' "
                    + "AND u.deleted_at IS NULL")
    AuthSessionUserEntity findActiveSessionUserByTokenHash(
            @Param("tokenHash") String tokenHash, @Param("now") Instant now);

    /**
     * 按用户与会话 ID 单次联表查询未撤销、未过期会话及活跃用户。
     */
    @Select(
            "SELECT s.id AS session_id, s.expires_at, u.id AS user_id, u.email, "
                    + "u.display_name, u.status, u.role, u.auth_provider, u.avatar_url, "
                    + "u.job_title, u.created_at, u.updated_at "
                    + "FROM auth_sessions s JOIN users u ON u.id = s.user_id "
                    + "WHERE s.id = #{sessionId} AND s.user_id = #{userId} "
                    + "AND s.revoked_at IS NULL AND s.expires_at > #{now} "
                    + "AND u.status = 'active' AND u.deleted_at IS NULL")
    AuthSessionUserEntity findActiveSessionUserByUserIdAndSessionId(
            @Param("userId") String userId,
            @Param("sessionId") String sessionId,
            @Param("now") Instant now);

    /**
     * 按用户与会话 ID 单次左联表查询活跃会话及用户行，供需要区分会话与用户状态的复核。
     */
    @Select(
            "SELECT s.id AS session_id, s.expires_at, u.id AS user_id, u.email, "
                    + "u.display_name, u.status, u.role, u.auth_provider, u.avatar_url, "
                    + "u.job_title, u.created_at, u.updated_at, u.deleted_at "
                    + "FROM auth_sessions s LEFT JOIN users u ON u.id = s.user_id "
                    + "WHERE s.id = #{sessionId} AND s.user_id = #{userId} "
                    + "AND s.revoked_at IS NULL AND s.expires_at > #{now}")
    AuthSessionUserEntity findActiveSessionWithUser(
            @Param("userId") String userId,
            @Param("sessionId") String sessionId,
            @Param("now") Instant now);
}
