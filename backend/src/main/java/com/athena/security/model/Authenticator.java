package com.athena.security.model;

/**
 * HTTP 鉴权层所需的会话 Token 验证端口（由 AuthService 实现，便于过滤器和单测解耦）。
 */
public interface Authenticator {

    /**
     * 验证原始 Cookie Token 并返回登录上下文；无效或过期返回 null。
     */
    AuthContext authenticate(String token);
}
