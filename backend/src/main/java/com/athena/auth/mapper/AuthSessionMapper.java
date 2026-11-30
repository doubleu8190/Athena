package com.athena.auth.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.time.Instant;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;
import com.athena.auth.entity.AuthSessionEntity;

@Mapper
public interface AuthSessionMapper extends BaseMapper<AuthSessionEntity> {

    /**
     * 批量吊销指定用户的全部未撤销会话（用于账号停用、离职同步或应急重置）。
     */
    @Update(
            "UPDATE auth_sessions SET revoked_time = #{now} "
                    + "WHERE user_id = #{userId} AND revoked_time IS NULL")
    int revokeAllByUserId(@Param("userId") String userId, @Param("now") Instant now);

    /**
     * 撤销指定用户除当前会话以外的其他全部活跃会话（用于修改密码后踢出其他设备）。
     */
    @Update(
            "UPDATE auth_sessions SET revoked_time = #{now} "
                    + "WHERE user_id = #{userId} AND id != #{keepSessionId} AND revoked_time IS NULL")
    int revokeOtherSessions(
            @Param("userId") String userId,
            @Param("keepSessionId") String keepSessionId,
            @Param("now") Instant now);

    /**
     * 撤销指定 token_hash 对应的会话（登出保持幂等）。
     */
    @Update(
            "UPDATE auth_sessions SET revoked_time = #{now} "
                    + "WHERE token_hash = #{tokenHash} AND revoked_time IS NULL")
    int revokeByTokenHash(@Param("tokenHash") String tokenHash, @Param("now") Instant now);

    /**
     * 滑动续期会话过期时间。
     */
    @Update(
            "UPDATE auth_sessions SET expires_at = #{newExpiresAt} "
                    + "WHERE id = #{sessionId} AND revoked_time IS NULL")
    int extendExpiry(@Param("sessionId") String sessionId, @Param("newExpiresAt") Instant newExpiresAt);
}
