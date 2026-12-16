package com.athena.auth.service;

import com.athena.auth.mapper.AuthSessionMapper;
import com.athena.security.model.AuthSessionPort;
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

    @Override
    public boolean isSessionActive(String userId, String sessionId, Instant now) {
        return authSessionMapper.findActiveSession(userId, sessionId, now) != null;
    }

    @Override
    public int revokeAllByUserId(String userId, Instant now) {
        return authSessionMapper.revokeAllByUserId(userId, now);
    }
}
