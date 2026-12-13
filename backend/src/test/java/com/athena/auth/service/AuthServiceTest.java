package com.athena.auth.service;



import com.athena.security.enums.UserStatus;
import com.athena.security.enums.AuthProvider;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.auth.entity.AuthSessionEntity;
import com.athena.auth.mapper.AuthSessionMapper;
import com.athena.auth.model.AuthModels;
import com.athena.auth.model.AuthModels.AuthProvidersResponse;
import com.athena.auth.model.AuthModels.IssuedAuthResult;
import com.athena.auth.model.AuthModels.MockUserListResponse;
import com.athena.auth.model.AuthModels.UserDepartmentItem;
import com.athena.auth.model.AuthModels.UserOrgMembership;
import com.athena.auth.model.AuthModels.UserResponse;
import com.athena.common.TestTransactionTemplates;
import com.athena.config.AthenaProperties;
import com.athena.org.client.FeishuClient;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.org.model.OrgModels.FeishuUserIdentity;
import com.athena.org.model.OrgModels.OrgUserResponse;
import com.athena.org.service.OrgService;
import com.athena.security.crypto.Argon2PasswordHasher;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.security.enums.UserRole;
import com.athena.web.DomainException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class AuthServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    private UserMapper userMapper;
    private AuthSessionMapper authSessionMapper;
    private OrgService orgService;
    private FeishuClient feishuClient;
    private OAuthStateStore oauthStateStore;
    private LoginRateLimiter rateLimiter;
    private Argon2PasswordHasher passwordHasher;
    private AthenaProperties properties;
    private AuthService authService;

    @BeforeEach
    void setUp() {
        userMapper = mock(UserMapper.class);
        authSessionMapper = mock(AuthSessionMapper.class);
        orgService = mock(OrgService.class);
        feishuClient = mock(FeishuClient.class);
        oauthStateStore = mock(OAuthStateStore.class);
        rateLimiter = mock(LoginRateLimiter.class);
        passwordHasher = mock(Argon2PasswordHasher.class);
        properties = new AthenaProperties();

        when(passwordHasher.getDummyHash()).thenReturn("$argon2id$dummy");

        authService = new AuthService(
                userMapper,
                authSessionMapper,
                orgService,
                feishuClient,
                oauthStateStore,
                rateLimiter,
                passwordHasher,
                properties,
                TestTransactionTemplates.passthrough(),
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static UserEntity localUser(String id, String email, String status, String role) {
        UserEntity u = new UserEntity();
        u.setId(id);
        u.setEmail(email);
        u.setDisplayName("Alice");
        u.setStatus(UserStatus.fromValue(status));
        u.setRole(UserRole.fromValue(role));
        u.setAuthProvider(AuthProvider.LOCAL);
        u.setPasswordHash("$argon2id$real");
        u.setCreatedAt(NOW);
        u.setUpdatedAt(NOW);
        return u;
    }

    private static AuthContext authContext(String userId, String sessionId) {
        return new AuthContext(
                new AuthUser(userId, "a@b.com", "Alice", UserStatus.ACTIVE, UserRole.MEMBER, AuthProvider.LOCAL, null, "Dev", NOW, NOW),
                sessionId);
    }

    @Test
    void providersAndFlags() {
        when(feishuClient.isEnabled()).thenReturn(true);
        properties.setAuthMockEnabled(true);
        AuthProvidersResponse resp = authService.getProviders();
        assertThat(resp.feishuEnabled()).isTrue();
        assertThat(resp.localLoginEnabled()).isTrue();
        assertThat(resp.mockEnabled()).isTrue();
    }

    @Test
    void authenticate_handlesInvalidTokensAndSlidingExpiry() {
        assertThat(authService.authenticate(null)).isNull();
        assertThat(authService.authenticate("")).isNull();
        assertThat(authService.authenticate("x".repeat(513))).isNull();

        when(authSessionMapper.selectOne(any())).thenReturn(null);
        assertThat(authService.authenticate("tok_missing")).isNull();

        AuthSessionEntity session = new AuthSessionEntity();
        session.setId("ses_1");
        session.setUserId("usr_1");
        session.setExpiresAt(NOW.plusSeconds(1000)); // less than half of 7 days -> should extend!
        when(authSessionMapper.selectOne(any())).thenReturn(session);
        when(userMapper.selectOne(any())).thenReturn(null);
        assertThat(authService.authenticate("tok_no_user")).isNull();

        UserEntity user = localUser("usr_1", "a@b.com", "active", "member");
        when(userMapper.selectOne(any())).thenReturn(user);
        AuthContext ctx = authService.authenticate("tok_valid");
        assertThat(ctx).isNotNull();
        assertThat(ctx.user().id()).isEqualTo("usr_1");
        assertThat(ctx.sessionId()).isEqualTo("ses_1");
        verify(authSessionMapper).extendExpiry("ses_1", NOW.plusSeconds(AuthService.DEFAULT_SESSION_SECONDS));

        // Fresh session with > half remaining -> should not extend
        session.setExpiresAt(NOW.plusSeconds(AuthService.DEFAULT_SESSION_SECONDS));
        authService.authenticate("tok_valid_fresh");
        verify(authSessionMapper, org.mockito.Mockito.times(1)).extendExpiry(any(), any());
    }

    @Test
    void verifyActiveSessionUser_checksNullsSessionAndUser() {
        assertThat(authService.verifyActiveSessionUser(null, "s1")).isNull();
        assertThat(authService.verifyActiveSessionUser("u1", null)).isNull();

        when(authSessionMapper.selectOne(any())).thenReturn(null);
        assertThat(authService.verifyActiveSessionUser("u1", "s1")).isNull();

        AuthSessionEntity ses = new AuthSessionEntity();
        ses.setId("s1");
        when(authSessionMapper.selectOne(any())).thenReturn(ses);
        when(userMapper.selectOne(any())).thenReturn(localUser("u1", "a@b.com", "active", "member"));
        assertThat(authService.verifyActiveSessionUser("u1", "s1")).isNotNull();
    }

    @Test
    void login_enforcesRateLimitsValidatesPasswordAndIssuesSession() {
        // IP rate limited
        when(rateLimiter.consume(eq("login:ip:1.2.3.4"), eq(30), any(Duration.class))).thenReturn(false);
        assertThatThrownBy(() -> authService.login("a@b.com", "secret123456", false, "1.2.3.4"))
                .isInstanceOf(DomainException.class)
                .hasMessage("rate_limited")
                .extracting(e -> ((DomainException) e).getStatus())
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);

        // Account rate limited
        when(rateLimiter.consume(any(), eq(30), any())).thenReturn(true);
        when(rateLimiter.consume(any(), eq(5), any())).thenReturn(false);
        assertThatThrownBy(() -> authService.login("a@b.com", "secret123456", false, null))
                .isInstanceOf(DomainException.class)
                .hasMessage("rate_limited");

        // Blank or too long password
        when(rateLimiter.consume(any(), any(Integer.class), any())).thenReturn(true);
        assertThatThrownBy(() -> authService.login("a@b.com", "", false, "1.2.3.4"))
                .isInstanceOf(DomainException.class)
                .hasMessage("invalid_credentials");
        assertThatThrownBy(() -> authService.login("a@b.com", "x".repeat(129), false, "1.2.3.4"))
                .isInstanceOf(DomainException.class)
                .hasMessage("invalid_credentials");

        // Invalid email triggers dummy hash
        assertThatThrownBy(() -> authService.login("not-an-email", "secret123456", false, "1.2.3.4"))
                .isInstanceOf(DomainException.class)
                .hasMessage("invalid_credentials");
        verify(passwordHasher).verifyPassword("secret123456", "$argon2id$dummy");

        // Missing user triggers dummy hash
        when(userMapper.selectOne(any())).thenReturn(null);
        assertThatThrownBy(() -> authService.login("a@b.com", "secret123456", false, "1.2.3.4"))
                .isInstanceOf(DomainException.class)
                .hasMessage("invalid_credentials");

        // Disabled user fails even if password matches
        UserEntity disabled = localUser("u1", "a@b.com", "disabled", "member");
        when(userMapper.selectOne(any())).thenReturn(disabled);
        when(passwordHasher.verifyPassword("secret123456", "$argon2id$real")).thenReturn(true);
        assertThatThrownBy(() -> authService.login("a@b.com", "secret123456", false, "1.2.3.4"))
                .isInstanceOf(DomainException.class)
                .hasMessage("invalid_credentials");

        // Active user succeeds with rememberMe
        UserEntity active = localUser("u1", "a@b.com", "active", "super_admin");
        when(userMapper.selectOne(any())).thenReturn(active);
        IssuedAuthResult result = authService.login(" A@B.COM ", "secret123456", true, "1.2.3.4");
        assertThat(result.user().id()).isEqualTo("u1");
        assertThat(result.maxAgeSeconds()).isEqualTo(AuthService.REMEMBER_SESSION_SECONDS);
        assertThat(result.token()).isNotBlank();
        verify(authSessionMapper).insert(any(AuthSessionEntity.class));
        verify(rateLimiter).reset(any());
    }

    @Test
    void logout_revokesValidTokenAndIgnoresInvalid() {
        authService.logout(null);
        authService.logout("");
        authService.logout("x".repeat(513));
        verify(authSessionMapper, never()).revokeByTokenSha256(any(), any());

        authService.logout("raw_tok");
        verify(authSessionMapper).revokeByTokenSha256(AuthModels.sha256Hex("raw_tok"), NOW);
    }

    @Test
    void buildFeishuAuthorizeUrl_andHandleFeishuCallback_newAndExistingAndDisabled() {
        when(feishuClient.isEnabled()).thenReturn(false);
        assertThatThrownBy(() -> authService.buildFeishuAuthorizeUrl("/"))
                .isInstanceOf(DomainException.class)
                .hasMessage("feishu_not_enabled");
        assertThatThrownBy(() -> authService.handleFeishuCallback("c", "s"))
                .isInstanceOf(DomainException.class)
                .hasMessage("feishu_not_enabled");

        when(feishuClient.isEnabled()).thenReturn(true);
        when(oauthStateStore.issue("feishu", "/chat")).thenReturn("st_1");
        when(feishuClient.buildAuthorizeUrl("st_1")).thenReturn("https://feishu/auth?state=st_1");
        assertThat(authService.buildFeishuAuthorizeUrl("/chat")).isEqualTo("https://feishu/auth?state=st_1");

        // Missing code/state
        assertThatThrownBy(() -> authService.handleFeishuCallback(" ", "st_1"))
                .isInstanceOf(DomainException.class)
                .hasMessage("invalid_oauth_callback");
        // Missing state payload
        when(oauthStateStore.consume("st_bad", "feishu")).thenReturn(null);
        assertThatThrownBy(() -> authService.handleFeishuCallback("code1", "st_bad"))
                .isInstanceOf(DomainException.class)
                .hasMessage("invalid_oauth_state");

        // Create new Feishu user
        when(oauthStateStore.consume("st_ok", "feishu"))
                .thenReturn(new OAuthStateStore.StatePayload("feishu", "/chat"));
        when(feishuClient.exchangeCodeForUser("code1"))
                .thenReturn(new FeishuUserIdentity("on_1", "ou_1", "Alice\u0000", "alice@corp.com", "https://av", "E1", "Dev"));
        when(userMapper.selectOne(any())).thenReturn(null);
        when(userMapper.selectCount(any())).thenReturn(0L);

        AuthService.FeishuCallbackResult createdRes = authService.handleFeishuCallback("code1", "st_ok");
        assertThat(createdRes.returnTo()).isEqualTo("/chat");
        assertThat(createdRes.issued().user().displayName()).isEqualTo("Alice");
        verify(userMapper).insert(any(UserEntity.class));

        // Existing active Feishu user updated
        UserEntity existingFeishu = localUser("u_f", "old@corp.com", "active", "member");
        existingFeishu.setAuthProvider(AuthProvider.FEISHU);
        when(userMapper.selectOne(any())).thenReturn(existingFeishu);
        AuthService.FeishuCallbackResult updatedRes = authService.handleFeishuCallback("code1", "st_ok");
        assertThat(updatedRes.issued().user().id()).isEqualTo("u_f");
        verify(userMapper).updateById(existingFeishu);

        // Existing disabled Feishu user -> revokes sessions and throws 403
        UserEntity disabledFeishu = localUser("u_dis", "d@corp.com", "disabled", "member");
        disabledFeishu.setAuthProvider(AuthProvider.FEISHU);
        when(userMapper.selectOne(any())).thenReturn(disabledFeishu);
        assertThatThrownBy(() -> authService.handleFeishuCallback("code1", "st_ok"))
                .isInstanceOf(DomainException.class)
                .hasMessage("user_disabled")
                .extracting(e -> ((DomainException) e).getStatus())
                .isEqualTo(HttpStatus.FORBIDDEN);
        verify(authSessionMapper).revokeAllByUserId("u_dis", NOW);
    }

    @Test
    void getMe_andUpdateMe_validatesDisplayNameAndSession() {
        AuthContext ctx = authContext("u1", "s1");
        UserOrgMembership membership = new UserOrgMembership(
                List.of(new UserDepartmentItem("d1", "RD", "/d1/", true)), List.of("d1"));
        when(orgService.getUserOrgMembership("u1")).thenReturn(membership);

        UserResponse me = authService.getMe(ctx);
        assertThat(me.id()).isEqualTo("u1");
        assertThat(me.managedDepartmentIds()).containsExactly("d1");

        // Invalid display name (too long or control char)
        assertThatThrownBy(() -> authService.updateMe(ctx, "a".repeat(81)))
                .isInstanceOf(DomainException.class)
                .hasMessage("display_name_invalid");
        assertThatThrownBy(() -> authService.updateMe(ctx, "Bad\nName"))
                .isInstanceOf(DomainException.class)
                .hasMessage("display_name_invalid");

        // Session expired
        when(authSessionMapper.selectOne(any())).thenReturn(null);
        assertThatThrownBy(() -> authService.updateMe(ctx, "New Name"))
                .isInstanceOf(DomainException.class)
                .hasMessage("not_authenticated");

        // Success
        AuthSessionEntity ses = new AuthSessionEntity();
        ses.setId("s1");
        UserEntity u = localUser("u1", "a@b.com", "active", "member");
        when(authSessionMapper.selectOne(any())).thenReturn(ses);
        when(userMapper.selectOne(any())).thenReturn(u);
        when(userMapper.selectByIdForUpdate("u1")).thenReturn(u);

        UserResponse updated = authService.updateMe(ctx, "  New Name  ");
        assertThat(updated.displayName()).isEqualTo("New Name");
        verify(userMapper).updateById(u);
    }

    @Test
    void changePassword_validatesProviderRateLimitCurrentAndNewPassword() {
        AuthContext ctx = authContext("u1", "s1");

        when(userMapper.selectByIdForUpdate("u1")).thenReturn(null);
        assertThatThrownBy(() -> authService.changePassword(ctx, "old", "newpassword123"))
                .isInstanceOf(DomainException.class)
                .hasMessage("not_authenticated");

        UserEntity feishuUser = localUser("u1", "a@b.com", "active", "member");
        feishuUser.setAuthProvider(AuthProvider.FEISHU);
        when(userMapper.selectByIdForUpdate("u1")).thenReturn(feishuUser);
        assertThatThrownBy(() -> authService.changePassword(ctx, "old", "newpassword123"))
                .isInstanceOf(DomainException.class)
                .hasMessage("password_change_not_supported");

        UserEntity local = localUser("u1", "a@b.com", "active", "member");
        when(userMapper.selectByIdForUpdate("u1")).thenReturn(local);
        when(rateLimiter.consume(eq("change_password:user:u1"), eq(5), any())).thenReturn(false);
        assertThatThrownBy(() -> authService.changePassword(ctx, "old", "newpassword123"))
                .isInstanceOf(DomainException.class)
                .hasMessage("rate_limited");

        when(rateLimiter.consume(eq("change_password:user:u1"), eq(5), any())).thenReturn(true);
        when(passwordHasher.verifyPassword("wrong", "$argon2id$real")).thenReturn(false);
        assertThatThrownBy(() -> authService.changePassword(ctx, "wrong", "newpassword123"))
                .isInstanceOf(DomainException.class)
                .hasMessage("current_password_invalid");

        when(passwordHasher.verifyPassword("oldpass12345", "$argon2id$real")).thenReturn(true);
        assertThatThrownBy(() -> authService.changePassword(ctx, "oldpass12345", "short"))
                .isInstanceOf(DomainException.class)
                .hasMessage("password_invalid");

        when(passwordHasher.hashPassword("newpassword123")).thenReturn("$argon2id$new");
        doThrow(new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "rate_limit_unavailable"))
                .when(rateLimiter)
                .reset("change_password:user:u1");

        // Even if rateLimiter.reset throws DomainException, changePassword succeeds
        authService.changePassword(ctx, "oldpass12345", "newpassword123");
        assertThat(local.getPasswordHash()).isEqualTo("$argon2id$new");
        verify(authSessionMapper).revokeOtherSessions("u1", "s1", NOW);
    }

    @Test
    void mockUsersAndMockLogin_handlesEnabledDisabledMissingAndInactive() {
        properties.setAuthMockEnabled(false);
        assertThatThrownBy(() -> authService.listMockUsers())
                .isInstanceOf(DomainException.class)
                .hasMessage("auth_mock_not_enabled");
        assertThatThrownBy(() -> authService.mockLogin("mock_1"))
                .isInstanceOf(DomainException.class)
                .hasMessage("auth_mock_not_enabled");

        properties.setAuthMockEnabled(true);
        OrgUserResponse mockOrgUser = new OrgUserResponse(
                "mock_1", "m@mock", "Mock", UserRole.MEMBER, UserStatus.ACTIVE, AuthProvider.MOCK, "M1", "Dev", null, NOW, NOW, NOW, List.of(), List.of(), List.of());
        when(orgService.listActiveMockUsers()).thenReturn(List.of(mockOrgUser));
        MockUserListResponse list = authService.listMockUsers();
        assertThat(list.items()).hasSize(1);

        assertThatThrownBy(() -> authService.mockLogin("  "))
                .isInstanceOf(DomainException.class)
                .hasMessage("mock_user_not_found");

        when(userMapper.selectById("mock_missing")).thenReturn(null);
        assertThatThrownBy(() -> authService.mockLogin("mock_missing"))
                .isInstanceOf(DomainException.class)
                .hasMessage("mock_user_not_found");

        UserEntity inactiveMock = localUser("mock_2", "m2@mock", "disabled", "member");
        inactiveMock.setAuthProvider(AuthProvider.MOCK);
        when(userMapper.selectById("mock_2")).thenReturn(inactiveMock);
        assertThatThrownBy(() -> authService.mockLogin("mock_2"))
                .isInstanceOf(DomainException.class)
                .hasMessage("invalid_credentials");

        UserEntity activeMock = localUser("mock_1", "m1@mock", "active", "member");
        activeMock.setAuthProvider(AuthProvider.MOCK);
        when(userMapper.selectById("mock_1")).thenReturn(activeMock);
        IssuedAuthResult issued = authService.mockLogin(" mock_1 ");
        assertThat(issued.user().id()).isEqualTo("mock_1");
    }

    @Test
    void bootstrapSuperAdmin_createsUpdatesAndRejectsNonLocalConflict() {
        when(passwordHasher.hashPassword("superSecret123")).thenReturn("$argon2id$hash");
        when(userMapper.selectOne(any())).thenReturn(null);

        AuthService.BootstrapSuperAdminResult created =
                authService.bootstrapSuperAdmin("Admin@Corp.COM", "superSecret123", null);
        assertThat(created.created()).isTrue();
        assertThat(created.user().email()).isEqualTo("admin@corp.com");
        assertThat(created.user().displayName()).isEqualTo("Super Admin");
        verify(userMapper).insert(any(UserEntity.class));

        // Existing local user -> updated + sessions revoked
        UserEntity existingLocal = localUser("u_adm", "admin@corp.com", "disabled", "member");
        existingLocal.setDisplayName("");
        when(userMapper.selectOne(any())).thenReturn(existingLocal);
        AuthService.BootstrapSuperAdminResult updated =
                authService.bootstrapSuperAdmin("admin@corp.com", "superSecret123", null);
        assertThat(updated.created()).isFalse();
        assertThat(existingLocal.getRole()).isEqualTo(UserRole.SUPER_ADMIN);
        assertThat(existingLocal.getStatus()).isEqualTo(UserStatus.ACTIVE);
        assertThat(existingLocal.getDisplayName()).isEqualTo("Super Admin");
        verify(authSessionMapper).revokeAllByUserId("u_adm", NOW);

        // Existing non-local user -> conflict
        UserEntity existingFeishu = localUser("u_f", "admin@corp.com", "active", "member");
        existingFeishu.setAuthProvider(AuthProvider.FEISHU);
        when(userMapper.selectOne(any())).thenReturn(existingFeishu);
        assertThatThrownBy(() -> authService.bootstrapSuperAdmin("admin@corp.com", "superSecret123", "Boss"))
                .isInstanceOf(DomainException.class)
                .hasMessage("admin_promotion_unavailable");
    }

    @Test
    void promoteAdmin_byIdAndByEmailAndValidationErrors() {
        assertThatThrownBy(() -> authService.promoteAdmin("  ", ""))
                .isInstanceOf(DomainException.class)
                .hasMessage("email_or_user_id_required");

        assertThatThrownBy(() -> authService.promoteAdmin("bad-email", null))
                .isInstanceOf(DomainException.class)
                .hasMessage("admin_promotion_unavailable");

        when(userMapper.selectByIdForUpdate("u_missing")).thenReturn(null);
        assertThatThrownBy(() -> authService.promoteAdmin(null, "u_missing"))
                .isInstanceOf(DomainException.class)
                .hasMessage("admin_promotion_unavailable");

        UserEntity byIdUser = localUser("u1", "a@b.com", "active", "member");
        when(userMapper.selectByIdForUpdate("u1")).thenReturn(byIdUser);
        AuthUser promoted1 = authService.promoteAdmin(null, " u1 ");
        assertThat(promoted1.role()).isEqualTo(UserRole.SUPER_ADMIN);

        UserEntity byEmailUser = localUser("u2", "b@b.com", "active", "dept_admin");
        when(userMapper.selectOne(any())).thenReturn(byEmailUser);
        AuthUser promoted2 = authService.promoteAdmin("B@B.COM", null);
        assertThat(promoted2.role()).isEqualTo(UserRole.SUPER_ADMIN);
    }
}
