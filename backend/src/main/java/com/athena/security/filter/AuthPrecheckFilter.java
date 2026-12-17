package com.athena.security.filter;

import com.athena.config.AthenaProperties;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.security.model.Authenticator;
import com.athena.web.DomainException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.Collections;
import java.util.Enumeration;
import java.util.IdentityHashMap;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 全局前置同源校验与登录态鉴权过滤器。
 *
 * <p>
 * 在上传准入、请求体解析和 Controller 分发前执行：
 * 1. 写请求同源 Origin 校验；
 * 2. 公开认证路由放行；
 * 3. Cookie 会话鉴权并缓存 AuthContext 到 request attribute；
 * 4. /api/v1/admin/** 角色预检。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class AuthPrecheckFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(AuthPrecheckFilter.class);

    public static final String PRE_AUTH_CONTEXT_ATTR = "_pre_auth_context";
    public static final String NOT_AUTHENTICATED = "not_authenticated";
    public static final String ORIGIN_NOT_ALLOWED = "origin_not_allowed";
    public static final String ADMIN_REQUIRED = "admin_required";

    private static final String API_PREFIX = "/api/v1";
    private static final String ADMIN_PREFIX = "/api/v1/admin";
    private static final String SKILL_MANAGER_PREFIX = "/api/v1/admin/skills";
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");
    private static final Set<String> PUBLIC_AUTH_ROUTES = Set.of(
            "GET /api/v1/auth/providers",
            "POST /api/v1/auth/login",
            "POST /api/v1/auth/logout",
            "GET /api/v1/auth/feishu/authorize",
            "GET /api/v1/auth/feishu/callback",
            "GET /api/v1/auth/mock/users",
            "POST /api/v1/auth/mock/login",
            "GET /api/v1/auth/test/accounts",
            "POST /api/v1/auth/test/login");

    private final ObjectProvider<Authenticator> authenticatorProvider;
    private final AthenaProperties properties;

    public AuthPrecheckFilter(
            ObjectProvider<Authenticator> authenticatorProvider,
            AthenaProperties properties) {
        this.authenticatorProvider = authenticatorProvider;
        this.properties = properties;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain)
            throws ServletException, IOException {
        String path = request.getRequestURI();
        String method = request.getMethod() != null ? request.getMethod().toUpperCase() : "";

        if (!isPathUnderPrefix(path, API_PREFIX) || "OPTIONS".equals(method)) {
            filterChain.doFilter(request, response);
            return;
        }

        request.removeAttribute(PRE_AUTH_CONTEXT_ATTR);

        // 第一道防线：写请求先做同源校验，阻断跨站请求触达数据库或路由
        if (!isWriteOriginAllowed(request, method)) {
            writeJsonError(response, HttpServletResponse.SC_FORBIDDEN, ORIGIN_NOT_ALLOWED);
            return;
        }

        // 公开认证路由白名单通过 Origin 校验后直接放行
        if (PUBLIC_AUTH_ROUTES.contains(method + " " + path)) {
            filterChain.doFilter(request, response);
            return;
        }

        // 未装配 Authenticator 时（例如纯骨架阶段或局部测试）交由下游处理
        Authenticator authenticator = authenticatorProvider.getIfAvailable();
        if (authenticator == null) {
            filterChain.doFilter(request, response);
            return;
        }

        AuthContext context = authenticateRequest(request, response, authenticator, path);
        if (context == null) {
            return;
        }

        if (!isRoleAllowedForPath(path, context.user().role())) {
            writeJsonError(response, HttpServletResponse.SC_FORBIDDEN, ADMIN_REQUIRED);
            return;
        }

        // 缓存当前请求已验证上下文，避免下游重复查库
        request.setAttribute(PRE_AUTH_CONTEXT_ATTR, context);
        filterChain.doFilter(request, response);
    }

    public static AuthContext currentAuth(HttpServletRequest request) {
        Object attr = request.getAttribute(PRE_AUTH_CONTEXT_ATTR);
        return attr instanceof AuthContext ctx ? ctx : null;
    }

    public static AuthContext requireAuth(HttpServletRequest request) {
        return requireAuth(request, NOT_AUTHENTICATED);
    }

    public static AuthContext requireAuth(HttpServletRequest request, String errorCode) {
        AuthContext ctx = currentAuth(request);
        if (ctx == null) {
            throw new DomainException(HttpStatus.UNAUTHORIZED, errorCode);
        }
        return ctx;
    }

    private boolean isWriteOriginAllowed(HttpServletRequest request, String method) {
        if (SAFE_METHODS.contains(method)) {
            return true;
        }
        Enumeration<String> originHeaders = request.getHeaders("Origin");
        if (originHeaders == null || !originHeaders.hasMoreElements()) {
            return true;
        }
        String requestOrigin = resolveRequestOrigin(request);
        String publicOrigin = properties.getPublicOrigin();
        for (String supplied : Collections.list(originHeaders)) {
            if (!OriginValidator.isOriginAllowed(method, supplied, requestOrigin, publicOrigin)) {
                return false;
            }
        }
        return true;
    }

    private AuthContext authenticateRequest(
            HttpServletRequest request,
            HttpServletResponse response,
            Authenticator authenticator,
            String path)
            throws IOException {
        String token = extractCookieToken(request, properties.getSessionCookieName());
        if (token == null || token.isEmpty()) {
            writeJsonError(response, HttpServletResponse.SC_UNAUTHORIZED, NOT_AUTHENTICATED);
            return null;
        }
        AuthContext context;
        try {
            context = authenticator.authenticate(token);
        } catch (RuntimeException e) {
            if (e instanceof DataAccessException || e.getCause() instanceof SQLException) {
                log.error("database_unavailable path={}", path, e);
                writeJsonError(
                        response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "database_unavailable");
                return null;
            }
            throw e;
        }
        if (context == null) {
            writeJsonError(response, HttpServletResponse.SC_UNAUTHORIZED, NOT_AUTHENTICATED);
            return null;
        }
        return context;
    }

    private static boolean isRoleAllowedForPath(String path, UserRole role) {
        if (isPathUnderPrefix(path, SKILL_MANAGER_PREFIX)) {
            return role == UserRole.SUPER_ADMIN || role == UserRole.DEPT_ADMIN;
        }
        if (isPathUnderPrefix(path, ADMIN_PREFIX)) {
            return role == UserRole.SUPER_ADMIN;
        }
        return true;
    }

    private static boolean isPathUnderPrefix(String path, String prefix) {
        return path != null && (path.equals(prefix) || path.startsWith(prefix + "/"));
    }

    private static String extractCookieToken(HttpServletRequest request, String cookieName) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        String matched = null;
        for (Cookie cookie : cookies) {
            if (cookieName.equals(cookie.getName())) {
                matched = cookie.getValue();
            }
        }
        return (matched == null || matched.isEmpty()) ? null : matched;
    }

    private static String resolveRequestOrigin(HttpServletRequest request) {
        String scheme = request.getScheme();
        String hostHeader = request.getHeader("Host");
        if (hostHeader != null && !hostHeader.isBlank()) {
            String normalized = OriginValidator.normalizeOrigin(scheme + "://" + hostHeader.trim());
            if (normalized != null) {
                return normalized;
            }
        }
        String serverName = request.getServerName();
        if (serverName == null || serverName.isBlank()) {
            return null;
        }
        String formattedHost = serverName.contains(":") && !serverName.startsWith("[")
                ? "[" + serverName + "]"
                : serverName;
        int port = request.getServerPort();
        String netloc = port > 0 ? formattedHost + ":" + port : formattedHost;
        return OriginValidator.normalizeOrigin(scheme + "://" + netloc);
    }

    static void writeJsonError(HttpServletResponse response, int status, String detail)
            throws IOException {
        if (response.isCommitted()) {
            return;
        }
        byte[] body = ("{\"detail\":\"" + detail + "\"}").getBytes(StandardCharsets.UTF_8);
        response.setStatus(status);
        response.setHeader("Cache-Control", "no-store");
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentLength(body.length);
        response.getOutputStream().write(body);
    }

    /**
     * 沿异常 cause 链查找目标异常类型（防止循环引用死循环）。
     */
    static <T extends Throwable> T findCause(Throwable throwable, Class<T> targetType) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = throwable;
        while (current != null && visited.add(current)) {
            if (targetType.isInstance(current)) {
                return targetType.cast(current);
            }
            current = current.getCause();
        }
        return null;
    }
}
