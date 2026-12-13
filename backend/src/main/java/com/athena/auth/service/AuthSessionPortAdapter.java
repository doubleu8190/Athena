package com.athena.auth.service;

import com.athena.auth.entity.AuthSessionEntity;
import com.athena.auth.mapper.AuthSessionMapper;
import com.athena.security.model.AuthSessionPort;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.time.Instant;
import org.springframework.stereotype.Component;

/**
 * 基于 AuthSessionMapper 的认证会话端口实现。
 */
@Component
public class AuthSessionPortAdapter implements AuthSessionPort {

    private final AuthSessionMapper authSessionMapper;

    public AuthSessionPortAdapter(AuthSessionMapper authSessionMapper) {
        this.authSessionMapper = authSessionMapper;
    }

    @SuppressWarnings("null")
    @Override
    public boolean isSessionActive(String userId, String sessionId, Instant now) {
        if (userId == null || sessionId == null || now == null) {
            return false;
        }
        AuthSessionEntity session = authSessionMapper.selectOne(
                new LambdaQueryWrapper<AuthSessionEntity>()
                        .eq(AuthSessionEntity::getId, sessionId)
                        .eq(AuthSessionEntity::getUserId, userId)
                        .isNull(AuthSessionEntity::getRevokedAt)
                        .gt(AuthSessionEntity::getExpiresAt, now));
        return session != null;
    }

    @Override
    public int revokeAllByUserId(String userId, Instant now) {
        return authSessionMapper.revokeAllByUserId(userId, now);
    }
}
