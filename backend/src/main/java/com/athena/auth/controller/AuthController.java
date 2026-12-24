package com.athena.auth.controller;

import com.athena.auth.model.AuthModels.AuthProvidersResponse;
import com.athena.auth.model.AuthModels.ChangePasswordRequest;
import com.athena.auth.model.AuthModels.IssuedAuthResult;
import com.athena.auth.model.AuthModels.LoginRequest;
import com.athena.auth.model.AuthModels.MockLoginRequest;
import com.athena.auth.model.AuthModels.MockUserListResponse;
import com.athena.auth.model.AuthModels.UpdateCurrentUserRequest;
import com.athena.auth.model.AuthModels.UserResponse;
import com.athena.config.AthenaProperties;
import com.athena.org.model.OrgModels.UserOrgMembership;
import com.athena.org.service.OrgService;
import com.athena.security.model.AuthContext;
import com.athena.security.filter.AuthPrecheckFilter;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import com.athena.auth.service.AuthService;

/**
 * 企业身份认证 HTTP 接口（本地账号登录与非生产 Mock 快捷登录）。
 */
@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private final AuthService authService;
    private final OrgService orgService;
    private final AthenaProperties properties;

    public AuthController(
            AuthService authService, OrgService orgService, AthenaProperties properties) {
        this.authService = authService;
        this.orgService = orgService;
        this.properties = properties;
    }

    @GetMapping("/providers")
    public ResponseEntity<AuthProvidersResponse> providers() {
        return noStoreOk(authService.getProviders());
    }

    @PostMapping("/login")
    public ResponseEntity<UserResponse> login(
            @Valid @RequestBody LoginRequest body,
            HttpServletRequest request) {
        String clientKey = request.getRemoteAddr() != null ? request.getRemoteAddr() : "unknown";
        return okWithSession(authService.login(
                body.email(), body.password(), body.rememberMe(), clientKey));
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(HttpServletRequest request) {
        String token = extractSessionCookie(request);
        if (token != null) {
            authService.logout(token);
        }
        return ResponseEntity.noContent()
                .header(HttpHeaders.SET_COOKIE, buildSessionCookie("", 0))
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .build();
    }

    @GetMapping("/me")
    public ResponseEntity<UserResponse> me(HttpServletRequest request) {
        return noStoreOk(authService.getMe(AuthPrecheckFilter.requireAuth(request)));
    }

    @PatchMapping("/me")
    public ResponseEntity<UserResponse> updateMe(
            @Valid @RequestBody UpdateCurrentUserRequest body,
            HttpServletRequest request) {
        return noStoreOk(authService.updateMe(
                AuthPrecheckFilter.requireAuth(request), body.displayName()));
    }

    @PostMapping("/password")
    public ResponseEntity<Void> changePassword(
            @Valid @RequestBody ChangePasswordRequest body,
            HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        authService.changePassword(auth, body.currentPassword(), body.newPassword());
        return ResponseEntity.noContent()
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .build();
    }

    @GetMapping("/mock/users")
    public ResponseEntity<MockUserListResponse> mockUsers() {
        return noStoreOk(authService.listMockUsers());
    }

    @PostMapping("/mock/login")
    public ResponseEntity<UserResponse> mockLogin(@Valid @RequestBody MockLoginRequest body) {
        return okWithSession(authService.mockLogin(body.userId()));
    }

    @GetMapping("/test/accounts")
    public ResponseEntity<MockUserListResponse> testAccounts() {
        return noStoreOk(authService.listTestAccounts());
    }

    @PostMapping("/test/login")
    public ResponseEntity<UserResponse> testLogin(@Valid @RequestBody MockLoginRequest body) {
        return okWithSession(authService.testLogin(body.userId()));
    }

    private static <T> ResponseEntity<T> noStoreOk(T body) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(body);
    }

    private ResponseEntity<UserResponse> okWithSession(IssuedAuthResult issued) {
        UserOrgMembership membership = orgService.getUserOrgMembership(issued.user().id());
        UserResponse userResponse = authService.toUserResponse(issued.user(), membership);
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, buildSessionCookie(issued.token(), issued.maxAgeSeconds()))
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(userResponse);
    }

    private String buildSessionCookie(String token, int maxAgeSeconds) {
        return ResponseCookie.from(properties.getSessionCookieName(), token)
                .httpOnly(true)
                .secure(properties.isCookieSecure())
                .path("/")
                .sameSite("Lax")
                .maxAge(maxAgeSeconds)
                .build()
                .toString();
    }

    private String extractSessionCookie(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        String cookieName = properties.getSessionCookieName();
        String matched = null;
        for (Cookie cookie : cookies) {
            if (cookieName.equals(cookie.getName())) {
                matched = cookie.getValue();
            }
        }
        return (matched == null || matched.isEmpty()) ? null : matched;
    }
}
