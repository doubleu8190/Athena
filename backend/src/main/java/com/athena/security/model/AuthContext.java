package com.athena.security.model;

/**
 * 一次已通过服务端验证的登录上下文。
 */
public record AuthContext(AuthUser user, String sessionId) {}
